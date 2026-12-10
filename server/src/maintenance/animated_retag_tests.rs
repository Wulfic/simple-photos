//! Tests for `animated_retag` (O1). Every guard is fed the bad input and the
//! library is asserted untouched; the blob-only path decrypts a real v1 envelope.

use super::*;
use std::path::PathBuf;
use std::str::FromStr;

const USER: &str = "u-1";
const KEY: [u8; 32] = [9u8; 32]; // codeql[rust/hard-coded-cryptographic-value] -- test fixture

async fn test_pool() -> SqlitePool {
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
    let root = std::env::temp_dir().join(format!("animated-retag-{}", uuid::Uuid::new_v4()));
    std::fs::create_dir_all(&root).unwrap();
    root
}

/// The first 32 bytes of a WebP; `animated` sets the VP8X animation flag.
fn webp(animated: bool) -> Vec<u8> {
    let mut h = b"RIFF".to_vec();
    h.extend_from_slice(&[0, 16, 0, 0]);
    h.extend_from_slice(b"WEBPVP8X");
    h.extend_from_slice(&[10, 0, 0, 0]);
    h.push(if animated { 0x02 } else { 0x10 });
    h.extend_from_slice(&[0u8; 11]);
    h
}

const JPEG: &[u8] = b"\xFF\xD8\xFF\xE0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00";
const GIF: &[u8] = b"GIF89a\x01\x00\x01\x00\x80\x00\x00\xFF\xFF\xFF\x00\x00\x00!\xF9\x04";

async fn add_photo(pool: &SqlitePool, id: &str, file_path: &str, mime: &str, blob: Option<&str>) {
    sqlx::query(
        "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, created_at, \
         encrypted_blob_id) VALUES (?, ?, ?, ?, ?, 'photo', '2026-12-03T00:00:00Z', ?)",
    )
    .bind(id)
    .bind(USER)
    .bind(format!("{id}.jpg"))
    .bind(file_path)
    .bind(mime)
    .bind(blob)
    .execute(pool)
    .await
    .unwrap();
}

/// A server-held file `root/rel` with `bytes`.
fn add_file(root: &Path, rel: &str, bytes: &[u8]) {
    let p = root.join(rel);
    std::fs::create_dir_all(p.parent().unwrap()).unwrap();
    std::fs::write(p, bytes).unwrap();
}

/// A phone-style v1 encrypted blob holding `media`.
async fn add_v1_blob(pool: &SqlitePool, root: &Path, id: &str, media: &[u8]) {
    use base64::Engine;
    let envelope = serde_json::json!({
        "v": 1,
        "mime_type": "image\\/jpeg",
        "data": base64::engine::general_purpose::STANDARD.encode(media),
    });
    let enc = crate::crypto::encrypt(&KEY, &serde_json::to_vec(&envelope).unwrap()).unwrap();
    let rel = format!("blobs/{USER}/{id}");
    add_file(root, &rel, &enc);
    sqlx::query(
        "INSERT INTO blobs (id, user_id, blob_type, size_bytes, upload_time, storage_path) \
         VALUES (?, ?, 'photo', ?, '2026-12-03T00:00:00Z', ?)",
    )
    .bind(id)
    .bind(USER)
    .bind(enc.len() as i64)
    .bind(&rel)
    .execute(pool)
    .await
    .unwrap();
}

/// Library: A animated WebP file, G GIF file named .jpg, B phone-upload GIF
/// (blob only), S still WebP, J JPEG, V a video (never a candidate).
async fn library(pool: &SqlitePool, root: &Path) {
    add_file(root, "p/a.webp", &webp(true));
    add_photo(pool, "A", "p/a.webp", "image/webp", None).await;
    add_file(root, "p/g.jpg", GIF);
    add_photo(pool, "G", "p/g.jpg", "image/jpeg", None).await;
    add_v1_blob(pool, root, "blob-b", GIF).await;
    add_photo(pool, "B", "", "image/jpeg", Some("blob-b")).await;
    add_file(root, "p/s.webp", &webp(false));
    add_photo(pool, "S", "p/s.webp", "image/webp", None).await;
    add_file(root, "p/j.jpg", JPEG);
    add_photo(pool, "J", "p/j.jpg", "image/jpeg", None).await;
    add_file(root, "p/v.mp4", GIF); // a GIF signature can never re-tag a video
    sqlx::query(
        "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, created_at) \
         VALUES ('V', ?, 'v.mp4', 'p/v.mp4', 'video/mp4', 'video', '2026-12-03T00:00:00Z')",
    )
    .bind(USER)
    .execute(pool)
    .await
    .unwrap();
}

/// `id → (media_type, mime_type)` for the whole table, to prove "nothing moved".
async fn snapshot(pool: &SqlitePool) -> Vec<(String, String, String)> {
    sqlx::query_as("SELECT id, media_type, mime_type FROM photos ORDER BY id")
        .fetch_all(pool)
        .await
        .unwrap()
}

async fn log_rows(pool: &SqlitePool) -> i64 {
    sqlx::query_scalar("SELECT COUNT(*) FROM media_retag_log")
        .fetch_one(pool)
        .await
        .unwrap()
}

fn opts(apply: bool, confirm: Option<u64>) -> RetagOptions {
    RetagOptions {
        apply,
        confirm_count: confirm,
    }
}

#[tokio::test]
async fn dry_run_finds_animated_images_and_writes_nothing() {
    let pool = test_pool().await;
    let root = scratch_root();
    library(&pool, &root).await;
    let before = snapshot(&pool).await;

    let r = retag(&pool, &root, Some(KEY), opts(false, None))
        .await
        .unwrap();
    assert!(r.dry_run);
    assert_eq!(r.scanned, 5, "the video is not a candidate");
    assert_eq!((r.found, r.found_gif, r.found_webp), (3, 2, 1));
    let ids: Vec<&str> = r.sample.iter().map(|f| f.photo_id.as_str()).collect();
    assert_eq!(ids, ["A", "B", "G"]);
    assert_eq!(r.unreadable, 0);
    assert_eq!(snapshot(&pool).await, before);
    assert_eq!(log_rows(&pool).await, 0);
}

