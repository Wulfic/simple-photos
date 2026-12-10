//! Shared per-file registration for native media.
//!
//! The manual `/scan` endpoint ([`crate::photos::scan::scan_and_register`]) and
//! the background / bulk-import autoscan ([`crate::backup::autoscan`]) both walk
//! the storage tree and register unregistered native files. They used to carry
//! two hand-copied versions of the per-file body, which drifted apart into real
//! bugs: `/scan` never excluded gallery-hidden originals (a secure-gallery leak)
//! and the autoscan never extracted embedded motion-photo videos.
//!
//! This module is the single source of truth. A caller does the cheap directory
//! walk to produce [`NativeCandidate`]s, then registers each one — ideally with
//! bounded concurrency (see [`crate::photos::scan::scan_parallelism`]) — via
//! [`register_native_file`].

use std::collections::HashSet;
use std::path::Path;
use std::path::PathBuf;
use std::sync::Arc;

use sqlx::SqlitePool;
use uuid::Uuid;

use crate::import::models::GooglePhotosMetadata;
use crate::import::{google_photos, sidecar};
use crate::photos::metadata::{
    apply_aspect_subtype_fallback_with, extract_media_metadata_async, extract_xmp_subtype_async,
    PanoSensitivity,
};
use crate::photos::motion::extract_and_store_motion_video;
use crate::photos::thumbnail::generate_thumbnail_file;
use crate::photos::utils::{compute_photo_hash_streaming, resolve_taken_at, utc_now_iso};

/// Read up to the first 16 bytes of a file for content-signature sniffing
/// (magic-byte format detection). Returns `None` on any IO error — callers
/// treat that as "no signature available" and fall back to extension/MIME.
pub(crate) async fn read_header_bytes(path: &Path) -> Option<Vec<u8>> {
    use tokio::io::AsyncReadExt;
    let mut file = tokio::fs::File::open(path).await.ok()?;
    let mut buf = [0u8; crate::media::ANIMATION_SNIFF_BYTES];
    let n = file.read(&mut buf).await.ok()?;
    Some(buf[..n].to_vec())
}

/// An unregistered native media file discovered on disk during the walk phase.
///
/// The walk resolves everything cheap (paths, MIME, size, mtime) so the
/// expensive per-file work (EXIF, hashing, thumbnail) can be fanned out.
pub(crate) struct NativeCandidate {
    /// Absolute path on disk.
    pub abs_path: PathBuf,
    /// Storage-root-relative path with forward slashes (the DB `file_path`).
    pub rel_path: String,
    /// File name (the DB `filename`).
    pub name: String,
    /// MIME type derived from the extension.
    pub mime: String,
    /// `"photo" | "video" | "audio" | "gif"`.
    pub media_type: &'static str,
    /// File size in bytes.
    pub size: i64,
    /// File mtime as a normalized ISO string, used as the `taken_at` fallback
    /// when neither EXIF nor a Google Takeout sidecar carries a capture date.
    pub modified: Option<String>,
    /// Absolute path to this file's Google Takeout JSON sidecar, if the walk
    /// found one (see [`crate::import::sidecar`]). The sidecar is the authoritative
    /// source of `taken_at`/GPS for Takeout exports, which frequently strip both
    /// from the JPEG itself.
    pub sidecar_abs: Option<PathBuf>,
    /// Takeout album name derived from the parent folder, when this file lives in
    /// a genuine Takeout album directory. Recorded in `photo_source_albums` so
    /// clients can rebuild albums deterministically. This is the album's identity
    /// key, so it stays the folder name even though Takeout mangles it.
    pub album_name: Option<String>,
    /// The album's real title from its folder's `metadata.json`, when present.
    /// Display only — `None` means clients fall back to [`Self::album_name`].
    pub album_title: Option<String>,
}

/// Read-only context shared across every file in one registration pass.
pub(crate) struct RegisterContext {
    /// Owner the new rows are assigned to.
    pub user_id: String,
    /// Panorama-detection sensitivity, resolved once per pass (item #7).
    pub pano_sensitivity: PanoSensitivity,
    /// Content hashes of gallery-hidden originals (secure gallery). Any file
    /// whose content hash matches one of these is skipped so a secure-gallery
    /// original can never be re-imported into the normal gallery.
    pub gallery_hashes: Arc<HashSet<String>>,
}

/// Record a Google Takeout album membership. Shared with the bulk-import and
/// backfill writers so an album captures its members regardless of which
/// physical copy of a photo the walk registers first; errors are logged there,
/// and a failed membership must not abort the registration itself.
async fn record_source_album(
    pool: &SqlitePool,
    user_id: &str,
    photo_id: &str,
    album: &str,
    album_title: Option<&str>,
    now: &str,
) {
    let _ = crate::import::takeout::record_source_album(
        pool,
        user_id,
        photo_id,
        album,
        album_title,
        now,
    )
    .await;
}

/// Remember that a candidate was examined and rejected, so the auto-scan walk
/// can skip it next pass instead of re-hashing it over the storage mount. The
/// row is a pure cache (see migration 031) and self-heals: `INSERT OR REPLACE`
/// keeps size/mtime current, and a delete-trigger drops it when the photo it
/// deduped against goes away. A failure here is non-fatal — the worst case is we
/// re-hash the file once more next pass, exactly the old behaviour.
async fn record_scan_skip(
    pool: &SqlitePool,
    user_id: &str,
    cand: &NativeCandidate,
    reason: &str,
    photo_hash: Option<&str>,
    now: &str,
) {
    record_scan_skip_path(
        pool,
        user_id,
        &cand.rel_path,
        cand.size,
        cand.modified.as_deref(),
        reason,
        photo_hash,
        now,
    )
    .await;
}

