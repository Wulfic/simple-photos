//! Regenerate oversized server-made GIF thumbnails (TODO.md §4e, N3f).
//!
//! Before N3b the server's animated GIF thumbnail upscaled small GIFs and had
//! no palette pass. On CT132 (2026-11-30) the 1,389 in secure albums averaged
//! 4.2 MB — the largest 47 MB for a 21.7 MB GIF — and every secure tile
//! downloaded one. N3b fixed the generator for new thumbnails; this job
//! regenerates the existing ones from the GIF the server still holds.
//!
//! Per photo, [`regenerate`] with `apply`:
//!  1. builds a new thumbnail with the N3b generator from `photos.file_path`;
//!  2. encrypts it in the same envelope the migration uses
//!     ([`encrypt_thumb_envelope`]) — and keeps the old one unless the new
//!     encrypted blob is strictly smaller;
//!  3. writes the new blob, then in ONE write transaction: re-proves the photo
//!     still names the old thumbnail, repoints it, proves nothing else names
//!     the old blob or its file (the F1 sweeper's own SQL), logs both ids in
//!     `gif_thumb_regens` (migration 046) and moves the old blob row into
//!     `quarantined_blobs` (reason [`REASON`]);
//!  4. moves the old file under `<root>/.quarantine/<run_id>/`.
//!
//! Nothing is unlinked here. [`undo`] puts a run's old thumbnails back (the new
//! blobs become ordinary orphans for the F1 sweeper). [`purge`] — the only
//! unlink — refuses any run that is not a GIF-thumbnail run.
//!
//! A secure album's moved membership resolves its thumbnail through the photo
//! row, so it follows the repoint with no membership change. A legacy row that
//! still names the old thumbnail itself keeps the photo out of the run.

use std::path::Path;

use serde::Serialize;

use super::orphan_thumbs::{
    parse_run_id, path_used_elsewhere_sql, referenced_by_any_sql, referenced_ids_sql,
    refuse_on_backup_mode, restore_one, safe_relative, unquarantine_row, QuarantinedRow,
    BLOB_COLUMNS, QUARANTINE_DIR,
};
use crate::blobs::storage;
use crate::error::AppError;
use crate::photos::server_migrate_encrypt::encrypt_thumb_envelope;
use crate::photos::thumbnail::generate_thumbnail_file;

/// `quarantined_blobs.reason` for a replaced GIF thumbnail.
pub const REASON: &str = "gif_thumb_regen";

/// Thumbnails at or below this are left alone: there is little to win, and the
/// run is ffmpeg per photo.
pub const DEFAULT_MIN_BYTES: i64 = 256 * 1024;

/// Photos per apply call. Each is a full ffmpeg encode of the GIF.
pub const DEFAULT_APPLY_LIMIT: u32 = 25;
pub const MAX_APPLY_LIMIT: u32 = 200;

