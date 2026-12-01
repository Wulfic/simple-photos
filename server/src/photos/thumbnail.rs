//! Thumbnail generation for media files.
//!
//! Supports multiple formats with a priority-based fallback chain:
//! - **Images** (non-GIF): Pure Rust `image` crate → fit within 512px JPEG.
//! - **GIFs**: FFmpeg → scaled animated GIF; falls back to static single-frame.
//! - **Videos**: FFmpeg → real frame at ~10% of duration; falls back to placeholder.
//! - **Audio**: Solid-color placeholder (no external tools needed).
//!
//! Thumbnails preserve the original aspect ratio (scaled to fit within 512px
//! on the longest edge) so the justified grid can display them without
//! excessive cropping.
//!
//! **EXIF orientation** is applied during thumbnail generation for static
//! images so that camera-taken portrait photos render correctly.  The
//! `image` crate's `open()` loads raw pixel data without consulting EXIF,
//! so we read the orientation tag separately and apply the matching
//! rotation/flip before resizing.
//!
//! Extracted from `scan.rs` so that upload, backup, and migration code can
//! reuse the same thumbnail pipeline without pulling in the scan handler.

use std::path::Path;

use crate::process::{run_with_timeout, status_with_timeout, FFPROBE_TIMEOUT, THUMBNAIL_TIMEOUT};

/// Generate a thumbnail for a media file.
///
/// Supported inputs: JPEG, PNG, GIF, WebP, BMP, ICO, AVIF, video, audio.
///
/// The `output_path` extension determines the format:
/// - `.thumb.gif` for animated GIF thumbnails
/// - `.thumb.jpg` for everything else
pub async fn generate_thumbnail_file(
    input_path: &Path,
    output_path: &Path,
    mime: &str,
    _crop_metadata: Option<&str>,
) -> bool {
    if let Some(parent) = output_path.parent() {
        let _ = tokio::fs::create_dir_all(parent).await;
    }

    // Audio → black 256×256 placeholder with no external tools
    if mime.starts_with("audio/") {
        return generate_placeholder_thumbnail(output_path, [0, 0, 0]).await;
    }

    // Video → FFmpeg frame extraction, fallback to placeholder
    if mime.starts_with("video/") {
        return generate_video_thumbnail_ffmpeg(input_path, output_path).await;
    }

    // GIF → FFmpeg scaled animated GIF, fallback to static single-frame GIF
    if mime == "image/gif" {
        if generate_gif_thumbnail_ffmpeg(input_path, output_path).await {
            return true;
        }
        tracing::debug!(path = %input_path.display(), "FFmpeg GIF thumbnail failed, falling back to static GIF");
        return generate_static_gif_thumbnail(input_path, output_path).await;
    }

    // All other image formats → image crate (JPEG)
    generate_static_image_thumbnail(input_path, output_path).await
}

