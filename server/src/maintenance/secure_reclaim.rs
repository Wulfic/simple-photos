//! Reclaim legacy secure-album clones (TODO.md §4d, S5).
//!
//! Before migration 044 every secure add copied the photo into a clone blob the
//! membership owned. On CT132 (2026-11-30) that was 11,362 clones / 36.9 GB, and
//! every one was a byte copy of ciphertext the server already held: the
//! original `photos` row, its encrypted blob and an identical `client_hash`
//! were all still there.
//!
//! A reclaim turns each such clone's memberships into `'moved'` ones (pointing
//! at the original photo, exactly what a new add writes) and moves the clone
//! blob into the F1 quarantine (`quarantined_blobs`, reason `secure_clone`,
//! file under `<root>/.quarantine/<run_id>/`). Nothing is unlinked here:
//!
//! - [`reclaim`] is a dry run unless `apply`, and `apply` needs `confirm_count`
//!   equal to the dry run's candidate count;
//! - [`undo`] restores a run exactly — clone file and row back, every rewritten
//!   membership back from `secure_clone_reclaims` (migration 045);
//! - the only unlink is [`super::orphan_thumbs::purge`], reached through
//!   [`purge`], which refuses any run that is not a secure-clone run.
//!
//! # What makes a clone reclaimable
//!
//! Proven per clone, never assumed ([`classify`]): the clone is a `blobs` row
//! that no `photos` row is or references; all its memberships name ONE
//! original; that original is the same user's photo; the original's encrypted
//! blob exists with a `client_hash` equal to the clone's (the SHA-256 the
//! upload handler verified over the streamed bytes); and at apply time the
//! original's file is on disk with the clone's size. Anything else is kept and
//! counted by reason.

use std::path::Path;

use serde::Serialize;

use super::orphan_thumbs::{
    parse_run_id, refuse_on_backup_mode, restore_one, safe_relative, unquarantine_row,
    QuarantinedRow, BLOB_COLUMNS, QUARANTINE_DIR,
};
use crate::error::AppError;
use crate::gallery::secure::{STORAGE_CLONE, STORAGE_MOVED};

/// `quarantined_blobs.reason` for a reclaimed clone.
pub const REASON: &str = "secure_clone";

pub const DEFAULT_APPLY_LIMIT: u32 = 1000;
pub const MAX_APPLY_LIMIT: u32 = 5000;

