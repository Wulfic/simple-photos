//! Photo management endpoints: listing, registration, favorites, and crop.
//!
//! File serving (originals, thumbnails, web previews) with Range/ETag support
//! lives in [`super::serve`].

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::Json;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::audit::{self, AuditEvent};
use crate::auth::middleware::AuthUser;
use crate::error::AppError;
use crate::sanitize;
use crate::state::AppState;

use super::models::*;
use super::utils::{copy_base_name, copy_base_name_sql, normalize_iso_timestamp, utc_now_iso};

// ── Photo Endpoints ───────────────────────────────────────────────────────────

/// Query parameters for `GET /api/photos`.
#[derive(Debug, Deserialize)]
pub struct PhotoListQuery {
    /// Cursor for reverse-chronological pagination (taken_at or created_at).
    pub after: Option<String>,
    /// Maximum items to return (default 100, max 500).
    pub limit: Option<i64>,
    /// Filter by media type: "photo", "video", "gif", "audio".
    pub media_type: Option<String>,
    /// When `true`, return only favorited photos.
    pub favorites_only: Option<bool>,
    /// Filter by photo subtype: "motion", "panorama", "equirectangular", "hdr", "burst".
    pub subtype: Option<String>,
    /// When `true`, collapse burst sequences to show only the representative photo.
    pub collapse_bursts: Option<bool>,
}

/// GET /api/photos
/// List photos in the photos table for the authenticated user.
pub async fn list_photos(
    State(state): State<AppState>,
    auth: AuthUser,
    Query(params): Query<PhotoListQuery>,
) -> Result<Json<PhotoListResponse>, AppError> {
    Ok(Json(
        list_photos_page(&state.read_pool, &auth.user_id, &params).await?,
    ))
}

/// Split a `"<ts>|<filename>|<id>"` photo cursor into its three parts.
///
/// The middle field, `filename`, may itself contain `|`; `ts` is an ISO
/// timestamp and `id` a UUID, so neither does. So take `ts` up to the FIRST
/// `|` and `id` after the LAST, and everything between is the filename. A legacy
/// bare-timestamp cursor (no `|`) yields empty filename/id, which re-serves the
/// whole timestamp group at the boundary — a duplicate, never a skip.
fn parse_photo_cursor(after: &str) -> (String, String, String) {
    match (after.find('|'), after.rfind('|')) {
        (Some(first), Some(last)) if first < last => (
            after[..first].to_string(),
            after[first + 1..last].to_string(),
            after[last + 1..].to_string(),
        ),
        (Some(only), _) => (
            after[..only].to_string(),
            after[only + 1..].to_string(),
            String::new(),
        ),
        (None, _) => (after.to_string(), String::new(), String::new()),
    }
}

/// Fetch one keyset page of the photo listing.
///
/// Split out of the handler so the pagination contract is unit-testable without
/// an HTTP stack. The cursor is composite — `"<ts>|<filename>|<id>"`. The list
/// orders by `COALESCE(taken_at, created_at) DESC`, then base name (O9, see
/// `copy_base_name`), filename and id ASC, but neither
/// timestamp nor filename is unique (a batch import shares a `taken_at`, and two
/// sources can carry the same filename), and the boundary predicate used only
/// the timestamp — so a page cut inside a same-timestamp run dropped every row
/// after the first. `id` is the unique final tiebreak that makes the boundary
/// exact, the same fix `gallery::sync::fetch_page` applied to the encrypted feed.
pub async fn list_photos_page(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    params: &PhotoListQuery,
) -> Result<PhotoListResponse, AppError> {
    let limit = params.limit.unwrap_or(100).min(500);
    let fav_only = params.favorites_only.unwrap_or(false);

    let collapse = params.collapse_bursts.unwrap_or(false);

    // Build dynamic query
    let mut sql = if collapse {
        // When collapsing bursts, use a window function to pick the first photo
        // in each burst group and count the group size.
        String::from(
            "SELECT id, filename, file_path, mime_type, media_type, size_bytes, width, height, \
             duration_secs, taken_at, latitude, longitude, thumb_path, created_at, is_favorite, \
             crop_metadata, camera_model, photo_hash, photo_subtype, burst_id, motion_video_blob_id, \
             burst_count, geo_city, geo_state, geo_country, geo_country_code FROM (\
             SELECT *, \
             CASE WHEN burst_id IS NOT NULL THEN \
               (SELECT COUNT(*) FROM photos p2 WHERE p2.user_id = photos.user_id AND p2.burst_id = photos.burst_id) \
             ELSE NULL END AS burst_count, \
             CASE WHEN burst_id IS NOT NULL THEN \
               ROW_NUMBER() OVER (PARTITION BY burst_id ORDER BY COALESCE(taken_at, created_at) ASC) \
             ELSE 1 END AS rn \
             FROM photos WHERE user_id = ? \
             AND id NOT IN (SELECT blob_id FROM encrypted_gallery_items) \
             AND id NOT IN (SELECT original_blob_id FROM encrypted_gallery_items WHERE original_blob_id IS NOT NULL)",
        )
    } else {
        String::from(
            "SELECT id, filename, file_path, mime_type, media_type, size_bytes, width, height, \
             duration_secs, taken_at, latitude, longitude, thumb_path, created_at, is_favorite, \
             crop_metadata, camera_model, photo_hash, photo_subtype, burst_id, motion_video_blob_id, \
             NULL AS burst_count, geo_city, geo_state, geo_country, geo_country_code \
             FROM photos WHERE user_id = ? \
             AND id NOT IN (SELECT blob_id FROM encrypted_gallery_items) \
             AND id NOT IN (SELECT original_blob_id FROM encrypted_gallery_items WHERE original_blob_id IS NOT NULL)",
        )
    };
    let mut binds: Vec<String> = vec![user_id.to_string()];

    if let Some(ref mt) = params.media_type {
        sql.push_str(" AND media_type = ?");
        binds.push(mt.clone());
    }

    if let Some(ref st) = params.subtype {
        sql.push_str(" AND photo_subtype = ?");
        binds.push(st.clone());
    }

    if fav_only {
        sql.push_str(" AND is_favorite = 1");
    }

    // Within a date tie: base name (O9 — a copy next to its original), then
    // filename, then id. The cursor still carries the filename; its base name
    // is derived from it, so the cursor format is unchanged.
    let base = copy_base_name_sql("filename");
    if let Some(ref after) = params.after {
        // Composite (ts, base, filename, id) keyset boundary for DESC ts / ASC
        // base / ASC filename / ASC id. A bare `ts < ?` dropped every
        // same-timestamp row after the first at a page boundary.
        sql.push_str(&format!(
            " AND (COALESCE(taken_at, created_at) < ? \
             OR (COALESCE(taken_at, created_at) = ? AND {base} > ?) \
             OR (COALESCE(taken_at, created_at) = ? AND {base} = ? AND filename > ?) \
             OR (COALESCE(taken_at, created_at) = ? AND {base} = ? AND filename = ? AND id > ?))"
        ));
        let (ts, fname, id) = parse_photo_cursor(after);
        let fbase = copy_base_name(&fname).to_string();
        binds.extend([ts.clone(), ts.clone(), fbase.clone()]);
        binds.extend([ts.clone(), fbase.clone(), fname.clone()]);
        binds.extend([ts, fbase, fname, id]);
    }

    let order = format!(
        "ORDER BY COALESCE(taken_at, created_at) DESC, {base} ASC, filename ASC, id ASC LIMIT ?"
    );
    if collapse {
        sql.push_str(&format!(") WHERE rn = 1 {order}"));
    } else {
        sql.push(' ');
        sql.push_str(&order);
    }
    binds.push((limit + 1).to_string());

    let mut query = sqlx::query_as::<_, PhotoRecord>(&sql);
    for (i, val) in binds.iter().enumerate() {
        if i == binds.len() - 1 {
            // Last bind is the limit (integer)
            query = query.bind(val.parse::<i64>().unwrap_or(limit + 1));
        } else {
            query = query.bind(val);
        }
    }

    let mut photos = query.fetch_all(pool).await?;

    // Truncate before deriving the cursor: the extra row exists only to detect
    // a next page, and the next-page predicate is strict, so a cursor built from
    // the peeked row skips it permanently. See `gallery::sync::fetch_page`.
    let has_more = photos.len() as i64 > limit;
    photos.truncate(limit as usize);

    let next_cursor = if has_more {
        photos.last().map(|p| {
            let ts = p.taken_at.clone().unwrap_or_else(|| p.created_at.clone());
            format!("{}|{}|{}", ts, p.filename, p.id)
        })
    } else {
        None
    };

    Ok(PhotoListResponse {
        photos,
        next_cursor,
    })
}