/// `record_scan_skip` for callers that hold the fields loose rather than a
/// `NativeCandidate` — specifically `crate::ingest`, whose candidates are
/// `ConvertCandidate`s. Same cache, same invalidation, so it must be the same
/// write; a second copy of this INSERT is how the two walks would drift.
///
/// Records a **terminal** verdict and leaves `attempt_count` at its default:
/// `INSERT OR REPLACE` deletes and re-inserts the row, so any attempt history is
/// dropped. That is correct here and wrong for charging an attempt — see
/// [`charge_conversion_attempt`], which is why the two are separate functions
/// rather than one with a flag.
#[allow(clippy::too_many_arguments)]
pub(crate) async fn record_scan_skip_path(
    pool: &SqlitePool,
    user_id: &str,
    rel_path: &str,
    size: i64,
    modified: Option<&str>,
    reason: &str,
    photo_hash: Option<&str>,
    now: &str,
) {
    if let Err(e) = sqlx::query(
        "INSERT OR REPLACE INTO scan_skipped_paths \
         (user_id, rel_path, size_bytes, mtime, reason, photo_hash, created_at) \
         VALUES (?, ?, ?, ?, ?, ?, ?)",
    )
    .bind(user_id)
    .bind(rel_path)
    .bind(size)
    .bind(modified)
    .bind(reason)
    .bind(photo_hash)
    .bind(now)
    .execute(pool)
    .await
    {
        tracing::warn!(
            file = %rel_path,
            reason = %reason,
            error = %e,
            "Failed to record scan-skip row (file will be re-hashed next pass)"
        );
    }
}

/// Charge one conversion attempt against `rel_path` and return the new total
/// (#40). Called **before** the transcode runs, so a file that OOMs or
/// hard-kills ffmpeg — never reaching any error handler — still burns its
/// attempt and is eventually retired.
///
/// Deliberately **not** `INSERT OR REPLACE`: that deletes and re-inserts, which
/// resets `attempt_count` to its DEFAULT 0 and turns a three-strike cap into an
/// infinite retry loop that merely looks bounded. `ON CONFLICT DO UPDATE` reads
/// the stored value and increments it. The same distinction bit migration 035's
/// rendition triggers (an upsert taking the DO UPDATE branch fires UPDATE
/// triggers, not INSERT ones), so it is a known-sharp edge in this codebase.
///
/// `size_bytes`/`mtime` are refreshed on every charge so the row keeps
/// describing the file it is counting; if the user replaces the file, the walk's
/// staleness check (migration 031) drops the row and the count starts over,
/// which is the retry escape hatch.
///
/// Returns `None` if the write failed, in which case the caller proceeds
/// uncapped for this pass — losing a cap for one pass is strictly better than
/// refusing to convert a file because a cache write failed.
pub(crate) async fn charge_conversion_attempt(
    pool: &SqlitePool,
    user_id: &str,
    rel_path: &str,
    size: i64,
    modified: Option<&str>,
    now: &str,
) -> Option<i64> {
    let result: Result<(i64,), _> = sqlx::query_as(
        "INSERT INTO scan_skipped_paths \
         (user_id, rel_path, size_bytes, mtime, reason, photo_hash, created_at, attempt_count) \
         VALUES (?, ?, ?, ?, ?, NULL, ?, 1) \
         ON CONFLICT(user_id, rel_path) DO UPDATE SET \
           attempt_count = scan_skipped_paths.attempt_count + 1, \
           size_bytes    = excluded.size_bytes, \
           mtime         = excluded.mtime, \
           reason        = excluded.reason, \
           photo_hash    = NULL \
         RETURNING attempt_count",
    )
    .bind(user_id)
    .bind(rel_path)
    .bind(size)
    .bind(modified)
    .bind(crate::photos::scan_skip::REASON_CONVERSION_FAILED)
    .bind(now)
    .fetch_one(pool)
    .await;

    match result {
        Ok((count,)) => Some(count),
        Err(e) => {
            tracing::warn!(
                file = %rel_path,
                error = %e,
                "[INGEST] Failed to charge a conversion attempt — this file is \
                 uncapped for this pass and may be retried again next pass"
            );
            None
        }
    }
}

/// Drop a skip row once the path is genuinely registered, so a file that
/// succeeded on its second or third attempt does not leave a `conversion_failed`
/// row behind. Such a row is normally invisible (the path is in `existing_set`
/// from then on), but it would resurface as a spurious retirement if the photo
/// were ever deleted and the file re-scanned.
pub(crate) async fn clear_scan_skip(pool: &SqlitePool, user_id: &str, rel_path: &str) {
    if let Err(e) = sqlx::query("DELETE FROM scan_skipped_paths WHERE user_id = ? AND rel_path = ?")
        .bind(user_id)
        .bind(rel_path)
        .execute(pool)
        .await
    {
        tracing::warn!(
            file = %rel_path,
            error = %e,
            "Failed to clear scan-skip row after a successful conversion"
        );
    }
}