/// One server-made GIF and its current encrypted thumbnail.
#[derive(Debug, Clone, sqlx::FromRow)]
pub struct GifFacts {
    pub photo_id: String,
    pub user_id: String,
    pub file_path: String,
    pub thumb_path: Option<String>,
    pub thumb_blob_id: String,
    pub thumb_owner: String,
    pub thumb_size: i64,
    pub thumb_storage_path: String,
    /// How many reference columns name the thumbnail blob — exactly 1 (this
    /// photo's own `encrypted_thumb_blob_id`) for a candidate.
    pub refs: i64,
    /// 1 when this job already handled the CURRENT thumbnail: it is a
    /// non-undone regeneration's output, or it is in `gif_thumb_kept`.
    pub done: i64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Verdict {
    Candidate,
    /// Something besides this photo's thumbnail column names the blob.
    Referenced,
    /// The thumbnail blob belongs to another user.
    ForeignBlob,
    /// `file_path` or the blob's `storage_path` is unsafe.
    BadPath,
    /// This job already regenerated or kept the current thumbnail.
    Done,
}

/// Pure: may this photo's thumbnail be regenerated?
pub fn classify(f: &GifFacts) -> Verdict {
    if f.done != 0 {
        return Verdict::Done;
    }
    if f.thumb_owner != f.user_id {
        return Verdict::ForeignBlob;
    }
    if safe_relative(&f.file_path).is_none() || safe_relative(&f.thumb_storage_path).is_none() {
        return Verdict::BadPath;
    }
    if f.refs != 1 {
        return Verdict::Referenced;
    }
    Verdict::Candidate
}

/// Every server-made GIF whose thumbnail is over `min_bytes`, with a reference
/// count from ONE grouped pass over the reference columns (a correlated
/// OR-EXISTS per row is what took >300 s on the live library in S5).
/// `?1` = min_bytes, `?2` = a single photo id or NULL for all.
fn facts_sql() -> String {
    format!(
        "WITH cand AS ( \
            SELECT p.id AS photo_id, p.user_id, p.file_path, p.thumb_path, \
                   tb.id AS thumb_blob_id, tb.user_id AS thumb_owner, \
                   tb.size_bytes AS thumb_size, tb.storage_path AS thumb_storage_path \
            FROM photos p JOIN blobs tb ON tb.id = p.encrypted_thumb_blob_id \
            WHERE p.media_type = 'gif' AND p.mime_type = 'image/gif' \
              AND p.file_path <> '' AND tb.size_bytes > ?1 \
              AND (?2 IS NULL OR p.id = ?2) \
         ), refs AS ( \
            SELECT id, COUNT(*) AS n FROM ({}) \
            WHERE id IN (SELECT thumb_blob_id FROM cand) GROUP BY id \
         ) \
         SELECT cand.*, COALESCE(refs.n, 0) AS refs, \
                (EXISTS(SELECT 1 FROM gif_thumb_regens g \
                        WHERE g.new_thumb_blob_id = cand.thumb_blob_id AND g.undone_at IS NULL) \
                 OR EXISTS(SELECT 1 FROM gif_thumb_kept k \
                           WHERE k.thumb_blob_id = cand.thumb_blob_id)) AS done \
         FROM cand LEFT JOIN refs ON refs.id = cand.thumb_blob_id \
         ORDER BY cand.thumb_size DESC, cand.photo_id",
        referenced_ids_sql()
    )
}

async fn load_facts(
    pool: &sqlx::SqlitePool,
    min_bytes: i64,
    photo_id: Option<&str>,
) -> Result<Vec<GifFacts>, AppError> {
    Ok(sqlx::query_as::<_, GifFacts>(&facts_sql())
        .bind(min_bytes)
        .bind(photo_id)
        .fetch_all(pool)
        .await?)
}

#[derive(Debug, Default, Serialize, PartialEq)]
pub struct RegenReport {
    pub dry_run: bool,
    pub min_bytes: i64,
    /// Server-made GIFs with a thumbnail over `min_bytes`.
    pub gifs: u64,
    pub candidates: u64,
    pub candidate_bytes: i64,
    pub kept_referenced: u64,
    pub kept_foreign_blob: u64,
    pub kept_bad_path: u64,
    /// Already done: the thumbnail is this job's own output, or this job
    /// already found that regenerating it would not shrink it.
    pub kept_done: u64,
    pub regenerated: u64,
    pub old_bytes: i64,
    pub new_bytes: i64,
    /// The new encrypted thumbnail was not smaller — the old one stays.
    pub skipped_not_smaller: u64,
    /// The GIF the server holds is not on disk.
    pub skipped_source_missing: u64,
    /// The photo or its thumbnail changed between the scan and its transaction.
    pub skipped_changed: u64,
    pub failed: u64,
    pub remaining: u64,
    pub run_id: Option<String>,
    pub quarantine_dir: Option<String>,
    /// Up to 20 candidate photo ids for spot checks.
    pub sample: Vec<String>,
}

pub struct RegenOptions {
    pub apply: bool,
    pub confirm_count: Option<u64>,
    pub limit: Option<u32>,
    pub min_bytes: Option<i64>,
}

/// Scan; with `apply`, regenerate up to `limit` candidates with `key`.
pub async fn regenerate(
    pool: &sqlx::SqlitePool,
    root: &Path,
    key: Option<[u8; 32]>,
    opts: RegenOptions,
) -> Result<RegenReport, AppError> {
    refuse_on_backup_mode(pool).await?;
    let min_bytes = opts.min_bytes.unwrap_or(DEFAULT_MIN_BYTES).max(0);
    let facts = load_facts(pool, min_bytes, None).await?;
    let mut report = RegenReport {
        dry_run: !opts.apply,
        min_bytes,
        gifs: facts.len() as u64,
        ..Default::default()
    };
    let mut candidates: Vec<&GifFacts> = Vec::new();
    for f in &facts {
        match classify(f) {
            Verdict::Candidate => {
                report.candidate_bytes += f.thumb_size;
                candidates.push(f);
            }
            Verdict::Referenced => report.kept_referenced += 1,
            Verdict::ForeignBlob => report.kept_foreign_blob += 1,
            Verdict::BadPath => report.kept_bad_path += 1,
            Verdict::Done => report.kept_done += 1,
        }
    }
    report.candidates = candidates.len() as u64;
    report.sample = candidates
        .iter()
        .take(20)
        .map(|f| f.photo_id.clone())
        .collect();
    tracing::info!(
        apply = opts.apply,
        min_bytes,
        gifs = report.gifs,
        candidates = report.candidates,
        candidate_bytes = report.candidate_bytes,
        kept_referenced = report.kept_referenced,
        kept_done = report.kept_done,
        "[GIF-THUMBS] scan complete"
    );

    if !opts.apply {
        report.remaining = report.candidates;
        return Ok(report);
    }
    match opts.confirm_count {
        None => {
            return Err(AppError::BadRequest(format!(
                "apply needs confirm_count = the candidate count ({}) from a dry run",
                report.candidates
            )))
        }
        Some(n) if n != report.candidates => {
            return Err(AppError::Conflict(format!(
                "confirm_count {n} does not match the current {} candidates — re-run the dry run",
                report.candidates
            )))
        }
        Some(_) => {}
    }
    let Some(key) = key else {
        return Err(AppError::Conflict(
            "no server encryption key is active — nothing here was encrypted by the server".into(),
        ));
    };

    let limit = opts
        .limit
        .unwrap_or(DEFAULT_APPLY_LIMIT)
        .clamp(1, MAX_APPLY_LIMIT) as usize;
    let run_id = uuid::Uuid::new_v4().to_string();
    let qdir = format!("{QUARANTINE_DIR}/{run_id}");
    let batch = &candidates[..limit.min(candidates.len())];
    tracing::warn!(run_id = %run_id, quarantine_dir = %qdir, batch = batch.len(),
        "[GIF-THUMBS] regenerating (undo: POST /api/admin/maintenance/gif-thumbnails/undo)");

    for f in batch {
        match regenerate_one(pool, root, &key, &run_id, min_bytes, f).await {
            Ok(Outcome::Regenerated { old, new }) => {
                report.regenerated += 1;
                report.old_bytes += old;
                report.new_bytes += new;
            }
            Ok(Outcome::NotSmaller) => report.skipped_not_smaller += 1,
            Ok(Outcome::SourceMissing) => report.skipped_source_missing += 1,
            Ok(Outcome::Changed) => report.skipped_changed += 1,
            Err(e) => {
                report.failed += 1;
                tracing::error!(photo_id = %f.photo_id, run_id = %run_id,
                    "[GIF-THUMBS] regeneration failed: {e}");
            }
        }
    }
    report.remaining = (candidates.len() - batch.len()) as u64;
    report.run_id = Some(run_id.clone());
    report.quarantine_dir = Some(qdir);
    tracing::warn!(run_id = %run_id, regenerated = report.regenerated,
        old_bytes = report.old_bytes, new_bytes = report.new_bytes,
        not_smaller = report.skipped_not_smaller, source_missing = report.skipped_source_missing,
        changed = report.skipped_changed, failed = report.failed, remaining = report.remaining,
        "[GIF-THUMBS] run complete");
    Ok(report)
}

#[derive(Debug, PartialEq)]
enum Outcome {
    Regenerated { old: i64, new: i64 },
    NotSmaller,
    SourceMissing,
    Changed,
}

async fn regenerate_one(
    pool: &sqlx::SqlitePool,
    root: &Path,
    key: &[u8; 32],
    run_id: &str,
    min_bytes: i64,
    f: &GifFacts,
) -> Result<Outcome, AppError> {
    let (Some(src_rel), Some(old_rel)) = (
        safe_relative(&f.file_path),
        safe_relative(&f.thumb_storage_path),
    ) else {
        return Ok(Outcome::Changed);
    };
    let src = root.join(&src_rel);
    if !tokio::fs::try_exists(&src).await.unwrap_or(false) {
        tracing::warn!(photo_id = %f.photo_id, "[GIF-THUMBS] kept: source GIF not on disk");
        record_kept(pool, f, "source_missing").await?;
        return Ok(Outcome::SourceMissing);
    }

    // 1. New plaintext thumbnail, built beside the run's quarantine.
    let work = root.join(QUARANTINE_DIR).join(run_id).join("work");
    tokio::fs::create_dir_all(&work)
        .await
        .map_err(|e| AppError::Internal(format!("mkdir {}: {e}", work.display())))?;
    let tmp = work.join(format!("{}.thumb.gif", f.photo_id));
    let built = generate_thumbnail_file(&src, &tmp, "image/gif", None).await;
    let plain = if built {
        tokio::fs::read(&tmp).await.ok()
    } else {
        None
    };
    let Some(plain) = plain else {
        let _ = tokio::fs::remove_file(&tmp).await;
        return Err(AppError::Internal("thumbnail generation failed".into()));
    };

    // 2. Encrypt; only a strictly smaller blob replaces the old one.
    let enc = encrypt_thumb_envelope(plain, *key)
        .await
        .map_err(AppError::Internal)?;
    let new_size = enc.len() as i64;
    if new_size >= f.thumb_size {
        let _ = tokio::fs::remove_file(&tmp).await;
        tracing::info!(photo_id = %f.photo_id, old = f.thumb_size, new = new_size,
            "[GIF-THUMBS] kept: regenerated thumbnail is not smaller");
        record_kept(pool, f, "not_smaller").await?;
        return Ok(Outcome::NotSmaller);
    }

    // 3. Write the new blob, then swap in one transaction.
    let new_id = uuid::Uuid::new_v4().to_string();
    let new_rel = storage::write_blob(root, &f.user_id, &new_id, &enc).await?;
    let hash = {
        use sha2::Digest;
        hex::encode(sha2::Sha256::digest(&enc))
    };
    let now = chrono::Utc::now().to_rfc3339();
    let qrel = format!("{QUARANTINE_DIR}/{run_id}/{}", f.thumb_storage_path);

    let swapped = swap_in(
        pool, f, min_bytes, &new_id, &new_rel, new_size, &hash, run_id, &qrel, &now,
    )
    .await;
    match swapped {
        Ok(true) => {}
        Ok(false) => {
            discard_new(root, &new_rel).await;
            let _ = tokio::fs::remove_file(&tmp).await;
            return Ok(Outcome::Changed);
        }
        Err(e) => {
            discard_new(root, &new_rel).await;
            let _ = tokio::fs::remove_file(&tmp).await;
            return Err(e);
        }
    }

    // 4. The old file into quarantine.
    let (from, to) = (root.join(&old_rel), root.join(&qrel));
    let moved = async {
        if let Some(parent) = to.parent() {
            tokio::fs::create_dir_all(parent).await?;
        }
        tokio::fs::rename(&from, &to).await
    }
    .await;
    match moved {
        Ok(()) => {}
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            tracing::warn!(photo_id = %f.photo_id, "[GIF-THUMBS] old thumbnail file already gone");
        }
        Err(e) => {
            // The old file never left: put the rows back where they were.
            revert_one(pool, run_id, &f.photo_id, &f.thumb_blob_id, &new_id).await?;
            discard_new(root, &new_rel).await;
            let _ = tokio::fs::remove_file(&tmp).await;
            return Err(AppError::Internal(format!(
                "move {} -> {}: {e} (rows restored)",
                from.display(),
                to.display()
            )));
        }
    }

