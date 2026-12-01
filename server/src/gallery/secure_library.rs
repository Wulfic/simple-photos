//! The per-user **Secure Gallery** (L1, TODO.md §4f; migration 048).
//!
//! Every secured photo has a membership in its owner's one gallery of kind
//! `'library'`; custom secure albums are extra membership rows naming the same
//! photo. So:
//!
//! - removing a photo from an album, or deleting an album, only drops album rows
//!   — the library row keeps it secure;
//! - removing it from the library ("Move out of Secure") drops every membership
//!   the user has for it, which is what returns it to the main gallery.
//!
//! The library's id is deterministic (`lib-<user_id>`) so a primary and its
//! backup name it identically and the backup's upsert cannot collide with the
//! one-library-per-user unique index.
//!
//! "Same photo" across memberships = same `blob_id`: a moved row's `blob_id` is
//! the photo id, and an adopted row copies its donor's `blob_id` verbatim
//! (`add_gallery_item`), so this one column identifies every membership of a
//! photo in both storage modes.

use chrono::Utc;
use sqlx::{SqliteConnection, SqlitePool};
use uuid::Uuid;

use crate::error::AppError;

/// `encrypted_galleries.kind` of the per-user Secure Gallery.
pub const KIND_LIBRARY: &str = "library";
/// `encrypted_galleries.kind` of a user-created secure album.
pub const KIND_ALBUM: &str = "album";
/// The Secure Gallery's display name (the clients render it as the pinned tile).
pub const LIBRARY_NAME: &str = "Secure Gallery";

/// The deterministic id of `user_id`'s Secure Gallery.
pub fn library_id(user_id: &str) -> String {
    format!("lib-{user_id}")
}

/// The kind of `gallery_id` if `user_id` owns it, else `None` — the ownership
/// check every handler starts with (IDOR guard), now also telling it which
/// rules apply.
pub async fn gallery_kind(
    pool: &SqlitePool,
    user_id: &str,
    gallery_id: &str,
) -> Result<Option<String>, AppError> {
    Ok(
        sqlx::query_scalar("SELECT kind FROM encrypted_galleries WHERE id = ? AND user_id = ?")
            .bind(gallery_id)
            .bind(user_id)
            .fetch_optional(pool)
            .await?,
    )
}

/// Create `user_id`'s Secure Gallery if it does not exist yet; returns its id.
///
/// Reads first so the common case (it exists) never takes the write lock — the
/// album list calls this on every open.
pub async fn ensure_library(pool: &SqlitePool, user_id: &str) -> Result<String, AppError> {
    let id = library_id(user_id);
    let exists: bool = sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM encrypted_galleries WHERE id = ? AND user_id = ? AND kind = ?)",
    )
    .bind(&id)
    .bind(user_id)
    .bind(KIND_LIBRARY)
    .fetch_one(pool)
    .await?;
    if exists {
        return Ok(id);
    }
    let created = sqlx::query(
        "INSERT OR IGNORE INTO encrypted_galleries \
         (id, user_id, name, password_hash, created_at, kind) \
         VALUES (?, ?, ?, 'account-auth', ?, ?)",
    )
    .bind(&id)
    .bind(user_id)
    .bind(LIBRARY_NAME)
    .bind(Utc::now().to_rfc3339())
    .bind(KIND_LIBRARY)
    .execute(pool)
    .await?;
    if created.rows_affected() > 0 {
        tracing::info!(user_id = %user_id, gallery_id = %id, "[DIAG:SECURE_LIBRARY] Created Secure Gallery");
    }
    Ok(id)
}

