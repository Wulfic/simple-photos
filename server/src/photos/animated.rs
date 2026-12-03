//! Content-based "animated image" classification of encrypted uploads (O1).
//!
//! Phone uploads arrive as encrypted blobs with the client's MIME, and the
//! phone takes that MIME from MediaStore — i.e. from the file extension. A GIF
//! saved as `x.jpeg` or any animated WebP was therefore registered as `photo`
//! and never reached the GIF album, the badge or grid autoplay (CT132 12-03:
//! 5 GIFs + ≈807 animated WebPs). The server holds the key, so it decrypts the
//! first bytes of the blob and applies [`crate::media::animated_override`].

use std::path::Path;

use sqlx::SqlitePool;

use crate::blobs::chunked::decrypt_head_from_file;
use crate::media::{animated_override, ANIMATION_SNIFF_BYTES};

/// True when a registered row's classification is worth checking: only a
/// `photo` can be an unrecognised animated image (video/audio/gif never are).
pub fn is_sniff_candidate(media_type: &str) -> bool {
    media_type == "photo"
}

/// The corrected `(mime, "gif")` for blob `blob_id` when its content is an
/// animated image, `Ok(None)` when it is not. Errors (missing row or file,
/// decrypt failure) are returned for the caller to log — a sniff failure must
/// never block the upload or the repair of other rows.
pub async fn sniff_blob(
    pool: &SqlitePool,
    root: &Path,
    key: &[u8; 32],
    user_id: &str,
    blob_id: &str,
) -> Result<Option<(&'static str, &'static str)>, String> {
    let storage_path: Option<String> =
        sqlx::query_scalar("SELECT storage_path FROM blobs WHERE id = ? AND user_id = ?")
            .bind(blob_id)
            .bind(user_id)
            .fetch_optional(pool)
            .await
            .map_err(|e| format!("blob lookup: {e}"))?;
    let storage_path = storage_path.ok_or_else(|| format!("blob {blob_id} not found"))?;
    let path = root.join(storage_path);
    let key = *key;
    let head = tokio::task::spawn_blocking(move || {
        decrypt_head_from_file(&key, &path, ANIMATION_SNIFF_BYTES)
    })
    .await
    .map_err(|e| format!("sniff task: {e}"))??;
    Ok(animated_override("photo", &head))
}

/// Upload-time check for `register-encrypted`: the classification to store
/// instead of the client's, or `None` to keep it. Logs every failure (with the
/// blob id) and keeps the client's type — the admin backfill
/// (`maintenance::animated_retag`) can retry later.
pub async fn reclassify_upload(
    pool: &SqlitePool,
    root: &Path,
    jwt_secret: &str,
    user_id: &str,
    blob_id: &str,
    media_type: &str,
) -> Option<(&'static str, &'static str)> {
    if !is_sniff_candidate(media_type) {
        return None;
    }
    let key = match crate::crypto::load_wrapped_key(pool, jwt_secret).await {
        Ok(Some(k)) => k,
        Ok(None) => {
            tracing::warn!(
                blob_id,
                "O1 sniff skipped: no server encryption key configured"
            );
            return None;
        }
        Err(e) => {
            tracing::warn!(blob_id, error = %e, "O1 sniff skipped: loading the encryption key failed");
            return None;
        }
    };
    match sniff_blob(pool, root, &key, user_id, blob_id).await {
        Ok(Some(found)) => {
            tracing::info!(
                blob_id,
                mime = found.0,
                "register-encrypted: content is an animated image — tagged gif (O1)"
            );
            Some(found)
        }
        Ok(None) => None,
        Err(e) => {
            tracing::warn!(blob_id, error = %e, "O1 sniff failed — keeping the client's media type");
            None
        }
    }
}