    // 5. The plaintext thumbnail cache the server serves for this photo is a
    //    derived artifact of the source GIF (which is untouched); replace it so
    //    it stops serving the bloated one. Regenerable, so not quarantined.
    replace_thumb_cache(root, f, &tmp).await;
    Ok(Outcome::Regenerated {
        old: f.thumb_size,
        new: new_size,
    })
}

/// Remember that this photo's CURRENT thumbnail was looked at and kept, so the
/// next scan does not offer it again (N3g). Keyed on the thumbnail id: if the
/// photo later gets another thumbnail, that one is eligible. A failure here is
/// an error, not a silent skip — without the row the job stops converging.
async fn record_kept(pool: &sqlx::SqlitePool, f: &GifFacts, reason: &str) -> Result<(), AppError> {
    sqlx::query(
        "INSERT OR REPLACE INTO gif_thumb_kept (thumb_blob_id, photo_id, size_bytes, reason, kept_at) \
         VALUES (?, ?, ?, ?, ?)",
    )
    .bind(&f.thumb_blob_id)
    .bind(&f.photo_id)
    .bind(f.thumb_size)
    .bind(reason)
    .bind(chrono::Utc::now().to_rfc3339())
    .execute(pool)
    .await
    .map_err(|e| {
        tracing::error!(photo_id = %f.photo_id, reason, "[GIF-THUMBS] could not record a kept thumbnail: {e}");
        AppError::from(e)
    })?;
    Ok(())
}