/// POST /api/photos/register
/// Register a file on disk as a photo in the database.
/// The file must already exist at the given path within the storage root.
pub async fn register_photo(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<RegisterPhotoRequest>,
) -> Result<(StatusCode, Json<serde_json::Value>), AppError> {
    // Security: ensure file_path is a safe relative path (no traversal, no absolute)
    sanitize::validate_relative_path(&req.file_path)
        .map_err(|reason| AppError::BadRequest(format!("Invalid file_path: {reason}")))?;

    // Lock-free read via ArcSwap.
    let storage_root = (**state.storage_root.load()).clone();
    let full_path = storage_root.join(&req.file_path);

    // Verify the file actually exists
    if !tokio::fs::try_exists(&full_path).await.unwrap_or(false) {
        return Err(AppError::BadRequest(format!(
            "File does not exist: {}",
            req.file_path
        )));
    }

    let photo_id = Uuid::new_v4().to_string();
    let now = utc_now_iso();
    let media_type = req.media_type.unwrap_or_else(|| {
        if req.mime_type.starts_with("video/") {
            "video".to_string()
        } else if req.mime_type.starts_with("audio/") {
            "audio".to_string()
        } else if req.mime_type == "image/gif" {
            "gif".to_string()
        } else {
            "photo".to_string()
        }
    });

    // Compute content-based hash using streaming I/O (64 KB chunks) so large
    // files never need to be buffered entirely in memory.
    let photo_hash = super::utils::compute_photo_hash_streaming(&full_path)
        .await
        .unwrap_or_default();

    // ── Hash-based dedup ────────────────────────────────────────────────────
    // If a photo with the same content hash already exists for this user,
    // return the existing record instead of inserting a duplicate.  This
    // mirrors the upload endpoint's dedup behaviour.
    if !photo_hash.is_empty() {
        let existing: Option<(String, String)> = sqlx::query_as(
            "SELECT id, file_path FROM photos \
             WHERE user_id = ? AND photo_hash = ? LIMIT 1",
        )
        .bind(&auth.user_id)
        .bind(&photo_hash)
        .fetch_optional(&state.read_pool)
        .await?;

        if let Some((eid, _epath)) = existing {
            tracing::info!(
                user_id = %auth.user_id,
                existing_photo_id = %eid,
                photo_hash = %photo_hash,
                "Duplicate registration detected (hash match) — returning existing record"
            );
            return Ok((
                StatusCode::OK,
                Json(serde_json::json!({
                    "photo_id": eid,
                    "photo_hash": photo_hash,
                    "duplicate": true,
                })),
            ));
        }
    }

    // Generate thumbnail path (will be created by a separate endpoint/process)
    let thumb_filename = format!("{photo_id}.thumb.jpg");
    let thumb_rel = format!(".thumbnails/{thumb_filename}");

    sqlx::query(
        "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, size_bytes, \
         width, height, duration_secs, taken_at, latitude, longitude, thumb_path, created_at, photo_hash) \
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
    )
    .bind(&photo_id)
    .bind(&auth.user_id)
    .bind(&req.filename)
    .bind(&req.file_path)
    .bind(&req.mime_type)
    .bind(&media_type)
    .bind(req.size_bytes)
    .bind(req.width.unwrap_or(0))
    .bind(req.height.unwrap_or(0))
    .bind(req.duration_secs)
    .bind(req.taken_at.as_ref().map(|t| normalize_iso_timestamp(t)))
    .bind(req.latitude)
    .bind(req.longitude)
    .bind(&thumb_rel)
    .bind(&now)
    .bind(&photo_hash)
    .execute(&state.pool)
    .await?;

    audit::log(
        &state,
        AuditEvent::PhotoRegister,
        Some(&auth.user_id),
        &headers,
        Some(serde_json::json!({
            "photo_id": photo_id,
            "filename": req.filename,
            "media_type": media_type,
        })),
    )
    .await;

    Ok((
        StatusCode::CREATED,
        Json(serde_json::json!({
            "photo_id": photo_id,
            "thumb_path": thumb_rel,
            "photo_hash": photo_hash,
        })),
    ))
}