/// Give membership `item_id`'s photo a library row if it has none, copied from
/// that row (same blob ids, storage mode and crop). Returns whether one was
/// added. Idempotent.
///
/// Called on every album add (the invariant's normal path) and before every
/// album-row removal (its fail-closed net: if a row ever lacked a library twin,
/// dropping it would silently un-secure the photo).
pub async fn ensure_in_library(
    conn: &mut SqliteConnection,
    user_id: &str,
    item_id: &str,
) -> Result<bool, AppError> {
    let lib = library_id(user_id);
    let added = sqlx::query(
        "INSERT INTO encrypted_gallery_items \
         (id, gallery_id, blob_id, added_at, original_blob_id, encrypted_blob_id, \
          encrypted_thumb_blob_id, original_photo_hash, crop_metadata, storage_mode) \
         SELECT ?1, ?2, gi.blob_id, gi.added_at, gi.original_blob_id, gi.encrypted_blob_id, \
                gi.encrypted_thumb_blob_id, gi.original_photo_hash, gi.crop_metadata, gi.storage_mode \
         FROM encrypted_gallery_items gi \
         JOIN encrypted_galleries g ON g.id = gi.gallery_id AND g.user_id = ?3 \
         WHERE gi.id = ?4 \
           AND gi.gallery_id != ?2 \
           AND NOT EXISTS (SELECT 1 FROM encrypted_gallery_items l \
                           WHERE l.gallery_id = ?2 AND l.blob_id = gi.blob_id)",
    )
    .bind(Uuid::new_v4().to_string())
    .bind(&lib)
    .bind(user_id)
    .bind(item_id)
    .execute(&mut *conn)
    .await?;
    Ok(added.rows_affected() > 0)
}

/// [`ensure_in_library`] for every row of album `gallery_id` — the net under
/// deleting an album. Returns how many library rows it had to add (expected 0;
/// non-zero is logged by the caller as an invariant repair).
pub async fn ensure_album_in_library(
    conn: &mut SqliteConnection,
    user_id: &str,
    gallery_id: &str,
) -> Result<u64, AppError> {
    let lib = library_id(user_id);
    // One new id per row: SQLite's randomblob, hex-encoded (the ids are opaque).
    let added = sqlx::query(
        "INSERT INTO encrypted_gallery_items \
         (id, gallery_id, blob_id, added_at, original_blob_id, encrypted_blob_id, \
          encrypted_thumb_blob_id, original_photo_hash, crop_metadata, storage_mode) \
         SELECT lower(hex(randomblob(16))), ?1, gi.blob_id, MIN(gi.added_at), gi.original_blob_id, \
                gi.encrypted_blob_id, gi.encrypted_thumb_blob_id, gi.original_photo_hash, \
                gi.crop_metadata, gi.storage_mode \
         FROM encrypted_gallery_items gi \
         JOIN encrypted_galleries g ON g.id = gi.gallery_id AND g.user_id = ?2 \
         WHERE gi.gallery_id = ?3 AND gi.gallery_id != ?1 \
           AND NOT EXISTS (SELECT 1 FROM encrypted_gallery_items l \
                           WHERE l.gallery_id = ?1 AND l.blob_id = gi.blob_id) \
         GROUP BY gi.blob_id",
    )
    .bind(&lib)
    .bind(user_id)
    .bind(gallery_id)
    .execute(&mut *conn)
    .await?;
    Ok(added.rows_affected())
}

/// Delete every membership `user_id` has for the photo behind `item_id`
/// EXCEPT `item_id` itself — the album rows that must go when a photo leaves
/// the library. Rows only: bytes are the caller's business (the remaining row
/// goes through the normal removal, which then sees no other reference).
pub async fn drop_other_memberships(
    conn: &mut SqliteConnection,
    user_id: &str,
    item_id: &str,
) -> Result<u64, AppError> {
    let dropped = sqlx::query(
        "DELETE FROM encrypted_gallery_items \
         WHERE id != ?1 \
           AND blob_id = (SELECT blob_id FROM encrypted_gallery_items WHERE id = ?1) \
           AND gallery_id IN (SELECT id FROM encrypted_galleries WHERE user_id = ?2)",
    )
    .bind(item_id)
    .bind(user_id)
    .execute(&mut *conn)
    .await?;
    Ok(dropped.rows_affected())
}