/// The swap transaction. `Ok(false)` = something changed since the scan;
/// nothing was written.
#[allow(clippy::too_many_arguments)]
async fn swap_in(
    pool: &sqlx::SqlitePool,
    f: &GifFacts,
    min_bytes: i64,
    new_id: &str,
    new_rel: &str,
    new_size: i64,
    hash: &str,
    run_id: &str,
    qrel: &str,
    now: &str,
) -> Result<bool, AppError> {
    let mut tx = crate::db::begin_write(pool).await?;
    // Re-prove inside the write transaction.
    let still = sqlx::query_as::<_, GifFacts>(&facts_sql())
        .bind(min_bytes)
        .bind(&f.photo_id)
        .fetch_optional(&mut *tx)
        .await?;
    let unchanged = matches!(&still, Some(n)
        if classify(n) == Verdict::Candidate
            && n.thumb_blob_id == f.thumb_blob_id
            && n.thumb_size == f.thumb_size);
    if !unchanged {
        tx.rollback().await?;
        return Ok(false);
    }
    sqlx::query(
        "INSERT INTO blobs (id, user_id, blob_type, size_bytes, client_hash, upload_time, storage_path, content_hash) \
         VALUES (?, ?, 'thumbnail', ?, ?, ?, ?, NULL)",
    )
    .bind(new_id)
    .bind(&f.user_id)
    .bind(new_size)
    .bind(hash)
    .bind(now)
    .bind(new_rel)
    .execute(&mut *tx)
    .await?;
    let repointed = sqlx::query(
        "UPDATE photos SET encrypted_thumb_blob_id = ?1 WHERE id = ?2 AND encrypted_thumb_blob_id = ?3",
    )
    .bind(new_id)
    .bind(&f.photo_id)
    .bind(&f.thumb_blob_id)
    .execute(&mut *tx)
    .await?
    .rows_affected();
    // With the photo repointed, nothing may still name the old blob or its file.
    let still_named: bool = sqlx::query_scalar(&format!("SELECT {}", referenced_by_any_sql()))
        .bind(&f.thumb_blob_id)
        .fetch_one(&mut *tx)
        .await?;
    let path_shared: bool = sqlx::query_scalar(&format!(
        "SELECT {} FROM blobs WHERE blobs.id = ?1",
        path_used_elsewhere_sql()
    ))
    .bind(&f.thumb_blob_id)
    .fetch_one(&mut *tx)
    .await?;
    if repointed != 1 || still_named || path_shared {
        tracing::warn!(photo_id = %f.photo_id, repointed, still_named, path_shared,
            "[GIF-THUMBS] kept: the old thumbnail is still in use");
        tx.rollback().await?;
        return Ok(false);
    }
    sqlx::query(
        "INSERT INTO gif_thumb_regens (run_id, photo_id, old_thumb_blob_id, new_thumb_blob_id, \
         old_size, new_size, regenerated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
    )
    .bind(run_id)
    .bind(&f.photo_id)
    .bind(&f.thumb_blob_id)
    .bind(new_id)
    .bind(f.thumb_size)
    .bind(new_size)
    .bind(now)
    .execute(&mut *tx)
    .await?;
    sqlx::query(&format!(
        "INSERT INTO quarantined_blobs ({BLOB_COLUMNS}, run_id, quarantine_path, quarantined_at, reason) \
         SELECT {BLOB_COLUMNS}, ?2, ?3, ?4, '{REASON}' FROM blobs WHERE id = ?1"
    ))
    .bind(&f.thumb_blob_id)
    .bind(run_id)
    .bind(qrel)
    .bind(now)
    .execute(&mut *tx)
    .await?;
    sqlx::query("DELETE FROM blobs WHERE id = ?")
        .bind(&f.thumb_blob_id)
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;
    Ok(true)
}