/// `(id, encrypted_blob_id, encrypted_thumb_blob_id)` of a photo a
/// `register-encrypted` call turned out to duplicate.
type ExistingEncryptedPhoto = (String, Option<String>, Option<String>);

/// The `200 duplicate` answer of `register-encrypted`, shared by both dedup arms
/// so they cannot drift apart.
///
/// It names the existing photo's **canonical** blobs, not the ones the caller just
/// uploaded. Without them a re-uploading phone (reinstall, second device) records
/// the existing photo id against its own new blob — a blob nothing server-side
/// references, which also slips past the blob-keyed secure filter when that photo
/// is secured. Measured live: 158 secured photos surfaced that way (TODO.md S1).
fn duplicate_register_response(
    (photo_id, blob_id, thumb_id): ExistingEncryptedPhoto,
) -> (StatusCode, Json<serde_json::Value>) {
    (
        StatusCode::OK,
        Json(serde_json::json!({
            "photo_id": photo_id,
            "duplicate": true,
            "encrypted_blob_id": blob_id,
            "encrypted_thumb_blob_id": thumb_id,
        })),
    )
}

/// What [`insert_registered_photo`] did.
#[derive(Debug, PartialEq)]
enum RegisterInsert {
    Created,
    /// Another registration of the same `photo_hash` committed between this
    /// call's dedup check and its insert; this is the row that won.
    LostRace(ExistingEncryptedPhoto),
}

/// Insert the `photos` row for a `register-encrypted` call that passed the
/// dedup checks.
///
/// The checks and this insert are separate statements, so two registrations of
/// one content hash can both pass them. `idx_photos_user_hash` stops the second
/// insert; without the conflict clause the loser surfaced that as a **500**, the
/// phone marked its row FAILED and only a later retry healed it (TODO.md F6).
///
/// The conflict target is that one index, deliberately not `INSERT OR IGNORE`:
/// any other violation (primary key, NOT NULL) is a real bug and must still fail
/// loudly instead of being reported as a duplicate.
async fn insert_registered_photo(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    photo_id: &str,
    media_type: &str,
    now: &str,
    req: &RegisterEncryptedPhotoRequest,
) -> Result<RegisterInsert, AppError> {
    let inserted = sqlx::query(
        "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
         size_bytes, width, height, duration_secs, taken_at, latitude, longitude, \
         thumb_path, created_at, encrypted_blob_id, encrypted_thumb_blob_id, photo_hash, \
         photo_subtype, burst_id, motion_video_blob_id, camera_model) \
         VALUES (?, ?, ?, '', ?, ?, 0, ?, ?, ?, ?, ?, ?, '', ?, ?, ?, ?, ?, ?, ?, ?) \
         ON CONFLICT (user_id, photo_hash) WHERE photo_hash IS NOT NULL DO NOTHING",
    )
    .bind(photo_id)
    .bind(user_id)
    .bind(&req.filename)
    .bind(&req.mime_type)
    .bind(media_type)
    .bind(req.width.unwrap_or(0))
    .bind(req.height.unwrap_or(0))
    .bind(req.duration_secs)
    .bind(req.taken_at.as_ref().map(|t| normalize_iso_timestamp(t)))
    .bind(req.latitude)
    .bind(req.longitude)
    .bind(now)
    .bind(&req.encrypted_blob_id)
    .bind(&req.encrypted_thumb_blob_id)
    .bind(&req.photo_hash)
    .bind(&req.photo_subtype)
    .bind(&req.burst_id)
    .bind(&req.motion_video_blob_id)
    .bind(&req.camera_model)
    .execute(pool)
    .await?;

    if inserted.rows_affected() == 1 {
        return Ok(RegisterInsert::Created);
    }

    // Only the hash index can make the insert a no-op, so the winner exists and
    // is committed. Read it on the WRITE pool: it is the connection that just
    // observed the conflict.
    let winner: Option<ExistingEncryptedPhoto> = sqlx::query_as(
        "SELECT id, encrypted_blob_id, encrypted_thumb_blob_id \
         FROM photos WHERE user_id = ? AND photo_hash = ? LIMIT 1",
    )
    .bind(user_id)
    .bind(&req.photo_hash)
    .fetch_optional(pool)
    .await?;

    match winner {
        Some(winner) => Ok(RegisterInsert::LostRace(winner)),
        None => {
            // Fail closed: a no-op insert with no row to point at is not a
            // duplicate, and answering one would leave the client with no photo.
            tracing::error!(
                user_id = %user_id,
                photo_hash = ?req.photo_hash,
                blob_id = %req.encrypted_blob_id,
                "register-encrypted: insert conflicted on photo_hash but no winner row exists"
            );
            Err(AppError::Internal(
                "register-encrypted: hash conflict with no winning row".into(),
            ))
        }
    }
}

