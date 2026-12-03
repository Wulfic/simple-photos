//! `POST /api/photos/held` — which of these photos does the server PROVABLY hold?
//!
//! The Android "Free up space" button (TODO §4h V6) deletes phone originals.
//! Before this endpoint it decided "backed up" from the `encrypted-sync` feed,
//! which (a) excludes secured photos, so they could never be freed, and (b) is
//! a database listing — it never checked that the bytes were on disk.
//!
//! A hash is **held** only when every link in the chain is present:
//! 1. a `photos` row of this user carries `photo_hash = hash` and an
//!    `encrypted_blob_id` (trashed photos have no `photos` row ⇒ never held);
//! 2. that blob row exists and belongs to the same user;
//! 3. the blob file exists under the storage root and its size on disk equals
//!    `blobs.size_bytes` (a truncated or missing file is not a backup).
//!
//! Secured photos count (owner, 2026-12-02): their bytes are on the server, the
//! secure gallery only hides them. `secured` is reported so the client can say
//! how many of the files it is about to delete are in the Secure Gallery.
//!
//! Read-only. Anything the check cannot prove is simply absent from the answer —
//! the caller treats absence as "do not delete". Storage offline ⇒ 503, so an
//! unmounted disk can never read as "nothing missing".

use std::collections::BTreeMap;
use std::path::Path;

use axum::extract::State;
use axum::Json;
use serde::{Deserialize, Serialize};

use crate::auth::middleware::AuthUser;
use crate::error::AppError;
use crate::photos::models::LOOKUP_HASHES_MAX;
use crate::state::AppState;

/// Longest string accepted as one hash (real ones are 12 hex chars).
const HELD_HASH_MAX_LEN: usize = 128;

#[derive(Debug, Deserialize)]
pub struct HeldRequest {
    /// `photo_hash` values (sha256(original)[..6] as 12 hex chars).
    pub hashes: Vec<String>,
}

/// One photo whose bytes are verified on the server's disk.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct HeldPhoto {
    pub photo_id: String,
    pub encrypted_blob_id: String,
    /// On-disk size of the encrypted blob (equals `blobs.size_bytes`).
    pub size_bytes: i64,
    /// The photo is in one of this user's secure galleries.
    pub secured: bool,
}

#[derive(Debug, Serialize)]
pub struct HeldResponse {
    /// hash → held photo. A requested hash missing here is NOT held.
    pub held: BTreeMap<String, HeldPhoto>,
}

fn validate(hashes: &[String]) -> Result<(), AppError> {
    if hashes.len() > LOOKUP_HASHES_MAX {
        return Err(AppError::BadRequest(format!(
            "At most {LOOKUP_HASHES_MAX} hashes per request (got {})",
            hashes.len()
        )));
    }
    if let Some(bad) = hashes
        .iter()
        .find(|h| h.is_empty() || h.len() > HELD_HASH_MAX_LEN)
    {
        return Err(AppError::BadRequest(format!(
            "Hash length must be 1..={HELD_HASH_MAX_LEN} (got {})",
            bad.len()
        )));
    }
    Ok(())
}

/// A DB candidate before its file has been checked.
#[derive(Debug, sqlx::FromRow)]
struct Candidate {
    photo_hash: String,
    photo_id: String,
    encrypted_blob_id: String,
    size_bytes: i64,
    storage_path: String,
    secured: bool,
}

/// Why a DB candidate failed the on-disk check — logged, never returned.
#[derive(Debug, PartialEq)]
enum FileCheck {
    Ok,
    Missing,
    SizeMismatch { on_disk: u64 },
    Unreadable(String),
}

async fn check_file(root: &Path, storage_path: &str, expected: i64) -> FileCheck {
    if storage_path.is_empty() {
        return FileCheck::Missing;
    }
    match tokio::fs::metadata(root.join(storage_path)).await {
        Ok(meta) if !meta.is_file() => FileCheck::Missing,
        Ok(meta) if expected >= 0 && meta.len() == expected as u64 => FileCheck::Ok,
        Ok(meta) => FileCheck::SizeMismatch {
            on_disk: meta.len(),
        },
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => FileCheck::Missing,
        Err(e) => FileCheck::Unreadable(e.to_string()),
    }
}

