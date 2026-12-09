//! Who may see a photo through a shared album (TODO.md §2b Q12).
//!
//! The media handlers (`/photos/{id}/file|thumb|thumbnail|web|motion-video`)
//! used to bind `user_id = caller` in every lookup, so an album member got a
//! 404 for every photo the album owner shared. Access is now resolved here,
//! once, and the handlers bind the OWNER's id that this returns.
//!
//! # The rule
//!
//! A caller may see photo `p` when they own it, or when ALL of these hold for
//! at least one shared album `sa` with a `ref_type = 'photo'` row naming `p`:
//!
//! 1. the caller owns `sa` or is one of its members;
//! 2. `p` is in the gallery feed ([`ELIGIBLE_PREDICATE`]) — securing a photo
//!    after sharing it withdraws it; trashing deletes the `photos` row, so a
//!    trashed photo has nothing to match at all;
//! 3. `p`'s owner (the contributor) still owns `sa` or is still a member —
//!    removing a member withdraws the photos they shared.
//!
//! Library media is decrypted server-side with the instance key, so serving
//! the owner's bytes is all a member needs: no key ever leaves the server.
//! `ref_type = 'blob'` rows grant nothing — a raw client blob is only readable
//! with its owner's own key.
//!
//! [`visible_in_album`] is the single statement of 1–3's photo half (2 and 3);
//! the album listing interpolates it too, so a photo is listed exactly when it
//! can be fetched.

use crate::error::AppError;
use crate::gallery::eligibility::ELIGIBLE_PREDICATE;

/// `WHERE` fragment: shared-album row `sap` (in album `sa`) shows photo `p`.
///
/// Callers alias `photos p`, `shared_album_photos sap`, `shared_albums sa`.
/// Uses no bind parameters, so it can sit inside any query.
pub fn visible_in_album() -> String {
    format!(
        "sap.ref_type = 'photo' AND sap.photo_ref = p.id AND {ELIGIBLE_PREDICATE} \
         AND (sa.owner_user_id = p.user_id \
              OR EXISTS(SELECT 1 FROM shared_album_members cm \
                        WHERE cm.album_id = sa.id AND cm.user_id = p.user_id))"
    )
}

/// Returns the owner's user id when `caller` may see `photo_id`, else `None`.
///
/// `None` covers "no such photo" and "exists but not yours / not shared with
/// you" alike: callers answer both with the same 404, so the media routes are
/// not an oracle for which photo ids exist.
///
/// The caller's OWN photo is returned without the eligibility check — the
/// owner's secure photos stay reachable, gated as before by
/// `require_secure_access` in each handler.
pub async fn viewable_photo_owner(
    pool: &sqlx::SqlitePool,
    photo_id: &str,
    caller: &str,
) -> Result<Option<String>, AppError> {
    // ?1 = photo id, ?2 = caller.
    let sql = format!(
        "SELECT p.user_id FROM photos p WHERE p.id = ?1 AND ( \
           p.user_id = ?2 \
           OR EXISTS( \
             SELECT 1 FROM shared_album_photos sap \
             JOIN shared_albums sa ON sa.id = sap.album_id \
             WHERE {visible} \
               AND (sa.owner_user_id = ?2 \
                    OR EXISTS(SELECT 1 FROM shared_album_members m \
                              WHERE m.album_id = sa.id AND m.user_id = ?2)) \
           ) \
         )",
        visible = visible_in_album()
    );
    let owner: Option<String> = sqlx::query_scalar(&sql)
        .bind(photo_id)
        .bind(caller)
        .fetch_optional(pool)
        .await?;

    if let Some(owner_id) = &owner {
        if owner_id != caller {
            tracing::debug!(
                photo_id = %photo_id,
                caller = %caller,
                owner = %owner_id,
                "shared access: serving another user's photo through a shared album"
            );
        }
    }
    Ok(owner)
}