/// Generate a JPEG thumbnail from a static image using the `image` crate.
///
/// Preserves the original aspect ratio, scaling so the longest edge is at
/// most 512 px.  This avoids the double-crop problem where a square
/// thumbnail displayed in an aspect-ratio-preserving grid causes excessive
/// zoom / cut-off.
async fn generate_static_image_thumbnail(input_path: &Path, output_path: &Path) -> bool {
    if let Some(parent) = output_path.parent() {
        let _ = tokio::fs::create_dir_all(parent).await;
    }

    let input = input_path.to_path_buf();
    let output = output_path.to_path_buf();

    let result = tokio::task::spawn_blocking(move || -> Result<(), String> {
        let img = image::open(&input).map_err(|e| format!("Failed to open image: {e}"))?;
        let raw_w = img.width();
        let raw_h = img.height();
        let img = apply_exif_orientation(&input, img);
        let exif_w = img.width();
        let exif_h = img.height();
        // ── Panorama-aware sizing ────────────────────────────────────
        // Standard photos: long edge ≤ 512 px (fits the gallery grid).
        // Panoramas (aspect ≥ 2): scale by **short edge** to 384 px so
        // a 7000×1000 stitch becomes 2688×384 instead of 512×73 — the
        // gallery still gets a reasonable cell, and clicking through to
        // the panorama viewer no longer shows a 73-pixel-tall blob.
        let aspect = if exif_h > 0 {
            exif_w as f64 / exif_h as f64
        } else {
            1.0
        };
        let (target_w, target_h) = if aspect >= 2.0 {
            // Short-edge fit: scale so min(w, h) <= 384.
            (3072u32, 384u32)
        } else if (1.0 / aspect) >= 2.0 {
            // Tall panorama (rare but possible).
            (384u32, 3072u32)
        } else {
            (512u32, 512u32)
        };
        tracing::info!(
            "[thumbnail] Static image: raw={}×{}, after_exif={}×{} (changed={}), target={}×{}, src={}",
            raw_w, raw_h, exif_w, exif_h,
            raw_w != exif_w || raw_h != exif_h,
            target_w, target_h,
            input.display(),
        );
        let thumb = img.resize(target_w, target_h, image::imageops::FilterType::Triangle);
        tracing::info!(
            "[thumbnail] Resized to {}×{}, saving to {}",
            thumb.width(), thumb.height(), output.display(),
        );
        thumb
            .save_with_format(&output, image::ImageFormat::Jpeg)
            .map_err(|e| format!("Failed to save thumbnail: {e}"))?;
        Ok(())
    })
    .await;

    match result {
        Ok(Ok(())) => true,
        Ok(Err(e)) => {
            tracing::warn!(
                path = %input_path.display(),
                error = %e,
                "image-crate thumbnail failed, trying FFmpeg fallback"
            );
            // FFmpeg handles many formats the `image` crate cannot —
            // SVG (via librsvg), RAW (CR2/NEF/etc), PSD, JP2, JPEG-XL, and
            // odd TIFF variants.  This avoids the grey placeholder for
            // formats we can otherwise decode through FFmpeg.
            if generate_static_image_ffmpeg(input_path, output_path).await {
                return true;
            }
            generate_placeholder_thumbnail(output_path, [50, 50, 50]).await
        }
        Err(e) => {
            tracing::warn!(path = %input_path.display(), error = %e, "Thumbnail task panicked");
            false
        }
    }
}

/// FFmpeg-based static image thumbnail fallback.
///
/// Used when the pure-Rust `image` crate cannot decode a format we still
/// want to display — SVG, RAW (CR2/NEF/ARW/etc), PSD, JP2, JPEG-XL, and
/// some TIFF variants with unusual compression.  FFmpeg routes the input
/// through its own decoders (often via `libheif` / `librsvg` /
/// `libopenjpeg`) and emits a JPEG sized to fit within 512 px on the
/// longest edge, preserving aspect ratio.
async fn generate_static_image_ffmpeg(input_path: &Path, output_path: &Path) -> bool {
    let mut cmd = tokio::process::Command::new("ffmpeg");
    cmd.args(["-y", "-i"])
        .arg(input_path)
        .args([
            "-frames:v",
            "1",
            "-vf",
            "scale=512:512:force_original_aspect_ratio=decrease",
            "-q:v",
            "5",
        ])
        .arg(output_path)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    let result = status_with_timeout(&mut cmd, THUMBNAIL_TIMEOUT).await;
    match result {
        Ok(status) if status.success() && output_path.exists() => {
            tracing::info!(
                path = %input_path.display(),
                "Static image FFmpeg fallback succeeded"
            );
            true
        }
        Ok(status) => {
            tracing::warn!(
                path = %input_path.display(),
                exit_code = ?status.code(),
                "FFmpeg static image fallback failed"
            );
            false
        }
        Err(e) => {
            tracing::warn!(path = %input_path.display(), error = %e, "FFmpeg fallback errored");
            false
        }
    }
}

