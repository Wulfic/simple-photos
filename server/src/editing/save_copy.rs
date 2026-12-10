//! Rendered save-copy â€” the "Save As Copy" action in the editing engine.
//!
//! Two entry points share one render + persist pipeline:
//!
//! - `POST /api/photos/:id/duplicate` â€” a regular photo's copy, filed in the
//!   main library.
//! - `POST /api/galleries/secure/:id/items/:item_id/duplicate` (V5) â€” a secured
//!   photo's copy, filed in the Secure Gallery and every secure album holding
//!   the original, never the main library.
//!
//! When `crop_metadata` is provided, edits are baked into the new file via
//! **ffmpeg** (video/audio/GIF) or the **image crate** (photos), producing a new
//! `photos` row with `crop_metadata = NULL`. Without it the original file is
//! copied verbatim so the duplicate is still a fully independent file.

use std::path::{Path as StdPath, PathBuf};

use axum::extract::{Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::Json;
use chrono::Utc;
use serde::Deserialize;
use sha2::{Digest, Sha256};
use uuid::Uuid;

use crate::auth::middleware::AuthUser;
use crate::blobs::storage;
use crate::crypto;
use crate::error::AppError;
use crate::gallery::secure_library;
use crate::photos::metadata::extract_media_metadata_async;
use crate::photos::models::Photo;
use crate::photos::thumbnail::{generate_thumbnail_file, probe_duration};
use crate::photos::utils::COPY_PREFIX;
use crate::state::AppState;

use super::models::{validate_crop_json, CropMeta};

/// Request body for both duplicate endpoints.
///
/// When `crop_metadata` is provided the edits are baked into a new rendered
/// file; the copy's `crop_metadata` will be `NULL`.
#[derive(Debug, Deserialize)]
pub struct DuplicatePhotoRequest {
    pub crop_metadata: Option<String>,
}

/// Plaintext files a save-copy writes â€” the decrypted source, the rendered
/// copy, its thumbnail â€” removed on **every** exit, error paths included.
///
/// The old handler deleted them only on its success path, so a failed render,
/// probe or encrypt left the decrypted original in the temp dir and the rendered
/// copy in `uploads/` indefinitely. For a secured photo that is the whole album
/// defeated by one ffmpeg error. A path the caller decides to keep (the
/// unencrypted fallback's final file) is released with [`PlaintextFiles::keep`].
#[derive(Default)]
struct PlaintextFiles {
    paths: Vec<PathBuf>,
}

impl PlaintextFiles {
    fn track(&mut self, path: PathBuf) {
        self.paths.push(path);
    }

    fn keep(&mut self, path: &StdPath) {
        self.paths.retain(|p| p != path);
    }
}

impl Drop for PlaintextFiles {
    fn drop(&mut self) {
        for p in &self.paths {
            match std::fs::remove_file(p) {
                Ok(()) => tracing::debug!("[editing/save_copy] removed plaintext {}", p.display()),
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(e) => tracing::warn!(
                    "[editing/save_copy] could not remove plaintext {}: {e} â€” delete it by hand",
                    p.display()
                ),
            }
        }
    }
}

/// The rendered copy on disk, before it is encrypted and recorded.
struct RenderedCopy {
    new_id: String,
    filename: String,
    copy_abs: PathBuf,
    copy_rel: String,
    thumb_abs: PathBuf,
    thumb_rel: Option<String>,
    width: i64,
    height: i64,
    duration: Option<f64>,
    size_bytes: i64,
}

/// The copy's encrypted blobs and, for a secure copy, its memberships.
struct StoredCopy {
    blob_id: String,
    thumb_blob_id: Option<String>,
    /// `(gallery_id, item_id)` per secure membership; empty for a regular copy.
    memberships: Vec<(String, String)>,
}

/// Owner-scoped fetch of the photo a copy renders from.
async fn load_photo(
    state: &AppState,
    user_id: &str,
    photo_id: &str,
) -> Result<Option<Photo>, AppError> {
    Ok(sqlx::query_as(
        "SELECT id, user_id, filename, file_path, mime_type, media_type, size_bytes, \
         width, height, duration_secs, taken_at, latitude, longitude, thumb_path, \
         created_at, encrypted_blob_id, encrypted_thumb_blob_id, is_favorite, \
         crop_metadata, camera_model, photo_hash, photo_subtype, burst_id, motion_video_blob_id \
         FROM photos WHERE id = ? AND user_id = ?",
    )
    .bind(photo_id)
    .bind(user_id)
    .fetch_optional(&state.pool)
    .await?)
}

/// Validate and parse the request's `crop_metadata`.
fn parse_copy_meta(raw: Option<&str>) -> Result<Option<CropMeta>, AppError> {
    if let Some(raw_crop) = raw {
        tracing::info!(
            "[editing/save_copy] Raw crop_metadata from client: {}",
            raw_crop
        );
    }
    let meta_json: Option<String> = raw.map(|m| validate_crop_json(m, 2048)).transpose()?;
    let meta: Option<CropMeta> = meta_json.as_deref().and_then(CropMeta::from_json);
    if let Some(ref m) = meta {
        tracing::info!(
            "[editing/save_copy] Parsed CropMeta: crop=({:.4},{:.4},{:.4},{:.4}), \
             rotate={}Â°, brightness={:.1}, trim=({:.2},{:.2}), \
             has_crop={}, has_rotation={}, swaps_dims={}",
            m.x.unwrap_or(0.0),
            m.y.unwrap_or(0.0),
            m.width.unwrap_or(1.0),
            m.height.unwrap_or(1.0),
            m.rotation_degrees(),
            m.brightness.unwrap_or(0.0),
            m.trim_start.unwrap_or(0.0),
            m.trim_end.unwrap_or(0.0),
            m.has_crop(),
            m.has_rotation(),
            m.rotation_swaps_dimensions(),
        );
    }
    Ok(meta)
}

/// POST /api/photos/:id/duplicate â€” render a fully independent copy.
///
/// When `crop_metadata` is supplied, edits are applied via ffmpeg (video/audio)
/// or the image crate (images) and baked into a new file.  The resulting
/// `photos` row has its own blobs, correct dimensions, and
/// `crop_metadata = NULL`.
///
/// When no crop_metadata is given, the original file is copied verbatim.
pub async fn duplicate_photo(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(photo_id): Path<String>,
    Json(req): Json<DuplicatePhotoRequest>,
) -> Result<(StatusCode, Json<serde_json::Value>), AppError> {
    let original = load_photo(&state, &auth.user_id, &photo_id)
        .await?
        .ok_or(AppError::NotFound)?;
    tracing::info!(
        "[editing/save_copy] Starting duplicate for photo_id={}, user={}, \
         original={}Ã—{}, media_type={}, mime={}, has_crop_metadata={}",
        photo_id,
        auth.user_id,
        original.width,
        original.height,
        original.media_type,
        original.mime_type,
        req.crop_metadata.is_some(),
    );
    let meta = parse_copy_meta(req.crop_metadata.as_deref())?;

    let mut files = PlaintextFiles::default();
    let copy = render_copy(&state, &auth.user_id, &original, meta.as_ref(), &mut files).await?;

    // â”€â”€ Try to encrypt the copy inline (so no unencrypted file persists) â”€
    let enc_key = crypto::load_wrapped_key(&state.pool, &state.config.auth.jwt_secret)
        .await
        .ok()
        .flatten();

    let (enc_blob_id, enc_thumb_blob_id) = if let Some(key) = enc_key {
        let stored =
            encrypt_and_store_copy(&state, &auth.user_id, &original, key, &copy, &[]).await?;
        (Some(stored.blob_id), stored.thumb_blob_id)
    } else {
        // No encryption key â€” fall back to unencrypted storage
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
             size_bytes, width, height, duration_secs, taken_at, latitude, longitude, \
             thumb_path, created_at, encrypted_blob_id, encrypted_thumb_blob_id, \
             is_favorite, crop_metadata, camera_model, photo_hash) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL, 0, NULL, ?, NULL)",
        )
        .bind(&copy.new_id)
        .bind(&auth.user_id)
        .bind(&copy.filename)
        .bind(&copy.copy_rel)
        .bind(&original.mime_type)
        .bind(&original.media_type)
        .bind(copy.size_bytes)
        .bind(copy.width)
        .bind(copy.height)
        .bind(copy.duration.or(original.duration_secs))
        .bind(&original.taken_at)
        .bind(original.latitude)
        .bind(original.longitude)
        .bind(&copy.thumb_rel)
        .bind(&original.created_at)
        .bind(&original.camera_model)
        .execute(&state.pool)
        .await?;
        // These ARE the copy now â€” the guard must not remove them.
        files.keep(&copy.copy_abs);
        files.keep(&copy.thumb_abs);
        (None, None)
    };

    tracing::info!(
        "Rendered duplicate {} â†’ {} ({}Ã—{}, encrypted={}) for user {}",
        photo_id,
        copy.new_id,
        copy.width,
        copy.height,
        enc_blob_id.is_some(),
        auth.user_id
    );

    Ok((
        StatusCode::CREATED,
        Json(serde_json::json!({
            "id": copy.new_id,
            "source_photo_id": photo_id,
            "filename": copy.filename,
            "crop_metadata": null,
            "width": copy.width,
            "height": copy.height,
            "duration_secs": copy.duration.or(original.duration_secs),
            "mime_type": original.mime_type,
            "media_type": original.media_type,
            "size_bytes": copy.size_bytes,
            "encrypted_blob_id": enc_blob_id,
            "encrypted_thumb_blob_id": enc_thumb_blob_id,
        })),
    ))
}

