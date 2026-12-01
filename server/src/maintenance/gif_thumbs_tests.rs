//! Tests for `gif_thumbs` (N3f). Every guard has a test that feeds it the bad
//! input and asserts nothing moved. The regeneration itself runs the real N3b
//! generator (ffmpeg) and the real envelope encryption, and the result is
//! decrypted back.

use super::*;
use std::path::PathBuf;
use std::str::FromStr;

const USER: &str = "u-1";
const KEY: [u8; 32] = [7u8; 32];
/// Bigger than the default `min_bytes`, far bigger than a regenerated thumb.
const OLD_THUMB_BYTES: usize = 300 * 1024;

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
    let root = std::env::temp_dir().join(format!("gif-thumbs-{}", uuid::Uuid::new_v4()));
    std::fs::create_dir_all(&root).unwrap();
    root
}

/// A real 160x90 looping GIF at `root/rel`, or false when ffmpeg is absent.
fn make_source_gif(root: &Path, rel: &str) -> bool {
    let path = root.join(rel);
    std::fs::create_dir_all(path.parent().unwrap()).unwrap();
    std::process::Command::new("ffmpeg")
        .args([
            "-y",
            "-f",
            "lavfi",
            "-i",
            "testsrc2=duration=2:size=160x90:rate=10",
            "-loop",
            "0",
        ])
        .arg(&path)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()
        .map(|s| s.success())
        .unwrap_or(false)
}

async fn add_blob(pool: &sqlx::SqlitePool, root: &Path, id: &str, len: usize) -> String {
    let rel = format!("blobs/{USER}/{id}");
    std::fs::create_dir_all(root.join("blobs").join(USER)).unwrap();
    std::fs::write(root.join(&rel), vec![0xAB; len]).unwrap();
    sqlx::query(
        "INSERT INTO blobs (id, user_id, blob_type, size_bytes, client_hash, upload_time, storage_path) \
         VALUES (?, ?, 'thumbnail', ?, 'h', '2026-08-07T00:00:00Z', ?)",
    )
    .bind(id)
    .bind(USER)
    .bind(len as i64)
    .bind(&rel)
    .execute(pool)
    .await
    .unwrap();
    rel
}

async fn add_gif_photo(pool: &sqlx::SqlitePool, id: &str, file_path: &str, thumb: &str) {
    sqlx::query(
        "INSERT INTO photos (id, user_id, filename, file_path, thumb_path, mime_type, media_type, \
         created_at, encrypted_blob_id, encrypted_thumb_blob_id) \
         VALUES (?, ?, 'x.gif', ?, ?, 'image/gif', 'gif', '2026-08-07T00:00:00Z', ?, ?)",
    )
    .bind(id)
    .bind(USER)
    .bind(file_path)
    .bind(format!(".thumbnails/{id}.thumb.gif"))
    .bind(format!("enc-{id}"))
    .bind(thumb)
    .execute(pool)
    .await
    .unwrap();
}

/// One server-made GIF "P" with a bloated thumbnail "T". `None` without ffmpeg.
async fn library(pool: &sqlx::SqlitePool, root: &Path) -> Option<()> {
    if !make_source_gif(root, "photos/p.gif") {
        eprintln!("ffmpeg unavailable — skipping");
        return None;
    }
    add_blob(pool, root, "T", OLD_THUMB_BYTES).await;
    add_gif_photo(pool, "P", "photos/p.gif", "T").await;
    std::fs::create_dir_all(root.join(".thumbnails")).unwrap();
    std::fs::write(
        root.join(".thumbnails/P.thumb.gif"),
        vec![0u8; OLD_THUMB_BYTES],
    )
    .unwrap();
    Some(())
}

fn opts(apply: bool, confirm: Option<u64>) -> RegenOptions {
    RegenOptions {
        apply,
        confirm_count: confirm,
        limit: None,
        min_bytes: None,
    }
}