#[tokio::test]
async fn apply_without_or_with_a_wrong_confirm_count_changes_nothing() {
    let pool = test_pool().await;
    let root = scratch_root();
    library(&pool, &root).await;
    let before = snapshot(&pool).await;

    assert!(matches!(
        retag(&pool, &root, Some(KEY), opts(true, None)).await,
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        retag(&pool, &root, Some(KEY), opts(true, Some(2))).await,
        Err(AppError::Conflict(_))
    ));
    assert_eq!(snapshot(&pool).await, before);
    assert_eq!(log_rows(&pool).await, 0);
}

#[tokio::test]
async fn apply_retags_keeping_the_content_mime_and_undo_restores() {
    let pool = test_pool().await;
    let root = scratch_root();
    library(&pool, &root).await;
    let before = snapshot(&pool).await;
    let seq_before: i64 = sqlx::query_scalar("SELECT COALESCE(MAX(seq), 0) FROM photo_change_log")
        .fetch_one(&pool)
        .await
        .unwrap();

    let r = retag(&pool, &root, Some(KEY), opts(true, Some(3)))
        .await
        .unwrap();
    assert_eq!(r.retagged, 3);
    let run_id = r.run_id.clone().unwrap();
    let after = snapshot(&pool).await;
    let row = |id: &str| after.iter().find(|r| r.0 == id).cloned().unwrap();
    assert_eq!(row("A"), ("A".into(), "gif".into(), "image/webp".into()));
    assert_eq!(row("B"), ("B".into(), "gif".into(), "image/gif".into()));
    assert_eq!(row("G"), ("G".into(), "gif".into(), "image/gif".into()));
    assert_eq!(row("S").1, "photo");
    assert_eq!(row("J").1, "photo");
    assert_eq!(row("V").1, "video");
    // Clients learn of it through the delta feed.
    let changed: i64 =
        sqlx::query_scalar("SELECT COUNT(DISTINCT photo_id) FROM photo_change_log WHERE seq > ?")
            .bind(seq_before)
            .fetch_one(&pool)
            .await
            .unwrap();
    assert_eq!(changed, 3);

    // Undo dry run: reports, changes nothing.
    let u = undo(&pool, &run_id, false).await.unwrap();
    assert_eq!((u.pending, u.restored), (3, 0));
    assert_eq!(snapshot(&pool).await, after);

    let u = undo(&pool, &run_id, true).await.unwrap();
    assert_eq!(u.restored, 3);
    assert_eq!(snapshot(&pool).await, before);
    // An undone run is never undone twice.
    assert_eq!(undo(&pool, &run_id, true).await.unwrap().pending, 0);
}

#[tokio::test]
async fn undo_leaves_a_row_changed_since_the_run() {
    let pool = test_pool().await;
    let root = scratch_root();
    library(&pool, &root).await;
    let run_id = retag(&pool, &root, Some(KEY), opts(true, Some(3)))
        .await
        .unwrap()
        .run_id
        .unwrap();
    sqlx::query("UPDATE photos SET mime_type = 'image/png' WHERE id = 'A'")
        .execute(&pool)
        .await
        .unwrap();

    let u = undo(&pool, &run_id, true).await.unwrap();
    assert_eq!((u.restored, u.photo_changed), (2, 1));
    let a: (String, String) =
        sqlx::query_as("SELECT media_type, mime_type FROM photos WHERE id = 'A'")
            .fetch_one(&pool)
            .await
            .unwrap();
    assert_eq!(a, ("gif".into(), "image/png".into()));
}

#[tokio::test]
async fn blob_only_rows_without_a_key_are_unreadable_not_guessed() {
    let pool = test_pool().await;
    let root = scratch_root();
    library(&pool, &root).await;
    let r = retag(&pool, &root, None, opts(false, None)).await.unwrap();
    assert_eq!(r.unreadable, 1);
    assert_eq!(r.found, 2);
    // A wrong key is an error too, never a match on garbage bytes.
    let r = retag(&pool, &root, Some([1u8; 32]), opts(false, None))
        .await
        .unwrap();
    assert_eq!((r.unreadable, r.found), (1, 2));
}

#[tokio::test]
async fn nothing_to_retag_is_a_no_op() {
    let pool = test_pool().await;
    let root = scratch_root();
    let r = retag(&pool, &root, Some(KEY), opts(true, Some(0)))
        .await
        .unwrap();
    assert_eq!((r.scanned, r.found, r.retagged), (0, 0, 0));
    assert!(r.run_id.is_none());
    assert_eq!(log_rows(&pool).await, 0);
}

#[tokio::test]
async fn undo_refuses_a_missing_or_malformed_run_id() {
    let pool = test_pool().await;
    assert!(matches!(
        undo(&pool, "", true).await,
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        undo(&pool, "not-a-uuid", true).await,
        Err(AppError::BadRequest(_))
    ));
}

#[tokio::test]
async fn migration_050_documented_reverse_runs() {
    let pool = test_pool().await;
    sqlx::query("DROP INDEX IF EXISTS idx_media_retag_log_run")
        .execute(&pool)
        .await
        .unwrap();
    sqlx::query("DROP TABLE IF EXISTS media_retag_log")
        .execute(&pool)
        .await
        .unwrap();
    let left: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM sqlite_master WHERE name LIKE '%media_retag_log%'",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(left, 0);
}