/// POST /api/galleries/secure/:id/items/:item_id/duplicate â€” Save Copy of a
/// secured photo (V5).
///
/// Same render as [`duplicate_photo`]; the copy is then filed into the Secure
/// Gallery and every secure album holding the original, in the same
/// transaction as its `photos` row â€” the regular feeds hide a photo only
/// through those memberships, so it is never visible in the main gallery, not
/// even between two statements. Owner, 2026-12-02: a secure edit behaves like a
/// regular one except its copy "lands in the Secure Gallery + the original's
/// secure albums, never the regular library".
///
/// Fails closed: requires the secure unlock token, and refuses without an
/// encryption key rather than leaving an unencrypted secure file on disk.
pub async fn duplicate_secure_item(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Path((gallery_id, item_id)): Path<(String, String)>,
    Json(req): Json<DuplicatePhotoRequest>,
) -> Result<(StatusCode, Json<serde_json::Value>), AppError> {
    crate::gallery::secure_token::require_header(
        &headers,
        &auth.user_id,
        &state.config.auth.jwt_secret,
    )?;
    secure_library::ensure_library(&state.pool, &auth.user_id).await?;
    let plan = secure_library::secure_copy_plan(&state.pool, &auth.user_id, &gallery_id, &item_id)
        .await?
        .ok_or(AppError::NotFound)?;
    let Some(source_id) = plan.source_photo_id.as_deref() else {
        tracing::warn!(
            gallery_id = %gallery_id,
            item_id = %item_id,
            "[DIAG:SECURE_COPY] Refused â€” membership names no photo row to render from"
        );
        return Err(AppError::BadRequest(
            "This item has no photo record to copy from".into(),
        ));
    };
    let original = load_photo(&state, &auth.user_id, source_id)
        .await?
        .ok_or(AppError::NotFound)?;

    // Key first: never render plaintext we then cannot encrypt.
    let key = crypto::load_wrapped_key(&state.pool, &state.config.auth.jwt_secret)
        .await
        .map_err(|e| AppError::Internal(format!("Failed to load encryption key: {e}")))?
        .ok_or_else(|| {
            tracing::error!(
                item_id = %item_id,
                "[DIAG:SECURE_COPY] Refused â€” no encryption key; a secure copy is never stored unencrypted"
            );
            AppError::Internal("No encryption key configured".into())
        })?;

    tracing::info!(
        gallery_id = %gallery_id,
        item_id = %item_id,
        source_photo_id = %source_id,
        target_galleries = plan.galleries.len(),
        has_crop_metadata = req.crop_metadata.is_some(),
        "[DIAG:SECURE_COPY] Starting secure duplicate"
    );
    let meta = parse_copy_meta(req.crop_metadata.as_deref())?;

    let mut files = PlaintextFiles::default();
    let copy = render_copy(&state, &auth.user_id, &original, meta.as_ref(), &mut files).await?;
    let stored = encrypt_and_store_copy(
        &state,
        &auth.user_id,
        &original,
        key,
        &copy,
        &plan.galleries,
    )
    .await?;

    // What the feeds publish for the copy â€” through the shared expression, never
    // re-derived here (the Z1f lesson). Every membership resolves the same id.
    let first_item = stored
        .memberships
        .iter()
        .find(|(g, _)| *g == gallery_id)
        .or_else(|| stored.memberships.first())
        .map(|(_, i)| i.clone())
        .ok_or_else(|| AppError::Internal("Secure copy recorded no membership".into()))?;
    let published_blob_id =
        crate::gallery::secure::published_blob_id_of(&state.pool, &first_item).await?;

    tracing::info!(
        gallery_id = %gallery_id,
        item_id = %item_id,
        copy_photo_id = %copy.new_id,
        copy_item_id = %first_item,
        memberships = stored.memberships.len(),
        "[DIAG:SECURE_COPY] Secure duplicate stored"
    );

    Ok((
        StatusCode::CREATED,
        Json(serde_json::json!({
            "photo_id": copy.new_id,
            "item_id": first_item,
            "blob_id": published_blob_id,
            "encrypted_thumb_blob_id": stored.thumb_blob_id,
            "filename": copy.filename,
            "width": copy.width,
            "height": copy.height,
            "duration_secs": copy.duration.or(original.duration_secs),
            "media_type": original.media_type,
            "galleries": stored.memberships.iter().map(|(g, i)| serde_json::json!({
                "gallery_id": g,
                "item_id": i,
            })).collect::<Vec<_>>(),
        })),
    ))
}