/// Remove a new blob file this job wrote and nothing references (its row was
/// rolled back or never committed).
async fn discard_new(root: &Path, new_rel: &str) {
    if let Some(rel) = safe_relative(new_rel) {
        if let Err(e) = tokio::fs::remove_file(root.join(rel)).await {
            tracing::warn!(path = %new_rel, "[GIF-THUMBS] could not remove an unused new blob file: {e}");
        }
    }
}

async fn replace_thumb_cache(root: &Path, f: &GifFacts, tmp: &Path) {
    let rel = f
        .thumb_path
        .as_deref()
        .filter(|p| p.ends_with(".gif"))
        .and_then(safe_relative);
    let Some(rel) = rel else {
        let _ = tokio::fs::remove_file(tmp).await;
        return;
    };
    let dst = root.join(rel);
    if let Err(e) = tokio::fs::rename(tmp, &dst).await {
        tracing::warn!(photo_id = %f.photo_id, "[GIF-THUMBS] thumbnail cache not replaced: {e}");
        let _ = tokio::fs::remove_file(tmp).await;
    }
}

/// Undo one photo inside a run: old blob row back, photo back onto it, new
/// blob row removed, log row marked. Used when the old file could not move.
async fn revert_one(
    pool: &sqlx::SqlitePool,
    run_id: &str,
    photo_id: &str,
    old_id: &str,
    new_id: &str,
) -> Result<(), AppError> {
    unquarantine_row(pool, old_id).await?;
    let mut tx = crate::db::begin_write(pool).await?;
    sqlx::query("UPDATE photos SET encrypted_thumb_blob_id = ?1 WHERE id = ?2 AND encrypted_thumb_blob_id = ?3")
        .bind(old_id)
        .bind(photo_id)
        .bind(new_id)
        .execute(&mut *tx)
        .await?;
    sqlx::query("DELETE FROM blobs WHERE id = ?")
        .bind(new_id)
        .execute(&mut *tx)
        .await?;
    sqlx::query("UPDATE gif_thumb_regens SET undone_at = ?3 WHERE run_id = ?1 AND photo_id = ?2")
        .bind(run_id)
        .bind(photo_id)
        .bind(chrono::Utc::now().to_rfc3339())
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;
    Ok(())
}