/// Generate a single-frame GIF thumbnail as a fallback when FFmpeg is
/// unavailable.  Preserves aspect ratio (fits within 512px).
/// Writes to the same `.thumb.gif` path the DB references.
async fn generate_static_gif_thumbnail(input_path: &Path, output_path: &Path) -> bool {
    if let Some(parent) = output_path.parent() {
        let _ = tokio::fs::create_dir_all(parent).await;
    }

    let input = input_path.to_path_buf();
    let output = output_path.to_path_buf();

    let result = tokio::task::spawn_blocking(move || -> Result<(), String> {
        let img = image::open(&input).map_err(|e| format!("Failed to open GIF: {e}"))?;
        // Shrink only: `resize` scales UP to fill the box too (N3b).
        let thumb = if img.width() > 512 || img.height() > 512 {
            img.resize(512, 512, image::imageops::FilterType::Triangle)
        } else {
            img
        };
        thumb
            .save_with_format(&output, image::ImageFormat::Gif)
            .map_err(|e| format!("Failed to save GIF thumbnail: {e}"))?;
        Ok(())
    })
    .await;

    match result {
        Ok(Ok(())) => true,
        Ok(Err(e)) => {
            tracing::warn!(path = %input_path.display(), error = %e, "Static GIF thumbnail failed");
            generate_placeholder_thumbnail(output_path, [50, 50, 50]).await
        }
        Err(e) => {
            tracing::warn!(path = %input_path.display(), error = %e, "GIF thumbnail task panicked");
            false
        }
    }
}

/// Extract a real video frame using FFmpeg and save as a JPEG thumbnail.
///
/// Preserves the original aspect ratio, scaling so the longest edge is at
/// most 512 px.  This avoids the double-crop that occurred when a square
/// thumbnail was displayed in the aspect-ratio-preserving justified grid.
///
/// Seeks to 10% of the video duration (at least 1 second in) to avoid
/// black intro frames.  For very short clips (≤ 1.5 s) it grabs the
/// first frame instead.  Falls back to a gray placeholder if FFmpeg fails.
async fn generate_video_thumbnail_ffmpeg(input_path: &Path, output_path: &Path) -> bool {
    let duration_secs = probe_duration(input_path).await.unwrap_or(10.0);
    let seek_to = if duration_secs <= 1.5 {
        0.0
    } else {
        f64::min(f64::max(duration_secs * 0.1, 1.0), duration_secs - 0.5)
    };

    // setsar=1 normalises non-square pixel aspect ratios before scaling.
    // force_original_aspect_ratio=decrease fits within 512×512 without cropping.
    let mut cmd = tokio::process::Command::new("ffmpeg");
    cmd.args(["-y", "-ss", &format!("{seek_to:.2}"), "-i"])
        .arg(input_path)
        .args([
            "-frames:v",
            "1",
            "-vf",
            "setsar=1,scale=512:512:force_original_aspect_ratio=decrease",
            "-q:v",
            "5",
        ])
        .arg(output_path)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    let result = status_with_timeout(&mut cmd, THUMBNAIL_TIMEOUT).await;

    match result {
        Ok(status) if status.success() && output_path.exists() => {
            tracing::debug!(path = %input_path.display(), "Generated video thumbnail via FFmpeg");
            true
        }
        Ok(status) => {
            tracing::warn!(
                path = %input_path.display(),
                exit_code = ?status.code(),
                "FFmpeg video thumbnail failed, using placeholder"
            );
            generate_placeholder_thumbnail(output_path, [30, 30, 30]).await
        }
        Err(e) => {
            tracing::warn!(
                path = %input_path.display(),
                error = %e,
                "FFmpeg not available or timed out for video thumbnail, using placeholder"
            );
            generate_placeholder_thumbnail(output_path, [30, 30, 30]).await
        }
    }
}

/// Frame-rate ceiling for animated GIF thumbnails. A source at or below it keeps
/// its own rate (see [`gif_thumbnail_filter`]).
const GIF_THUMB_MAX_FPS: f64 = 15.0;