/// Render `original` with `meta` baked in (or copy it verbatim) into
/// `uploads/copy-<id>.<ext>`, probe it and generate its thumbnail. Every
/// plaintext file written is tracked in `files`.
async fn render_copy(
    state: &AppState,
    user_id: &str,
    original: &Photo,
    meta: Option<&CropMeta>,
    files: &mut PlaintextFiles,
) -> Result<RenderedCopy, AppError> {
    let new_id = Uuid::new_v4().to_string();

    // â”€â”€ Prepare output path â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€
    let storage_root = (**state.storage_root.load()).clone();
    let uploads_dir = storage_root.join("uploads");
    tokio::fs::create_dir_all(&uploads_dir)
        .await
        .map_err(|e| AppError::Internal(format!("Failed to create uploads directory: {e}")))?;

    let ext = StdPath::new(&original.filename)
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("bin");
    let copy_disk_name = format!("copy-{new_id}.{ext}");
    let copy_abs = uploads_dir.join(&copy_disk_name);
    let copy_rel = format!("uploads/{copy_disk_name}");
    files.track(copy_abs.clone());

    // â”€â”€ Build "Copy of <filename>" display name â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€
    let copy_filename = if original.filename.starts_with(COPY_PREFIX) {
        original.filename.clone()
    } else {
        format!("{COPY_PREFIX}{}", original.filename)
    };

    // For blob-only photos (uploaded from mobile, no file on disk), decrypt
    // the encrypted blob to a temp file so the rendering pipeline can read it.
    let mut temp_source_path: Option<PathBuf> = None;
    let source_abs = if original.file_path.is_empty() {
        if original.encrypted_blob_id.is_empty() {
            return Err(AppError::Internal(
                "Photo has no file_path and no encrypted_blob_id".into(),
            ));
        }
        let blob_id = &original.encrypted_blob_id;
        tracing::info!(
            "[editing/save_copy] Blob-only photo â€” decrypting blob {} to temp file",
            blob_id,
        );
        let enc_key = crypto::load_wrapped_key(&state.pool, &state.config.auth.jwt_secret)
            .await
            .map_err(|e| AppError::Internal(format!("Failed to load encryption key: {e}")))?
            .ok_or_else(|| AppError::Internal("No encryption key configured".into()))?;

        // Look up the blob's storage_path
        let blob_row: Option<(String,)> =
            sqlx::query_as("SELECT storage_path FROM blobs WHERE id = ? AND user_id = ?")
                .bind(blob_id)
                .bind(user_id)
                .fetch_optional(&state.read_pool)
                .await?;
        let (blob_storage_path,) = blob_row.ok_or(AppError::NotFound)?;

        let enc_data = storage::read_blob(&storage_root, &blob_storage_path).await?;
        // Format-aware: handles both the legacy monolithic envelope and the v2
        // chunked container â€” see blobs/chunked.rs.
        let raw_bytes = {
            let k = enc_key;
            tokio::task::spawn_blocking(move || {
                crate::blobs::chunked::decrypt_photo_blob(&k, &enc_data)
            })
            .await
            .map_err(|e| AppError::Internal(format!("Decrypt panicked: {e}")))?
            .map_err(|e| AppError::Internal(format!("Decrypt failed: {e}")))?
        };

        // Write to a temp file with proper extension for ffmpeg/image crate.
        // Filename embeds the freshly-generated `new_id` (UUID), preventing
        // predictable-name attacks.
        // nosemgrep: rust.lang.security.temp-dir.temp-dir
        let tmp_path = std::env::temp_dir().join(format!("sp-dup-{new_id}.{ext}"));
        files.track(tmp_path.clone());
        tokio::fs::write(&tmp_path, &raw_bytes)
            .await
            .map_err(|e| AppError::Internal(format!("Failed to write temp source: {e}")))?;
        tracing::info!(
            "[editing/save_copy] Decrypted blob to temp file: {} ({} bytes)",
            tmp_path.display(),
            raw_bytes.len(),
        );
        temp_source_path = Some(tmp_path.clone());
        tmp_path
    } else {
        let source_abs = storage_root.join(&original.file_path);
        if !tokio::fs::try_exists(&source_abs).await.unwrap_or(false) {
            return Err(AppError::NotFound);
        }
        source_abs
    };

    let media_type = original.media_type.as_str();
    // GIFs are stored with media_type "photo" (mime image/gif). The image crate
    // decodes only their first frame, so an edited GIF must be re-encoded via
    // ffmpeg to keep its animation. Detect by mime, not media_type.
    let is_gif = original.mime_type == "image/gif";

    // â”€â”€ Render or copy the file â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€
    match meta {
        Some(m) if media_type == "video" || media_type == "audio" => {
            tracing::info!(
                "[editing/save_copy] Rendering video/audio via ffmpeg: {} â†’ {}",
                source_abs.display(),
                copy_abs.display(),
            );
            super::ffmpeg::run_ffmpeg_render(&source_abs, &copy_abs, media_type, m, ext).await?;
            tracing::info!("[editing/save_copy] FFmpeg render completed");
        }
        Some(m) if is_gif => {
            tracing::info!(
                "[editing/save_copy] Rendering animated GIF via ffmpeg: {} â†’ {}",
                source_abs.display(),
                copy_abs.display(),
            );
            // Preserve animation via ffmpeg. If ffmpeg is unavailable, fall back to
            // a single-frame render through the image crate so the copy still
            // succeeds (with a warning) rather than failing outright.
            if let Err(e) = super::ffmpeg::run_gif_render(&source_abs, &copy_abs, m).await {
                tracing::warn!(
                    "[editing/save_copy] GIF ffmpeg render failed ({e}) â€” \
                     falling back to single-frame image render"
                );
                super::image_render::render_image(&source_abs, &copy_abs, m).await?;
            }
            tracing::info!("[editing/save_copy] GIF render completed");
        }
        Some(m) if media_type == "photo" => {
            tracing::info!(
                "[editing/save_copy] Rendering photo via image crate: {} â†’ {}",
                source_abs.display(),
                copy_abs.display(),
            );
            super::image_render::render_image(&source_abs, &copy_abs, m).await?;
            tracing::info!("[editing/save_copy] Image render completed");
        }
        _ => {
            tracing::info!(
                "[editing/save_copy] No edits â€” plain file copy: {} â†’ {}",
                source_abs.display(),
                copy_abs.display(),
            );
            tokio::fs::copy(&source_abs, &copy_abs)
                .await
                .map_err(|e| AppError::Internal(format!("Failed to copy file: {e}")))?;
        }
    }

    // The decrypted source is the whole original in plaintext â€” gone as soon
    // as the render no longer needs it, not at the end of the request.
    if let Some(ref tmp) = temp_source_path {
        if let Err(e) = tokio::fs::remove_file(tmp).await {
            tracing::warn!(
                "[editing/save_copy] could not remove decrypted source {} now ({e}); \
                 retried when the request ends",
                tmp.display()
            );
        }
    }

    // â”€â”€ Probe rendered file for dimensions and size â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€
    let file_meta = tokio::fs::metadata(&copy_abs)
        .await
        .map_err(|e| AppError::Internal(format!("Failed to stat rendered copy: {e}")))?;
    let size_bytes = file_meta.len() as i64;

    let (new_w, new_h, _, _, _, _, _) = extract_media_metadata_async(copy_abs.clone()).await;

    tracing::info!(
        "[editing/save_copy] Rendered file metadata: {}Ã—{}, size={} bytes, \
         original was {}Ã—{}",
        new_w,
        new_h,
        size_bytes,
        original.width,
        original.height,
    );

    // Sanity check: if rotation swaps dimensions, verify they actually changed
    if let Some(m) = meta {
        if m.rotation_swaps_dimensions() {
            let expected_swap = (new_w != original.width) || (new_h != original.height);
            tracing::info!(
                "[editing/save_copy] Rotation {}Â° swaps dims: original={}Ã—{} â†’ \
                 rendered={}Ã—{} (dims_changed={})",
                m.rotation_degrees(),
                original.width,
                original.height,
                new_w,
                new_h,
                expected_swap,
            );
        }
    }

    // For video copies, probe the new duration
    let new_duration = if media_type == "video" || media_type == "audio" {
        probe_duration(&copy_abs).await
    } else {
        None
    };

    // â”€â”€ Generate thumbnail from the rendered file â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€
    let thumb_ext = if is_gif { "gif" } else { "jpg" };
    let thumb_rel = format!(".thumbnails/{new_id}.thumb.{thumb_ext}");
    let thumb_abs = storage_root.join(&thumb_rel);
    files.track(thumb_abs.clone());
    tracing::info!(
        "[editing/save_copy] Generating thumbnail from rendered file: {} â†’ {}",
        copy_abs.display(),
        thumb_abs.display(),
    );
    let thumb_rel_opt =
        if generate_thumbnail_file(&copy_abs, &thumb_abs, &original.mime_type, None).await {
            if let Ok(tsize) = imagesize::size(&thumb_abs) {
                tracing::info!(
                    "[editing/save_copy] Thumbnail generated: {}Ã—{} (source rendered={}Ã—{})",
                    tsize.width,
                    tsize.height,
                    new_w,
                    new_h,
                );
            }
            Some(thumb_rel)
        } else {
            tracing::warn!(
                "[editing/save_copy] Thumbnail generation FAILED for {}",
                copy_abs.display(),
            );
            None
        };

    Ok(RenderedCopy {
        new_id,
        filename: copy_filename,
        copy_abs,
        copy_rel,
        thumb_abs,
        thumb_rel: thumb_rel_opt,
        width: new_w,
        height: new_h,
        duration: new_duration,
        size_bytes,
    })
}

