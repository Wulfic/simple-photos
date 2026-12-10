//! Re-tag animated images stored as `photo` (TODO.md §1 O1).
//!
//! `media_type = 'gif'` means "animated image". Until O1 every classifier was
//! GIF-only and phone uploads trusted an extension-derived MIME, so on CT132
//! (2026-12-03) ≈807 animated WebPs and 5 GIFs named `.jpeg` were `photo`.
//! New uploads are classified from their content now; this job fixes the rows
//! already stored.
//!
//! [`retag`] reads the leading bytes of every `photo` row — from
//! `photos.file_path` when the server holds the file, else by decrypting the
//! head of the photo's encrypted blob — and applies [`animated_override`]. Dry
//! run by default; `apply` needs `confirm_count` equal to the count found,
//! re-proves each row is still `photo` with the same MIME inside the write
//! transaction, and logs the old values in `media_retag_log` (migration 050).
//! [`undo`] restores a run's rows that nobody has changed since. Every UPDATE
//! lands in `photo_change_log`, so both clients pick it up on their next delta.

use std::path::Path;

use futures_util::stream::{self, StreamExt};
use serde::Serialize;
use sqlx::SqlitePool;

use super::orphan_thumbs::parse_run_id;
use crate::blobs::chunked::decrypt_head_from_file;
use crate::error::AppError;
use crate::media::{animated_override, ANIMATION_SNIFF_BYTES};

/// Rows read concurrently. A phone upload is a whole v1 blob decrypt, so keep
/// this modest — the job shares the box with live serving.
const SNIFF_PARALLELISM: usize = 4;

/// Samples returned in a report.
const SAMPLE_LIMIT: usize = 20;

#[derive(Debug, Clone, sqlx::FromRow)]
struct Candidate {
    id: String,
    filename: String,
    file_path: String,
    mime_type: String,
    blob_path: Option<String>,
}

/// One row the job would re-tag (or did).
#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Found {
    pub photo_id: String,
    pub filename: String,
    pub old_mime: String,
    pub new_mime: String,
}

#[derive(Debug, Default, Serialize)]
pub struct RetagReport {
    pub dry_run: bool,
    pub run_id: Option<String>,
    /// `photo` rows read.
    pub scanned: u64,
    /// Animated images among them.
    pub found: u64,
    pub found_gif: u64,
    pub found_webp: u64,
    /// Rows whose content could not be read (each logged).
    pub unreadable: u64,
    pub retagged: u64,
    /// Found rows that changed between the read and the write (left alone).
    pub skipped_changed: u64,
    pub sample: Vec<Found>,
}

#[derive(Debug, Default)]
pub struct RetagOptions {
    pub apply: bool,
    pub confirm_count: Option<u64>,
}

/// Read one candidate's leading content bytes.
async fn read_head(root: &Path, key: Option<[u8; 32]>, c: &Candidate) -> Result<Vec<u8>, String> {
    if !c.file_path.is_empty() {
        return crate::photos::register::read_header_bytes(&root.join(&c.file_path))
            .await
            .ok_or_else(|| format!("cannot read file {}", c.file_path));
    }
    let blob_path = c
        .blob_path
        .as_deref()
        .ok_or("no file_path and no blob row")?;
    let key = key.ok_or("blob-only row and no server encryption key is active")?;
    let path = root.join(blob_path);
    tokio::task::spawn_blocking(move || decrypt_head_from_file(&key, &path, ANIMATION_SNIFF_BYTES))
        .await
        .map_err(|e| format!("sniff task: {e}"))?
}

/// Every `photo` row whose content is an animated image.
async fn find(
    pool: &SqlitePool,
    root: &Path,
    key: Option<[u8; 32]>,
    report: &mut RetagReport,
) -> Result<Vec<Found>, AppError> {
    let candidates: Vec<Candidate> = sqlx::query_as(
        "SELECT p.id, p.filename, p.file_path, p.mime_type, b.storage_path AS blob_path \
         FROM photos p LEFT JOIN blobs b ON b.id = p.encrypted_blob_id \
         WHERE p.media_type = 'photo' ORDER BY p.id",
    )
    .fetch_all(pool)
    .await?;
    report.scanned = candidates.len() as u64;

    let results: Vec<(Candidate, Result<Vec<u8>, String>)> = stream::iter(candidates)
        .map(|c| async move {
            let head = read_head(root, key, &c).await;
            (c, head)
        })
        .buffer_unordered(SNIFF_PARALLELISM)
        .collect()
        .await;

    let mut found = Vec::new();
    for (c, head) in results {
        match head {
            Ok(h) => {
                if let Some((new_mime, _)) = animated_override("photo", &h) {
                    found.push(Found {
                        photo_id: c.id,
                        filename: c.filename,
                        old_mime: c.mime_type,
                        new_mime: new_mime.to_string(),
                    });
                }
            }
            Err(e) => {
                report.unreadable += 1;
                tracing::warn!(photo_id = %c.id, error = %e, "[ANIMATED-RETAG] content unreadable — row left as is");
            }
        }
    }
    found.sort_by(|a, b| a.photo_id.cmp(&b.photo_id));
    report.found = found.len() as u64;
    report.found_gif = found.iter().filter(|f| f.new_mime == "image/gif").count() as u64;
    report.found_webp = report.found - report.found_gif;
    report.sample = found.iter().take(SAMPLE_LIMIT).cloned().collect();
    Ok(found)
}