/// POST /api/photos/register-encrypted
/// Create a photos record linked to already-uploaded encrypted blobs.
/// This is called by mobile clients after uploading blobs to bridge the
/// gap between the blobs table and the photos table.
pub async fn register_encrypted_photo(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(mut req): Json<RegisterEncryptedPhotoRequest>,
) -> Result<(StatusCode, Json<serde_json::Value>), AppError> {
    // Verify the blob actually exists and belongs to this user.
    let blob_exists: Option<(String,)> =
        sqlx::query_as("SELECT id FROM blobs WHERE id = ? AND user_id = ?")
            .bind(&req.encrypted_blob_id)
            .bind(&auth.user_id)
            .fetch_optional(&state.read_pool)
            .await?;

    if blob_exists.is_none() {
        return Err(AppError::BadRequest(format!(
            "Blob {} not found or does not belong to user",
            req.encrypted_blob_id
        )));
    }

    // Dedup: if a photo already references this blob, return it.
    let existing: Option<ExistingEncryptedPhoto> = sqlx::query_as(
        "SELECT id, encrypted_blob_id, encrypted_thumb_blob_id \
         FROM photos WHERE user_id = ? AND encrypted_blob_id = ? LIMIT 1",
    )
    .bind(&auth.user_id)
    .bind(&req.encrypted_blob_id)
    .fetch_optional(&state.read_pool)
    .await?;

    if let Some(existing) = existing {
        tracing::info!(
            user_id = %auth.user_id,
            existing_photo_id = %existing.0,
            blob_id = %req.encrypted_blob_id,
            "register-encrypted: photo already exists for this blob"
        );
        return Ok(duplicate_register_response(existing));
    }

    // Content-hash dedup.
    if let Some(ref hash) = req.photo_hash {
        if !hash.is_empty() {
            let existing: Option<ExistingEncryptedPhoto> = sqlx::query_as(
                "SELECT id, encrypted_blob_id, encrypted_thumb_blob_id \
                 FROM photos WHERE user_id = ? AND photo_hash = ? LIMIT 1",
            )
            .bind(&auth.user_id)
            .bind(hash)
            .fetch_optional(&state.read_pool)
            .await?;

            if let Some(existing) = existing {
                // The caller's freshly uploaded blobs are NOT what this photo
                // serves. Logged so an operator can see the orphans a
                // re-uploading client leaves behind (TODO.md F1).
                tracing::info!(
                    user_id = %auth.user_id,
                    existing_photo_id = %existing.0,
                    photo_hash = %hash,
                    uploaded_blob_id = %req.encrypted_blob_id,
                    canonical_blob_id = ?existing.1,
                    "register-encrypted: duplicate hash — returning existing"
                );
                return Ok(duplicate_register_response(existing));
            }
        }
    }

    let photo_id = Uuid::new_v4().to_string();
    let now = utc_now_iso();
    let mut media_type = req.media_type.clone().unwrap_or_else(|| {
        if req.mime_type.starts_with("video/") {
            "video".to_string()
        } else if req.mime_type == "image/gif" {
            "gif".to_string()
        } else {
            "photo".to_string()
        }
    });
    // O1: the client's MIME is extension-derived on the phone, so a GIF saved
    // as `.jpeg` or any animated WebP arrives as `photo`. Read the blob's first
    // bytes and store what the content is.
    let storage_root = (**state.storage_root.load()).clone();
    if let Some((mime, animated)) = super::animated::reclassify_upload(
        &state.pool,
        &storage_root,
        &state.config.auth.jwt_secret,
        &auth.user_id,
        &req.encrypted_blob_id,
        &media_type,
    )
    .await
    {
        media_type = animated.to_string();
        req.mime_type = mime.to_string();
    }

    match insert_registered_photo(
        &state.pool,
        &auth.user_id,
        &photo_id,
        &media_type,
        &now,
        &req,
    )
    .await?
    {
        RegisterInsert::Created => {}
        RegisterInsert::LostRace(winner) => {
            tracing::info!(
                user_id = %auth.user_id,
                existing_photo_id = %winner.0,
                photo_hash = ?req.photo_hash,
                uploaded_blob_id = %req.encrypted_blob_id,
                canonical_blob_id = ?winner.1,
                "register-encrypted: lost a concurrent registration race — returning winner"
            );
            return Ok(duplicate_register_response(winner));
        }
    }

    audit::log(
        &state,
        AuditEvent::PhotoRegister,
        Some(&auth.user_id),
        &headers,
        Some(serde_json::json!({
            "photo_id": photo_id,
            "filename": req.filename,
            "encrypted_blob_id": req.encrypted_blob_id,
        })),
    )
    .await;

    tracing::info!(
        user_id = %auth.user_id,
        photo_id = %photo_id,
        filename = %req.filename,
        blob_id = %req.encrypted_blob_id,
        "register-encrypted: created photos row"
    );

    // Notify the user's other connected clients so their gallery refetches the
    // new photo within seconds instead of at the next periodic sync (item #11).
    state.emit_sync(&auth.user_id, "photo", &photo_id);

    Ok((
        StatusCode::CREATED,
        Json(serde_json::json!({
            "photo_id": photo_id,
        })),
    ))
}

// ── Pre-upload hash lookup ──────────────────────────────────────────────────

/// Longest string accepted as one hash. Real ones are 12 chars; this only stops
/// a client from making the server bind megabytes of junk.
const LOOKUP_HASH_MAX_LEN: usize = 128;

/// Reject a lookup the server should not run. Read-only, so an empty list is
/// simply an empty answer, not an error.
fn validate_lookup_hashes(hashes: &[String]) -> Result<(), AppError> {
    if hashes.len() > LOOKUP_HASHES_MAX {
        return Err(AppError::BadRequest(format!(
            "At most {LOOKUP_HASHES_MAX} hashes per lookup (got {})",
            hashes.len()
        )));
    }
    if let Some(bad) = hashes
        .iter()
        .find(|h| h.is_empty() || h.len() > LOOKUP_HASH_MAX_LEN)
    {
        return Err(AppError::BadRequest(format!(
            "Hash length must be 1..={LOOKUP_HASH_MAX_LEN} (got {})",
            bad.len()
        )));
    }
    Ok(())
}

/// The photos of `user_id` that already hold content with one of `hashes`.
///
/// Keys on `photos.photo_hash` — the value `register-encrypted` dedups on — so a
/// hit is exactly a registration the server would have answered `duplicate`.
/// Only photos with an `encrypted_blob_id` count: a client can adopt only a photo
/// it can download, and a parked/unencrypted one is a miss (it uploads as before).
/// `idx_photos_user_hash` (UNIQUE, `photo_hash IS NOT NULL`) makes a hit unique;
/// Save Copy rows carry no hash and never answer.
pub async fn lookup_hashes_for(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    hashes: &[String],
) -> Result<std::collections::BTreeMap<String, HashMatch>, sqlx::Error> {
    let mut found = std::collections::BTreeMap::new();
    if hashes.is_empty() {
        return Ok(found);
    }
    // One bound JSON array instead of N placeholders.
    let wanted = serde_json::to_string(hashes).map_err(|e| sqlx::Error::Encode(Box::new(e)))?;
    let rows: Vec<(String, String, String, Option<String>)> = sqlx::query_as(
        "SELECT photo_hash, id, encrypted_blob_id, encrypted_thumb_blob_id FROM photos \
         WHERE user_id = ? AND encrypted_blob_id IS NOT NULL \
           AND photo_hash IN (SELECT value FROM json_each(?))",
    )
    .bind(user_id)
    .bind(&wanted)
    .fetch_all(pool)
    .await?;
    for (hash, photo_id, encrypted_blob_id, encrypted_thumb_blob_id) in rows {
        found.insert(
            hash,
            HashMatch {
                photo_id,
                encrypted_blob_id,
                encrypted_thumb_blob_id,
            },
        );
    }
    Ok(found)
}

