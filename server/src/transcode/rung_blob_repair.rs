//! Correct the `blobs` rows of #49 rendition blobs (TODO.md §1 O11).
//!
//! Until O11 the rung writer encrypted with `encrypt_file_chunked` (v2 bytes)
//! but recorded `blob_format = 1` and `size_bytes` = the PLAINTEXT length. The
//! blob route takes the file length from that row, so a full download stopped
//! short by the frame overhead and a Range probe reported a total that hid the
//! last frame. CT132 12-03: all 132 rung rows.
//!
//! [`repair`] reads each non-source rung blob's file — its length and its
//! first 8 bytes — and sets the row from what is on disk. Every boot, because
//! it is idempotent and cheap (one stat + 8 bytes per rung); a correct row is
//! never written. Each change is logged with the old values, which are the undo.
//! A missing file is logged and left alone (the orphan sweeper owns that).

use std::path::Path;

use sqlx::SqlitePool;
use tokio::io::AsyncReadExt;

use crate::blobs::chunked::{FORMAT_V2, MAGIC};

#[derive(Debug, Default, PartialEq, Eq)]
pub struct RepairReport {
    pub checked: u64,
    pub fixed: u64,
    pub missing: u64,
}

#[derive(sqlx::FromRow)]
struct RungBlob {
    id: String,
    storage_path: String,
    size_bytes: i64,
    blob_format: i64,
}

/// What the row should say for the file at `path`: `(size, format)`.
async fn on_disk(path: &Path) -> std::io::Result<(i64, i64)> {
    let mut f = tokio::fs::File::open(path).await?;
    let len = f.metadata().await?.len() as i64;
    let mut head = [0u8; MAGIC.len()];
    let mut got = 0;
    while got < head.len() {
        let n = f.read(&mut head[got..]).await?;
        if n == 0 {
            break;
        }
        got += n;
    }
    let format = if got == head.len() && head == MAGIC {
        FORMAT_V2
    } else {
        1
    };
    Ok((len, format))
}

pub async fn repair(pool: &SqlitePool, storage_root: &Path) -> Result<RepairReport, sqlx::Error> {
    // Non-source rungs only: a source rung's blob is the photo's own blob,
    // written (and described) by whoever uploaded the photo.
    let rows: Vec<RungBlob> = sqlx::query_as(
        "SELECT DISTINCT b.id, b.storage_path, b.size_bytes, b.blob_format \
         FROM video_renditions r JOIN blobs b ON b.id = r.blob_id \
         WHERE r.is_source = 0",
    )
    .fetch_all(pool)
    .await?;

    let mut report = RepairReport {
        checked: rows.len() as u64,
        ..Default::default()
    };
    for row in rows {
        let (size, format) = match on_disk(&storage_root.join(&row.storage_path)).await {
            Ok(v) => v,
            Err(e) => {
                report.missing += 1;
                tracing::warn!(blob_id = %row.id, path = %row.storage_path, error = %e,
                    "[LADDER-REPAIR] rung blob unreadable — row left as is");
                continue;
            }
        };
        if size == row.size_bytes && format == row.blob_format {
            continue;
        }
        // Re-prove the row is what we read, so a concurrent writer wins.
        let changed = sqlx::query(
            "UPDATE blobs SET size_bytes = ?1, blob_format = ?2 \
             WHERE id = ?3 AND size_bytes = ?4 AND blob_format = ?5",
        )
        .bind(size)
        .bind(format)
        .bind(&row.id)
        .bind(row.size_bytes)
        .bind(row.blob_format)
        .execute(pool)
        .await?
        .rows_affected();
        if changed == 1 {
            report.fixed += 1;
            tracing::info!(blob_id = %row.id, old_size = row.size_bytes, old_format = row.blob_format,
                new_size = size, new_format = format, "[LADDER-REPAIR] rung blob row corrected (O11)");
        }
    }
    if report.fixed > 0 || report.missing > 0 {
        tracing::info!(
            checked = report.checked,
            fixed = report.fixed,
            missing = report.missing,
            "[LADDER-REPAIR] rung blob rows checked"
        );
    }
    Ok(report)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::str::FromStr;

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

    async fn add(
        pool: &SqlitePool,
        root: &Path,
        id: &str,
        bytes: &[u8],
        row_size: i64,
        row_format: i64,
        is_source: bool,
    ) {
        let rel = format!("blobs/{id}.bin");
        std::fs::create_dir_all(root.join("blobs")).unwrap();
        std::fs::write(root.join(&rel), bytes).unwrap();
        sqlx::query(
            "INSERT INTO blobs (id, user_id, blob_type, size_bytes, upload_time, storage_path, blob_format) \
             VALUES (?, 'u', 'video', ?, '2026-12-03T00:00:00Z', ?, ?)",
        )
        .bind(id)
        .bind(row_size)
        .bind(&rel)
        .bind(row_format)
        .execute(pool)
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO video_renditions (photo_id, short_edge, width, height, is_source, blob_id, size_bytes, created_at) \
             VALUES (?, 720, 1280, 720, ?, ?, 1, '2026-12-03T00:00:00Z')",
        )
        .bind(format!("photo-{id}"))
        .bind(is_source as i64)
        .bind(id)
        .execute(pool)
        .await
        .unwrap();
    }

    async fn row(pool: &SqlitePool, id: &str) -> (i64, i64) {
        sqlx::query_as("SELECT size_bytes, blob_format FROM blobs WHERE id = ?")
            .bind(id)
            .fetch_one(pool)
            .await
            .unwrap()
    }

    fn v2_bytes(n: usize) -> Vec<u8> {
        let mut b = MAGIC.to_vec();
        b.resize(n, 0xAB);
        b
    }

    fn root() -> std::path::PathBuf {
        let r = std::env::temp_dir().join(format!("rung-repair-{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&r).unwrap();
        r
    }

    #[tokio::test]
    async fn a_mislabelled_rung_row_is_set_from_the_file_once() {
        let pool = test_pool().await;
        let root = root();
        add(&pool, &root, "rung", &v2_bytes(5000), 4800, 1, false).await;

        let r = repair(&pool, &root).await.unwrap();
        assert_eq!(
            r,
            RepairReport {
                checked: 1,
                fixed: 1,
                missing: 0
            }
        );
        assert_eq!(row(&pool, "rung").await, (5000, FORMAT_V2));

        // Idempotent: nothing left to fix.
        assert_eq!(repair(&pool, &root).await.unwrap().fixed, 0);
    }

    #[tokio::test]
    async fn a_source_rung_and_a_missing_file_are_left_alone() {
        let pool = test_pool().await;
        let root = root();
        // The source rung points at the photo's own blob: never touched here.
        add(&pool, &root, "src", &v2_bytes(5000), 4800, 1, true).await;
        add(&pool, &root, "gone", &v2_bytes(5000), 4800, 1, false).await;
        std::fs::remove_file(root.join("blobs/gone.bin")).unwrap();

        let r = repair(&pool, &root).await.unwrap();
        assert_eq!(
            r,
            RepairReport {
                checked: 1,
                fixed: 0,
                missing: 1
            }
        );
        assert_eq!(row(&pool, "src").await, (4800, 1));
        assert_eq!(row(&pool, "gone").await, (4800, 1));
    }

    #[tokio::test]
    async fn a_real_v1_rung_keeps_format_1_and_gets_its_true_size() {
        let pool = test_pool().await;
        let root = root();
        add(&pool, &root, "old", &[0x11u8; 300], 250, 1, false).await;
        repair(&pool, &root).await.unwrap();
        assert_eq!(row(&pool, "old").await, (300, 1));
    }
}