#[derive(Debug, Default, Serialize, PartialEq)]
pub struct UndoReport {
    pub dry_run: bool,
    pub run_id: String,
    pub photos: u64,
    pub restored: u64,
    /// The photo no longer names the new thumbnail (changed or deleted since).
    pub photo_changed: u64,
    /// The old thumbnail could not come back (live id / path occupied / purged).
    pub conflicts: u64,
    pub failed: u64,
}

#[derive(sqlx::FromRow)]
struct LogRow {
    photo_id: String,
    old_thumb_blob_id: String,
    new_thumb_blob_id: String,
}

/// Reverse a run: each photo back onto its old thumbnail. The new thumbnails
/// stay as blobs nothing references — the F1 orphan sweeper's to collect.
pub async fn undo(
    pool: &sqlx::SqlitePool,
    root: &Path,
    run_id: &str,
    apply: bool,
) -> Result<UndoReport, AppError> {
    let run_id = parse_run_id(run_id)?;
    let rows: Vec<LogRow> = sqlx::query_as(
        "SELECT photo_id, old_thumb_blob_id, new_thumb_blob_id FROM gif_thumb_regens \
         WHERE run_id = ? AND undone_at IS NULL ORDER BY id",
    )
    .bind(&run_id)
    .fetch_all(pool)
    .await?;
    let mut report = UndoReport {
        dry_run: !apply,
        run_id: run_id.clone(),
        photos: rows.len() as u64,
        ..Default::default()
    };
    if !apply {
        return Ok(report);
    }
    for row in &rows {
        match undo_one(pool, root, &run_id, row).await {
            Ok(UndoOutcome::Restored) => report.restored += 1,
            Ok(UndoOutcome::PhotoChanged) => report.photo_changed += 1,
            Ok(UndoOutcome::Conflict) => report.conflicts += 1,
            Err(e) => {
                report.failed += 1;
                tracing::error!(photo_id = %row.photo_id, "[GIF-THUMBS] undo failed: {e}");
            }
        }
    }
    tracing::warn!(run_id = %run_id, restored = report.restored, photo_changed = report.photo_changed,
        conflicts = report.conflicts, failed = report.failed, "[GIF-THUMBS] undo complete");
    Ok(report)
}