/// The `-vf` graph for an animated GIF thumbnail (N3b, TODO §4e).
///
/// The old graph was `scale=512:512:…decrease,fps=15` with ffmpeg's default
/// palette, and on the live library it made thumbnails BIGGER than their
/// sources (a 47 MB "thumbnail" of a 21.7 MB 350×196 GIF; server-made GIF
/// thumbs averaged 4.2 MB) for three reasons, each fixed here:
///  - `scale=512:512:decrease` *upscales* anything smaller — most GIFs are.
///    `min(iw,512)` only ever shrinks.
///  - `fps=15` *duplicates* frames of a slower source (a 14.3 fps GIF grew
///    2.4×), so the cap is applied only when the source is faster.
///  - no palette: one shared `palettegen`/`paletteuse` pass keeps LZW effective.
pub(crate) fn gif_thumbnail_filter(source_fps: Option<f64>) -> String {
    let fps = match source_fps {
        Some(f) if f > GIF_THUMB_MAX_FPS + 0.5 => format!("fps={GIF_THUMB_MAX_FPS},"),
        _ => String::new(),
    };
    format!(
        "scale='min(iw,512)':'min(ih,512)':force_original_aspect_ratio=decrease,{fps}\
         split[a][b];[a]palettegen=stats_mode=diff[p];[b][p]paletteuse=dither=bayer:bayer_scale=5:diff_mode=rectangle"
    )
}

/// Whether a re-encoded GIF thumbnail is worth keeping over the source itself.
///
/// Re-encoding barely shrinks a GIF that is already small in pixels — its
/// bytes are its frames (measured live: 31 s at 25 fps stays ~11–16 MB whatever
/// the flags). A thumbnail that is not smaller than the file it previews costs
/// every client more than the file would, so the source wins ties.
pub(crate) fn reencoded_gif_thumb_wins(reencoded_len: u64, source_len: u64) -> bool {
    reencoded_len < source_len
}

/// Generate a scaled animated GIF thumbnail using FFmpeg.
///
/// See [`gif_thumbnail_filter`] for the graph. Frames are written opaque
/// (`-gifflags -transdiff-offsetting`): palettegen output with the muxer's
/// default inter-frame transparency rendered a white/black void at the loop
/// wrap on device (2026-06-30, `editing/ffmpeg.rs`). If the result is not
/// smaller than the source, the source GIF itself becomes the thumbnail — it
/// already animates, and every client plays a GIF thumbnail directly.
async fn generate_gif_thumbnail_ffmpeg(input_path: &Path, output_path: &Path) -> bool {
    let fps = probe_frame_rate(input_path).await;
    let mut cmd = tokio::process::Command::new("ffmpeg");
    cmd.args(["-y", "-i"])
        .arg(input_path)
        .args([
            "-vf",
            &gif_thumbnail_filter(fps),
            "-gifflags",
            "-transdiff-offsetting",
            "-loop",
            "0",
        ])
        .arg(output_path)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null());
    let result = status_with_timeout(&mut cmd, THUMBNAIL_TIMEOUT).await;

    match result {
        Ok(status) if status.success() && output_path.exists() => {}
        Ok(status) => {
            tracing::warn!(
                path = %input_path.display(),
                exit_code = ?status.code(),
                "FFmpeg animated GIF thumbnail failed"
            );
            return false;
        }
        Err(e) => {
            tracing::warn!(path = %input_path.display(), error = %e, "FFmpeg animated GIF thumbnail errored");
            return false;
        }
    }

    let (out_len, src_len) = match (
        tokio::fs::metadata(output_path).await,
        tokio::fs::metadata(input_path).await,
    ) {
        (Ok(o), Ok(s)) => (o.len(), s.len()),
        (o, s) => {
            // The encode succeeded; without sizes we cannot compare, so keep it.
            tracing::warn!(
                path = %input_path.display(),
                output_err = ?o.err(),
                source_err = ?s.err(),
                "GIF thumbnail size check failed — keeping the re-encode"
            );
            return true;
        }
    };
    if reencoded_gif_thumb_wins(out_len, src_len) {
        tracing::debug!(path = %input_path.display(), out_len, src_len, ?fps, "Generated animated GIF thumbnail via FFmpeg");
        return true;
    }
    match tokio::fs::copy(input_path, output_path).await {
        Ok(_) => {
            tracing::info!(
                path = %input_path.display(),
                reencoded = out_len,
                source = src_len,
                "GIF thumbnail re-encode was not smaller — using the source GIF"
            );
            true
        }
        Err(e) => {
            // The re-encode is still on disk and still a valid animated thumb.
            tracing::warn!(path = %input_path.display(), error = %e, "Copying the source GIF as its thumbnail failed — keeping the re-encode");
            true
        }
    }
}

