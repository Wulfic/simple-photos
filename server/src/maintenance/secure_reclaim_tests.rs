//! Tests for `secure_reclaim`. Every guard has a test that feeds it the bad
//! input and asserts nothing moved.

use super::*;
use std::path::PathBuf;
use std::str::FromStr;

const USER: &str = "u-1";
const OTHER: &str = "u-2";

fn facts() -> CloneFacts {
    CloneFacts {
        clone_blob_id: "C".into(),
        clone_owner: Some(USER.into()),
        clone_size: Some(10),
        clone_path: Some("u-1/C".into()),
        clone_hash: Some("H".into()),
        memberships: 1,
        distinct_originals: 1,
        original_id: Some("P".into()),
        foreign_galleries: 0,
        clone_has_photo_row: false,
        clone_referenced: false,
        original_owner: Some(USER.into()),
        original_blob_id: Some("B".into()),
        original_hash: Some("H".into()),
        original_path: Some("u-1/B".into()),
    }
}

#[test]
fn a_byte_identical_phone_clone_is_a_candidate() {
    assert_eq!(classify(&facts()), Verdict::Candidate);
}

#[test]
fn every_unproven_clone_is_kept() {
    let cases: Vec<(CloneFacts, Verdict)> = vec![
        (
            CloneFacts {
                clone_owner: None,
                ..facts()
            },
            Verdict::CloneBlobMissing,
        ),
        (
            CloneFacts {
                clone_has_photo_row: true,
                ..facts()
            },
            Verdict::ServerSideClone,
        ),
        (
            CloneFacts {
                clone_referenced: true,
                ..facts()
            },
            Verdict::CloneReferenced,
        ),
        (
            CloneFacts {
                distinct_originals: 2,
                ..facts()
            },
            Verdict::MixedOriginals,
        ),
        (
            CloneFacts {
                original_id: None,
                ..facts()
            },
            Verdict::MixedOriginals,
        ),
        (
            CloneFacts {
                foreign_galleries: 1,
                ..facts()
            },
            Verdict::ForeignGallery,
        ),
        (
            CloneFacts {
                original_owner: None,
                ..facts()
            },
            Verdict::OriginalMissing,
        ),
        (
            CloneFacts {
                original_owner: Some(OTHER.into()),
                ..facts()
            },
            Verdict::OriginalMissing,
        ),
        (
            CloneFacts {
                original_blob_id: None,
                ..facts()
            },
            Verdict::OriginalBlobMissing,
        ),
        (
            CloneFacts {
                original_path: None,
                ..facts()
            },
            Verdict::OriginalBlobMissing,
        ),
        (
            CloneFacts {
                original_hash: Some("X".into()),
                ..facts()
            },
            Verdict::HashMismatch,
        ),
        (
            CloneFacts {
                clone_hash: None,
                ..facts()
            },
            Verdict::HashMismatch,
        ),
        (
            CloneFacts {
                clone_hash: Some(String::new()),
                original_hash: Some(String::new()),
                ..facts()
            },
            Verdict::HashMismatch,
        ),
        (
            CloneFacts {
                clone_path: Some("../etc/C".into()),
                ..facts()
            },
            Verdict::BadPath,
        ),
        (
            CloneFacts {
                original_path: Some("/abs/B".into()),
                ..facts()
            },
            Verdict::BadPath,
        ),
    ];
    for (f, want) in cases {
        assert_eq!(classify(&f), want, "{f:?}");
    }
}

// ── against a real schema + a scratch storage root ─────────────────────────

async fn test_pool() -> sqlx::SqlitePool {
    let opts = sqlx::sqlite::SqliteConnectOptions::from_str("sqlite::memory:")
        .unwrap()
        .foreign_keys(false);
    let pool = sqlx::sqlite::SqlitePoolOptions::new()
        .max_connections(1)
        .connect_with(opts)
        .await
        .unwrap();
    sqlx::migrate!("./migrations").run(&pool).await.unwrap();
    pool
}

fn scratch_root() -> PathBuf {
    let root = std::env::temp_dir().join(format!("secure-reclaim-{}", uuid::Uuid::new_v4()));
    std::fs::create_dir_all(&root).unwrap();
    root
}

/// A blob row + its file. `bytes` decides the size the apply-time check sees.
async fn add_blob(pool: &sqlx::SqlitePool, root: &Path, id: &str, hash: &str, bytes: &[u8]) {
    let rel = format!("{USER}/{id}");
    std::fs::create_dir_all(root.join(USER)).unwrap();
    std::fs::write(root.join(&rel), bytes).unwrap();
    sqlx::query(
        "INSERT INTO blobs (id, user_id, blob_type, size_bytes, client_hash, upload_time, storage_path) \
         VALUES (?, ?, 'photo', ?, ?, '2026-08-07T00:00:00Z', ?)",
    )
    .bind(id)
    .bind(USER)
    .bind(bytes.len() as i64)
    .bind(hash)
    .bind(&rel)
    .execute(pool)
    .await
    .unwrap();
}