/// POST /api/photos/lookup-hashes
/// Which of these content hashes does the server already hold for this user?
///
/// A reinstalled phone otherwise re-uploads every photo in full only for the
/// server to discard the media blob and keep an orphan thumbnail (measured on
/// CT132: 298/298 uploads were duplicates). Read-only.
pub async fn lookup_hashes(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<LookupHashesRequest>,
) -> Result<Json<serde_json::Value>, AppError> {
    if let Err(e) = validate_lookup_hashes(&req.hashes) {
        tracing::warn!(
            user_id = %auth.user_id,
            requested = req.hashes.len(),
            "lookup-hashes rejected: {e}"
        );
        return Err(e);
    }
    let matches = lookup_hashes_for(&state.read_pool, &auth.user_id, &req.hashes).await?;
    tracing::info!(
        user_id = %auth.user_id,
        requested = req.hashes.len(),
        matched = matches.len(),
        "lookup-hashes"
    );
    Ok(Json(serde_json::json!({ "matches": matches })))
}

// ── Favorite Toggle ─────────────────────────────────────────────────────────

/// PUT /api/photos/:id/favorite
/// Toggle the is_favorite flag on a photo.
///
/// **Performance:** Uses `RETURNING` (SQLite 3.35+) to get the new value in
/// the same statement, eliminating a second SELECT round-trip.
pub async fn toggle_favorite(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Path(photo_id): Path<String>,
) -> Result<Json<serde_json::Value>, AppError> {
    // Toggle and return new value in a single statement (RETURNING, SQLite 3.35+).
    // Eliminates a second SELECT query that was previously needed to read back
    // the toggled value.
    let new_fav: Option<bool> = sqlx::query_scalar(
        "UPDATE photos SET is_favorite = 1 - is_favorite \
         WHERE id = ? AND user_id = ? \
         RETURNING is_favorite",
    )
    .bind(&photo_id)
    .bind(&auth.user_id)
    .fetch_optional(&state.pool)
    .await?;

    let is_favorite = new_fav.ok_or(AppError::NotFound)?;

    // Favorite count changed — drop the cached summary so the next
    // /photos/summary recomputes immediately instead of waiting out the TTL.
    state.summary_cache.invalidate(&auth.user_id);

    audit::log(
        &state,
        AuditEvent::PhotoFavorite,
        Some(&auth.user_id),
        &headers,
        Some(serde_json::json!({
            "photo_id": photo_id,
            "is_favorite": is_favorite,
        })),
    )
    .await;

    Ok(Json(serde_json::json!({
        "id": photo_id,
        "is_favorite": is_favorite,
    })))
}

// ── Favorite sync (lightweight delta for cross-device sync) ───────────────────

/// Lightweight record returned by the favorite-sync endpoint.
#[derive(Debug, Serialize, sqlx::FromRow)]
pub struct FavSyncRecord {
    pub id: String,
    pub is_favorite: bool,
}