/// The video stream's average frame rate, or `None` when ffprobe cannot say.
/// `None` means "do not cap" — capping blind is what used to duplicate frames.
pub(crate) async fn probe_frame_rate(path: &Path) -> Option<f64> {
    let mut cmd = tokio::process::Command::new("ffprobe");
    cmd.args([
        "-v",
        "error",
        "-select_streams",
        "v:0",
        "-show_entries",
        "stream=avg_frame_rate",
        "-of",
        "default=noprint_wrappers=1:nokey=1",
    ])
    .arg(path)
    .stdout(std::process::Stdio::piped())
    .stderr(std::process::Stdio::null());
    let output = match run_with_timeout(&mut cmd, FFPROBE_TIMEOUT).await {
        Ok(o) => o,
        Err(e) => {
            tracing::debug!(path = %path.display(), error = %e, "ffprobe frame rate failed");
            return None;
        }
    };
    parse_frame_rate(String::from_utf8_lossy(&output.stdout).trim())
}

/// Parse ffprobe's `num/den` (or a plain number). `0/0` and garbage are `None`.
pub(crate) fn parse_frame_rate(s: &str) -> Option<f64> {
    let rate = match s.split_once('/') {
        Some((n, d)) => {
            let (n, d) = (n.trim().parse::<f64>().ok()?, d.trim().parse::<f64>().ok()?);
            if d == 0.0 {
                return None;
            }
            n / d
        }
        None => s.parse::<f64>().ok()?,
    };
    (rate.is_finite() && rate > 0.0).then_some(rate)
}

/// Probe the duration of a media file using ffprobe.
pub async fn probe_duration(path: &Path) -> Option<f64> {
    let mut cmd = tokio::process::Command::new("ffprobe");
    cmd.args([
        "-v",
        "error",
        "-show_entries",
        "format=duration",
        "-of",
        "default=noprint_wrappers=1:nokey=1",
    ])
    .arg(path)
    .stdout(std::process::Stdio::piped())
    .stderr(std::process::Stdio::null());
    let output = run_with_timeout(&mut cmd, FFPROBE_TIMEOUT).await.ok()?;

    let s = String::from_utf8_lossy(&output.stdout);
    s.trim().parse::<f64>().ok()
}

/// Generate a solid-color 512×512 JPEG placeholder thumbnail.
pub async fn generate_placeholder_thumbnail(output_path: &Path, color: [u8; 3]) -> bool {
    let img = image::RgbImage::from_pixel(512, 512, image::Rgb(color));
    let mut buf = std::io::Cursor::new(Vec::new());
    if image::DynamicImage::ImageRgb8(img)
        .write_to(&mut buf, image::ImageFormat::Jpeg)
        .is_ok()
    {
        return tokio::fs::write(output_path, buf.into_inner())
            .await
            .is_ok();
    }
    false
}