async fn add_photo(pool: &sqlx::SqlitePool, id: &str, blob: &str, thumb: &str) {
    sqlx::query(
        "INSERT INTO photos (id, user_id, filename, file_path, mime_type, created_at, \
         encrypted_blob_id, encrypted_thumb_blob_id) \
         VALUES (?, ?, 'x.jpg', '', 'image/jpeg', '2026-08-07T00:00:00Z', ?, ?)",
    )
    .bind(id)
    .bind(USER)
    .bind(blob)
    .bind(thumb)
    .execute(pool)
    .await
    .unwrap();
}

async fn add_gallery(pool: &sqlx::SqlitePool, id: &str) {
    sqlx::query(
        "INSERT INTO encrypted_galleries (id, user_id, name, password_hash, created_at) \
         VALUES (?, ?, ?, 'x', '2026-08-07T00:00:00Z')",
    )
    .bind(id)
    .bind(USER)
    .bind(id)
    .execute(pool)
    .await
    .unwrap();
}

/// The live shape: blob_id = clone, encrypted_blob_id = clone, thumb = the
/// ORIGINAL's thumb, mode 'clone'.
async fn add_clone_member(
    pool: &sqlx::SqlitePool,
    item: &str,
    gallery: &str,
    clone: &str,
    orig: &str,
    thumb: &str,
) {
    sqlx::query(
        "INSERT INTO encrypted_gallery_items (id, gallery_id, blob_id, added_at, original_blob_id, \
         encrypted_blob_id, encrypted_thumb_blob_id, storage_mode) \
         VALUES (?, ?, ?, '2026-11-26T09:00:00Z', ?, ?, ?, 'clone')",
    )
    .bind(item)
    .bind(gallery)
    .bind(clone)
    .bind(orig)
    .bind(clone)
    .bind(thumb)
    .execute(pool)
    .await
    .unwrap();
}

type Member = (String, Option<String>, Option<String>, String);

async fn member(pool: &sqlx::SqlitePool, item: &str) -> Member {
    sqlx::query_as(
        "SELECT blob_id, encrypted_blob_id, encrypted_thumb_blob_id, storage_mode \
         FROM encrypted_gallery_items WHERE id = ?",
    )
    .bind(item)
    .fetch_one(pool)
    .await
    .unwrap()
}

async fn blob_live(pool: &sqlx::SqlitePool, id: &str) -> bool {
    sqlx::query_scalar("SELECT EXISTS(SELECT 1 FROM blobs WHERE id = ?)")
        .bind(id)
        .fetch_one(pool)
        .await
        .unwrap()
}

/// Photo P (blob B, thumb T) secured into two albums sharing clone C — plus a
/// second clone D whose hash does NOT match its original Q (must survive).
async fn library(pool: &sqlx::SqlitePool, root: &Path) {
    add_blob(pool, root, "B", "H", b"0123456789").await;
    add_blob(pool, root, "T", "HT", b"thumb").await;
    add_blob(pool, root, "C", "H", b"0123456789").await;
    add_photo(pool, "P", "B", "T").await;
    add_gallery(pool, "G1").await;
    add_gallery(pool, "G2").await;
    add_clone_member(pool, "i1", "G1", "C", "P", "T").await;
    add_clone_member(pool, "i2", "G2", "C", "P", "T").await;

    add_blob(pool, root, "BQ", "HQ", b"abcdefghij").await;
    add_blob(pool, root, "D", "NOT-HQ", b"abcdefghij").await;
    add_photo(pool, "Q", "BQ", "TQ").await;
    add_clone_member(pool, "i3", "G1", "D", "Q", "TQ").await;
}

fn opts(apply: bool, confirm: Option<u64>) -> ReclaimOptions {
    ReclaimOptions {
        apply,
        confirm_count: confirm,
        limit: None,
    }
}

#[tokio::test]
async fn a_dry_run_counts_and_moves_nothing() {
    let (pool, root) = (test_pool().await, scratch_root());
    library(&pool, &root).await;

    let r = reclaim(&pool, &root, opts(false, None)).await.unwrap();
    assert!(r.dry_run);
    assert_eq!((r.clones, r.candidates, r.candidate_memberships), (2, 1, 2));
    assert_eq!(r.candidate_bytes, 10);
    assert_eq!(r.kept_hash_mismatch, 1);
    assert_eq!(r.sample, vec!["C".to_string()]);

    assert!(blob_live(&pool, "C").await);
    assert!(root.join("u-1/C").exists());
    assert_eq!(member(&pool, "i1").await.3, "clone");
}

