//! Tests for `held` (TODO §4h V6). The Android client DELETES phone originals
//! for every hash this answers, so each way a hash can be wrongly "held" has a
//! test feeding exactly that state and asserting the hash is absent.

use super::*;
use std::path::PathBuf;
use std::str::FromStr;

const USER: &str = "u1";
const OTHER: &str = "u2";
const BLOB_LEN: usize = 4096;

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
    let root = std::env::temp_dir().join(format!("held-{}", uuid::Uuid::new_v4()));
    std::fs::create_dir_all(&root).unwrap();
    root
}

/// Blob row of `user` claiming `BLOB_LEN` bytes; `file_len` = what is really on
/// disk (None = no file at all).
async fn add_blob(
    pool: &sqlx::SqlitePool,
    root: &Path,
    user: &str,
    id: &str,
    file_len: Option<usize>,
) {
    let rel = format!("blobs/{user}/{id}.bin");
    if let Some(len) = file_len {
        std::fs::create_dir_all(root.join("blobs").join(user)).unwrap();
        std::fs::write(root.join(&rel), vec![0xAB; len]).unwrap();
    }
    sqlx::query(
        "INSERT INTO blobs (id, user_id, blob_type, size_bytes, upload_time, storage_path) \
         VALUES (?, ?, 'photo', ?, '2026-12-03T00:00:00Z', ?)",
    )
    .bind(id)
    .bind(user)
    .bind(BLOB_LEN as i64)
    .bind(&rel)
    .execute(pool)
    .await
    .unwrap();
}

async fn add_photo(pool: &sqlx::SqlitePool, user: &str, id: &str, hash: &str, blob: Option<&str>) {
    sqlx::query(
        "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
         created_at, photo_hash, encrypted_blob_id) \
         VALUES (?, ?, 'IMG.jpg', '', 'image/jpeg', 'photo', '2026-12-03T00:00:00Z', ?, ?)",
    )
    .bind(id)
    .bind(user)
    .bind(hash)
    .bind(blob)
    .execute(pool)
    .await
    .unwrap();
}

async fn secure(pool: &sqlx::SqlitePool, user: &str, photo_id: &str) {
    let gallery = format!("g-{user}");
    sqlx::query(
        "INSERT OR IGNORE INTO encrypted_galleries (id, user_id, name, password_hash, created_at) \
         VALUES (?, ?, 'Secure', 'x', '2026-12-03T00:00:00Z')",
    )
    .bind(&gallery)
    .bind(user)
    .execute(pool)
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO encrypted_gallery_items (id, gallery_id, blob_id, added_at, storage_mode) \
         VALUES (?, ?, ?, '2026-12-03T00:00:00Z', 'moved')",
    )
    .bind(format!("gi-{photo_id}"))
    .bind(&gallery)
    .bind(photo_id)
    .execute(pool)
    .await
    .unwrap();
}

fn hashes(list: &[&str]) -> Vec<String> {
    list.iter().map(|s| s.to_string()).collect()
}

#[tokio::test]
async fn a_photo_whose_blob_file_is_on_disk_is_held() {
    let (pool, root) = (test_pool().await, scratch_root());
    add_blob(&pool, &root, USER, "b1", Some(BLOB_LEN)).await;
    add_photo(&pool, USER, "p1", "aaaaaaaaaaaa", Some("b1")).await;

    let got = held_for(&pool, &root, USER, &hashes(&["aaaaaaaaaaaa"]))
        .await
        .unwrap();

    assert_eq!(
        got.get("aaaaaaaaaaaa"),
        Some(&HeldPhoto {
            photo_id: "p1".into(),
            encrypted_blob_id: "b1".into(),
            size_bytes: BLOB_LEN as i64,
            secured: false,
        })
    );
}

/// The V6 bug: secured photos were never "on the server" to the phone.
#[tokio::test]
async fn a_secured_photo_is_held_and_flagged_secured() {
    let (pool, root) = (test_pool().await, scratch_root());
    add_blob(&pool, &root, USER, "b1", Some(BLOB_LEN)).await;
    add_photo(&pool, USER, "p1", "aaaaaaaaaaaa", Some("b1")).await;
    secure(&pool, USER, "p1").await;

    let got = held_for(&pool, &root, USER, &hashes(&["aaaaaaaaaaaa"]))
        .await
        .unwrap();

    assert!(got["aaaaaaaaaaaa"].secured, "{got:?}");
}

#[tokio::test]
async fn a_missing_blob_file_is_not_held() {
    let (pool, root) = (test_pool().await, scratch_root());
    add_blob(&pool, &root, USER, "b1", None).await;
    add_photo(&pool, USER, "p1", "aaaaaaaaaaaa", Some("b1")).await;

    let got = held_for(&pool, &root, USER, &hashes(&["aaaaaaaaaaaa"]))
        .await
        .unwrap();

    assert!(got.is_empty(), "missing file reported held: {got:?}");
}