/// Read the EXIF orientation tag from an image file and apply the
/// corresponding rotation/flip to the `DynamicImage`.
///
/// EXIF orientation values:
/// 1 = Normal
/// 2 = Flip horizontal
/// 3 = Rotate 180°
/// 4 = Flip vertical
/// 5 = Rotate 90° CW + flip horizontal
/// 6 = Rotate 90° CW       (most common portrait)
/// 7 = Rotate 90° CCW + flip horizontal
/// 8 = Rotate 90° CCW
pub(crate) fn apply_exif_orientation(path: &Path, img: image::DynamicImage) -> image::DynamicImage {
    let orientation = (|| -> Option<u32> {
        let file = std::fs::File::open(path).ok()?;
        let mut reader = std::io::BufReader::new(file);
        let exif = exif::Reader::new().read_from_container(&mut reader).ok()?;
        let field = exif.get_field(exif::Tag::Orientation, exif::In::PRIMARY)?;
        field.value.get_uint(0)
    })();

    tracing::debug!(
        "[thumbnail] EXIF orientation for {}: {:?} (1=normal, 6=90°CW, 8=90°CCW)",
        path.display(),
        orientation,
    );

    match orientation {
        Some(2) => img.fliph(),
        Some(3) => img.rotate180(),
        Some(4) => img.flipv(),
        Some(5) => img.rotate90().fliph(),
        Some(6) => img.rotate90(),
        Some(7) => img.rotate270().fliph(),
        Some(8) => img.rotate270(),
        _ => img, // 1 or missing — no rotation needed
    }
}

/// Apply EXIF orientation from raw image bytes (in-memory variant).
///
/// Same rotation/flip logic as [`apply_exif_orientation`] but reads the
/// EXIF tag from a byte slice instead of a file path.  Used by the
/// encryption migration pipeline where the file data is already in memory.
pub(crate) fn apply_exif_orientation_from_bytes(
    data: &[u8],
    img: image::DynamicImage,
) -> image::DynamicImage {
    let orientation = (|| -> Option<u32> {
        let mut cursor = std::io::Cursor::new(data);
        let exif = exif::Reader::new().read_from_container(&mut cursor).ok()?;
        let field = exif.get_field(exif::Tag::Orientation, exif::In::PRIMARY)?;
        field.value.get_uint(0)
    })();

    match orientation {
        Some(2) => img.fliph(),
        Some(3) => img.rotate180(),
        Some(4) => img.flipv(),
        Some(5) => img.rotate90().fliph(),
        Some(6) => img.rotate90(),
        Some(7) => img.rotate270().fliph(),
        Some(8) => img.rotate270(),
        _ => img,
    }
}

/// Read the EXIF orientation value from a file (0 if unreadable or absent).
fn read_exif_orientation(path: &Path) -> u32 {
    (|| -> Option<u32> {
        let file = std::fs::File::open(path).ok()?;
        let mut reader = std::io::BufReader::new(file);
        let exif = exif::Reader::new().read_from_container(&mut reader).ok()?;
        let field = exif.get_field(exif::Tag::Orientation, exif::In::PRIMARY)?;
        field.value.get_uint(0)
    })()
    .unwrap_or(0)
}

