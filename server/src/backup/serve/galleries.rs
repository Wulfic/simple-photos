//! Secure-gallery sync endpoint: full-state replacement of
//! `encrypted_galleries` / `encrypted_gallery_items` plus a retroactive purge
//! of stale photos/blobs that have since become secure-album clones.

use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::Json;

use crate::error::AppError;
use crate::state::AppState;

use super::validate_api_key;

/// The `storage_mode` to store for a synced membership (S3, TODO Â§4d).
///
/// Absent means the sender predates migration 044, and every row such a sender
/// ever wrote was a clone. An unrecognised value fails CLOSED to `'moved'`:
/// removal of a moved row never destroys bytes and the 044 trigger protects its
/// photo, whereas a wrong `'clone'` lets a removal delete what may be the only
/// copy of the user's photo.
pub(crate) fn normalize_storage_mode(sent: Option<&str>) -> &'static str {
    use crate::gallery::secure::{STORAGE_CLONE, STORAGE_MOVED};
    match sent {
        None => STORAGE_CLONE,
        Some(s) if s == STORAGE_CLONE => STORAGE_CLONE,
        Some(s) => {
            if s != STORAGE_MOVED {
                tracing::warn!(
                    storage_mode = %s,
                    "backup gallery sync: unknown storage_mode â€” stored as 'moved' (fail closed)"
                );
            }
            STORAGE_MOVED
        }
    }
}