async fn thumb_of(pool: &sqlx::SqlitePool, photo: &str) -> String {
    sqlx::query_scalar("SELECT encrypted_thumb_blob_id FROM photos WHERE id = ?")
        .bind(photo)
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

/// Nothing about the original state changed.
async fn assert_untouched(pool: &sqlx::SqlitePool, root: &Path) {
    assert_eq!(thumb_of(pool, "P").await, "T");
    assert!(blob_live(pool, "T").await);
    assert!(root.join(format!("blobs/{USER}/T")).exists());
    let q: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM quarantined_blobs")
        .fetch_one(pool)
        .await
        .unwrap();
    assert_eq!(q, 0);
}

#[tokio::test]
async fn a_dry_run_counts_and_moves_nothing() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    let r = regenerate(&pool, &root, Some(KEY), opts(false, None))
        .await
        .unwrap();
    assert!(r.dry_run);
    assert_eq!((r.gifs, r.candidates), (1, 1));
    assert_eq!(r.candidate_bytes, OLD_THUMB_BYTES as i64);
    assert_eq!(r.sample, vec!["P".to_string()]);
    assert_untouched(&pool, &root).await;
}

#[tokio::test]
async fn only_server_made_gifs_with_big_thumbnails_are_scanned() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    // A phone GIF (no file on the server), a small thumbnail, and a photo.
    add_blob(&pool, &root, "T-phone", OLD_THUMB_BYTES).await;
    add_gif_photo(&pool, "Phone", "", "T-phone").await;
    add_blob(&pool, &root, "T-small", 1000).await;
    add_gif_photo(&pool, "Small", "photos/p.gif", "T-small").await;
    add_blob(&pool, &root, "T-jpeg", OLD_THUMB_BYTES).await;
    sqlx::query(
        "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, created_at, \
         encrypted_thumb_blob_id) VALUES ('J', ?, 'j.jpg', 'photos/j.jpg', 'image/jpeg', 'photo', \
         '2026-08-07T00:00:00Z', 'T-jpeg')",
    )
    .bind(USER)
    .execute(&pool)
    .await
    .unwrap();
    let r = regenerate(&pool, &root, Some(KEY), opts(false, None))
        .await
        .unwrap();
    assert_eq!((r.gifs, r.candidates), (1, 1));
}

#[tokio::test]
async fn a_thumbnail_anything_else_names_is_kept() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    // A legacy secure membership that names the thumbnail itself.
    sqlx::query(
        "INSERT INTO encrypted_gallery_items (id, gallery_id, blob_id, added_at, encrypted_thumb_blob_id) \
         VALUES ('i', 'g', 'clone', '2026-08-07T00:00:00Z', 'T')",
    )
    .execute(&pool)
    .await
    .unwrap();
    let r = regenerate(&pool, &root, Some(KEY), opts(false, None))
        .await
        .unwrap();
    assert_eq!((r.candidates, r.kept_referenced), (0, 1));
    let r = regenerate(&pool, &root, Some(KEY), opts(true, Some(0)))
        .await
        .unwrap();
    assert_eq!(r.regenerated, 0);
    assert_untouched(&pool, &root).await;
}

#[tokio::test]
async fn apply_refuses_without_the_dry_runs_count_or_a_key() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    assert!(matches!(
        regenerate(&pool, &root, Some(KEY), opts(true, None)).await,
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        regenerate(&pool, &root, Some(KEY), opts(true, Some(2))).await,
        Err(AppError::Conflict(_))
    ));
    assert!(matches!(
        regenerate(&pool, &root, None, opts(true, Some(1))).await,
        Err(AppError::Conflict(_))
    ));
    assert_untouched(&pool, &root).await;
}

#[tokio::test]
async fn regeneration_refuses_on_a_backup_server() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    sqlx::query(
        "INSERT INTO server_settings (key, value) VALUES ('backup_mode', 'backup') \
         ON CONFLICT(key) DO UPDATE SET value = excluded.value",
    )
    .execute(&pool)
    .await
    .unwrap();
    assert!(matches!(
        regenerate(&pool, &root, Some(KEY), opts(true, Some(1))).await,
        Err(AppError::Conflict(_))
    ));
    assert_untouched(&pool, &root).await;
}