#[tokio::test]
async fn apply_refuses_without_the_dry_runs_count() {
    let (pool, root) = (test_pool().await, scratch_root());
    library(&pool, &root).await;

    assert!(matches!(
        reclaim(&pool, &root, opts(true, None)).await,
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        reclaim(&pool, &root, opts(true, Some(2))).await,
        Err(AppError::Conflict(_))
    ));
    assert!(blob_live(&pool, "C").await);
    assert!(root.join("u-1/C").exists());
    assert_eq!(member(&pool, "i1").await.0, "C");
}

#[tokio::test]
async fn apply_moves_memberships_onto_the_original_and_quarantines_the_clone() {
    let (pool, root) = (test_pool().await, scratch_root());
    library(&pool, &root).await;

    let r = reclaim(&pool, &root, opts(true, Some(1))).await.unwrap();
    assert_eq!(
        (r.reclaimed, r.reclaimed_memberships, r.reclaimed_bytes),
        (1, 2, 10)
    );
    let run = r.run_id.clone().unwrap();

    for item in ["i1", "i2"] {
        assert_eq!(
            member(&pool, item).await,
            ("P".to_string(), None, None, "moved".to_string())
        );
    }
    // The feeds now publish the ORIGINAL's blob and thumbnail.
    let published: (String, Option<String>) = sqlx::query_as(&format!(
        "SELECT {}, COALESCE(gi.encrypted_thumb_blob_id, p.encrypted_thumb_blob_id) \
         FROM encrypted_gallery_items gi {} WHERE gi.id = 'i1'",
        crate::gallery::secure::SECURE_ITEM_PUBLISHED_BLOB_ID,
        crate::gallery::secure::SECURE_ITEM_CLONE_JOIN
    ))
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(published, ("B".to_string(), Some("T".to_string())));

    assert!(!blob_live(&pool, "C").await);
    assert!(!root.join("u-1/C").exists());
    assert!(root.join(format!(".quarantine/{run}/u-1/C")).exists());
    let reason: String = sqlx::query_scalar("SELECT reason FROM quarantined_blobs WHERE id = 'C'")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(reason, REASON);

    // Untouched: the original's bytes, its thumbnail, and the unproven clone.
    for id in ["B", "T", "D"] {
        assert!(blob_live(&pool, id).await, "{id}");
    }
    assert!(root.join("u-1/B").exists() && root.join("u-1/D").exists());
    assert_eq!(member(&pool, "i3").await.0, "D");
}

#[tokio::test]
async fn undo_puts_the_run_back_exactly() {
    let (pool, root) = (test_pool().await, scratch_root());
    library(&pool, &root).await;
    let before = (member(&pool, "i1").await, member(&pool, "i2").await);
    let run = reclaim(&pool, &root, opts(true, Some(1)))
        .await
        .unwrap()
        .run_id
        .unwrap();

    let dry = undo(&pool, &root, &run, false).await.unwrap();
    assert_eq!((dry.clones, dry.bytes, dry.restored_clones), (1, 10, 0));
    assert!(!blob_live(&pool, "C").await, "a dry undo moves nothing");

    let u = undo(&pool, &root, &run, true).await.unwrap();
    assert_eq!(
        (
            u.restored_clones,
            u.reverted_memberships,
            u.conflicts,
            u.failed
        ),
        (1, 2, 0, 0)
    );
    assert_eq!(
        (member(&pool, "i1").await, member(&pool, "i2").await),
        before
    );
    assert!(blob_live(&pool, "C").await);
    assert_eq!(std::fs::read(root.join("u-1/C")).unwrap(), b"0123456789");

    // An undone run cannot be undone again (nothing left in quarantine).
    let again = undo(&pool, &root, &run, true).await.unwrap();
    assert_eq!(again.clones, 0);
}

#[tokio::test]
async fn a_missing_or_short_original_file_keeps_the_clone() {
    let (pool, root) = (test_pool().await, scratch_root());
    library(&pool, &root).await;
    std::fs::write(root.join("u-1/B"), b"short").unwrap();

    let r = reclaim(&pool, &root, opts(true, Some(1))).await.unwrap();
    assert_eq!((r.reclaimed, r.skipped_original_file), (0, 1));
    assert!(blob_live(&pool, "C").await);
    assert!(root.join("u-1/C").exists());
    assert_eq!(member(&pool, "i1").await.3, "clone");

    std::fs::remove_file(root.join("u-1/B")).unwrap();
    let r = reclaim(&pool, &root, opts(true, Some(1))).await.unwrap();
    assert_eq!((r.reclaimed, r.skipped_original_file), (0, 1));
    assert!(blob_live(&pool, "C").await);
}