/// [`viewable_photo_owner`] for a handler: the owner id, or a logged 404.
pub async fn require_viewable_photo(
    pool: &sqlx::SqlitePool,
    photo_id: &str,
    caller: &str,
    route: &'static str,
) -> Result<String, AppError> {
    match viewable_photo_owner(pool, photo_id, caller).await? {
        Some(owner) => Ok(owner),
        None => {
            tracing::warn!(
                user_id = %caller,
                photo_id = %photo_id,
                route,
                "photo not found, or not owned by / shared with the caller"
            );
            Err(AppError::NotFound)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions};
    use sqlx::SqlitePool;
    use std::str::FromStr;

    async fn pool() -> SqlitePool {
        let opts = SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(true);
        let pool = SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();
        // owner, member, stranger
        for u in ["own", "mem", "str"] {
            sqlx::query(
                "INSERT INTO users (id, username, password_hash, created_at) \
                 VALUES (?, ?, 'x', '2026-01-01T00:00:00Z')",
            )
            .bind(u)
            .bind(format!("name-{u}"))
            .execute(&pool)
            .await
            .unwrap();
        }
        pool
    }

    async fn photo(pool: &SqlitePool, id: &str, user: &str) {
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
             created_at, encrypted_blob_id) \
             VALUES (?, ?, 'IMG.jpg', '', 'image/jpeg', 'photo', '2026-12-09T00:00:00Z', ?)",
        )
        .bind(id)
        .bind(user)
        .bind(format!("blob-{id}"))
        .execute(pool)
        .await
        .unwrap();
    }

    async fn album(pool: &SqlitePool, id: &str, owner: &str) {
        sqlx::query(
            "INSERT INTO shared_albums (id, owner_user_id, name, created_at) \
             VALUES (?, ?, 'A', '2026-12-09T00:00:00Z')",
        )
        .bind(id)
        .bind(owner)
        .execute(pool)
        .await
        .unwrap();
    }

    async fn member(pool: &SqlitePool, album: &str, user: &str) {
        sqlx::query(
            "INSERT INTO shared_album_members (id, album_id, user_id, added_at) \
             VALUES (?, ?, ?, '2026-12-09T00:00:00Z')",
        )
        .bind(format!("m-{album}-{user}"))
        .bind(album)
        .bind(user)
        .execute(pool)
        .await
        .unwrap();
    }

    async fn share(pool: &SqlitePool, album: &str, photo_ref: &str, ref_type: &str) {
        sqlx::query(
            "INSERT INTO shared_album_photos (id, album_id, photo_ref, ref_type, added_at) \
             VALUES (?, ?, ?, ?, '2026-12-09T00:00:00Z')",
        )
        .bind(format!("s-{album}-{photo_ref}"))
        .bind(album)
        .bind(photo_ref)
        .bind(ref_type)
        .execute(pool)
        .await
        .unwrap();
    }

    async fn secure(pool: &SqlitePool, photo_id: &str, user: &str) {
        sqlx::query(
            "INSERT INTO encrypted_galleries (id, user_id, name, password_hash, created_at) \
             VALUES ('g1', ?, 'S', 'x', '2026-12-09T00:00:00Z')",
        )
        .bind(user)
        .execute(pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO encrypted_gallery_items (id, gallery_id, blob_id, added_at) \
             VALUES ('gi1', 'g1', ?, '2026-12-09T00:00:00Z')",
        )
        .bind(photo_id)
        .execute(pool)
        .await
        .unwrap();
    }

    async fn owner_of(pool: &SqlitePool, photo: &str, caller: &str) -> Option<String> {
        viewable_photo_owner(pool, photo, caller).await.unwrap()
    }

    /// Owner's photo, shared into owner's album, member added.
    async fn shared_setup() -> SqlitePool {
        let p = pool().await;
        photo(&p, "p1", "own").await;
        album(&p, "a1", "own").await;
        member(&p, "a1", "mem").await;
        share(&p, "a1", "p1", "photo").await;
        p
    }

    #[tokio::test]
    async fn owner_sees_own_unshared_photo() {
        let p = pool().await;
        photo(&p, "p1", "own").await;
        assert_eq!(owner_of(&p, "p1", "own").await.as_deref(), Some("own"));
    }

    #[tokio::test]
    async fn stranger_and_unshared_get_nothing() {
        let p = pool().await;
        photo(&p, "p1", "own").await;
        assert_eq!(owner_of(&p, "p1", "mem").await, None);
        assert_eq!(owner_of(&p, "missing", "own").await, None);
    }

    #[tokio::test]
    async fn member_sees_shared_photo_as_owner_id() {
        let p = shared_setup().await;
        assert_eq!(owner_of(&p, "p1", "mem").await.as_deref(), Some("own"));
        // A user who is in no album still gets nothing.
        assert_eq!(owner_of(&p, "p1", "str").await, None);
    }

    #[tokio::test]
    async fn album_owner_sees_members_contribution() {
        let p = shared_setup().await;
        photo(&p, "p2", "mem").await;
        share(&p, "a1", "p2", "photo").await;
        assert_eq!(owner_of(&p, "p2", "own").await.as_deref(), Some("mem"));
    }

    #[tokio::test]
    async fn removed_member_loses_access() {
        let p = shared_setup().await;
        sqlx::query("DELETE FROM shared_album_members WHERE user_id = 'mem'")
            .execute(&p)
            .await
            .unwrap();
        assert_eq!(owner_of(&p, "p1", "mem").await, None);
    }

    #[tokio::test]
    async fn removed_contributor_withdraws_their_photos() {
        let p = shared_setup().await;
        member(&p, "a1", "str").await;
        photo(&p, "p2", "mem").await;
        share(&p, "a1", "p2", "photo").await;
        assert_eq!(owner_of(&p, "p2", "str").await.as_deref(), Some("mem"));
        sqlx::query("DELETE FROM shared_album_members WHERE user_id = 'mem'")
            .execute(&p)
            .await
            .unwrap();
        assert_eq!(owner_of(&p, "p2", "str").await, None);
        assert_eq!(owner_of(&p, "p2", "own").await, None);
    }

    #[tokio::test]
    async fn secured_photo_is_withdrawn_but_owner_keeps_it() {
        let p = shared_setup().await;
        secure(&p, "p1", "own").await;
        assert_eq!(owner_of(&p, "p1", "mem").await, None);
        assert_eq!(owner_of(&p, "p1", "own").await.as_deref(), Some("own"));
    }

    #[tokio::test]
    async fn trashed_photo_is_gone() {
        let p = shared_setup().await;
        // Trash deletes the photos row (trash/operations.rs); the share row stays.
        sqlx::query("DELETE FROM photos WHERE id = 'p1'")
            .execute(&p)
            .await
            .unwrap();
        assert_eq!(owner_of(&p, "p1", "mem").await, None);
    }

    #[tokio::test]
    async fn blob_ref_grants_nothing() {
        let p = pool().await;
        photo(&p, "p1", "own").await;
        album(&p, "a1", "own").await;
        member(&p, "a1", "mem").await;
        share(&p, "a1", "p1", "blob").await;
        assert_eq!(owner_of(&p, "p1", "mem").await, None);
    }

    #[tokio::test]
    async fn require_viewable_is_404_when_not_shared() {
        let p = pool().await;
        photo(&p, "p1", "own").await;
        let err = require_viewable_photo(&p, "p1", "mem", "test")
            .await
            .unwrap_err();
        assert!(matches!(err, AppError::NotFound));
    }

    #[tokio::test]
    async fn migration_054_documented_reverse_runs_and_reapply_backfills() {
        let p = shared_setup().await;
        // A blob ref owned by the member, and a photo ref whose photo is gone.
        sqlx::query(
            "INSERT INTO blobs (id, user_id, blob_type, size_bytes, client_hash, upload_time, storage_path)              VALUES ('b1', 'mem', 'photo', 1, 'h', '2026-12-09T00:00:00Z', 'x')",
        )
        .execute(&p)
        .await
        .unwrap();
        share(&p, "a1", "b1", "blob").await;
        share(&p, "a1", "gone", "photo").await;

        // The documented reverse.
        sqlx::raw_sql(
            "DROP INDEX IF EXISTS idx_shared_album_photos_ref;              ALTER TABLE shared_album_photos DROP COLUMN added_by_user_id;",
        )
        .execute(&p)
        .await
        .unwrap();
        // The pre-054 insert still works.
        share(&p, "a1", "p9", "photo").await;

        // Re-apply the real migration file: the backfill names every adder it can.
        sqlx::raw_sql(include_str!(
            "../../migrations/054_shared_album_added_by.sql"
        ))
        .execute(&p)
        .await
        .unwrap();
        let by = |r: &'static str| {
            let p = p.clone();
            async move {
                sqlx::query_scalar::<_, Option<String>>(
                    "SELECT added_by_user_id FROM shared_album_photos WHERE photo_ref = ?",
                )
                .bind(r)
                .fetch_one(&p)
                .await
                .unwrap()
            }
        };
        assert_eq!(by("p1").await.as_deref(), Some("own"));
        assert_eq!(by("b1").await.as_deref(), Some("mem"));
        assert_eq!(by("gone").await, None);
    }
}