/// POST /api/backup/sync-secure-galleries
/// Receives the full state of `encrypted_galleries` and `encrypted_gallery_items`
/// from the primary.  Upserts all rows and removes any that no longer exist on
/// the primary (full-state replacement).
///
/// This ensures the backup knows which `photos` rows are secure-album clones
/// and can filter them from the regular gallery view via `encrypted-sync`.
pub async fn backup_sync_secure_galleries(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<serde_json::Value>,
) -> Result<StatusCode, AppError> {
    validate_api_key(&state, &headers).await?;

    let galleries = body
        .get("galleries")
        .and_then(|v| v.as_array())
        .cloned()
        .unwrap_or_default();
    let items = body
        .get("items")
        .and_then(|v| v.as_array())
        .cloned()
        .unwrap_or_default();

    let mut tx = crate::db::begin_write(&state.pool).await?;

    // Upsert galleries
    let mut gallery_ids = std::collections::HashSet::new();
    for g in &galleries {
        let id = g["id"].as_str().unwrap_or_default();
        let user_id = g["user_id"].as_str().unwrap_or_default();
        let name = g["name"].as_str().unwrap_or_default();
        let password_hash = g["password_hash"].as_str().unwrap_or("account-auth");
        let created_at = g["created_at"].as_str().unwrap_or_default();
        // A primary older than migration 048 sends no kind: every gallery it
        // has is an album.
        let kind = match g["kind"].as_str() {
            Some(crate::gallery::secure_library::KIND_LIBRARY) => {
                crate::gallery::secure_library::KIND_LIBRARY
            }
            _ => crate::gallery::secure_library::KIND_ALBUM,
        };

        if id.is_empty() || user_id.is_empty() {
            continue;
        }

        gallery_ids.insert(id.to_string());

        sqlx::query(
            "INSERT INTO encrypted_galleries (id, user_id, name, password_hash, created_at, kind) \
             VALUES (?, ?, ?, ?, ?, ?) \
             ON CONFLICT(id) DO UPDATE SET \
               name = excluded.name, \
               password_hash = excluded.password_hash, \
               kind = excluded.kind",
        )
        .bind(id)
        .bind(user_id)
        .bind(name)
        .bind(password_hash)
        .bind(created_at)
        .bind(kind)
        .execute(&mut *tx)
        .await?;
    }

    // Upsert items
    let mut item_ids = std::collections::HashSet::new();
    for i in &items {
        let id = i["id"].as_str().unwrap_or_default();
        let gallery_id = i["gallery_id"].as_str().unwrap_or_default();
        let blob_id = i["blob_id"].as_str().unwrap_or_default();
        let added_at = i["added_at"].as_str().unwrap_or_default();
        let original_blob_id = i["original_blob_id"].as_str();
        let encrypted_blob_id = i["encrypted_blob_id"].as_str();
        let encrypted_thumb_blob_id = i["encrypted_thumb_blob_id"].as_str();
        let original_photo_hash = i["original_photo_hash"].as_str();

        if id.is_empty() || gallery_id.is_empty() || blob_id.is_empty() {
            continue;
        }

        item_ids.insert(id.to_string());

        // No placeholder `blobs` row any more (S3, TODO Â§4d). It existed only to
        // satisfy `blob_id REFERENCES blobs(id)`, which migration 044 dropped â€”
        // and for a MOVED bare blob it was actively harmful: a placeholder
        // under the real blob's id made the backup report "I have it", so the
        // primary never sent the bytes and the secure item 404'd here.
        let storage_mode = normalize_storage_mode(i["storage_mode"].as_str());

        sqlx::query(
            "INSERT INTO encrypted_gallery_items (id, gallery_id, blob_id, added_at, original_blob_id, encrypted_blob_id, encrypted_thumb_blob_id, original_photo_hash, storage_mode) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) \
             ON CONFLICT(id) DO UPDATE SET \
               blob_id = excluded.blob_id, \
               original_blob_id = excluded.original_blob_id, \
               encrypted_blob_id = excluded.encrypted_blob_id, \
               encrypted_thumb_blob_id = excluded.encrypted_thumb_blob_id, \
               original_photo_hash = excluded.original_photo_hash, \
               storage_mode = excluded.storage_mode",
        )
        .bind(id)
        .bind(gallery_id)
        .bind(blob_id)
        .bind(added_at)
        .bind(original_blob_id)
        .bind(encrypted_blob_id)
        .bind(encrypted_thumb_blob_id)
        .bind(original_photo_hash)
        .bind(storage_mode)
        .execute(&mut *tx)
        .await?;
    }

    // Remove galleries/items that no longer exist on the primary.
    // Only prune if the primary sent at least one gallery (avoid wiping
    // everything when the request is empty due to a transient error).
    if !gallery_ids.is_empty() {
        let existing_gallery_ids: Vec<String> =
            sqlx::query_scalar("SELECT id FROM encrypted_galleries")
                .fetch_all(&mut *tx)
                .await
                .unwrap_or_default();

        for existing_id in &existing_gallery_ids {
            if !gallery_ids.contains(existing_id) {
                sqlx::query("DELETE FROM encrypted_galleries WHERE id = ?")
                    .bind(existing_id)
                    .execute(&mut *tx)
                    .await?;
            }
        }
    }

    if !item_ids.is_empty() {
        let existing_item_ids: Vec<String> =
            sqlx::query_scalar("SELECT id FROM encrypted_gallery_items")
                .fetch_all(&mut *tx)
                .await
                .unwrap_or_default();

        for existing_id in &existing_item_ids {
            if !item_ids.contains(existing_id) {
                sqlx::query("DELETE FROM encrypted_gallery_items WHERE id = ?")
                    .bind(existing_id)
                    .execute(&mut *tx)
                    .await?;
            }
        }
    }

    // â”€â”€ Retroactive purge â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€
    // A photo synced here BEFORE it became a legacy secure-album CLONE (or
    // the original a clone shadowed) is now a stale duplicate: remove it so it
    // no longer appears in backup listings. Never a MOVED membership's photo â€”
    // that photo IS the secure item, its only copy (F14).
    let hidden_ids = clone_purge_targets(&mut tx).await?;

    let mut purged = PurgeCounts::default();
    // Unlinked only AFTER the transaction commits, and only for rows whose
    // DELETE actually removed them, so autoscan cannot re-register a purged
    // file and a refused DELETE never costs a file.
    let mut files_to_delete: Vec<String> = Vec::new();

    for hidden_id in &hidden_ids {
        purge_stale_id(&mut tx, hidden_id, &mut files_to_delete, &mut purged).await?;
    }

    // Acquire scan_lock BEFORE committing so that a concurrent autoscan
    // cannot re-register a purged file in the window between the DB commit
    // (which removes the photos row) and the physical file deletion.
    // background_auto_scan_task uses try_lock(), so it will simply skip
    // this cycle rather than block.
    let _scan_guard = state.scan_lock.lock().await;

    tx.commit().await?;

    // Delete physical files from disk so autoscan cannot re-register them.
    // The scan_lock is held, preventing any concurrent scan from seeing
    // orphaned files between the DB purge and physical deletion.
    if !files_to_delete.is_empty() {
        let storage_root = (**state.storage_root.load()).clone();
        let mut deleted_files = 0usize;
        for rel_path in &files_to_delete {
            let full_path = storage_root.join(rel_path);
            match tokio::fs::remove_file(&full_path).await {
                Ok(_) => {
                    deleted_files += 1;
                    tracing::debug!("Purged file from disk: {}", rel_path);
                }
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                    // Already gone â€” not an error
                }
                Err(e) => {
                    tracing::warn!("Failed to delete purged file {}: {}", rel_path, e);
                }
            }
        }
        if deleted_files > 0 {
            tracing::info!(
                "Secure gallery purge: deleted {} physical files from disk",
                deleted_files
            );
        }
    }

    drop(_scan_guard);

    if purged.photos > 0 || purged.blobs > 0 || purged.refused > 0 {
        tracing::info!(
            purged_photos = purged.photos,
            purged_blobs = purged.blobs,
            refused = purged.refused,
            "Secure gallery sync: purged stale clone rows from backup"
        );
    }

    tracing::info!(
        "Received secure gallery sync: {} galleries, {} items",
        galleries.len(),
        items.len()
    );

    Ok(StatusCode::OK)
}