/// Decrypt an encrypted thumbnail blob back to the image bytes inside it.
fn open_envelope(enc: &[u8]) -> Vec<u8> {
    let json = crate::crypto::decrypt(&KEY, enc).expect("decrypts with the server key");
    let v: serde_json::Value = serde_json::from_slice(&json).expect("envelope JSON");
    assert_eq!(v["v"], 1);
    base64::Engine::decode(
        &base64::engine::general_purpose::STANDARD,
        v["data"].as_str().expect("data"),
    )
    .expect("base64")
}

#[tokio::test]
async fn apply_swaps_in_a_smaller_animated_thumbnail_and_quarantines_the_old_one() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    let r = regenerate(&pool, &root, Some(KEY), opts(true, Some(1)))
        .await
        .unwrap();
    assert_eq!((r.regenerated, r.failed), (1, 0), "{r:?}");
    assert!(r.new_bytes < r.old_bytes);
    let run = r.run_id.unwrap();

    // The photo names a new, live blob that decrypts to an animated GIF no
    // bigger than its source.
    let new_id = thumb_of(&pool, "P").await;
    assert_ne!(new_id, "T");
    let new_rel: String = sqlx::query_scalar("SELECT storage_path FROM blobs WHERE id = ?")
        .bind(&new_id)
        .fetch_one(&pool)
        .await
        .unwrap();
    let gif = open_envelope(&std::fs::read(root.join(&new_rel)).unwrap());
    assert_eq!(&gif[..4], b"GIF8");
    assert!(gif.len() as u64 <= std::fs::metadata(root.join("photos/p.gif")).unwrap().len());

    // The old blob is quarantined under this run — row and file.
    assert!(!blob_live(&pool, "T").await);
    let reason: String =
        sqlx::query_scalar("SELECT reason FROM quarantined_blobs WHERE id = 'T' AND run_id = ?")
            .bind(&run)
            .fetch_one(&pool)
            .await
            .unwrap();
    assert_eq!(reason, REASON);
    assert!(!root.join(format!("blobs/{USER}/T")).exists());
    assert!(root
        .join(format!(".quarantine/{run}/blobs/{USER}/T"))
        .exists());

    // Logged for undo; the plaintext cache now holds the new thumbnail.
    let logged: (String, String) = sqlx::query_as(
        "SELECT old_thumb_blob_id, new_thumb_blob_id FROM gif_thumb_regens WHERE run_id = ?",
    )
    .bind(&run)
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(logged, ("T".to_string(), new_id));
    assert_eq!(
        std::fs::read(root.join(".thumbnails/P.thumb.gif")).unwrap(),
        gif
    );

    // A second pass finds nothing left to do.
    let again = regenerate(&pool, &root, Some(KEY), opts(false, None))
        .await
        .unwrap();
    assert_eq!(again.candidates, 0);
}

#[tokio::test]
async fn a_regeneration_that_is_not_smaller_changes_nothing() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    // Shrink the "old" thumbnail below anything ffmpeg + the envelope can make.
    sqlx::query("UPDATE blobs SET size_bytes = 600 WHERE id = 'T'")
        .execute(&pool)
        .await
        .unwrap();
    let mut o = opts(true, Some(1));
    o.min_bytes = Some(0);
    let r = regenerate(&pool, &root, Some(KEY), o).await.unwrap();
    assert_eq!((r.regenerated, r.skipped_not_smaller), (0, 1));
    assert_untouched(&pool, &root).await;
    let blobs: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM blobs")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(blobs, 1, "no new blob row left behind");
}

/// `min_bytes = 0` makes every thumbnail "big", as a regenerated live GIF
/// thumbnail is (CT132: avg 10 MB after regeneration — full animation).
fn opts_all(apply: bool, confirm: Option<u64>) -> RegenOptions {
    let mut o = opts(apply, confirm);
    o.min_bytes = Some(0);
    o
}