#[cfg(test)]
mod tests {
    use super::*;
    use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions};
    use std::str::FromStr;

    async fn pool() -> SqlitePool {
        let opts = SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(false);
        let pool = SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();
        pool
    }

    async fn album(pool: &SqlitePool, id: &str, user: &str) {
        sqlx::query(
            "INSERT INTO encrypted_galleries (id, user_id, name, password_hash, created_at) \
             VALUES (?, ?, ?, 'x', '2026-12-01T00:00:00Z')",
        )
        .bind(id)
        .bind(user)
        .bind(format!("album-{id}"))
        .execute(pool)
        .await
        .unwrap();
    }

    async fn member(pool: &SqlitePool, item: &str, gallery: &str, photo: &str, added: &str) {
        sqlx::query(
            "INSERT INTO encrypted_gallery_items \
             (id, gallery_id, blob_id, added_at, original_blob_id, crop_metadata, storage_mode) \
             VALUES (?, ?, ?, ?, ?, ?, 'moved')",
        )
        .bind(item)
        .bind(gallery)
        .bind(photo)
        .bind(added)
        .bind(photo)
        .bind(format!("crop-{item}"))
        .execute(pool)
        .await
        .unwrap();
    }

    async fn rows(pool: &SqlitePool, gallery: &str) -> Vec<(String, String)> {
        sqlx::query_as(
            "SELECT blob_id, COALESCE(crop_metadata, '') FROM encrypted_gallery_items \
             WHERE gallery_id = ? ORDER BY blob_id",
        )
        .bind(gallery)
        .fetch_all(pool)
        .await
        .unwrap()
    }

    #[tokio::test]
    async fn ensure_library_creates_once_with_the_deterministic_id() {
        let pool = pool().await;
        assert_eq!(ensure_library(&pool, "u1").await.unwrap(), "lib-u1");
        assert_eq!(ensure_library(&pool, "u1").await.unwrap(), "lib-u1");
        let (n, kind): (i64, String) = sqlx::query_as(
            "SELECT COUNT(*), MAX(kind) FROM encrypted_galleries WHERE user_id = 'u1'",
        )
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!((n, kind.as_str()), (1, KIND_LIBRARY));
        assert_eq!(
            gallery_kind(&pool, "u1", "lib-u1")
                .await
                .unwrap()
                .as_deref(),
            Some(KIND_LIBRARY)
        );
        assert_eq!(
            gallery_kind(&pool, "u2", "lib-u1").await.unwrap(),
            None,
            "IDOR"
        );
    }

    #[tokio::test]
    async fn one_library_per_user_is_enforced_by_the_schema() {
        let pool = pool().await;
        ensure_library(&pool, "u1").await.unwrap();
        let dup = sqlx::query(
            "INSERT INTO encrypted_galleries (id, user_id, name, password_hash, created_at, kind) \
             VALUES ('other', 'u1', 'x', 'x', 'x', 'library')",
        )
        .execute(&pool)
        .await;
        assert!(
            dup.is_err(),
            "a second library for one user must be refused"
        );
    }

    #[tokio::test]
    async fn ensure_in_library_copies_the_album_row_once() {
        let pool = pool().await;
        ensure_library(&pool, "u1").await.unwrap();
        album(&pool, "a1", "u1").await;
        member(&pool, "i1", "a1", "p1", "2026-12-01T01:00:00Z").await;

        let mut c = pool.acquire().await.unwrap();
        assert!(ensure_in_library(&mut c, "u1", "i1").await.unwrap());
        assert!(
            !ensure_in_library(&mut c, "u1", "i1").await.unwrap(),
            "idempotent"
        );
        // Another user's item is never copied into this user's library.
        assert!(!ensure_in_library(&mut c, "u2", "i1").await.unwrap());
        drop(c);
        assert_eq!(
            rows(&pool, "lib-u1").await,
            [("p1".into(), "crop-i1".into())]
        );
    }

    #[tokio::test]
    async fn ensure_album_in_library_fills_only_missing_photos() {
        let pool = pool().await;
        ensure_library(&pool, "u1").await.unwrap();
        album(&pool, "a1", "u1").await;
        member(&pool, "i1", "a1", "p1", "2026-12-01T01:00:00Z").await;
        member(&pool, "i2", "a1", "p2", "2026-12-01T01:00:00Z").await;
        member(&pool, "l1", "lib-u1", "p1", "2026-12-01T00:00:00Z").await;

        let mut c = pool.acquire().await.unwrap();
        assert_eq!(
            ensure_album_in_library(&mut c, "u1", "a1").await.unwrap(),
            1
        );
        assert_eq!(
            ensure_album_in_library(&mut c, "u1", "a1").await.unwrap(),
            0
        );
        drop(c);
        let lib: Vec<String> = rows(&pool, "lib-u1")
            .await
            .into_iter()
            .map(|r| r.0)
            .collect();
        assert_eq!(lib, ["p1", "p2"]);
    }

    #[tokio::test]
    async fn drop_other_memberships_spares_the_named_row_and_other_users() {
        let pool = pool().await;
        ensure_library(&pool, "u1").await.unwrap();
        album(&pool, "a1", "u1").await;
        album(&pool, "a2", "u1").await;
        album(&pool, "b1", "u2").await;
        member(&pool, "l1", "lib-u1", "p1", "x").await;
        member(&pool, "i1", "a1", "p1", "x").await;
        member(&pool, "i2", "a2", "p1", "x").await;
        member(&pool, "i3", "a1", "p2", "x").await;
        member(&pool, "o1", "b1", "p1", "x").await; // another user's row, same id

        let mut c = pool.acquire().await.unwrap();
        assert_eq!(drop_other_memberships(&mut c, "u1", "l1").await.unwrap(), 2);
        drop(c);
        let left: Vec<String> =
            sqlx::query_scalar("SELECT id FROM encrypted_gallery_items ORDER BY id")
                .fetch_all(&pool)
                .await
                .unwrap();
        assert_eq!(left, ["i3", "l1", "o1"]);
    }

    /// Migration 048's backfill: one library per user with memberships, one
    /// library row per distinct photo, copied from its EARLIEST membership.
    #[tokio::test]
    async fn migration_048_backfills_one_library_row_per_photo() {
        let pool = pool().await;
        album(&pool, "a1", "u1").await;
        album(&pool, "a2", "u1").await;
        album(&pool, "e1", "u3").await; // empty album: no library for u3
        member(&pool, "i1", "a1", "p1", "2026-12-01T02:00:00Z").await;
        member(&pool, "i2", "a2", "p1", "2026-12-01T01:00:00Z").await; // earliest p1
        member(&pool, "i3", "a2", "p2", "2026-12-01T03:00:00Z").await;

        // Re-run the migration's backfill statements (the ALTER/INDEX already ran).
        let sql = include_str!("../../migrations/048_secure_library.sql");
        let backfill = &sql[sql.find("INSERT INTO encrypted_galleries").unwrap()..];
        sqlx::raw_sql(backfill).execute(&pool).await.unwrap();

        let libs: Vec<(String, String, String)> = sqlx::query_as(
            "SELECT id, user_id, created_at FROM encrypted_galleries WHERE kind = 'library'",
        )
        .fetch_all(&pool)
        .await
        .unwrap();
        assert_eq!(
            libs,
            [("lib-u1".into(), "u1".into(), "2026-12-01T01:00:00Z".into())]
        );
        assert_eq!(
            rows(&pool, "lib-u1").await,
            [
                ("p1".into(), "crop-i2".into()),
                ("p2".into(), "crop-i3".into())
            ]
        );
    }

    /// The reverse documented in migration 048 runs and leaves the pre-048
    /// album rows intact.
    #[tokio::test]
    async fn migration_048_documented_reverse_runs() {
        let pool = pool().await;
        ensure_library(&pool, "u1").await.unwrap();
        album(&pool, "a1", "u1").await;
        member(&pool, "i1", "a1", "p1", "x").await;
        member(&pool, "l1", "lib-u1", "p1", "x").await;

        sqlx::raw_sql(
            "DELETE FROM encrypted_gallery_items \
               WHERE gallery_id IN (SELECT id FROM encrypted_galleries WHERE kind = 'library'); \
             DELETE FROM encrypted_galleries WHERE kind = 'library'; \
             DROP INDEX IF EXISTS idx_enc_galleries_one_library; \
             ALTER TABLE encrypted_galleries DROP COLUMN kind;",
        )
        .execute(&pool)
        .await
        .unwrap();

        let left: Vec<String> = sqlx::query_scalar("SELECT id FROM encrypted_gallery_items")
            .fetch_all(&pool)
            .await
            .unwrap();
        assert_eq!(left, ["i1"]);
        // The pre-048 gallery insert still works.
        album(&pool, "a2", "u1").await;
    }
}