/// Register a single native media file: extract metadata + subtype, hash it,
/// exclude gallery-hidden originals, `INSERT OR IGNORE`, extract an embedded
/// motion video (motion photos), and generate a thumbnail.
///
/// Returns `true` iff a new row was inserted (so callers can count). Original
/// files are never modified or deleted. Safe to run concurrently: the
/// `INSERT OR IGNORE` collapses races between overlapping passes.
pub(crate) async fn register_native_file(
    pool: &SqlitePool,
    storage_root: &Path,
    cand: &NativeCandidate,
    ctx: &RegisterContext,
) -> bool {
    let photo_id = Uuid::new_v4().to_string();
    let now = utc_now_iso();

    // Content-based GIF rescue (#14): the extension-derived MIME misses GIFs that
    // were renamed or exported with a non-`.gif` name, tagging them `photo` so
    // they never reach the GIF smart album. Sniff the first bytes and correct the
    // classification before it's persisted.
    let (mime, media_type): (&str, &str) = match read_header_bytes(&cand.abs_path).await {
        Some(header) => match crate::media::animated_override(cand.media_type, &header) {
            Some((m, t)) => {
                tracing::info!(
                    file = %cand.rel_path,
                    "Reclassified as GIF from content signature (extension said {})",
                    cand.media_type
                );
                (m, t)
            }
            None => (cand.mime.as_str(), cand.media_type),
        },
        None => (cand.mime.as_str(), cand.media_type),
    };

    // GIFs keep an animated GIF thumbnail; everything else gets a JPEG.
    let thumb_ext = if mime == "image/gif" { "gif" } else { "jpg" };
    let thumb_rel = format!(".thumbnails/{photo_id}.thumb.{thumb_ext}");

    // Header-only metadata extraction (dimensions, camera, GPS, capture date).
    let (img_w, img_h, cam_model, exif_lat, exif_lon, exif_taken, exif_taken_offset) =
        extract_media_metadata_async(cand.abs_path.clone()).await;

    // XMP subtype (motion / panorama / 360 / HDR / burst) — photos only. Scanning
    // a video's bytes for XMP is meaningless and the aspect fallback would
    // mis-flag wide videos as panoramas.
    let subtype_info = if media_type == "photo" {
        let mut info = extract_xmp_subtype_async(cand.abs_path.clone()).await;
        apply_aspect_subtype_fallback_with(&mut info, img_w, img_h, ctx.pano_sensitivity);
        info
    } else {
        Default::default()
    };

    // Google Takeout sidecar (when the walk paired one): the exported JPEG often
    // has its capture date and GPS stripped, so the sidecar is the ONLY place the
    // true values survive. Parse it up front so `photoTakenTime` can beat the file
    // mtime — which for an unzipped Takeout is the extraction date, not capture.
    let mut sidecar_taken: Option<String> = None;
    let mut sidecar_lat: Option<f64> = None;
    let mut sidecar_lon: Option<f64> = None;
    let mut sidecar_meta: Option<GooglePhotosMetadata> = None;
    if let Some(ref sc_path) = cand.sidecar_abs {
        match tokio::fs::read(sc_path).await {
            Ok(bytes) => match google_photos::parse_sidecar(&bytes) {
                Ok(meta) if sidecar::is_photo_sidecar(&meta) => {
                    let rec =
                        google_photos::normalise(&meta, String::new(), String::new(), None, None);
                    sidecar_taken = rec.taken_at;
                    sidecar_lat = rec.latitude;
                    sidecar_lon = rec.longitude;
                    sidecar_meta = Some(meta);
                }
                Ok(_) => tracing::debug!(
                    file = %cand.rel_path,
                    "Paired .json is not a photo sidecar; ignoring"
                ),
                Err(e) => tracing::warn!(
                    file = %cand.rel_path, error = %e,
                    "Failed to parse Takeout sidecar"
                ),
            },
            Err(e) => tracing::warn!(
                file = %cand.rel_path, sidecar = ?sc_path, error = %e,
                "Failed to read Takeout sidecar"
            ),
        }
    }

    // Capture date priority: zoned EXIF > sidecar epoch > assume-UTC EXIF > mtime.
    let final_taken_at = resolve_taken_at(
        exif_taken.as_deref(),
        exif_taken_offset.is_some(),
        sidecar_taken.as_deref(),
        cand.modified.as_deref(),
    );
    // GPS: prefer embedded EXIF; fall back to the sidecar (Google frequently
    // strips GPS from the file and keeps it only in the JSON).
    let final_lat = exif_lat.or(sidecar_lat);
    let final_lon = exif_lon.or(sidecar_lon);

    // Content hash for dedup (streaming — never loads the whole file into RAM).
    let photo_hash = compute_photo_hash_streaming(&cand.abs_path).await;

    // A file whose content matches a gallery-hidden original belongs to a secure
    // gallery item and must stay hidden — never register it in the main gallery.
    if let Some(ref h) = photo_hash {
        if ctx.gallery_hashes.contains(h) {
            tracing::debug!(
                file = %cand.rel_path,
                hash = %h,
                "Skipping — content hash matches gallery-hidden original"
            );
            // Remember it so the walk doesn't re-hash this file every pass. The
            // egi-delete trigger clears the row if the item is ever un-hidden.
            record_scan_skip(
                pool,
                &ctx.user_id,
                cand,
                crate::photos::scan_skip::REASON_GALLERY_HIDDEN,
                Some(h),
                &now,
            )
            .await;
            return false;
        }
    }

    let insert_result = sqlx::query(
        "INSERT OR IGNORE INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
         size_bytes, width, height, taken_at, latitude, longitude, camera_model, thumb_path, \
         created_at, photo_hash, photo_subtype, burst_id, taken_at_offset) \
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
    )
    .bind(&photo_id)
    .bind(&ctx.user_id)
    .bind(&cand.name)
    .bind(&cand.rel_path)
    .bind(mime)
    .bind(media_type)
    .bind(cand.size)
    .bind(img_w)
    .bind(img_h)
    .bind(&final_taken_at)
    .bind(final_lat)
    .bind(final_lon)
    .bind(&cam_model)
    .bind(&thumb_rel)
    .bind(&now)
    .bind(&photo_hash)
    .bind(&subtype_info.photo_subtype)
    .bind(&subtype_info.burst_id)
    .bind(&exif_taken_offset)
    .execute(pool)
    .await;

    match insert_result {
        Ok(result) if result.rows_affected() == 0 => {
            // Hash-duplicate of an already-registered photo. Google Takeout stores
            // the SAME image bytes in both its "Photos from YYYY" date folder and
            // every album folder the photo belongs to, so the album copies collide
            // on the (user_id, photo_hash) unique index and land here. We must NOT
            // just skip: if this duplicate lives in an album, its membership has to
            // be recorded against the photo that already exists — otherwise an album
            // silently loses every member that also lives in a date folder (which,
            // for Takeout, is all of them). No new photo row is created, so we still
            // return false (callers count new registrations only).
            if let (Some(album), Some(h)) = (cand.album_name.as_deref(), photo_hash.as_ref()) {
                let existing_id: Option<String> = sqlx::query_scalar(
                    "SELECT id FROM photos WHERE user_id = ? AND photo_hash = ? LIMIT 1",
                )
                .bind(&ctx.user_id)
                .bind(h)
                .fetch_optional(pool)
                .await
                .unwrap_or(None);
                match existing_id {
                    Some(existing_id) => {
                        record_source_album(
                            pool,
                            &ctx.user_id,
                            &existing_id,
                            album,
                            cand.album_title.as_deref(),
                            &now,
                        )
                        .await;
                        tracing::debug!(file = %cand.rel_path, album = %album, "Duplicate copy — backfilled album membership onto existing photo");
                    }
                    None => {
                        tracing::warn!(file = %cand.rel_path, "Duplicate on insert but existing photo not found by hash — album membership not recorded")
                    }
                }
            } else {
                tracing::debug!(file = %cand.rel_path, "Already registered (concurrent scan or duplicate), skipping");
            }
            // Remember this duplicate so the walk skips it next pass instead of
            // re-hashing it (the Takeout album-copy loop). The photo-delete
            // trigger clears the row if the photo it deduped against is removed.
            record_scan_skip(
                pool,
                &ctx.user_id,
                cand,
                crate::photos::scan_skip::REASON_HASH_DUPLICATE,
                photo_hash.as_deref(),
                &now,
            )
            .await;
            return false;
        }
        Err(e) => {
            tracing::error!(file = %cand.rel_path, error = %e, "Failed to register photo");
            return false;
        }
        Ok(_) => {}
    }

    // Record Takeout album membership captured from the folder (idempotent via
    // the (photo_id, album_name) PK). Only set when the walk decided this file
    // lives in a genuine Takeout album directory, so a normal user folder never
    // becomes an album.
    if let Some(ref album) = cand.album_name {
        record_source_album(
            pool,
            &ctx.user_id,
            &photo_id,
            album,
            cand.album_title.as_deref(),
            &now,
        )
        .await;
    }

    // Persist the parsed sidecar (title/description/geo/views) for the info panel.
    // storage_path stays NULL — we don't copy the raw JSON blob on the scan path;
    // the parsed columns carry everything the clients read.
    if let Some(meta) = sidecar_meta {
        let meta_id = Uuid::new_v4().to_string();
        let rec = google_photos::normalise(
            &meta,
            meta_id,
            ctx.user_id.clone(),
            Some(photo_id.clone()),
            None,
        );
        if let Err(e) = sqlx::query(
            "INSERT INTO photo_metadata \
             (id, user_id, photo_id, blob_id, source, title, description, taken_at, \
              created_at_src, latitude, longitude, altitude, image_views, original_url, \
              storage_path, imported_at) \
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
        )
        .bind(&rec.id)
        .bind(&rec.user_id)
        .bind(&rec.photo_id)
        .bind(&rec.blob_id)
        .bind(&rec.source)
        .bind(&rec.title)
        .bind(&rec.description)
        .bind(&rec.taken_at)
        .bind(&rec.created_at_src)
        .bind(rec.latitude)
        .bind(rec.longitude)
        .bind(rec.altitude)
        .bind(rec.image_views)
        .bind(&rec.original_url)
        .bind(&rec.storage_path)
        .bind(&rec.imported_at)
        .execute(pool)
        .await
        {
            tracing::warn!(file = %cand.rel_path, error = %e, "Failed to store Takeout photo metadata");
        }
    }

    // Motion photo: store the embedded video trailer. Stills only, so the full
    // read here stays bounded; real videos never reach this branch.
    if subtype_info.photo_subtype.as_deref() == Some("motion") {
        let file_bytes = tokio::fs::read(&cand.abs_path).await.unwrap_or_default();
        if !file_bytes.is_empty() {
            extract_and_store_motion_video(
                pool,
                storage_root,
                &ctx.user_id,
                &photo_id,
                &file_bytes,
                subtype_info.motion_video_offset,
            )
            .await;
        }
    }

    if let Some(ref st) = subtype_info.photo_subtype {
        tracing::info!(
            file = %cand.rel_path,
            photo_subtype = %st,
            burst_id = ?subtype_info.burst_id,
            "Registered special photo subtype"
        );
    }

    // Generate the thumbnail last so a failure here still leaves a usable row.
    let thumb_abs = storage_root.join(&thumb_rel);
    if !generate_thumbnail_file(&cand.abs_path, &thumb_abs, mime, None).await {
        tracing::warn!(file = %cand.rel_path, "Failed to generate thumbnail");
    }

    true
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::str::FromStr;

    /// End-to-end proof that a paired Google Takeout sidecar drives the DB row —
    /// the exact behaviour the filesystem-scan import was missing: the sidecar's
    /// `photoTakenTime` beats the file mtime, its `geoData` fills the GPS the
    /// exported JPEG had stripped, the album folder is recorded, and a
    /// `photo_metadata` row is written. Thumbnail/EXIF extraction on the dummy
    /// bytes just no-ops (non-fatal), so the assertions isolate the sidecar path.
    #[tokio::test]
    async fn register_applies_takeout_sidecar_date_gps_and_album() {
        // ── A temp Takeout album folder on disk ──
        let root = std::env::temp_dir().join(format!("sp-reg-test-{}", uuid::Uuid::new_v4()));
        let album_dir = root.join("Trip to Rome");
        tokio::fs::create_dir_all(&album_dir).await.unwrap();
        let media = album_dir.join("IMG_1.jpg");
        tokio::fs::write(&media, b"dummy-bytes-just-need-something-to-hash")
            .await
            .unwrap();
        // Sidecar: photoTakenTime = 2017-05-16T19:37:54Z, GPS in Rome.
        let sidecar = album_dir.join("IMG_1.jpg.supplemental-metadata.json");
        tokio::fs::write(
            &sidecar,
            br#"{
                "title":"IMG_1.jpg",
                "photoTakenTime":{"timestamp":"1494963474"},
                "geoData":{"latitude":41.9028,"longitude":12.4964,"altitude":0.0},
                "googlePhotosOrigin":{"mobileUpload":{}}
            }"#,
        )
        .await
        .unwrap();

        // ── In-memory DB with the real migrations (FKs off: we insert a bare
        //    photo row without the full users/blobs graph). ──
        let opts = sqlx::sqlite::SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(false);
        let pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();

        // ── The candidate exactly as the walker would hand it over ──
        let cand = NativeCandidate {
            abs_path: media.clone(),
            rel_path: "Trip to Rome/IMG_1.jpg".to_string(),
            name: "IMG_1.jpg".to_string(),
            mime: "image/jpeg".to_string(),
            media_type: "photo",
            size: 39,
            // File mtime — the WRONG (extraction-day) date the sidecar overrides.
            modified: Some("2026-07-04T00:00:00.000Z".to_string()),
            sidecar_abs: Some(sidecar.clone()),
            album_name: Some("Trip to Rome".to_string()),
            album_title: Some("Trip to Rome 🇮🇹".to_string()),
        };
        let ctx = RegisterContext {
            user_id: "user-1".to_string(),
            pano_sensitivity: crate::photos::metadata::PanoSensitivity::Strict,
            gallery_hashes: Arc::new(std::collections::HashSet::new()),
        };

        assert!(
            register_native_file(&pool, &root, &cand, &ctx).await,
            "a new photo row must be inserted"
        );

        // taken_at came from the sidecar epoch, NOT the file mtime.
        let (taken_at, lat, lon): (Option<String>, Option<f64>, Option<f64>) = sqlx::query_as(
            "SELECT taken_at, latitude, longitude FROM photos WHERE user_id = 'user-1'",
        )
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(
            taken_at.as_deref(),
            Some("2017-05-16T19:37:54.000Z"),
            "sidecar photoTakenTime must beat the file mtime"
        );
        assert_eq!(lat, Some(41.9028), "GPS latitude comes from the sidecar");
        assert_eq!(lon, Some(12.4964), "GPS longitude comes from the sidecar");

        // Album membership recorded from the folder — keyed by the folder name,
        // carrying the real title from the album's metadata.json alongside it.
        let (album, title): (String, Option<String>) = sqlx::query_as(
            "SELECT album_name, album_title FROM photo_source_albums WHERE user_id = 'user-1'",
        )
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(album, "Trip to Rome");
        assert_eq!(title.as_deref(), Some("Trip to Rome 🇮🇹"));

        // Parsed sidecar metadata persisted for the info panel.
        let (meta_count,): (i64,) =
            sqlx::query_as("SELECT COUNT(*) FROM photo_metadata WHERE user_id = 'user-1'")
                .fetch_one(&pool)
                .await
                .unwrap();
        assert_eq!(
            meta_count, 1,
            "a parsed sidecar metadata row must be stored"
        );

        let _ = tokio::fs::remove_dir_all(&root).await;
    }

    /// A plain library (no sidecars) must be untouched: no album invented, mtime
    /// kept as the capture date. Guards against turning every user folder into an
    /// album or regressing non-Takeout imports.
    #[tokio::test]
    async fn register_without_sidecar_keeps_mtime_and_records_no_album() {
        let root = std::env::temp_dir().join(format!("sp-reg-test-{}", uuid::Uuid::new_v4()));
        let dir = root.join("Vacation Photos");
        tokio::fs::create_dir_all(&dir).await.unwrap();
        let media = dir.join("plain.jpg");
        tokio::fs::write(&media, b"another-dummy-blob")
            .await
            .unwrap();

        let opts = sqlx::sqlite::SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(false);
        let pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();

        let cand = NativeCandidate {
            abs_path: media.clone(),
            rel_path: "Vacation Photos/plain.jpg".to_string(),
            name: "plain.jpg".to_string(),
            mime: "image/jpeg".to_string(),
            media_type: "photo",
            size: 18,
            modified: Some("2020-01-02T03:04:05.000Z".to_string()),
            sidecar_abs: None,
            album_name: None,
            album_title: None,
        };
        let ctx = RegisterContext {
            user_id: "user-1".to_string(),
            pano_sensitivity: crate::photos::metadata::PanoSensitivity::Strict,
            gallery_hashes: Arc::new(std::collections::HashSet::new()),
        };

        assert!(register_native_file(&pool, &root, &cand, &ctx).await);

        let (taken_at,): (Option<String>,) =
            sqlx::query_as("SELECT taken_at FROM photos WHERE user_id = 'user-1'")
                .fetch_one(&pool)
                .await
                .unwrap();
        assert_eq!(taken_at.as_deref(), Some("2020-01-02T03:04:05.000Z"));

        let (album_count,): (i64,) =
            sqlx::query_as("SELECT COUNT(*) FROM photo_source_albums WHERE user_id = 'user-1'")
                .fetch_one(&pool)
                .await
                .unwrap();
        assert_eq!(album_count, 0, "no sidecars → no album invented");

        let _ = tokio::fs::remove_dir_all(&root).await;
    }

    /// THE Takeout album bug: Google stores identical bytes in both the
    /// "Photos from YYYY" date folder and every album folder. The date-folder copy
    /// registers first; the album copy then collides on the (user_id, photo_hash)
    /// unique index and is a dedup no-op. It must STILL record the album membership
    /// against the already-existing photo — otherwise albums come up empty.
    #[tokio::test]
    async fn duplicate_album_copy_backfills_membership_onto_existing_photo() {
        let root = std::env::temp_dir().join(format!("sp-reg-test-{}", uuid::Uuid::new_v4()));
        let year_dir = root.join("Photos from 2020");
        let album_dir = root.join("Cats");
        tokio::fs::create_dir_all(&year_dir).await.unwrap();
        tokio::fs::create_dir_all(&album_dir).await.unwrap();

        // Same bytes in both locations → same content hash → dedup collision.
        let bytes = b"identical-cat-photo-bytes-shared-across-both-folders";
        let year_media = year_dir.join("cat.jpg");
        let album_media = album_dir.join("cat.jpg");
        tokio::fs::write(&year_media, bytes).await.unwrap();
        tokio::fs::write(&album_media, bytes).await.unwrap();

        let opts = sqlx::sqlite::SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(false);
        let pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();

        let ctx = RegisterContext {
            user_id: "user-1".to_string(),
            pano_sensitivity: crate::photos::metadata::PanoSensitivity::Strict,
            gallery_hashes: Arc::new(std::collections::HashSet::new()),
        };

        // 1) Date-folder copy registers first — no album.
        let year_cand = NativeCandidate {
            abs_path: year_media.clone(),
            rel_path: "Photos from 2020/cat.jpg".to_string(),
            name: "cat.jpg".to_string(),
            mime: "image/jpeg".to_string(),
            media_type: "photo",
            size: bytes.len() as i64,
            modified: Some("2020-06-01T00:00:00.000Z".to_string()),
            sidecar_abs: None,
            album_name: None,
            album_title: None,
        };
        assert!(
            register_native_file(&pool, &root, &year_cand, &ctx).await,
            "first (date-folder) copy inserts a new photo"
        );

        // 2) Album-folder copy — identical bytes, carries the album name.
        let album_cand = NativeCandidate {
            abs_path: album_media.clone(),
            rel_path: "Cats/cat.jpg".to_string(),
            name: "cat.jpg".to_string(),
            mime: "image/jpeg".to_string(),
            media_type: "photo",
            size: bytes.len() as i64,
            modified: Some("2020-06-01T00:00:00.000Z".to_string()),
            sidecar_abs: None,
            album_name: Some("Cats".to_string()),
            album_title: None,
        };
        assert!(
            !register_native_file(&pool, &root, &album_cand, &ctx).await,
            "duplicate copy must NOT create a second photo row"
        );

        // Exactly one photo, and the album membership was backfilled onto it.
        let (photo_count,): (i64,) =
            sqlx::query_as("SELECT COUNT(*) FROM photos WHERE user_id = 'user-1'")
                .fetch_one(&pool)
                .await
                .unwrap();
        assert_eq!(photo_count, 1, "dedup keeps a single photo row");

        let (album, count): (String, i64) = sqlx::query_as(
            "SELECT album_name, COUNT(*) FROM photo_source_albums WHERE user_id = 'user-1'",
        )
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(count, 1, "album membership must be recorded despite dedup");
        assert_eq!(album, "Cats");

        let _ = tokio::fs::remove_dir_all(&root).await;
    }

    /// The disk-thrash fix (migration 031): a hash-duplicate copy must leave a
    /// `scan_skipped_paths` row so the auto-scan walk stops re-hashing it every
    /// pass. The row records the copy's own rel_path, size, mtime and the shared
    /// content hash (the key the delete-triggers invalidate on).
    #[tokio::test]
    async fn duplicate_copy_records_a_scan_skip_row() {
        let root = std::env::temp_dir().join(format!("sp-reg-test-{}", uuid::Uuid::new_v4()));
        let year_dir = root.join("Photos from 2021");
        let album_dir = root.join("Dogs");
        tokio::fs::create_dir_all(&year_dir).await.unwrap();
        tokio::fs::create_dir_all(&album_dir).await.unwrap();
        let bytes = b"identical-dog-photo-bytes-in-two-folders";
        tokio::fs::write(year_dir.join("dog.jpg"), bytes)
            .await
            .unwrap();
        tokio::fs::write(album_dir.join("dog.jpg"), bytes)
            .await
            .unwrap();

        let opts = sqlx::sqlite::SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(false);
        let pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();

        let ctx = RegisterContext {
            user_id: "user-1".to_string(),
            pano_sensitivity: crate::photos::metadata::PanoSensitivity::Strict,
            gallery_hashes: Arc::new(std::collections::HashSet::new()),
        };

        let year_cand = NativeCandidate {
            abs_path: year_dir.join("dog.jpg"),
            rel_path: "Photos from 2021/dog.jpg".to_string(),
            name: "dog.jpg".to_string(),
            mime: "image/jpeg".to_string(),
            media_type: "photo",
            size: bytes.len() as i64,
            modified: Some("2021-06-01T00:00:00.000Z".to_string()),
            sidecar_abs: None,
            album_name: None,
            album_title: None,
        };
        assert!(register_native_file(&pool, &root, &year_cand, &ctx).await);

        let album_cand = NativeCandidate {
            abs_path: album_dir.join("dog.jpg"),
            rel_path: "Dogs/dog.jpg".to_string(),
            name: "dog.jpg".to_string(),
            mime: "image/jpeg".to_string(),
            media_type: "photo",
            size: bytes.len() as i64,
            modified: Some("2021-06-01T00:00:00.000Z".to_string()),
            sidecar_abs: None,
            album_name: Some("Dogs".to_string()),
            album_title: None,
        };
        assert!(!register_native_file(&pool, &root, &album_cand, &ctx).await);

        // The copy is now remembered as a hash-duplicate dead end.
        let (reason, size, mtime, hash): (String, i64, Option<String>, Option<String>) =
            sqlx::query_as(
                "SELECT reason, size_bytes, mtime, photo_hash FROM scan_skipped_paths \
                 WHERE user_id = 'user-1' AND rel_path = 'Dogs/dog.jpg'",
            )
            .fetch_one(&pool)
            .await
            .unwrap();
        assert_eq!(reason, "hash_duplicate");
        assert_eq!(size, bytes.len() as i64);
        assert_eq!(mtime.as_deref(), Some("2021-06-01T00:00:00.000Z"));
        assert!(
            hash.is_some(),
            "the shared content hash drives invalidation"
        );

        // Only the copy is recorded, not the first-registered original.
        let (rows,): (i64,) =
            sqlx::query_as("SELECT COUNT(*) FROM scan_skipped_paths WHERE user_id = 'user-1'")
                .fetch_one(&pool)
                .await
                .unwrap();
        assert_eq!(rows, 1);

        let _ = tokio::fs::remove_dir_all(&root).await;
    }

    /// A file whose content hash matches a gallery-hidden (secure) original is
    /// skipped AND remembered, so the walk stops re-hashing it every pass. The
    /// egi-delete trigger clears the row if the item is ever un-hidden.
    #[tokio::test]
    async fn gallery_hidden_match_records_a_scan_skip_row() {
        let root = std::env::temp_dir().join(format!("sp-reg-test-{}", uuid::Uuid::new_v4()));
        let dir = root.join("Photos from 2019");
        tokio::fs::create_dir_all(&dir).await.unwrap();
        let media = dir.join("secret.jpg");
        let bytes = b"bytes-belonging-to-a-secure-gallery-original";
        tokio::fs::write(&media, bytes).await.unwrap();

        let opts = sqlx::sqlite::SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(false);
        let pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();

        // Pre-compute the hash the walk would compute, and mark it hidden.
        let hidden_hash = crate::photos::utils::compute_photo_hash_streaming(&media)
            .await
            .expect("hash");
        let mut hidden = std::collections::HashSet::new();
        hidden.insert(hidden_hash.clone());

        let ctx = RegisterContext {
            user_id: "user-1".to_string(),
            pano_sensitivity: crate::photos::metadata::PanoSensitivity::Strict,
            gallery_hashes: Arc::new(hidden),
        };
        let cand = NativeCandidate {
            abs_path: media.clone(),
            rel_path: "Photos from 2019/secret.jpg".to_string(),
            name: "secret.jpg".to_string(),
            mime: "image/jpeg".to_string(),
            media_type: "photo",
            size: bytes.len() as i64,
            modified: Some("2019-01-01T00:00:00.000Z".to_string()),
            sidecar_abs: None,
            album_name: None,
            album_title: None,
        };

        assert!(
            !register_native_file(&pool, &root, &cand, &ctx).await,
            "a gallery-hidden match must never register into the main gallery"
        );
        // Nothing registered…
        let (photo_count,): (i64,) =
            sqlx::query_as("SELECT COUNT(*) FROM photos WHERE user_id = 'user-1'")
                .fetch_one(&pool)
                .await
                .unwrap();
        assert_eq!(photo_count, 0);
        // …but the skip is remembered with the right reason + hash.
        let (reason, hash): (String, Option<String>) = sqlx::query_as(
            "SELECT reason, photo_hash FROM scan_skipped_paths \
             WHERE rel_path = 'Photos from 2019/secret.jpg'",
        )
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(reason, "gallery_hidden");
        assert_eq!(hash.as_deref(), Some(hidden_hash.as_str()));

        let _ = tokio::fs::remove_dir_all(&root).await;
    }

    // ── #40: the conversion attempt cap, at the SQL level ────────────────
    //
    // `scan_skip::skip_verdict` is unit-tested exhaustively without a database.
    // These tests cover the half that pure tests provably cannot: whether the
    // number the verdict reads is the number SQLite actually stored. The cap is
    // only as good as the increment, and the obvious increment is wrong.

    async fn skip_test_pool() -> sqlx::SqlitePool {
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

    async fn stored_row(
        pool: &sqlx::SqlitePool,
        rel_path: &str,
    ) -> crate::photos::scan_skip::SkipRow {
        let (size_bytes, mtime, reason, attempt_count): (i64, Option<String>, String, i64) =
            sqlx::query_as(
                "SELECT size_bytes, mtime, reason, attempt_count FROM scan_skipped_paths \
                 WHERE user_id = 'user-1' AND rel_path = ?",
            )
            .bind(rel_path)
            .fetch_one(pool)
            .await
            .unwrap();
        crate::photos::scan_skip::SkipRow {
            size_bytes,
            mtime,
            reason,
            attempt_count,
        }
    }

    /// The load-bearing test for #40. `INSERT OR REPLACE` — the statement the
    /// rest of this file uses for the same table — deletes and re-inserts the
    /// row, so `attempt_count` returns to its DEFAULT 0 on every charge. The cap
    /// would then never be reached and the file would be transcoded forever,
    /// while the code read as though it were bounded. Only SQLite can answer
    /// which of those two happened.
    #[tokio::test]
    async fn charging_an_attempt_increments_rather_than_resetting() {
        let pool = skip_test_pool().await;
        let mtime = Some("2026-07-21T00:00:00.000Z");

        for expected in 1..=5 {
            let got = charge_conversion_attempt(
                &pool,
                "user-1",
                "Videos/broken.mp4",
                4_096,
                mtime,
                "2026-07-21T00:00:00.000Z",
            )
            .await;
            assert_eq!(
                got,
                Some(expected),
                "charge #{expected} must accumulate, not reset"
            );
        }

        let (rows,): (i64,) =
            sqlx::query_as("SELECT COUNT(*) FROM scan_skipped_paths WHERE user_id = 'user-1'")
                .fetch_one(&pool)
                .await
                .unwrap();
        assert_eq!(rows, 1, "charges must update one row, not accumulate rows");
    }

    /// The stored row and the pure verdict must agree, which is the seam between
    /// the two halves of this feature. Three charges — and only three — retire
    /// the file.
    #[tokio::test]
    async fn three_charges_retire_the_file_and_a_fourth_pass_skips_it() {
        let pool = skip_test_pool().await;
        let mtime = Some("2026-07-21T00:00:00.000Z");
        let path = "Videos/broken.mp4";

        for attempt in 1..=crate::photos::scan_skip::CONVERSION_MAX_ATTEMPTS {
            // Before each charge the walk must still be willing to try.
            if attempt > 1 {
                assert_eq!(
                    crate::photos::scan_skip::skip_verdict(
                        &stored_row(&pool, path).await,
                        4_096,
                        mtime
                    ),
                    crate::photos::scan_skip::SkipVerdict::Retry,
                    "the walk must still retry before attempt {attempt}"
                );
            }
            charge_conversion_attempt(
                &pool,
                "user-1",
                path,
                4_096,
                mtime,
                "2026-07-21T00:00:00.000Z",
            )
            .await;
        }

        assert_eq!(
            crate::photos::scan_skip::skip_verdict(&stored_row(&pool, path).await, 4_096, mtime),
            crate::photos::scan_skip::SkipVerdict::Skip,
            "after the cap the walk must stop handing this file to the transcoder"
        );
    }

    /// The escape hatch, end to end: replacing the file on disk un-retires it.
    /// Without this a user who repairs a corrupt video has no way back short of
    /// editing the database.
    #[tokio::test]
    async fn replacing_a_retired_file_makes_its_row_stale() {
        let pool = skip_test_pool().await;
        let path = "Videos/broken.mp4";
        for _ in 0..crate::photos::scan_skip::CONVERSION_MAX_ATTEMPTS {
            charge_conversion_attempt(
                &pool,
                "user-1",
                path,
                4_096,
                Some("2026-07-21T00:00:00.000Z"),
                "2026-07-21T00:00:00.000Z",
            )
            .await;
        }
        let row = stored_row(&pool, path).await;

        // Same bytes, later mtime — the file was re-encoded or restored.
        assert_eq!(
            crate::photos::scan_skip::skip_verdict(&row, 4_096, Some("2026-07-22T09:00:00.000Z")),
            crate::photos::scan_skip::SkipVerdict::Stale
        );
        // Different size — outright replaced.
        assert_eq!(
            crate::photos::scan_skip::skip_verdict(&row, 8_192, Some("2026-07-21T00:00:00.000Z")),
            crate::photos::scan_skip::SkipVerdict::Stale
        );
    }

    /// A file that succeeds on its second attempt must not keep a row that would
    /// retire it later. The row is invisible while the photo exists (the path is
    /// in `existing_set`), so this only bites after a delete + re-scan — which is
    /// exactly when a silent retirement is hardest to explain.
    #[tokio::test]
    async fn a_successful_conversion_clears_its_attempt_row() {
        let pool = skip_test_pool().await;
        let path = "Videos/flaky.mp4";
        charge_conversion_attempt(
            &pool,
            "user-1",
            path,
            4_096,
            Some("2026-07-21T00:00:00.000Z"),
            "2026-07-21T00:00:00.000Z",
        )
        .await;

        clear_scan_skip(&pool, "user-1", path).await;

        let (rows,): (i64,) = sqlx::query_as(
            "SELECT COUNT(*) FROM scan_skipped_paths WHERE user_id = 'user-1' AND rel_path = ?",
        )
        .bind(path)
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(rows, 0, "a converted file must leave no attempt history");
    }

    /// A duplicate verdict supersedes any attempts already charged, and lands
    /// under migration 031's delete-triggers by carrying the content hash. This
    /// is the path a Google Takeout album copy takes after its transcode is
    /// discarded — three strikes would retire it with a reason that is not true.
    #[tokio::test]
    async fn a_duplicate_verdict_supersedes_charged_attempts() {
        let pool = skip_test_pool().await;
        let path = "Dogs/dog.heic";
        charge_conversion_attempt(
            &pool,
            "user-1",
            path,
            4_096,
            Some("2026-07-21T00:00:00.000Z"),
            "2026-07-21T00:00:00.000Z",
        )
        .await;

        record_scan_skip_path(
            &pool,
            "user-1",
            path,
            4_096,
            Some("2026-07-21T00:00:00.000Z"),
            crate::photos::scan_skip::REASON_HASH_DUPLICATE,
            Some("HASH-1"),
            "2026-07-21T00:00:00.000Z",
        )
        .await;

        let row = stored_row(&pool, path).await;
        assert_eq!(row.reason, crate::photos::scan_skip::REASON_HASH_DUPLICATE);
        assert_eq!(
            row.attempt_count, 0,
            "a terminal verdict must not inherit an attempt history"
        );
        assert_eq!(
            crate::photos::scan_skip::skip_verdict(&row, 4_096, Some("2026-07-21T00:00:00.000Z")),
            crate::photos::scan_skip::SkipVerdict::Skip,
            "a duplicate is skipped immediately, not after three transcodes"
        );

        let (hash,): (Option<String>,) = sqlx::query_as(
            "SELECT photo_hash FROM scan_skipped_paths WHERE user_id = 'user-1' AND rel_path = ?",
        )
        .bind(path)
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(
            hash.as_deref(),
            Some("HASH-1"),
            "without the hash, 031's delete-triggers cannot re-admit the copy"
        );
    }
}