#[tokio::test]
async fn a_regenerated_thumbnail_is_never_a_candidate_again() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    let r = regenerate(&pool, &root, Some(KEY), opts_all(true, Some(1)))
        .await
        .unwrap();
    assert_eq!(r.regenerated, 1, "{r:?}");
    let new_id = thumb_of(&pool, "P").await;

    // The new thumbnail is still over min_bytes, but it is the generator's own
    // output: the next scan must not offer it again.
    let again = regenerate(&pool, &root, Some(KEY), opts_all(false, None))
        .await
        .unwrap();
    assert_eq!((again.candidates, again.kept_done), (0, 1), "{again:?}");
    assert_eq!(thumb_of(&pool, "P").await, new_id);
}

#[tokio::test]
async fn a_not_smaller_thumbnail_is_never_a_candidate_again() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    sqlx::query("UPDATE blobs SET size_bytes = 600 WHERE id = 'T'")
        .execute(&pool)
        .await
        .unwrap();
    let r = regenerate(&pool, &root, Some(KEY), opts_all(true, Some(1)))
        .await
        .unwrap();
    assert_eq!(r.skipped_not_smaller, 1, "{r:?}");

    let again = regenerate(&pool, &root, Some(KEY), opts_all(false, None))
        .await
        .unwrap();
    assert_eq!((again.candidates, again.kept_done), (0, 1), "{again:?}");
    assert_untouched(&pool, &root).await;
}

#[tokio::test]
async fn batches_reach_photos_behind_the_biggest_ones() {
    // Two photos; the bigger thumbnail sorts first. With limit 1, the second
    // batch must process the OTHER photo, not re-pick the first.
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    assert!(make_source_gif(&root, "photos/q.gif"));
    add_blob(&pool, &root, "T2", OLD_THUMB_BYTES - 1).await;
    add_gif_photo(&pool, "Q", "photos/q.gif", "T2").await;

    let mut o = opts_all(true, Some(2));
    o.limit = Some(1);
    let first = regenerate(&pool, &root, Some(KEY), o).await.unwrap();
    assert_eq!((first.regenerated, first.remaining), (1, 1), "{first:?}");
    assert_ne!(thumb_of(&pool, "P").await, "T");

    let mut o = opts_all(true, Some(1));
    o.limit = Some(1);
    let second = regenerate(&pool, &root, Some(KEY), o).await.unwrap();
    assert_eq!((second.regenerated, second.remaining), (1, 0), "{second:?}");
    assert_ne!(thumb_of(&pool, "Q").await, "T2");
}

#[tokio::test]
async fn an_undone_photo_is_a_candidate_again() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    let r = regenerate(&pool, &root, Some(KEY), opts_all(true, Some(1)))
        .await
        .unwrap();
    let run = r.run_id.unwrap();
    undo(&pool, &root, &run, true).await.unwrap();
    assert_eq!(thumb_of(&pool, "P").await, "T");
    let again = regenerate(&pool, &root, Some(KEY), opts_all(false, None))
        .await
        .unwrap();
    assert_eq!((again.candidates, again.kept_done), (1, 0), "{again:?}");
}

#[tokio::test]
async fn migration_047_documented_reverse_runs() {
    let pool = test_pool().await;
    sqlx::query("DROP TABLE IF EXISTS gif_thumb_kept")
        .execute(&pool)
        .await
        .unwrap();
    let left: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM sqlite_master WHERE name LIKE '%gif_thumb_kept%'")
            .fetch_one(&pool)
            .await
            .unwrap();
    assert_eq!(left, 0);
}