/// An interrupted write leaves a short file behind a full-size row.
#[tokio::test]
async fn a_truncated_blob_file_is_not_held() {
    let (pool, root) = (test_pool().await, scratch_root());
    add_blob(&pool, &root, USER, "b1", Some(BLOB_LEN - 1)).await;
    add_photo(&pool, USER, "p1", "aaaaaaaaaaaa", Some("b1")).await;

    let got = held_for(&pool, &root, USER, &hashes(&["aaaaaaaaaaaa"]))
        .await
        .unwrap();

    assert!(got.is_empty(), "short file reported held: {got:?}");
}

#[tokio::test]
async fn a_photo_without_a_blob_row_is_not_held() {
    let (pool, root) = (test_pool().await, scratch_root());
    add_photo(&pool, USER, "p1", "aaaaaaaaaaaa", Some("no-such-blob")).await;

    let got = held_for(&pool, &root, USER, &hashes(&["aaaaaaaaaaaa"]))
        .await
        .unwrap();

    assert!(got.is_empty(), "{got:?}");
}

/// Autoscan-registered, never encrypted: no encrypted blob to restore from.
#[tokio::test]
async fn a_photo_without_an_encrypted_blob_is_not_held() {
    let (pool, root) = (test_pool().await, scratch_root());
    add_photo(&pool, USER, "p1", "aaaaaaaaaaaa", None).await;

    let got = held_for(&pool, &root, USER, &hashes(&["aaaaaaaaaaaa"]))
        .await
        .unwrap();

    assert!(got.is_empty(), "{got:?}");
}

#[tokio::test]
async fn another_users_photo_is_never_held_for_me() {
    let (pool, root) = (test_pool().await, scratch_root());
    add_blob(&pool, &root, OTHER, "b2", Some(BLOB_LEN)).await;
    add_photo(&pool, OTHER, "p2", "aaaaaaaaaaaa", Some("b2")).await;

    let got = held_for(&pool, &root, USER, &hashes(&["aaaaaaaaaaaa"]))
        .await
        .unwrap();

    assert!(got.is_empty(), "u2's photo answered for u1: {got:?}");
}

/// My photos row pointing at someone else's blob is not my backup.
#[tokio::test]
async fn my_photo_pointing_at_another_users_blob_is_not_held() {
    let (pool, root) = (test_pool().await, scratch_root());
    add_blob(&pool, &root, OTHER, "b2", Some(BLOB_LEN)).await;
    add_photo(&pool, USER, "p1", "aaaaaaaaaaaa", Some("b2")).await;

    let got = held_for(&pool, &root, USER, &hashes(&["aaaaaaaaaaaa"]))
        .await
        .unwrap();

    assert!(got.is_empty(), "{got:?}");
}

/// Trash removes the photos row (F11) — a trashed photo is on its way out.
#[tokio::test]
async fn a_trashed_photo_is_not_held() {
    let (pool, root) = (test_pool().await, scratch_root());
    add_blob(&pool, &root, USER, "b1", Some(BLOB_LEN)).await;
    add_photo(&pool, USER, "p1", "aaaaaaaaaaaa", Some("b1")).await;
    sqlx::query("DELETE FROM photos WHERE id = 'p1'")
        .execute(&pool)
        .await
        .unwrap();

    let got = held_for(&pool, &root, USER, &hashes(&["aaaaaaaaaaaa"]))
        .await
        .unwrap();

    assert!(got.is_empty(), "{got:?}");
}

#[tokio::test]
async fn only_the_requested_hashes_are_answered() {
    let (pool, root) = (test_pool().await, scratch_root());
    add_blob(&pool, &root, USER, "b1", Some(BLOB_LEN)).await;
    add_blob(&pool, &root, USER, "b2", Some(BLOB_LEN)).await;
    add_photo(&pool, USER, "p1", "aaaaaaaaaaaa", Some("b1")).await;
    add_photo(&pool, USER, "p2", "bbbbbbbbbbbb", Some("b2")).await;

    let got = held_for(
        &pool,
        &root,
        USER,
        &hashes(&["bbbbbbbbbbbb", "cccccccccccc"]),
    )
    .await
    .unwrap();

    assert_eq!(got.keys().collect::<Vec<_>>(), ["bbbbbbbbbbbb"]);
}

#[tokio::test]
async fn no_hashes_is_an_empty_answer() {
    let (pool, root) = (test_pool().await, scratch_root());
    assert!(held_for(&pool, &root, USER, &[]).await.unwrap().is_empty());
    assert!(validate(&[]).is_ok());
}

#[test]
fn rejects_more_than_the_batch_limit_and_bad_hashes() {
    assert!(validate(&vec!["aaaaaaaaaaaa".to_string(); LOOKUP_HASHES_MAX]).is_ok());
    assert!(matches!(
        validate(&vec!["aaaaaaaaaaaa".to_string(); LOOKUP_HASHES_MAX + 1]),
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        validate(&hashes(&["aaaaaaaaaaaa", ""])),
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        validate(&["a".repeat(HELD_HASH_MAX_LEN + 1)]),
        Err(AppError::BadRequest(_))
    ));
}