/// GET /api/photos/favorite-sync
///
/// Returns `{id, is_favorite}` for **all** of the user's photos.
/// Android clients poll this during periodic sync so favorites
/// toggled on the web (or another device) are reflected locally.
pub async fn favorite_sync(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<FavSyncRecord>>, AppError> {
    let records =
        sqlx::query_as::<_, FavSyncRecord>("SELECT id, is_favorite FROM photos WHERE user_id = ?")
            .bind(&auth.user_id)
            .fetch_all(&state.read_pool)
            .await?;

    Ok(Json(records))
}

// ── Batch dimension update ────────────────────────────────────────────────────

#[derive(Debug, Deserialize)]
pub struct DimensionUpdate {
    pub photo_id: Option<String>,
    pub blob_id: Option<String>,
    pub width: i64,
    pub height: i64,
}

#[derive(Debug, Deserialize)]
pub struct BatchDimensionUpdateRequest {
    pub updates: Vec<DimensionUpdate>,
}

/// PATCH /api/photos/dimensions
/// Batch-update width/height for photos owned by the authenticated user.
/// Each item can identify the photo by `photo_id` or `blob_id` (encrypted_blob_id).
pub async fn batch_update_dimensions(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<BatchDimensionUpdateRequest>,
) -> Result<Json<serde_json::Value>, AppError> {
    let mut updated = 0u64;
    for item in &req.updates {
        if item.width <= 0 || item.height <= 0 {
            continue;
        }
        let rows = if let Some(ref pid) = item.photo_id {
            sqlx::query("UPDATE photos SET width = ?, height = ? WHERE id = ? AND user_id = ?")
                .bind(item.width)
                .bind(item.height)
                .bind(pid)
                .bind(&auth.user_id)
                .execute(&state.pool)
                .await?
                .rows_affected()
        } else if let Some(ref bid) = item.blob_id {
            sqlx::query(
                "UPDATE photos SET width = ?, height = ? WHERE encrypted_blob_id = ? AND user_id = ?",
            )
            .bind(item.width)
            .bind(item.height)
            .bind(bid)
            .bind(&auth.user_id)
            .execute(&state.pool)
            .await?
            .rows_affected()
        } else {
            0
        };
        updated += rows;
    }

    Ok(Json(serde_json::json!({ "updated": updated })))
}

// ── Burst photo listing ───────────────────────────────────────────────────────

/// GET /api/photos/burst/{burst_id}
/// Returns all photos in a burst sequence, ordered by taken_at ascending.
pub async fn list_burst_photos(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(burst_id): Path<String>,
) -> Result<Json<Vec<PhotoRecord>>, AppError> {
    let photos = sqlx::query_as::<_, PhotoRecord>(
        "SELECT id, filename, file_path, mime_type, media_type, size_bytes, width, height, \
         duration_secs, taken_at, latitude, longitude, thumb_path, created_at, is_favorite, \
         crop_metadata, camera_model, photo_hash, photo_subtype, burst_id, motion_video_blob_id, \
         (SELECT COUNT(*) FROM photos p2 WHERE p2.user_id = photos.user_id AND p2.burst_id = photos.burst_id) AS burst_count, \
         geo_city, geo_state, geo_country, geo_country_code \
         FROM photos WHERE user_id = ? AND burst_id = ? \
         ORDER BY COALESCE(taken_at, created_at) ASC",
    )
    .bind(&auth.user_id)
    .bind(&burst_id)
    .fetch_all(&state.read_pool)
    .await?;

    if photos.is_empty() {
        return Err(AppError::NotFound);
    }

    Ok(Json(photos))
}

/// POST /api/photos/detect-bursts
/// Manually trigger timestamp-based burst detection for the current user.
pub async fn detect_bursts(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<serde_json::Value>, AppError> {
    let groups = crate::photos::burst::detect_bursts_for_user(&state.pool, &auth.user_id)
        .await
        .map_err(|e| AppError::Internal(format!("Burst detection failed: {e}")))?;

    Ok(Json(serde_json::json!({
        "burst_groups_created": groups,
    })))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashSet;
    use std::str::FromStr;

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

    async fn insert(pool: &sqlx::SqlitePool, id: &str, user: &str, filename: &str, taken_at: &str) {
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
             created_at, taken_at) \
             VALUES (?, ?, ?, ?, 'image/jpeg', 'photo', '2026-01-01T00:00:00Z', ?)",
        )
        .bind(id)
        .bind(user)
        .bind(filename)
        .bind(format!("uploads/{id}.jpg"))
        .bind(taken_at)
        .execute(pool)
        .await
        .unwrap();
    }

    fn query(after: Option<&str>, limit: i64) -> PhotoListQuery {
        PhotoListQuery {
            after: after.map(|s| s.to_string()),
            limit: Some(limit),
            media_type: None,
            favorites_only: None,
            subtype: None,
            collapse_bursts: None,
        }
    }

    async fn paginate_all(pool: &sqlx::SqlitePool, user: &str, limit: i64) -> Vec<String> {
        let mut ids = Vec::new();
        let mut cursor: Option<String> = None;
        for _ in 0..100 {
            let page = list_photos_page(pool, user, &query(cursor.as_deref(), limit))
                .await
                .unwrap();
            ids.extend(page.photos.iter().map(|p| p.id.clone()));
            match page.next_cursor {
                Some(c) => cursor = Some(c),
                None => return ids,
            }
        }
        panic!("pagination did not terminate — cursor is not advancing");
    }

    fn assert_round_trip(got: &[String], seeded: &[String]) {
        let got_set: HashSet<&String> = got.iter().collect();
        let want_set: HashSet<&String> = seeded.iter().collect();
        let missing: Vec<_> = want_set.difference(&got_set).collect();
        assert!(
            missing.is_empty(),
            "photos never returned by ANY page: {missing:?}"
        );
        assert_eq!(got.len(), seeded.len(), "expected each photo exactly once");
        assert_eq!(got_set, want_set);
    }

    #[test]
    fn parses_photo_cursors_including_pipes_in_filename() {
        assert_eq!(
            parse_photo_cursor("2026-01-01T00:00:00Z|IMG_1.jpg|abc"),
            (
                "2026-01-01T00:00:00Z".into(),
                "IMG_1.jpg".into(),
                "abc".into()
            )
        );
        // A filename containing '|' stays intact: ts up to first, id after last.
        assert_eq!(
            parse_photo_cursor("2026-01-01T00:00:00Z|od|d|name.jpg|abc"),
            (
                "2026-01-01T00:00:00Z".into(),
                "od|d|name.jpg".into(),
                "abc".into()
            )
        );
        // Legacy bare-timestamp cursor.
        assert_eq!(
            parse_photo_cursor("2026-01-01T00:00:00Z"),
            ("2026-01-01T00:00:00Z".into(), String::new(), String::new())
        );
    }

    #[tokio::test]
    async fn distinct_timestamps_round_trip() {
        let pool = test_pool().await;
        let mut seeded = Vec::new();
        for i in 0..7 {
            let id = format!("d{i:02}");
            insert(
                &pool,
                &id,
                "u1",
                &format!("IMG_{i}.jpg"),
                &format!("2026-01-{:02}T00:00:00Z", i + 1),
            )
            .await;
            seeded.push(id);
        }
        for limit in [1, 2, 3, 7] {
            assert_round_trip(&paginate_all(&pool, "u1", limit).await, &seeded);
        }
    }

    /// The bug: a batch import shares one `taken_at`. The list orders by
    /// `filename` within that group, but the boundary predicate used only the
    /// timestamp, so a page cut inside the group asked `ts < ?` next and skipped
    /// every remaining member. Verified RED against the pre-fix bare-ts cursor:
    /// `limit=1` returned a single photo of the five.
    #[tokio::test]
    async fn rows_sharing_a_timestamp_survive_a_page_boundary() {
        let pool = test_pool().await;
        let mut seeded = Vec::new();
        for i in 0..5 {
            let id = format!("t{i:02}");
            // Distinct filenames, identical taken_at — ordering falls to filename.
            insert(
                &pool,
                &id,
                "u1",
                &format!("IMG_{i}.jpg"),
                "2026-02-01T00:00:00Z",
            )
            .await;
            seeded.push(id);
        }
        for limit in [1, 2, 3, 4, 5] {
            assert_round_trip(&paginate_all(&pool, "u1", limit).await, &seeded);
        }
    }

    /// Worst case: same timestamp AND same filename (two sources of "IMG_1.jpg").
    /// Only the `id` tiebreak makes this boundary exact.
    #[tokio::test]
    async fn rows_sharing_timestamp_and_filename_survive_a_page_boundary() {
        let pool = test_pool().await;
        let mut seeded = Vec::new();
        for i in 0..4 {
            let id = format!("s{i:02}");
            insert(&pool, &id, "u1", "IMG_1.jpg", "2026-02-01T00:00:00Z").await;
            seeded.push(id);
        }
        for limit in [1, 2, 3, 4] {
            assert_round_trip(&paginate_all(&pool, "u1", limit).await, &seeded);
        }
    }

    #[tokio::test]
    async fn pagination_is_scoped_to_the_user() {
        let pool = test_pool().await;
        insert(&pool, "mine-1", "u1", "a.jpg", "2026-03-01T00:00:00Z").await;
        insert(&pool, "mine-2", "u1", "b.jpg", "2026-03-01T00:00:00Z").await;
        insert(&pool, "theirs", "u2", "c.jpg", "2026-03-01T00:00:00Z").await;
        assert_round_trip(
            &paginate_all(&pool, "u1", 1).await,
            &["mine-1".to_string(), "mine-2".to_string()],
        );
    }

    // ── lookup-hashes (TODO.md F2a) ─────────────────────────────────────────

    /// A photo as `register-encrypted` leaves it. `blob = None` is a photo the
    /// server holds but has not encrypted yet (parked / pre-migration).
    async fn insert_hashed(
        pool: &sqlx::SqlitePool,
        id: &str,
        user: &str,
        hash: &str,
        blob: Option<&str>,
        created_at: &str,
    ) {
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
             created_at, photo_hash, encrypted_blob_id, encrypted_thumb_blob_id) \
             VALUES (?, ?, 'IMG.jpg', '', 'image/jpeg', 'photo', ?, ?, ?, ?)",
        )
        .bind(id)
        .bind(user)
        .bind(created_at)
        .bind(hash)
        .bind(blob)
        .bind(blob.map(|b| format!("{b}-thumb")))
        .execute(pool)
        .await
        .unwrap();
    }

    fn hashes(list: &[&str]) -> Vec<String> {
        list.iter().map(|s| s.to_string()).collect()
    }

    #[tokio::test]
    async fn lookup_names_the_photo_and_its_blobs_for_a_hit_and_omits_a_miss() {
        let pool = test_pool().await;
        insert_hashed(
            &pool,
            "p1",
            "u1",
            "aaaaaaaaaaaa",
            Some("b1"),
            "2026-01-01T00:00:00Z",
        )
        .await;

        let got = lookup_hashes_for(&pool, "u1", &hashes(&["aaaaaaaaaaaa", "bbbbbbbbbbbb"]))
            .await
            .unwrap();

        assert_eq!(got.len(), 1, "the miss must not appear at all: {got:?}");
        assert_eq!(
            got["aaaaaaaaaaaa"],
            HashMatch {
                photo_id: "p1".into(),
                encrypted_blob_id: "b1".into(),
                encrypted_thumb_blob_id: Some("b1-thumb".into()),
            }
        );
    }

    #[tokio::test]
    async fn lookup_never_answers_with_another_users_photo() {
        let pool = test_pool().await;
        insert_hashed(
            &pool,
            "theirs",
            "u2",
            "aaaaaaaaaaaa",
            Some("b2"),
            "2026-01-01T00:00:00Z",
        )
        .await;

        let got = lookup_hashes_for(&pool, "u1", &hashes(&["aaaaaaaaaaaa"]))
            .await
            .unwrap();

        assert!(got.is_empty(), "u2's photo leaked to u1: {got:?}");
    }

    /// Adopting a photo with no encrypted blob would leave the phone a row it
    /// can never download — it must upload instead.
    #[tokio::test]
    async fn lookup_treats_a_photo_without_an_encrypted_blob_as_a_miss() {
        let pool = test_pool().await;
        insert_hashed(
            &pool,
            "parked",
            "u1",
            "aaaaaaaaaaaa",
            None,
            "2026-01-01T00:00:00Z",
        )
        .await;

        let got = lookup_hashes_for(&pool, "u1", &hashes(&["aaaaaaaaaaaa"]))
            .await
            .unwrap();

        assert!(got.is_empty(), "{got:?}");
    }

    /// The lookup answers one photo per hash with no tiebreak because the schema
    /// allows only one. If that index is ever dropped, this fails before the
    /// lookup silently starts answering an arbitrary photo.
    #[tokio::test]
    async fn one_photo_per_user_and_hash_is_a_schema_invariant() {
        let pool = test_pool().await;
        insert_hashed(
            &pool,
            "orig",
            "u1",
            "aaaaaaaaaaaa",
            Some("b1"),
            "2026-01-01T00:00:00Z",
        )
        .await;

        let second = sqlx::query(
            "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
             created_at, photo_hash) VALUES ('dup', 'u1', 'x.jpg', '', 'image/jpeg', 'photo', \
             '2026-01-02T00:00:00Z', 'aaaaaaaaaaaa')",
        )
        .execute(&pool)
        .await;

        assert!(
            second.is_err(),
            "a second photo with the same hash was admitted"
        );
    }

    #[tokio::test]
    async fn lookup_of_no_hashes_is_an_empty_answer() {
        let pool = test_pool().await;
        assert!(lookup_hashes_for(&pool, "u1", &[])
            .await
            .unwrap()
            .is_empty());
        assert!(validate_lookup_hashes(&[]).is_ok());
    }

    #[test]
    fn lookup_rejects_more_than_the_batch_limit() {
        let at_limit = vec!["aaaaaaaaaaaa".to_string(); LOOKUP_HASHES_MAX];
        assert!(validate_lookup_hashes(&at_limit).is_ok());

        let over = vec!["aaaaaaaaaaaa".to_string(); LOOKUP_HASHES_MAX + 1];
        assert!(matches!(
            validate_lookup_hashes(&over),
            Err(AppError::BadRequest(_))
        ));
    }

    #[test]
    fn lookup_rejects_an_empty_or_oversized_hash() {
        assert!(matches!(
            validate_lookup_hashes(&hashes(&["aaaaaaaaaaaa", ""])),
            Err(AppError::BadRequest(_))
        ));
        let huge = "a".repeat(LOOKUP_HASH_MAX_LEN + 1);
        assert!(matches!(
            validate_lookup_hashes(&[huge]),
            Err(AppError::BadRequest(_))
        ));
    }

    // ── register-encrypted insert race (TODO.md F6) ─────────────────────────

    fn register_req(blob: &str, hash: Option<&str>) -> RegisterEncryptedPhotoRequest {
        serde_json::from_value(serde_json::json!({
            "filename": "IMG_0001.jpg",
            "mime_type": "image/jpeg",
            "encrypted_blob_id": blob,
            "encrypted_thumb_blob_id": format!("{blob}-thumb"),
            "photo_hash": hash,
        }))
        .unwrap()
    }

    async fn insert_reg(
        pool: &sqlx::SqlitePool,
        user: &str,
        photo_id: &str,
        req: &RegisterEncryptedPhotoRequest,
    ) -> Result<RegisterInsert, AppError> {
        insert_registered_photo(pool, user, photo_id, "photo", "2026-11-25T00:00:00Z", req).await
    }

    async fn photo_ids_with_hash(pool: &sqlx::SqlitePool, hash: &str) -> Vec<String> {
        sqlx::query_scalar("SELECT id FROM photos WHERE photo_hash = ? ORDER BY id")
            .bind(hash)
            .fetch_all(pool)
            .await
            .unwrap()
    }

    #[tokio::test]
    async fn register_insert_creates_the_row_for_a_new_hash() {
        let pool = test_pool().await;
        let got = insert_reg(&pool, "u1", "p1", &register_req("b1", Some("aaaaaaaaaaaa")))
            .await
            .unwrap();
        assert_eq!(got, RegisterInsert::Created);
        assert_eq!(photo_ids_with_hash(&pool, "aaaaaaaaaaaa").await, ["p1"]);
    }

    /// The race itself: the winner commits after the loser's dedup check, so
    /// the loser reaches the insert. It must be told about the winner, not 500.
    #[tokio::test]
    async fn register_insert_that_loses_the_race_answers_the_winner() {
        let pool = test_pool().await;
        insert_hashed(
            &pool,
            "winner",
            "u1",
            "aaaaaaaaaaaa",
            Some("wb"),
            "2026-01-01T00:00:00Z",
        )
        .await;

        let got = insert_reg(
            &pool,
            "u1",
            "loser",
            &register_req("lb", Some("aaaaaaaaaaaa")),
        )
        .await
        .unwrap();

        assert_eq!(
            got,
            RegisterInsert::LostRace(("winner".into(), Some("wb".into()), Some("wb-thumb".into())))
        );
        assert_eq!(photo_ids_with_hash(&pool, "aaaaaaaaaaaa").await, ["winner"]);
    }

    #[tokio::test]
    async fn register_insert_does_not_treat_another_users_hash_as_a_winner() {
        let pool = test_pool().await;
        insert_hashed(
            &pool,
            "theirs",
            "u2",
            "aaaaaaaaaaaa",
            Some("tb"),
            "2026-01-01T00:00:00Z",
        )
        .await;
        let got = insert_reg(
            &pool,
            "u1",
            "mine",
            &register_req("mb", Some("aaaaaaaaaaaa")),
        )
        .await
        .unwrap();
        assert_eq!(got, RegisterInsert::Created);
        assert_eq!(
            photo_ids_with_hash(&pool, "aaaaaaaaaaaa").await,
            ["mine", "theirs"]
        );
    }

    /// Save Copy rows carry no hash; the partial index exempts them, and so
    /// must the conflict clause.
    #[tokio::test]
    async fn register_insert_admits_any_number_of_hashless_rows() {
        let pool = test_pool().await;
        for (id, blob) in [("c1", "b1"), ("c2", "b2")] {
            let got = insert_reg(&pool, "u1", id, &register_req(blob, None))
                .await
                .unwrap();
            assert_eq!(got, RegisterInsert::Created);
        }
    }

    /// The clause names only the hash index: a different violation is a bug
    /// and must still fail, not be reported as a duplicate.
    #[tokio::test]
    async fn register_insert_still_fails_on_a_primary_key_collision() {
        let pool = test_pool().await;
        insert_reg(&pool, "u1", "p1", &register_req("b1", Some("aaaaaaaaaaaa")))
            .await
            .unwrap();
        let got = insert_reg(&pool, "u1", "p1", &register_req("b2", Some("bbbbbbbbbbbb"))).await;
        assert!(matches!(got, Err(AppError::Sqlx(_))), "got {got:?}");
    }

    /// O9: a Save Copy keeps its original's date, so it ties with it — and a
    /// third photo taken in the same second used to land between them
    /// (`Copy of …` sorts under C). The tie-break is the base name, so the pair
    /// are neighbours on one page AND across page boundaries.
    #[tokio::test]
    async fn a_copy_sorts_next_to_its_original_within_a_date_tie() {
        let pool = test_pool().await;
        let t = "2019-02-04T23:58:06.000Z";
        insert(&pool, "orig", "u1", "m_shot.jpg", t).await;
        insert(&pool, "between", "u1", "f_other.jpg", t).await;
        insert(&pool, "copy", "u1", "Copy of m_shot.jpg", t).await;
        insert(&pool, "later", "u1", "a.jpg", "2020-01-01T00:00:00.000Z").await;

        let want = vec!["later", "between", "copy", "orig"];
        let one_page: Vec<String> = list_photos_page(&pool, "u1", &query(None, 50))
            .await
            .unwrap()
            .photos
            .into_iter()
            .map(|p| p.id)
            .collect();
        assert_eq!(one_page, want);
        for limit in [1, 2, 3] {
            assert_eq!(
                paginate_all(&pool, "u1", limit).await,
                want,
                "limit {limit}"
            );
        }
    }

    #[test]
    fn copy_base_name_strips_exactly_one_prefix() {
        use crate::photos::utils::copy_base_name;
        assert_eq!(copy_base_name("Copy of IMG_1.jpg"), "IMG_1.jpg");
        assert_eq!(copy_base_name("IMG_1.jpg"), "IMG_1.jpg");
        assert_eq!(
            copy_base_name("copy of IMG_1.jpg"),
            "copy of IMG_1.jpg",
            "case-sensitive"
        );
        assert_eq!(copy_base_name("Copy of Copy of x"), "Copy of x");
        assert_eq!(copy_base_name(""), "");
    }

    /// The SQL twin agrees with [`copy_base_name`] — the keyset cursor binds the
    /// Rust value against the SQL expression, so a disagreement skips rows.
    #[tokio::test]
    async fn copy_base_name_sql_matches_the_rust_rule() {
        use crate::photos::utils::{copy_base_name, copy_base_name_sql};
        let pool = test_pool().await;
        for name in [
            "Copy of IMG_1.jpg",
            "IMG_1.jpg",
            "copy of x",
            "Copy of ",
            "Copy o",
            "",
            "Copy of Ünï.jpg",
        ] {
            let got: String = sqlx::query_scalar(&format!("SELECT {}", copy_base_name_sql("?1")))
                .bind(name)
                .fetch_one(&pool)
                .await
                .unwrap();
            assert_eq!(got, copy_base_name(name), "for {name:?}");
        }
    }
}
