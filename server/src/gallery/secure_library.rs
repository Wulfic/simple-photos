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

/// Where a secure Save Copy (V5) of membership `item_id` comes from and goes to.
#[derive(Debug, PartialEq, Eq)]
pub struct SecureCopyPlan {
    /// The `photos` row to render from: the membership's own photo (`blob_id`
    /// of a moved row, or a legacy clone's row), else the original it was
    /// secured from. `None` = a bare blob no `photos` row owns — nothing the
    /// renderer can read metadata from.
    pub source_photo_id: Option<String>,
    /// Every gallery of this user that holds the photo, **always including the
    /// Secure Gallery**, sorted. The copy gets one membership in each, so it
    /// is exactly as secured as its original (owner, 2026-12-02: "never the
    /// regular library").
    pub galleries: Vec<String>,
}

/// Resolve a secure copy of `item_id` in `gallery_id`, owner-scoped. `None` when
/// the user has no such membership (IDOR ⇒ 404 at the caller).
///
/// The library is added even if a pre-048 photo somehow lacks its library row:
/// the copy must land in the Secure Gallery whatever the original's state.
/// Caller must have run [`ensure_library`].
pub async fn secure_copy_plan(
    pool: &SqlitePool,
    user_id: &str,
    gallery_id: &str,
    item_id: &str,
) -> Result<Option<SecureCopyPlan>, AppError> {
    let row: Option<(String, Option<String>)> = sqlx::query_as(
        "SELECT gi.blob_id, gi.original_blob_id FROM encrypted_gallery_items gi \
         JOIN encrypted_galleries g ON g.id = gi.gallery_id \
         WHERE gi.id = ?1 AND gi.gallery_id = ?2 AND g.user_id = ?3",
    )
    .bind(item_id)
    .bind(gallery_id)
    .bind(user_id)
    .fetch_optional(pool)
    .await?;
    let Some((blob_id, original_id)) = row else {
        return Ok(None);
    };

    // Prefer the membership's own row (moved: the photo; legacy clone: the
    // clone, which carries the album's edit state) over the original.
    let source_photo_id: Option<String> = sqlx::query_scalar(
        "SELECT id FROM photos WHERE user_id = ?1 AND id IN (?2, ?3) \
         ORDER BY (id = ?2) DESC LIMIT 1",
    )
    .bind(user_id)
    .bind(&blob_id)
    .bind(original_id.as_deref().unwrap_or(&blob_id))
    .fetch_optional(pool)
    .await?;

    let mut galleries: Vec<String> = sqlx::query_scalar(
        "SELECT DISTINCT gi.gallery_id FROM encrypted_gallery_items gi \
         JOIN encrypted_galleries g ON g.id = gi.gallery_id \
         WHERE g.user_id = ?1 AND gi.blob_id = ?2",
    )
    .bind(user_id)
    .bind(&blob_id)
    .fetch_all(pool)
    .await?;
    let lib = library_id(user_id);
    if !galleries.contains(&lib) {
        galleries.push(lib);
    }
    galleries.sort();

    Ok(Some(SecureCopyPlan {
        source_photo_id,
        galleries,
    }))
}