// â”€â”€ Inline encryption helper â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

/// Encrypt the rendered copy and its thumbnail, store them as blobs, and
/// create the photos row â€” plus one secure membership per `secure_galleries`
/// entry â€” all in a single transaction. The plaintext files are removed by the
/// caller's [`PlaintextFiles`] guard.
async fn encrypt_and_store_copy(
    state: &AppState,
    user_id: &str,
    original: &Photo,
    key: [u8; 32],
    copy: &RenderedCopy,
    secure_galleries: &[String],
) -> Result<StoredCopy, AppError> {
    let storage_root = (**state.storage_root.load()).clone();
    let created_at = original.created_at.as_str();

    // Read the rendered file data
    let file_data = tokio::fs::read(&copy.copy_abs)
        .await
        .map_err(|e| AppError::Internal(format!("Failed to read rendered copy: {e}")))?;

    // Read thumbnail data (if generated)
    let thumb_data = if copy.thumb_rel.is_some() {
        tokio::fs::read(&copy.thumb_abs).await.ok()
    } else {
        None
    };

    // Encrypt and store thumbnail blob
    let mut thumb_blob_id_str = String::new();
    let thumb_insert_params = if let Some(ref tb) = thumb_data {
        // Read actual thumbnail dimensions instead of hardcoding 256Ã—256
        let (thumb_w, thumb_h) = imagesize::blob_size(tb)
            .map(|s| (s.width as i64, s.height as i64))
            .unwrap_or((512, 512));
        tracing::info!(
            "[editing/save_copy] Encrypting thumbnail: {}Ã—{}, {} bytes",
            thumb_w,
            thumb_h,
            tb.len(),
        );
        let thumb_payload = serde_json::json!({
            "v": 1,
            "photo_blob_id": "",
            "width": thumb_w,
            "height": thumb_h,
            "data": base64::Engine::encode(
                &base64::engine::general_purpose::STANDARD, tb,
            ),
        });
        let thumb_json = serde_json::to_vec(&thumb_payload)
            .map_err(|e| AppError::Internal(format!("Thumb JSON failed: {e}")))?;

        let enc_thumb = {
            let kc = key;
            let jc = thumb_json;
            tokio::task::spawn_blocking(move || crypto::encrypt(&kc, &jc))
                .await
                .map_err(|e| AppError::Internal(format!("Thumb encrypt panicked: {e}")))?
                .map_err(|e| AppError::Internal(format!("Thumb encrypt failed: {e}")))?
        };

        let enc_thumb_hash = hex::encode(Sha256::digest(&enc_thumb));
        let tid = Uuid::new_v4().to_string();
        let ttype = if original.media_type == "video" {
            "video_thumbnail"
        } else {
            "thumbnail"
        };
        let tpath = storage::write_blob(&storage_root, user_id, &tid, &enc_thumb)
            .await
            .map_err(|e| AppError::Internal(format!("Write thumb blob: {e}")))?;
        let tnow = Utc::now().to_rfc3339();
        thumb_blob_id_str = tid.clone();
        Some((
            tid,
            ttype.to_string(),
            enc_thumb.len() as i64,
            enc_thumb_hash,
            tnow,
            tpath,
        ))
    } else {
        None
    };

    // Classify blob type
    let blob_type = if original.mime_type == "image/gif" {
        "gif"
    } else if original.mime_type.starts_with("video/") {
        "video"
    } else if original.mime_type.starts_with("audio/") {
        "audio"
    } else {
        "photo"
    };

    let duration = copy.duration.or(original.duration_secs);

    // Build photo payload (same format as encrypt_one_photo)
    let photo_payload = serde_json::json!({
        "v": 1,
        "filename": copy.filename,
        "taken_at": original.taken_at.as_deref().unwrap_or(created_at),
        "mime_type": original.mime_type,
        "media_type": original.media_type,
        "width": copy.width,
        "height": copy.height,
        "duration": duration,
        "latitude": original.latitude,
        "longitude": original.longitude,
        "album_ids": [],
        "thumbnail_blob_id": thumb_blob_id_str,
        "data": base64::Engine::encode(
            &base64::engine::general_purpose::STANDARD, &file_data,
        ),
    });
    let photo_json = serde_json::to_vec(&photo_payload)
        .map_err(|e| AppError::Internal(format!("Photo JSON failed: {e}")))?;

    // Encrypt the photo payload
    let enc_photo = {
        let kc = key;
        let jc = photo_json;
        tokio::task::spawn_blocking(move || crypto::encrypt(&kc, &jc))
            .await
            .map_err(|e| AppError::Internal(format!("Photo encrypt panicked: {e}")))?
            .map_err(|e| AppError::Internal(format!("Photo encrypt failed: {e}")))?
    };

    let enc_photo_hash = hex::encode(Sha256::digest(&enc_photo));
    let blob_id = Uuid::new_v4().to_string();
    let blob_storage_path = storage::write_blob(&storage_root, user_id, &blob_id, &enc_photo)
        .await
        .map_err(|e| AppError::Internal(format!("Write photo blob: {e}")))?;

    let now = Utc::now().to_rfc3339();

    // Atomic transaction: INSERT blob rows + photos row (+ secure memberships)
    let mut tx = crate::db::begin_write(&state.pool)
        .await
        .map_err(|e| AppError::Internal(format!("Begin tx: {e}")))?;

    if let Some((ref tid, ref ttype, tsize, ref thash, ref ttime, ref tpath)) = thumb_insert_params
    {
        sqlx::query(
            "INSERT INTO blobs (id, user_id, blob_type, size_bytes, client_hash, \
             upload_time, storage_path, content_hash) \
             VALUES (?, ?, ?, ?, ?, ?, ?, NULL)",
        )
        .bind(tid)
        .bind(user_id)
        .bind(ttype)
        .bind(tsize)
        .bind(thash)
        .bind(ttime)
        .bind(tpath)
        .execute(&mut *tx)
        .await
        .map_err(|e| AppError::Internal(format!("Insert thumb blob: {e}")))?;
    }

    sqlx::query(
        "INSERT INTO blobs (id, user_id, blob_type, size_bytes, client_hash, \
         upload_time, storage_path, content_hash) \
         VALUES (?, ?, ?, ?, ?, ?, ?, NULL)",
    )
    .bind(&blob_id)
    .bind(user_id)
    .bind(blob_type)
    .bind(enc_photo.len() as i64)
    .bind(&enc_photo_hash)
    .bind(&now)
    .bind(&blob_storage_path)
    .execute(&mut *tx)
    .await
    .map_err(|e| AppError::Internal(format!("Insert photo blob: {e}")))?;

    sqlx::query(
        "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
         size_bytes, width, height, duration_secs, taken_at, latitude, longitude, \
         thumb_path, created_at, encrypted_blob_id, encrypted_thumb_blob_id, \
         is_favorite, crop_metadata, camera_model, photo_hash) \
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, NULL, ?, NULL)",
    )
    .bind(&copy.new_id)
    .bind(user_id)
    .bind(&copy.filename)
    .bind("") // no unencrypted file_path
    .bind(&original.mime_type)
    .bind(&original.media_type)
    .bind(copy.size_bytes)
    .bind(copy.width)
    .bind(copy.height)
    .bind(duration)
    .bind(&original.taken_at)
    .bind(original.latitude)
    .bind(original.longitude)
    .bind(Option::<&str>::None) // no unencrypted thumb_path
    .bind(created_at)
    .bind(&blob_id)
    .bind(if thumb_blob_id_str.is_empty() {
        None::<&str>
    } else {
        Some(thumb_blob_id_str.as_str())
    })
    .bind(&original.camera_model)
    .execute(&mut *tx)
    .await
    .map_err(|e| AppError::Internal(format!("Insert photo row: {e}")))?;

    // A secure copy is filed before the commit, never after: see
    // `insert_copy_memberships`.
    let memberships = if secure_galleries.is_empty() {
        Vec::new()
    } else {
        secure_library::insert_copy_memberships(&mut tx, secure_galleries, &copy.new_id, &now)
            .await
            .map_err(|e| {
                tracing::error!("[DIAG:SECURE_COPY] membership insert failed, rolling back: {e}");
                e
            })?
    };

    tx.commit()
        .await
        .map_err(|e| AppError::Internal(format!("Commit tx: {e}")))?;

    Ok(StoredCopy {
        blob_id,
        thumb_blob_id: if thumb_blob_id_str.is_empty() {
            None
        } else {
            Some(thumb_blob_id_str)
        },
        memberships,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The guard removes every tracked file on drop â€” the error-path cleanup the
    /// old handler lacked â€” and leaves a kept one alone.
    #[test]
    fn plaintext_guard_removes_tracked_files_but_not_kept_ones() {
        let dir = std::env::temp_dir().join(format!("sp-guard-{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let a = dir.join("a.bin");
        let b = dir.join("b.bin");
        let missing = dir.join("never-written.bin");
        std::fs::write(&a, b"x").unwrap();
        std::fs::write(&b, b"y").unwrap();
        {
            let mut g = PlaintextFiles::default();
            g.track(a.clone());
            g.track(b.clone());
            g.track(missing);
            g.keep(&b);
        }
        assert!(!a.exists(), "tracked plaintext must be removed");
        assert!(b.exists(), "a kept file must survive");
        std::fs::remove_dir_all(&dir).unwrap();
    }
}