/// Find (and with `apply`, re-tag) animated images stored as `photo`.
pub async fn retag(
    pool: &SqlitePool,
    root: &Path,
    key: Option<[u8; 32]>,
    opts: RetagOptions,
) -> Result<RetagReport, AppError> {
    let mut report = RetagReport {
        dry_run: !opts.apply,
        ..Default::default()
    };
    let found = find(pool, root, key, &mut report).await?;
    tracing::info!(
        scanned = report.scanned,
        found = report.found,
        gif = report.found_gif,
        webp = report.found_webp,
        unreadable = report.unreadable,
        apply = opts.apply,
        "[ANIMATED-RETAG] scan complete"
    );
    if !opts.apply {
        return Ok(report);
    }
    match opts.confirm_count {
        None => {
            return Err(AppError::BadRequest(format!(
                "apply needs confirm_count = the found count ({}) from a dry run",
                report.found
            )))
        }
        Some(n) if n != report.found => {
            return Err(AppError::Conflict(format!(
                "confirm_count {n} does not match the {} found now — re-run the dry run",
                report.found
            )))
        }
        Some(_) => {}
    }
    if found.is_empty() {
        return Ok(report);
    }

    let run_id = uuid::Uuid::new_v4().to_string();
    let now = crate::photos::utils::utc_now_iso();
    tracing::warn!(run_id = %run_id, rows = found.len(),
        "[ANIMATED-RETAG] applying — undo: POST /api/admin/maintenance/animated-retag/undo {{run_id}}");
    let mut tx = crate::db::begin_write(pool).await?;
    for f in &found {
        // Re-prove: still `photo` with the MIME we read, else someone changed it.
        let changed = sqlx::query(
            "UPDATE photos SET media_type = 'gif', mime_type = ?1 \
             WHERE id = ?2 AND media_type = 'photo' AND mime_type = ?3",
        )
        .bind(&f.new_mime)
        .bind(&f.photo_id)
        .bind(&f.old_mime)
        .execute(&mut *tx)
        .await?
        .rows_affected();
        if changed == 0 {
            report.skipped_changed += 1;
            continue;
        }
        sqlx::query(
            "INSERT INTO media_retag_log (run_id, photo_id, old_media_type, old_mime_type, \
             new_media_type, new_mime_type, retagged_at) VALUES (?1, ?2, 'photo', ?3, 'gif', ?4, ?5)",
        )
        .bind(&run_id)
        .bind(&f.photo_id)
        .bind(&f.old_mime)
        .bind(&f.new_mime)
        .bind(&now)
        .execute(&mut *tx)
        .await?;
        report.retagged += 1;
    }
    tx.commit().await?;
    report.run_id = Some(run_id.clone());
    tracing::warn!(run_id = %run_id, retagged = report.retagged, skipped_changed = report.skipped_changed,
        "[ANIMATED-RETAG] applied");
    Ok(report)
}

#[derive(Debug, Default, Serialize)]
pub struct UndoReport {
    pub dry_run: bool,
    pub run_id: String,
    /// Logged rows not yet undone.
    pub pending: u64,
    pub restored: u64,
    /// Rows changed since the run (not `gif` with the run's MIME) — left alone.
    pub photo_changed: u64,
}

#[derive(Debug, sqlx::FromRow)]
struct LogRow {
    photo_id: String,
    old_media_type: String,
    old_mime_type: String,
    new_media_type: String,
    new_mime_type: String,
}

/// Put a run's rows back. Dry run unless `apply`.
pub async fn undo(pool: &SqlitePool, run_id: &str, apply: bool) -> Result<UndoReport, AppError> {
    let run_id = parse_run_id(run_id)?;
    let rows: Vec<LogRow> = sqlx::query_as(
        "SELECT photo_id, old_media_type, old_mime_type, new_media_type, new_mime_type \
         FROM media_retag_log WHERE run_id = ? AND undone_at IS NULL ORDER BY id",
    )
    .bind(&run_id)
    .fetch_all(pool)
    .await?;
    let mut report = UndoReport {
        dry_run: !apply,
        run_id: run_id.clone(),
        pending: rows.len() as u64,
        ..Default::default()
    };
    if !apply || rows.is_empty() {
        return Ok(report);
    }
    let now = crate::photos::utils::utc_now_iso();
    let mut tx = crate::db::begin_write(pool).await?;
    for r in &rows {
        let changed = sqlx::query(
            "UPDATE photos SET media_type = ?1, mime_type = ?2 \
             WHERE id = ?3 AND media_type = ?4 AND mime_type = ?5",
        )
        .bind(&r.old_media_type)
        .bind(&r.old_mime_type)
        .bind(&r.photo_id)
        .bind(&r.new_media_type)
        .bind(&r.new_mime_type)
        .execute(&mut *tx)
        .await?
        .rows_affected();
        if changed == 0 {
            report.photo_changed += 1;
            continue;
        }
        sqlx::query(
            "UPDATE media_retag_log SET undone_at = ?3 WHERE run_id = ?1 AND photo_id = ?2",
        )
        .bind(&run_id)
        .bind(&r.photo_id)
        .bind(&now)
        .execute(&mut *tx)
        .await?;
        report.restored += 1;
    }
    tx.commit().await?;
    tracing::warn!(run_id = %run_id, restored = report.restored, photo_changed = report.photo_changed,
        "[ANIMATED-RETAG] undone");
    Ok(report)
}

#[cfg(test)]
#[path = "animated_retag_tests.rs"]
mod tests;