/// One clone blob and everything the classification needs, in one row.
#[derive(Debug, Clone, Default, sqlx::FromRow)]
pub struct CloneFacts {
    pub clone_blob_id: String,
    /// `blobs.user_id` of the clone; `None` when the clone row is gone.
    pub clone_owner: Option<String>,
    pub clone_size: Option<i64>,
    pub clone_path: Option<String>,
    pub clone_hash: Option<String>,
    pub memberships: i64,
    pub distinct_originals: i64,
    pub original_id: Option<String>,
    /// Memberships filed in a gallery another user owns.
    pub foreign_galleries: i64,
    /// A `photos` row whose id IS the clone (a server-side clone).
    pub clone_has_photo_row: bool,
    /// A `photos` row names the clone as its encrypted/thumb/motion blob.
    pub clone_referenced: bool,
    pub original_owner: Option<String>,
    pub original_blob_id: Option<String>,
    pub original_hash: Option<String>,
    pub original_path: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Verdict {
    Candidate,
    CloneBlobMissing,
    ServerSideClone,
    CloneReferenced,
    MixedOriginals,
    ForeignGallery,
    OriginalMissing,
    OriginalBlobMissing,
    HashMismatch,
    BadPath,
}

/// Pure: may this clone be reclaimed? Every "no" is a reason to keep it.
pub fn classify(f: &CloneFacts) -> Verdict {
    let Some(owner) = f.clone_owner.as_deref() else {
        return Verdict::CloneBlobMissing;
    };
    if f.clone_has_photo_row {
        // Decrypt + re-encrypt copies: not byte copies, and none exist live.
        return Verdict::ServerSideClone;
    }
    if f.clone_referenced {
        return Verdict::CloneReferenced;
    }
    if f.distinct_originals != 1 || f.original_id.is_none() {
        return Verdict::MixedOriginals;
    }
    if f.foreign_galleries != 0 {
        return Verdict::ForeignGallery;
    }
    if f.original_owner.as_deref() != Some(owner) {
        return Verdict::OriginalMissing;
    }
    if f.original_blob_id.is_none() || f.original_path.is_none() {
        return Verdict::OriginalBlobMissing;
    }
    match (f.clone_hash.as_deref(), f.original_hash.as_deref()) {
        (Some(c), Some(o)) if !c.is_empty() && c == o => {}
        _ => return Verdict::HashMismatch,
    }
    let paths_safe = f.clone_path.as_deref().and_then(safe_relative).is_some()
        && f.original_path.as_deref().and_then(safe_relative).is_some();
    if !paths_safe {
        return Verdict::BadPath;
    }
    Verdict::Candidate
}

/// Every legacy clone with the facts [`classify`] needs. `?1` = an optional
/// single clone id (the apply-time re-check), NULL for all.
///
/// `clone_referenced` is a NON-correlated `IN (… UNION …)`: SQLite builds it
/// once. The first version was a correlated `EXISTS(… a = x OR b = x OR c = x)`,
/// which no index can serve — on the live library (11,362 clones × 17,565
/// photos) the dry run did not finish in 300 s.
fn facts_sql() -> String {
    format!(
        "SELECT c.clone_blob_id, c.clone_owner, c.clone_size, c.clone_path, c.clone_hash, \
                c.memberships, c.distinct_originals, c.original_id, c.foreign_galleries, \
                c.clone_has_photo_row, c.clone_referenced, \
                op.user_id AS original_owner, op.encrypted_blob_id AS original_blob_id, \
                ob.client_hash AS original_hash, ob.storage_path AS original_path \
         FROM ( \
           SELECT gi.blob_id AS clone_blob_id, \
                  cb.user_id AS clone_owner, cb.size_bytes AS clone_size, \
                  cb.storage_path AS clone_path, cb.client_hash AS clone_hash, \
                  COUNT(*) AS memberships, \
                  COUNT(DISTINCT COALESCE(gi.original_blob_id, '')) AS distinct_originals, \
                  MAX(gi.original_blob_id) AS original_id, \
                  SUM(CASE WHEN cb.user_id IS NOT NULL AND g.user_id <> cb.user_id THEN 1 ELSE 0 END) \
                    AS foreign_galleries, \
                  EXISTS(SELECT 1 FROM photos cp WHERE cp.id = gi.blob_id) AS clone_has_photo_row, \
                  gi.blob_id IN ( \
                    SELECT encrypted_blob_id FROM photos WHERE encrypted_blob_id IS NOT NULL \
                    UNION SELECT encrypted_thumb_blob_id FROM photos WHERE encrypted_thumb_blob_id IS NOT NULL \
                    UNION SELECT motion_video_blob_id FROM photos WHERE motion_video_blob_id IS NOT NULL \
                  ) AS clone_referenced \
           FROM encrypted_gallery_items gi \
           JOIN encrypted_galleries g ON g.id = gi.gallery_id \
           LEFT JOIN blobs cb ON cb.id = gi.blob_id \
           WHERE gi.storage_mode = '{STORAGE_CLONE}' AND (?1 IS NULL OR gi.blob_id = ?1) \
           GROUP BY gi.blob_id \
         ) c \
         LEFT JOIN photos op ON op.id = c.original_id \
         LEFT JOIN blobs ob ON ob.id = op.encrypted_blob_id \
         ORDER BY c.clone_blob_id"
    )
}

async fn load_facts(
    pool: &sqlx::SqlitePool,
    only: Option<&str>,
) -> Result<Vec<CloneFacts>, AppError> {
    Ok(sqlx::query_as::<_, CloneFacts>(&facts_sql())
        .bind(only)
        .fetch_all(pool)
        .await?)
}

#[derive(Debug, Default, Serialize, PartialEq)]
pub struct ReclaimReport {
    pub dry_run: bool,
    /// Distinct legacy clone blobs (memberships sharing one clone count once).
    pub clones: u64,
    pub candidates: u64,
    pub candidate_memberships: u64,
    pub candidate_bytes: i64,
    pub kept_clone_blob_missing: u64,
    pub kept_server_side_clone: u64,
    pub kept_clone_referenced: u64,
    pub kept_mixed_originals: u64,
    pub kept_foreign_gallery: u64,
    pub kept_original_missing: u64,
    pub kept_original_blob_missing: u64,
    pub kept_hash_mismatch: u64,
    pub kept_bad_path: u64,
    pub reclaimed: u64,
    pub reclaimed_memberships: u64,
    pub reclaimed_bytes: i64,
    /// Apply-time: the original's file was missing or not the clone's size.
    pub skipped_original_file: u64,
    /// Apply-time: the clone changed between the scan and its transaction.
    pub skipped_changed: u64,
    pub failed: u64,
    pub remaining: u64,
    pub run_id: Option<String>,
    pub quarantine_dir: Option<String>,
    /// Up to 20 candidate clone ids for spot checks.
    pub sample: Vec<String>,
}

pub struct ReclaimOptions {
    pub apply: bool,
    pub confirm_count: Option<u64>,
    pub limit: Option<u32>,
}

/// Scan every legacy clone; with `apply`, reclaim up to `limit` candidates.
pub async fn reclaim(
    pool: &sqlx::SqlitePool,
    root: &Path,
    opts: ReclaimOptions,
) -> Result<ReclaimReport, AppError> {
    refuse_on_backup_mode(pool).await?;

    let facts = load_facts(pool, None).await?;
    let mut report = ReclaimReport {
        dry_run: !opts.apply,
        clones: facts.len() as u64,
        ..Default::default()
    };
    let mut candidates: Vec<&CloneFacts> = Vec::new();
    for f in &facts {
        match classify(f) {
            Verdict::Candidate => {
                report.candidate_memberships += f.memberships as u64;
                report.candidate_bytes += f.clone_size.unwrap_or(0);
                candidates.push(f);
            }
            Verdict::CloneBlobMissing => report.kept_clone_blob_missing += 1,
            Verdict::ServerSideClone => report.kept_server_side_clone += 1,
            Verdict::CloneReferenced => report.kept_clone_referenced += 1,
            Verdict::MixedOriginals => report.kept_mixed_originals += 1,
            Verdict::ForeignGallery => report.kept_foreign_gallery += 1,
            Verdict::OriginalMissing => report.kept_original_missing += 1,
            Verdict::OriginalBlobMissing => report.kept_original_blob_missing += 1,
            Verdict::HashMismatch => report.kept_hash_mismatch += 1,
            Verdict::BadPath => report.kept_bad_path += 1,
        }
    }
    report.candidates = candidates.len() as u64;
    report.sample = candidates
        .iter()
        .take(20)
        .map(|f| f.clone_blob_id.clone())
        .collect();

    tracing::info!(
        apply = opts.apply,
        clones = report.clones,
        candidates = report.candidates,
        candidate_memberships = report.candidate_memberships,
        candidate_bytes = report.candidate_bytes,
        kept_hash_mismatch = report.kept_hash_mismatch,
        kept_original_missing = report.kept_original_missing,
        kept_original_blob_missing = report.kept_original_blob_missing,
        "[SECURE-RECLAIM] scan complete"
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

    let limit = opts
        .limit
        .unwrap_or(DEFAULT_APPLY_LIMIT)
        .clamp(1, MAX_APPLY_LIMIT) as usize;
    let run_id = uuid::Uuid::new_v4().to_string();
    let qdir = format!("{QUARANTINE_DIR}/{run_id}");
    let batch = &candidates[..limit.min(candidates.len())];
    tracing::warn!(
        run_id = %run_id,
        quarantine_dir = %qdir,
        batch = batch.len(),
        "[SECURE-RECLAIM] reclaiming (undo: POST /api/admin/maintenance/secure-clones/undo)"
    );

    for f in batch {
        match reclaim_one(pool, root, &run_id, f).await {
            Ok(Outcome::Reclaimed(n)) => {
                report.reclaimed += 1;
                report.reclaimed_memberships += n;
                report.reclaimed_bytes += f.clone_size.unwrap_or(0);
            }
            Ok(Outcome::OriginalFile) => report.skipped_original_file += 1,
            Ok(Outcome::Changed) => report.skipped_changed += 1,
            Err(e) => {
                report.failed += 1;
                tracing::error!(clone_blob_id = %f.clone_blob_id, run_id = %run_id,
                    "[SECURE-RECLAIM] reclaim failed: {e}");
            }
        }
    }
    report.remaining = (candidates.len() - batch.len()) as u64;
    report.run_id = Some(run_id.clone());
    report.quarantine_dir = Some(qdir);
    tracing::warn!(
        run_id = %run_id,
        reclaimed = report.reclaimed,
        reclaimed_memberships = report.reclaimed_memberships,
        reclaimed_bytes = report.reclaimed_bytes,
        skipped_original_file = report.skipped_original_file,
        skipped_changed = report.skipped_changed,
        failed = report.failed,
        remaining = report.remaining,
        "[SECURE-RECLAIM] run complete"
    );
    Ok(report)
}

enum Outcome {
    Reclaimed(u64),
    OriginalFile,
    Changed,
}

async fn reclaim_one(
    pool: &sqlx::SqlitePool,
    root: &Path,
    run_id: &str,
    f: &CloneFacts,
) -> Result<Outcome, AppError> {
    // `classify` proved these are Some and safe; re-derive rather than unwrap.
    let (Some(clone_rel), Some(orig_rel), Some(original_id), Some(clone_path)) = (
        f.clone_path.as_deref().and_then(safe_relative),
        f.original_path.as_deref().and_then(safe_relative),
        f.original_id.as_deref(),
        f.clone_path.as_deref(),
    ) else {
        return Ok(Outcome::Changed);
    };

    // The original's bytes must be on disk before its only copy-in-waiting
    // leaves. Same size as the clone: equal client_hash says the bytes were
    // equal at upload; this says the file is still the whole of them.
    match tokio::fs::metadata(root.join(&orig_rel)).await {
        Ok(m) if Some(m.len() as i64) == f.clone_size => {}
        Ok(m) => {
            tracing::warn!(clone_blob_id = %f.clone_blob_id, original_len = m.len(),
                clone_size = ?f.clone_size, "[SECURE-RECLAIM] kept: original file size differs");
            return Ok(Outcome::OriginalFile);
        }
        Err(e) => {
            tracing::warn!(clone_blob_id = %f.clone_blob_id, error = %e,
                "[SECURE-RECLAIM] kept: original file not readable");
            return Ok(Outcome::OriginalFile);
        }
    }

    let qrel = format!("{QUARANTINE_DIR}/{run_id}/{clone_path}");
    let now = chrono::Utc::now().to_rfc3339();

    let mut tx = crate::db::begin_write(pool).await?;
    // Re-prove inside the write transaction: nothing about this clone may have
    // changed since the scan.
    let now_facts = sqlx::query_as::<_, CloneFacts>(&facts_sql())
        .bind(&f.clone_blob_id)
        .fetch_optional(&mut *tx)
        .await?;
    let unchanged = matches!(&now_facts, Some(n)
        if classify(n) == Verdict::Candidate
            && n.memberships == f.memberships
            && n.original_id == f.original_id
            && n.clone_hash == f.clone_hash);
    if !unchanged {
        tx.rollback().await?;
        return Ok(Outcome::Changed);
    }

    sqlx::query(&format!(
        "INSERT INTO secure_clone_reclaims \
         (run_id, item_id, clone_blob_id, original_photo_id, old_encrypted_blob_id, \
          old_encrypted_thumb_blob_id, reclaimed_at) \
         SELECT ?1, id, blob_id, original_blob_id, encrypted_blob_id, encrypted_thumb_blob_id, ?2 \
         FROM encrypted_gallery_items WHERE blob_id = ?3 AND storage_mode = '{STORAGE_CLONE}'"
    ))
    .bind(run_id)
    .bind(&now)
    .bind(&f.clone_blob_id)
    .execute(&mut *tx)
    .await?;

    let rewritten = sqlx::query(&format!(
        "UPDATE encrypted_gallery_items \
         SET blob_id = ?1, encrypted_blob_id = NULL, encrypted_thumb_blob_id = NULL, \
             storage_mode = '{STORAGE_MOVED}' \
         WHERE blob_id = ?2 AND storage_mode = '{STORAGE_CLONE}'"
    ))
    .bind(original_id)
    .bind(&f.clone_blob_id)
    .execute(&mut *tx)
    .await?
    .rows_affected();

    sqlx::query(&format!(
        "INSERT INTO quarantined_blobs ({BLOB_COLUMNS}, run_id, quarantine_path, quarantined_at, reason) \
         SELECT {BLOB_COLUMNS}, ?2, ?3, ?4, '{REASON}' FROM blobs WHERE id = ?1"
    ))
    .bind(&f.clone_blob_id)
    .bind(run_id)
    .bind(&qrel)
    .bind(&now)
    .execute(&mut *tx)
    .await?;
    sqlx::query("DELETE FROM blobs WHERE id = ?")
        .bind(&f.clone_blob_id)
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;

    let src = root.join(&clone_rel);
    let dst = root.join(&qrel);
    let moved = async {
        if let Some(parent) = dst.parent() {
            tokio::fs::create_dir_all(parent).await?;
        }
        tokio::fs::rename(&src, &dst).await
    }
    .await;
    match moved {
        Ok(()) => Ok(Outcome::Reclaimed(rewritten)),
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
            // The clone's file was already gone: the rows are still correct —
            // the album now shows the original — and there is nothing to move.
            tracing::warn!(clone_blob_id = %f.clone_blob_id,
                "[SECURE-RECLAIM] clone file already gone; memberships moved");
            Ok(Outcome::Reclaimed(rewritten))
        }
        Err(e) => {
            // The file never left: put the rows back where they were.
            revert_memberships(pool, run_id, &f.clone_blob_id).await?;
            unquarantine_row(pool, &f.clone_blob_id).await?;
            Err(AppError::Internal(format!(
                "move {} -> {}: {e} (rows restored)",
                src.display(),
                dst.display()
            )))
        }
    }
}

/// Put every membership a run rewrote for `clone_blob_id` back, from the log.
/// A membership changed or removed since is left alone and counted.
async fn revert_memberships(
    pool: &sqlx::SqlitePool,
    run_id: &str,
    clone_blob_id: &str,
) -> Result<(u64, u64), AppError> {
    let mut tx = crate::db::begin_write(pool).await?;
    let rows: Vec<(i64, String, String, Option<String>, Option<String>)> = sqlx::query_as(
        "SELECT id, item_id, original_photo_id, old_encrypted_blob_id, old_encrypted_thumb_blob_id \
         FROM secure_clone_reclaims \
         WHERE run_id = ? AND clone_blob_id = ? AND undone_at IS NULL",
    )
    .bind(run_id)
    .bind(clone_blob_id)
    .fetch_all(&mut *tx)
    .await?;
    let now = chrono::Utc::now().to_rfc3339();
    let (mut reverted, mut gone) = (0u64, 0u64);
    for (log_id, item_id, original_id, old_enc, old_thumb) in rows {
        let n = sqlx::query(&format!(
            "UPDATE encrypted_gallery_items \
             SET blob_id = ?1, encrypted_blob_id = ?2, encrypted_thumb_blob_id = ?3, \
                 storage_mode = '{STORAGE_CLONE}' \
             WHERE id = ?4 AND blob_id = ?5 AND storage_mode = '{STORAGE_MOVED}'"
        ))
        .bind(clone_blob_id)
        .bind(&old_enc)
        .bind(&old_thumb)
        .bind(&item_id)
        .bind(&original_id)
        .execute(&mut *tx)
        .await?
        .rows_affected();
        if n == 1 {
            reverted += 1;
        } else {
            gone += 1;
            tracing::warn!(item_id = %item_id, clone_blob_id = %clone_blob_id,
                "[SECURE-RECLAIM] undo: membership changed or removed since; left as is");
        }
        sqlx::query("UPDATE secure_clone_reclaims SET undone_at = ? WHERE id = ?")
            .bind(&now)
            .bind(log_id)
            .execute(&mut *tx)
            .await?;
    }
    tx.commit().await?;
    Ok((reverted, gone))
}

#[derive(Debug, Default, Serialize, PartialEq)]
pub struct UndoReport {
    pub dry_run: bool,
    pub run_id: String,
    pub clones: u64,
    pub bytes: i64,
    pub restored_clones: u64,
    pub reverted_memberships: u64,
    /// Memberships removed or changed after the reclaim — not touched.
    pub memberships_gone: u64,
    /// The clone could not come back (live id / path occupied / purged).
    pub conflicts: u64,
    pub failed: u64,
}

/// Reverse a reclaim run: clone files and rows back, memberships back.
pub async fn undo(
    pool: &sqlx::SqlitePool,
    root: &Path,
    run_id: &str,
    apply: bool,
) -> Result<UndoReport, AppError> {
    let run_id = parse_run_id(run_id)?;
    let rows: Vec<QuarantinedRow> = sqlx::query_as(
        "SELECT id, size_bytes, storage_path, quarantine_path FROM quarantined_blobs \
         WHERE run_id = ? AND reason = ? ORDER BY id",
    )
    .bind(&run_id)
    .bind(REASON)
    .fetch_all(pool)
    .await?;
    let mut report = UndoReport {
        dry_run: !apply,
        run_id: run_id.clone(),
        clones: rows.len() as u64,
        bytes: rows.iter().map(|r| r.size_bytes).sum(),
        ..Default::default()
    };
    if !apply {
        return Ok(report);
    }
    for row in &rows {
        match restore_one(pool, root, &run_id, row).await {
            Ok(true) => match revert_memberships(pool, &run_id, &row.id).await {
                Ok((reverted, gone)) => {
                    report.restored_clones += 1;
                    report.reverted_memberships += reverted;
                    report.memberships_gone += gone;
                }
                Err(e) => {
                    report.failed += 1;
                    tracing::error!(clone_blob_id = %row.id, "[SECURE-RECLAIM] undo rows failed: {e}");
                }
            },
            Ok(false) => report.conflicts += 1,
            Err(e) => {
                report.failed += 1;
                tracing::error!(clone_blob_id = %row.id, "[SECURE-RECLAIM] undo restore failed: {e}");
            }
        }
    }
    tracing::warn!(run_id = %run_id, restored = report.restored_clones,
        reverted = report.reverted_memberships, gone = report.memberships_gone,
        conflicts = report.conflicts, failed = report.failed, "[SECURE-RECLAIM] undo complete");
    Ok(report)
}

/// Purge a reclaim run's quarantined clones — refuses a run that holds
/// anything but secure clones, so this endpoint cannot purge an F1 run by id.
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
            "run {rid} is not a secure-clone reclaim run ({ours} of {total} rows are)"
        )));
    }
    super::orphan_thumbs::purge(pool, root, &rid, apply, confirm_count).await
}

#[cfg(test)]
#[path = "secure_reclaim_tests.rs"]
mod tests;