#[tokio::test]
async fn a_missing_source_gif_changes_nothing() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    std::fs::remove_file(root.join("photos/p.gif")).unwrap();
    let r = regenerate(&pool, &root, Some(KEY), opts(true, Some(1)))
        .await
        .unwrap();
    assert_eq!((r.regenerated, r.skipped_source_missing), (0, 1));
    assert_untouched(&pool, &root).await;
    // Remembered, so the next batch moves on to other photos (N3g).
    let again = regenerate(&pool, &root, Some(KEY), opts(false, None))
        .await
        .unwrap();
    assert_eq!((again.candidates, again.kept_done), (0, 1), "{again:?}");
}

#[tokio::test]
async fn undo_puts_the_old_thumbnail_back() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    let run = regenerate(&pool, &root, Some(KEY), opts(true, Some(1)))
        .await
        .unwrap()
        .run_id
        .unwrap();
    let new_id = thumb_of(&pool, "P").await;

    let dry = undo(&pool, &root, &run, false).await.unwrap();
    assert_eq!((dry.photos, dry.restored), (1, 0));
    assert_ne!(thumb_of(&pool, "P").await, "T");

    let u = undo(&pool, &root, &run, true).await.unwrap();
    assert_eq!((u.restored, u.conflicts, u.failed), (1, 0, 0));
    assert_eq!(thumb_of(&pool, "P").await, "T");
    assert!(blob_live(&pool, "T").await);
    assert_eq!(
        std::fs::read(root.join(format!("blobs/{USER}/T")))
            .unwrap()
            .len(),
        OLD_THUMB_BYTES
    );
    // The new thumbnail is an ordinary unreferenced blob now — the sweeper's.
    assert!(blob_live(&pool, &new_id).await);
    // Undo twice is a no-op.
    assert_eq!(undo(&pool, &root, &run, true).await.unwrap().photos, 0);
}

#[tokio::test]
async fn purge_refuses_a_run_that_is_not_a_gif_thumbnail_run() {
    let (pool, root) = (test_pool().await, scratch_root());
    let other_run = uuid::Uuid::new_v4().to_string();
    sqlx::query(
        "INSERT INTO quarantined_blobs (id, run_id, user_id, blob_type, size_bytes, upload_time, \
         storage_path, quarantine_path, quarantined_at, reason) \
         VALUES ('c', ?, 'u-1', 'photo', 1, 't', 'u-1/c', 'q', 't', 'secure_clone')",
    )
    .bind(&other_run)
    .execute(&pool)
    .await
    .unwrap();
    assert!(matches!(
        purge(&pool, &root, &other_run, true, Some(1)).await,
        Err(AppError::BadRequest(_))
    ));
    let still: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM quarantined_blobs")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(still, 1);
    assert!(purge(&pool, &root, "", true, Some(0)).await.is_err());
}

#[tokio::test]
async fn purge_unlinks_only_after_the_count_is_confirmed() {
    let (pool, root) = (test_pool().await, scratch_root());
    if library(&pool, &root).await.is_none() {
        return;
    }
    let run = regenerate(&pool, &root, Some(KEY), opts(true, Some(1)))
        .await
        .unwrap()
        .run_id
        .unwrap();
    let qfile = root.join(format!(".quarantine/{run}/blobs/{USER}/T"));
    assert!(purge(&pool, &root, &run, true, None).await.is_err());
    assert!(qfile.exists());
    let p = purge(&pool, &root, &run, true, Some(1)).await.unwrap();
    assert_eq!(p.purged, 1);
    assert!(!qfile.exists());
    // The photo still shows its (new) thumbnail.
    let new_id = thumb_of(&pool, "P").await;
    assert!(blob_live(&pool, &new_id).await);
}

#[tokio::test]
async fn migration_046_documented_reverse_runs() {
    let pool = test_pool().await;
    sqlx::query("DROP INDEX IF EXISTS idx_gif_thumb_regens_run")
        .execute(&pool)
        .await
        .unwrap();
    sqlx::query("DROP TABLE IF EXISTS gif_thumb_regens")
        .execute(&pool)
        .await
        .unwrap();
    let left: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM sqlite_master WHERE name LIKE '%gif_thumb_regens%'",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(left, 0);
}