#[tokio::test]
async fn reclaim_refuses_on_a_backup_server() {
    let (pool, root) = (test_pool().await, scratch_root());
    library(&pool, &root).await;
    // Migrations seed the key; flip it.
    sqlx::query(
        "INSERT INTO server_settings (key, value) VALUES ('backup_mode', 'backup') \
         ON CONFLICT(key) DO UPDATE SET value = excluded.value",
    )
    .execute(&pool)
    .await
    .unwrap();
    assert!(matches!(
        reclaim(&pool, &root, opts(true, Some(1))).await,
        Err(AppError::Conflict(_))
    ));
    assert!(blob_live(&pool, "C").await);
}

#[tokio::test]
async fn purge_refuses_a_run_that_is_not_a_secure_clone_run() {
    let (pool, root) = (test_pool().await, scratch_root());
    let f1_run = uuid::Uuid::new_v4().to_string();
    sqlx::query(
        "INSERT INTO quarantined_blobs (id, run_id, user_id, blob_type, size_bytes, upload_time, \
         storage_path, quarantine_path, quarantined_at, reason) \
         VALUES ('th', ?, 'u-1', 'thumbnail', 1, 't', 'u-1/th', 'q', 't', 'orphan_thumbnail')",
    )
    .bind(&f1_run)
    .execute(&pool)
    .await
    .unwrap();
    assert!(matches!(
        purge(&pool, &root, &f1_run, true, Some(1)).await,
        Err(AppError::BadRequest(_))
    ));
    let still: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM quarantined_blobs")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(still, 1);
    // Unknown / empty run ids are refused too.
    assert!(purge(&pool, &root, "", true, Some(0)).await.is_err());
    assert!(purge(
        &pool,
        &root,
        &uuid::Uuid::new_v4().to_string(),
        true,
        Some(0)
    )
    .await
    .is_err());
}

#[tokio::test]
async fn purge_unlinks_only_after_the_count_is_confirmed() {
    let (pool, root) = (test_pool().await, scratch_root());
    library(&pool, &root).await;
    let run = reclaim(&pool, &root, opts(true, Some(1)))
        .await
        .unwrap()
        .run_id
        .unwrap();
    let qfile = root.join(format!(".quarantine/{run}/u-1/C"));

    assert!(purge(&pool, &root, &run, true, None).await.is_err());
    assert!(qfile.exists());
    let p = purge(&pool, &root, &run, true, Some(1)).await.unwrap();
    assert_eq!(p.purged, 1);
    assert!(!qfile.exists());
    // The album still shows the photo: its bytes were the original's all along.
    assert!(root.join("u-1/B").exists());
    assert_eq!(member(&pool, "i1").await.0, "P");
}

#[tokio::test]
async fn migration_045_documented_reverse_runs() {
    let pool = test_pool().await;
    sqlx::query("DROP INDEX IF EXISTS idx_secure_clone_reclaims_run")
        .execute(&pool)
        .await
        .unwrap();
    sqlx::query("DROP TABLE IF EXISTS secure_clone_reclaims")
        .execute(&pool)
        .await
        .unwrap();
    let left: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM sqlite_master WHERE name LIKE '%secure_clone_reclaims%'",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(left, 0);
}

/// The `clone_referenced` predicate in SQL, through each column it covers: a
/// clone some photo names as its blob, thumbnail or motion video is not a
/// redundant copy and must be kept.
#[tokio::test]
async fn a_clone_any_photo_references_is_kept() {
    for column in [
        "encrypted_blob_id",
        "encrypted_thumb_blob_id",
        "motion_video_blob_id",
    ] {
        let (pool, root) = (test_pool().await, scratch_root());
        library(&pool, &root).await;
        sqlx::query(&format!(
            "INSERT INTO photos (id, user_id, filename, file_path, mime_type, created_at, {column}) \
             VALUES ('R', ?, 'r.jpg', '', 'image/jpeg', '2026-08-07T00:00:00Z', 'C')"
        ))
        .bind(USER)
        .execute(&pool)
        .await
        .unwrap();
        let r = reclaim(&pool, &root, opts(false, None)).await.unwrap();
        assert_eq!((r.candidates, r.kept_clone_referenced), (0, 1), "{column}");
    }
}