enum UndoOutcome {
    Restored,
    PhotoChanged,
    Conflict,
}

async fn undo_one(
    pool: &sqlx::SqlitePool,
    root: &Path,
    run_id: &str,
    row: &LogRow,
) -> Result<UndoOutcome, AppError> {
    let names_new: bool = sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM photos WHERE id = ? AND encrypted_thumb_blob_id = ?)",
    )
    .bind(&row.photo_id)
    .bind(&row.new_thumb_blob_id)
    .fetch_one(pool)
    .await?;
    if !names_new {
        return Ok(UndoOutcome::PhotoChanged);
    }
    let q: Option<QuarantinedRow> = sqlx::query_as(
        "SELECT id, size_bytes, storage_path, quarantine_path FROM quarantined_blobs \
         WHERE id = ? AND run_id = ? AND reason = ?",
    )
    .bind(&row.old_thumb_blob_id)
    .bind(run_id)
    .bind(REASON)
    .fetch_optional(pool)
    .await?;
    let Some(q) = q else {
        return Ok(UndoOutcome::Conflict); // purged
    };
    if !restore_one(pool, root, run_id, &q).await? {
        return Ok(UndoOutcome::Conflict);
    }
    let mut tx = crate::db::begin_write(pool).await?;
    let back = sqlx::query(
        "UPDATE photos SET encrypted_thumb_blob_id = ?1 WHERE id = ?2 AND encrypted_thumb_blob_id = ?3",
    )
    .bind(&row.old_thumb_blob_id)
    .bind(&row.photo_id)
    .bind(&row.new_thumb_blob_id)
    .execute(&mut *tx)
    .await?
    .rows_affected();
    sqlx::query("UPDATE gif_thumb_regens SET undone_at = ?3 WHERE run_id = ?1 AND photo_id = ?2")
        .bind(run_id)
        .bind(&row.photo_id)
        .bind(chrono::Utc::now().to_rfc3339())
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;
    Ok(if back == 1 {
        UndoOutcome::Restored
    } else {
        UndoOutcome::PhotoChanged
    })
}

/// Purge a run's quarantined old thumbnails — refuses a run that holds
/// anything else, so this endpoint cannot purge an F1 or S5 run by id.
pub async fn purge(
    pool: &sqlx::SqlitePool,
    root: &Path,
    run_id: &str,
    apply: bool,
    confirm_count: Option<u64>,
) -> Result<super::orphan_thumbs::PurgeReport, AppError> {
    let rid = parse_run_id(run_id)?;
    let (total, ours): (i64, i64) = sqlx::query_as(
        "SELECT COUNT(*), COALESCE(SUM(reason = ?2), 0) FROM quarantined_blobs WHERE run_id = ?1",
    )
    .bind(&rid)
    .bind(REASON)
    .fetch_one(pool)
    .await?;
    if total == 0 || total != ours {
        return Err(AppError::BadRequest(format!(
            "run {rid} is not a GIF-thumbnail run ({ours} of {total} rows are)"
        )));
    }
    let report = super::orphan_thumbs::purge(pool, root, &rid, apply, confirm_count).await?;
    if apply {
        // The work dir only ever held plaintext thumbnails already moved or removed.
        let work = root.join(QUARANTINE_DIR).join(&rid).join("work");
        if let Err(e) = tokio::fs::remove_dir(&work).await {
            if e.kind() != std::io::ErrorKind::NotFound {
                tracing::warn!(run_id = %rid, "[GIF-THUMBS] work dir not removed: {e}");
            }
        }
    }
    Ok(report)
}

#[cfg(test)]
#[path = "gif_thumbs_tests.rs"]
mod tests;