/// Ids the retroactive purge may remove: what a legacy CLONE membership names
/// (the clone row, and the original it shadowed) â€” minus anything a MOVED
/// membership names, because a moved photo IS the secure item (F14). Before
/// F14 this took every membership id, and the backup unlinked the files of a
/// photo secured after it was backed up.
pub(crate) async fn clone_purge_targets(
    conn: &mut sqlx::SqliteConnection,
) -> Result<Vec<String>, sqlx::Error> {
    sqlx::query_scalar(
        "SELECT blob_id FROM encrypted_gallery_items WHERE storage_mode = 'clone' \
         UNION \
         SELECT original_blob_id FROM encrypted_gallery_items \
         WHERE original_blob_id IS NOT NULL AND storage_mode = 'clone' \
         EXCEPT \
         SELECT blob_id FROM encrypted_gallery_items WHERE storage_mode != 'clone' \
         EXCEPT \
         SELECT original_blob_id FROM encrypted_gallery_items \
         WHERE original_blob_id IS NOT NULL AND storage_mode != 'clone'",
    )
    .fetch_all(&mut *conn)
    .await
}

#[derive(Debug, Default)]
struct PurgeCounts {
    photos: usize,
    blobs: usize,
    /// Photo rows whose DELETE was refused (e.g. the 044 trigger) â€” kept, files too.
    refused: usize,
}

/// Remove one stale id's photo row, its server-encrypted blobs, and a bare
/// blob row of the same id. Each file path is queued only after the DELETE
/// that owns it removed a row.
async fn purge_stale_id(
    tx: &mut sqlx::SqliteConnection,
    id: &str,
    files: &mut Vec<String>,
    counts: &mut PurgeCounts,
) -> Result<(), sqlx::Error> {
    type PhotoPaths = (String, Option<String>, Option<String>, Option<String>);
    let photo: Option<PhotoPaths> = sqlx::query_as(
        "SELECT file_path, thumb_path, encrypted_blob_id, encrypted_thumb_blob_id \
         FROM photos WHERE id = ?",
    )
    .bind(id)
    .fetch_optional(&mut *tx)
    .await?;

    if let Some((file_path, thumb_path, enc_blob, enc_thumb)) = photo {
        match sqlx::query("DELETE FROM photos WHERE id = ?")
            .bind(id)
            .execute(&mut *tx)
            .await
        {
            Ok(r) if r.rows_affected() > 0 => {
                counts.photos += 1;
                files.extend(Some(file_path).filter(|p| !p.is_empty()));
                files.extend(thumb_path.filter(|p| !p.is_empty()));
                sqlx::query("DELETE FROM photo_tags WHERE photo_id = ?")
                    .bind(id)
                    .execute(&mut *tx)
                    .await?;
                for enc in [enc_blob, enc_thumb].into_iter().flatten() {
                    counts.blobs += delete_unreferenced_blob(tx, &enc, files).await?;
                }
            }
            Ok(_) => {}
            Err(e) => {
                // Keep the row AND its files: a refused delete must never
                // turn into an unlink.
                counts.refused += 1;
                tracing::warn!(photo_id = %id, error = %e,
                    "backup gallery purge: photo row kept (delete refused); files untouched");
            }
        }
    }

    counts.blobs += delete_unreferenced_blob(tx, id, files).await?;
    Ok(())
}

/// Delete a blob row unless any membership still names it (as its item, or as
/// its encrypted blob/thumb); queue its file only when a row was removed.
async fn delete_unreferenced_blob(
    tx: &mut sqlx::SqliteConnection,
    blob_id: &str,
    files: &mut Vec<String>,
) -> Result<usize, sqlx::Error> {
    let path: Option<String> = sqlx::query_scalar("SELECT storage_path FROM blobs WHERE id = ?")
        .bind(blob_id)
        .fetch_optional(&mut *tx)
        .await?;
    let removed = sqlx::query(
        "DELETE FROM blobs WHERE id = ? \
           AND id NOT IN (SELECT blob_id FROM encrypted_gallery_items) \
           AND id NOT IN (SELECT encrypted_blob_id FROM encrypted_gallery_items \
                          WHERE encrypted_blob_id IS NOT NULL) \
           AND id NOT IN (SELECT encrypted_thumb_blob_id FROM encrypted_gallery_items \
                          WHERE encrypted_thumb_blob_id IS NOT NULL)",
    )
    .bind(blob_id)
    .execute(&mut *tx)
    .await?
    .rows_affected() as usize;
    if removed > 0 {
        files.extend(path.filter(|p| !p.is_empty()));
    } else if path.is_some() {
        tracing::info!(blob_id = %blob_id, "backup gallery purge: blob kept (still referenced)");
    }
    Ok(removed)
}