/// One-time startup task: regenerate thumbnails for photos whose source
/// image has an EXIF orientation ≥ 2 (i.e. needs rotation/flip).
///
/// Previous thumbnail generation did **not** apply EXIF orientation, so
/// portrait camera photos had landscape thumbnails. This task corrects
/// existing thumbnails and records a flag so it only runs once.
pub async fn repair_thumbnail_orientation(pool: &sqlx::SqlitePool, storage_root: &std::path::Path) {
    // Check one-time flag
    let done: Option<String> = sqlx::query_scalar(
        "SELECT value FROM server_settings WHERE key = 'thumb_orientation_repaired'",
    )
    .fetch_optional(pool)
    .await
    .ok()
    .flatten();
    if done.is_some() {
        return;
    }

    // Fetch all non-GIF image photos that have a file_path and thumb_path
    let rows: Vec<(String, String, String)> = sqlx::query_as(
        "SELECT id, file_path, thumb_path FROM photos \
         WHERE file_path != '' AND thumb_path IS NOT NULL \
         AND media_type = 'photo' AND mime_type != 'image/gif'",
    )
    .fetch_all(pool)
    .await
    .unwrap_or_default();

    let total = rows.len();
    if total == 0 {
        tracing::info!("[THUMB-REPAIR] No photos to check");
    } else {
        let mut repaired = 0u64;
        for (id, file_path, thumb_path) in &rows {
            let src = storage_root.join(file_path);
            let orient = tokio::task::spawn_blocking({
                let src = src.clone();
                move || read_exif_orientation(&src)
            })
            .await
            .unwrap_or(0);

            if orient >= 2 {
                let thumb_abs = storage_root.join(thumb_path);
                if generate_thumbnail_file(&src, &thumb_abs, "image/jpeg", None).await {
                    repaired += 1;
                    tracing::debug!(photo_id = %id, orientation = orient, "[THUMB-REPAIR] Regenerated thumbnail");
                }
            }
        }
        tracing::info!(
            "[THUMB-REPAIR] Checked {} photos, regenerated {} thumbnails",
            total,
            repaired
        );
    }

    // Record flag
    let _ = sqlx::query(
        "INSERT INTO server_settings (key, value) VALUES ('thumb_orientation_repaired', '1') \
         ON CONFLICT(key) DO UPDATE SET value = '1'",
    )
    .execute(pool)
    .await;
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_gif_graph_never_upscales_and_caps_only_faster_sources() {
        for fps in [
            None,
            Some(5.0),
            Some(10.0),
            Some(14.3),
            Some(15.4),
            Some(25.0),
        ] {
            let g = gif_thumbnail_filter(fps);
            assert!(
                g.starts_with(
                    "scale='min(iw,512)':'min(ih,512)':force_original_aspect_ratio=decrease,"
                ),
                "{g}"
            );
            assert!(g.contains("palettegen") && g.contains("paletteuse"), "{g}");
        }
        // The live 14.3 fps GIF grew 2.4x under a blanket fps=15.
        assert!(!gif_thumbnail_filter(Some(100.0 / 7.0)).contains("fps="));
        assert!(!gif_thumbnail_filter(None).contains("fps="));
        assert!(gif_thumbnail_filter(Some(25.0)).contains("fps=15,"));
    }

    #[test]
    fn a_reencode_must_be_strictly_smaller_than_its_source() {
        assert!(reencoded_gif_thumb_wins(99, 100));
        assert!(!reencoded_gif_thumb_wins(100, 100));
        assert!(!reencoded_gif_thumb_wins(47_289_429, 21_700_300));
    }

    #[test]
    fn frame_rates_parse_like_ffprobe_prints_them() {
        assert_eq!(parse_frame_rate("25/1"), Some(25.0));
        assert!((parse_frame_rate("100/7").unwrap() - 14.2857).abs() < 1e-3);
        assert_eq!(parse_frame_rate("12.5"), Some(12.5));
        assert_eq!(parse_frame_rate("0/0"), None);
        assert_eq!(parse_frame_rate("0/1"), None);
        assert_eq!(parse_frame_rate(""), None);
        assert_eq!(parse_frame_rate("N/A"), None);
    }

    /// A GIF made by ffmpeg's lavfi `testsrc2`, or `None` when ffmpeg is absent.
    fn make_gif(name: &str, size: &str, rate: u32, secs: u32) -> Option<std::path::PathBuf> {
        let path =
            std::env::temp_dir().join(format!("sp_gifthumb_{}_{name}.gif", std::process::id()));
        let _ = std::fs::remove_file(&path);
        let ok = std::process::Command::new("ffmpeg")
            .args(["-y", "-f", "lavfi", "-i"])
            .arg(format!("testsrc2=duration={secs}:size={size}:rate={rate}"))
            .args(["-loop", "0"])
            .arg(&path)
            .stdin(std::process::Stdio::null())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null())
            .status()
            .map(|s| s.success())
            .unwrap_or(false);
        (ok && std::fs::metadata(&path)
            .map(|m| m.len() > 0)
            .unwrap_or(false))
        .then_some(path)
    }

    fn frame_count(path: &Path) -> u64 {
        let out = std::process::Command::new("ffprobe")
            .args(["-v", "error", "-count_frames", "-select_streams", "v:0"])
            .args(["-show_entries", "stream=nb_read_frames", "-of", "csv=p=0"])
            .arg(path)
            .output()
            .expect("ffprobe");
        String::from_utf8_lossy(&out.stdout)
            .trim()
            .parse()
            .expect("frame count")
    }

    #[tokio::test]
    async fn a_small_gif_thumbnail_is_never_upscaled_nor_bigger_than_its_source() {
        let Some(src) = make_gif("small", "160x90", 10, 2) else {
            eprintln!("ffmpeg unavailable — skipping");
            return;
        };
        let out = src.with_extension("thumb.gif");
        assert!(generate_thumbnail_file(&src, &out, "image/gif", None).await);

        let dims = image::image_dimensions(&out).expect("thumbnail decodes");
        let src_len = std::fs::metadata(&src).unwrap().len();
        let out_len = std::fs::metadata(&out).unwrap().len();
        let (src_frames, out_frames) = (frame_count(&src), frame_count(&out));
        let same_bytes = std::fs::read(&src).unwrap() == std::fs::read(&out).unwrap();
        let _ = std::fs::remove_file(&src);
        let _ = std::fs::remove_file(&out);

        // Either a strictly smaller re-encode, or the source itself.
        assert!(
            out_len < src_len || same_bytes,
            "{out_len} B vs {src_len} B, same={same_bytes}"
        );
        assert_eq!(dims, (160, 90), "the old graph upscaled this to 512x288");
        assert!(
            out_len <= src_len,
            "thumbnail {out_len} B > source {src_len} B"
        );
        assert_eq!(
            out_frames, src_frames,
            "a 10 fps source must not gain frames"
        );
        assert!(out_frames > 1, "the thumbnail must still animate");
    }

    #[tokio::test]
    async fn a_fast_gif_thumbnail_is_capped_at_15_fps() {
        // Big enough that the downscaled re-encode beats the source, so the
        // re-encode (and its cap) is what ships rather than the source copy.
        let Some(src) = make_gif("fast", "1024x576", 30, 2) else {
            eprintln!("ffmpeg unavailable — skipping");
            return;
        };
        let out = src.with_extension("thumb.gif");
        assert!(generate_thumbnail_file(&src, &out, "image/gif", None).await);
        let (src_frames, out_frames) = (frame_count(&src), frame_count(&out));
        let src_len = std::fs::metadata(&src).unwrap().len();
        let out_len = std::fs::metadata(&out).unwrap().len();
        let _ = std::fs::remove_file(&src);
        let _ = std::fs::remove_file(&out);

        assert_eq!(src_frames, 60);
        assert!(
            out_len < src_len,
            "precondition: the re-encode won ({out_len} vs {src_len})"
        );
        assert!(out_frames <= 31, "2 s at 15 fps, got {out_frames} frames");
        assert!(out_frames > 1);
    }

    #[tokio::test]
    async fn a_large_gif_thumbnail_fits_512() {
        let Some(src) = make_gif("large", "1024x576", 5, 1) else {
            eprintln!("ffmpeg unavailable — skipping");
            return;
        };
        let out = src.with_extension("thumb.gif");
        assert!(generate_thumbnail_file(&src, &out, "image/gif", None).await);
        let dims = image::image_dimensions(&out).expect("thumbnail decodes");
        let _ = std::fs::remove_file(&src);
        let _ = std::fs::remove_file(&out);
        assert_eq!(dims, (512, 288));
    }
}