/// The held subset of `hashes` for `user_id`, with every file stat'ed under `root`.
pub async fn held_for(
    pool: &sqlx::SqlitePool,
    root: &Path,
    user_id: &str,
    hashes: &[String],
) -> Result<BTreeMap<String, HeldPhoto>, AppError> {
    let mut held = BTreeMap::new();
    if hashes.is_empty() {
        return Ok(held);
    }
    let wanted = serde_json::to_string(hashes)
        .map_err(|e| AppError::Internal(format!("encode hashes: {e}")))?;
    // `b.user_id = p.user_id` — a photos row pointing at another user's blob is
    // not this user's backup. `secured` mirrors list_secure_blob_ids: a moved
    // item names the photo in blob_id, a legacy clone in original_blob_id.
    let candidates: Vec<Candidate> = sqlx::query_as(
        "SELECT p.photo_hash AS photo_hash, p.id AS photo_id, \
                p.encrypted_blob_id AS encrypted_blob_id, \
                b.size_bytes AS size_bytes, b.storage_path AS storage_path, \
                EXISTS (SELECT 1 FROM encrypted_gallery_items gi \
                        JOIN encrypted_galleries g ON g.id = gi.gallery_id \
                        WHERE g.user_id = p.user_id \
                          AND (gi.blob_id = p.id OR gi.original_blob_id = p.id)) AS secured \
         FROM photos p \
         JOIN blobs b ON b.id = p.encrypted_blob_id AND b.user_id = p.user_id \
         WHERE p.user_id = ? AND p.encrypted_blob_id IS NOT NULL \
           AND p.photo_hash IN (SELECT value FROM json_each(?))",
    )
    .bind(user_id)
    .bind(&wanted)
    .fetch_all(pool)
    .await?;

    for c in candidates {
        match check_file(root, &c.storage_path, c.size_bytes).await {
            FileCheck::Ok => {
                held.insert(
                    c.photo_hash,
                    HeldPhoto {
                        photo_id: c.photo_id,
                        encrypted_blob_id: c.encrypted_blob_id,
                        size_bytes: c.size_bytes,
                        secured: c.secured,
                    },
                );
            }
            bad => {
                // Not a client error: the server has lost (or never finished)
                // bytes it believes it holds. Loud, so it gets looked at.
                tracing::error!(
                    user_id = %user_id,
                    photo_id = %c.photo_id,
                    blob_id = %c.encrypted_blob_id,
                    storage_path = %c.storage_path,
                    expected_size = c.size_bytes,
                    check = ?bad,
                    "held: photo's blob file failed the on-disk check — reported NOT held"
                );
            }
        }
    }
    Ok(held)
}

/// POST /api/photos/held
pub async fn held(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<HeldRequest>,
) -> Result<Json<HeldResponse>, AppError> {
    if let Err(e) = validate(&req.hashes) {
        tracing::warn!(
            user_id = %auth.user_id,
            requested = req.hashes.len(),
            "held rejected: {e}"
        );
        return Err(e);
    }
    if !state.is_storage_available() {
        tracing::warn!(user_id = %auth.user_id, "held refused: storage unavailable");
        return Err(AppError::StorageUnavailable);
    }
    let root = (**state.storage_root.load()).clone();
    let held = held_for(&state.read_pool, &root, &auth.user_id, &req.hashes)
        .await
        .map_err(|e| {
            tracing::error!(user_id = %auth.user_id, error = ?e, "held lookup failed");
            e
        })?;
    tracing::info!(
        user_id = %auth.user_id,
        requested = req.hashes.len(),
        held = held.len(),
        secured = held.values().filter(|h| h.secured).count(),
        "held"
    );
    Ok(Json(HeldResponse { held }))
}

#[cfg(test)]
#[path = "held_tests.rs"]
mod tests;