/// File a freshly-created copy `photo_id` into `galleries` as `'moved'`
/// memberships — the shape `add_gallery_item` gives a photo it secures, so every
/// feed, removal and backup path treats the copy like any other secured photo.
///
/// Must run in the SAME transaction as the copy's `photos` INSERT: the regular
/// feeds hide a photo only through these rows (`ELIGIBLE_PREDICATE`), so a commit
/// in between would publish a copy of a secured photo to the main gallery.
/// Returns `(gallery_id, item_id)` per row, in `galleries` order.
pub async fn insert_copy_memberships(
    conn: &mut SqliteConnection,
    galleries: &[String],
    photo_id: &str,
    added_at: &str,
) -> Result<Vec<(String, String)>, AppError> {
    let mut out = Vec::with_capacity(galleries.len());
    for gallery_id in galleries {
        let item_id = Uuid::new_v4().to_string();
        sqlx::query(
            "INSERT INTO encrypted_gallery_items \
             (id, gallery_id, blob_id, added_at, original_blob_id, original_photo_hash, \
              encrypted_blob_id, encrypted_thumb_blob_id, crop_metadata, storage_mode) \
             VALUES (?, ?, ?, ?, ?, NULL, NULL, NULL, NULL, 'moved')",
        )
        .bind(&item_id)
        .bind(gallery_id)
        .bind(photo_id)
        .bind(added_at)
        .bind(photo_id)
        .execute(&mut *conn)
        .await?;
        out.push((gallery_id.clone(), item_id));
    }
    Ok(out)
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

    async fn photo(pool: &SqlitePool, id: &str, user: &str) {
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
             size_bytes, width, height, created_at) \
             VALUES (?, ?, 'a.jpg', '', 'image/jpeg', 'photo', 1, 1, 1, '2026-12-01T00:00:00Z')",
        )
        .bind(id)
        .bind(user)
        .execute(pool)
        .await
        .unwrap();
    }

    /// V5: a secure copy goes into the Secure Gallery and every album that
    /// holds the source photo — and nowhere else.
    #[tokio::test]
    async fn secure_copy_plan_targets_library_and_every_album_of_the_photo() {
        let pool = pool().await;
        ensure_library(&pool, "u1").await.unwrap();
        album(&pool, "a1", "u1").await;
        album(&pool, "a2", "u1").await;
        album(&pool, "a3", "u1").await; // does not hold p1
        album(&pool, "b1", "u2").await; // another user's album with the same id
        photo(&pool, "p1", "u1").await;
        member(&pool, "l1", "lib-u1", "p1", "x").await;
        member(&pool, "i1", "a1", "p1", "x").await;
        member(&pool, "i2", "a2", "p1", "x").await;
        member(&pool, "o1", "b1", "p1", "x").await;

        let plan = secure_copy_plan(&pool, "u1", "a1", "i1").await.unwrap();
        assert_eq!(
            plan,
            Some(SecureCopyPlan {
                source_photo_id: Some("p1".into()),
                galleries: vec!["a1".into(), "a2".into(), "lib-u1".into()],
            })
        );
        // IDOR: the other user's membership, and a mismatched gallery, resolve nothing.
        assert_eq!(
            secure_copy_plan(&pool, "u1", "b1", "o1").await.unwrap(),
            None
        );
        assert_eq!(
            secure_copy_plan(&pool, "u2", "a1", "i1").await.unwrap(),
            None
        );
        assert_eq!(
            secure_copy_plan(&pool, "u1", "a2", "i1").await.unwrap(),
            None
        );
    }

    /// A photo missing its library row still has its copy filed in the library.
    #[tokio::test]
    async fn secure_copy_plan_always_includes_the_library() {
        let pool = pool().await;
        ensure_library(&pool, "u1").await.unwrap();
        album(&pool, "a1", "u1").await;
        photo(&pool, "p1", "u1").await;
        member(&pool, "i1", "a1", "p1", "x").await;
        let plan = secure_copy_plan(&pool, "u1", "a1", "i1")
            .await
            .unwrap()
            .unwrap();
        assert_eq!(plan.galleries, ["a1", "lib-u1"]);
    }

    /// A legacy clone row whose `blob_id` names no `photos` row renders from the
    /// original; a bare blob with neither resolves no source.
    #[tokio::test]
    async fn secure_copy_plan_falls_back_to_the_original_photo() {
        let pool = pool().await;
        ensure_library(&pool, "u1").await.unwrap();
        photo(&pool, "orig", "u1").await;
        sqlx::query(
            "INSERT INTO encrypted_gallery_items (id, gallery_id, blob_id, added_at, original_blob_id, storage_mode) \
             VALUES ('c1', 'lib-u1', 'clone-blob', 'x', 'orig', 'clone'), \
                    ('c2', 'lib-u1', 'bare-blob', 'x', NULL, 'clone')",
        )
        .execute(&pool)
        .await
        .unwrap();
        let plan = secure_copy_plan(&pool, "u1", "lib-u1", "c1")
            .await
            .unwrap()
            .unwrap();
        assert_eq!(plan.source_photo_id.as_deref(), Some("orig"));
        let bare = secure_copy_plan(&pool, "u1", "lib-u1", "c2")
            .await
            .unwrap()
            .unwrap();
        assert_eq!(bare.source_photo_id, None);
    }

    /// The copy's memberships make it invisible to the main gallery: the same
    /// `ELIGIBLE_PREDICATE` every regular feed uses excludes it after commit.
    #[tokio::test]
    async fn inserted_copy_memberships_hide_the_copy_from_the_main_gallery() {
        use crate::gallery::eligibility::eligible_for_user;
        let pool = pool().await;
        ensure_library(&pool, "u1").await.unwrap();
        album(&pool, "a1", "u1").await;

        let mut tx = crate::db::begin_write(&pool).await.unwrap();
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
             size_bytes, width, height, created_at) \
             VALUES ('copy', 'u1', 'Copy of a.jpg', '', 'image/jpeg', 'photo', 1, 1, 1, 'x')",
        )
        .execute(&mut *tx)
        .await
        .unwrap();
        let rows = insert_copy_memberships(
            &mut tx,
            &["a1".to_string(), "lib-u1".to_string()],
            "copy",
            "2026-12-02T00:00:00Z",
        )
        .await
        .unwrap();
        tx.commit().await.unwrap();

        assert_eq!(
            rows.iter().map(|r| r.0.as_str()).collect::<Vec<_>>(),
            ["a1", "lib-u1"]
        );
        let eligible: Vec<String> = sqlx::query_scalar(&format!(
            "SELECT p.id FROM photos p WHERE {}",
            eligible_for_user()
        ))
        .bind("u1")
        .fetch_all(&pool)
        .await
        .unwrap();
        assert!(
            eligible.is_empty(),
            "secure copy leaked into the main feed: {eligible:?}"
        );
        let modes: Vec<(String, String, String)> = sqlx::query_as(
            "SELECT blob_id, original_blob_id, storage_mode FROM encrypted_gallery_items",
        )
        .fetch_all(&pool)
        .await
        .unwrap();
        assert!(modes
            .iter()
            .all(|m| m == &("copy".into(), "copy".into(), "moved".into())));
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