#[cfg(test)]
mod tests {
    use super::{clone_purge_targets, normalize_storage_mode, purge_stale_id, PurgeCounts};
    use std::str::FromStr;

    async fn pool() -> sqlx::SqlitePool {
        let opts = sqlx::sqlite::SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(false);
        let pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();
        for sql in [
            "INSERT INTO users (id, username, password_hash, created_at) \
             VALUES ('u1', 'u1', 'x', '2026-12-09T00:00:00Z')",
            "INSERT INTO encrypted_galleries (id, user_id, name, password_hash, created_at) \
             VALUES ('g1', 'u1', 'S', 'account-auth', '2026-12-09T00:00:00Z')",
        ] {
            sqlx::query(sql).execute(&pool).await.unwrap();
        }
        pool
    }

    async fn photo(pool: &sqlx::SqlitePool, id: &str) {
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, file_path, thumb_path, mime_type, \
             media_type, size_bytes, width, height, created_at) \
             VALUES (?, 'u1', 'a.jpg', ?, ?, 'image/jpeg', 'photo', 1, 1, 1, '2026-12-09')",
        )
        .bind(id)
        .bind(format!("photos/{id}.jpg"))
        .bind(format!("thumbs/{id}.jpg"))
        .execute(pool)
        .await
        .unwrap();
    }

    async fn member(pool: &sqlx::SqlitePool, id: &str, blob: &str, orig: Option<&str>, mode: &str) {
        sqlx::query(
            "INSERT INTO encrypted_gallery_items \
             (id, gallery_id, blob_id, added_at, original_blob_id, storage_mode) \
             VALUES (?, 'g1', ?, '2026-12-09', ?, ?)",
        )
        .bind(id)
        .bind(blob)
        .bind(orig)
        .bind(mode)
        .execute(pool)
        .await
        .unwrap();
    }

    /// F14: a moved photo IS the secure item — never a purge target, even when
    /// a legacy clone row also names it.
    #[tokio::test]
    async fn purge_targets_only_what_clone_rows_name() {
        let pool = pool().await;
        member(&pool, "m1", "moved-photo", Some("moved-photo"), "moved").await;
        member(&pool, "c1", "clone-row", Some("clone-original"), "clone").await;
        member(&pool, "c2", "clone-row-2", Some("moved-photo"), "clone").await;

        let mut c = pool.acquire().await.unwrap();
        let mut got = clone_purge_targets(&mut c).await.unwrap();
        got.sort();
        assert_eq!(got, ["clone-original", "clone-row", "clone-row-2"]);
    }

    /// A refused photo DELETE (the 044 trigger) must queue no file: before F14
    /// the purge unlinked the files of a row it had failed to delete.
    #[tokio::test]
    async fn refused_delete_queues_no_file() {
        let pool = pool().await;
        photo(&pool, "p1").await;
        member(&pool, "m1", "p1", Some("p1"), "moved").await;

        let mut c = pool.acquire().await.unwrap();
        let (mut files, mut counts) = (Vec::new(), PurgeCounts::default());
        purge_stale_id(&mut c, "p1", &mut files, &mut counts)
            .await
            .unwrap();
        assert!(files.is_empty(), "queued for unlink: {files:?}");
        assert_eq!((counts.photos, counts.refused), (0, 1));
        let kept: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM photos WHERE id = 'p1'")
            .fetch_one(&mut *c)
            .await
            .unwrap();
        assert_eq!(kept, 1);
    }

    /// A stale clone row that is deleted queues exactly its own files.
    #[tokio::test]
    async fn deleted_clone_row_queues_its_files() {
        let pool = pool().await;
        photo(&pool, "c1").await;
        member(&pool, "k1", "other", Some("c1"), "clone").await;

        let mut c = pool.acquire().await.unwrap();
        let (mut files, mut counts) = (Vec::new(), PurgeCounts::default());
        purge_stale_id(&mut c, "c1", &mut files, &mut counts)
            .await
            .unwrap();
        assert_eq!(files, ["photos/c1.jpg", "thumbs/c1.jpg"]);
        assert_eq!(counts.photos, 1);
    }

    #[test]
    fn storage_mode_from_the_wire() {
        assert_eq!(normalize_storage_mode(None), "clone", "pre-044 sender");
        assert_eq!(normalize_storage_mode(Some("clone")), "clone");
        assert_eq!(normalize_storage_mode(Some("moved")), "moved");
        // Fail closed: never let an unknown value become a destroying 'clone'.
        assert_eq!(normalize_storage_mode(Some("")), "moved");
        assert_eq!(normalize_storage_mode(Some("CLONE")), "moved");
    }
}
