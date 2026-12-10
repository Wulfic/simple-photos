//! Shared media file utilities — extension detection, MIME mapping.
//!
//! Used by both `photos` and `setup` modules to avoid duplication.
//!
//! Browser-native formats are supported directly.  Non-native formats that
//! can be converted via FFmpeg (HEIC, MKV, TIFF, etc.) are also accepted
//! and converted during import — see [`crate::conversion`].

/// Valid media file extensions — browser-native formats only.
pub const MEDIA_EXTENSIONS: &[&str] = &[
    // Images (all natively renderable by modern browsers)
    "jpg", "jpeg", "png", "gif", "webp", "avif", "bmp", "ico",
    // Videos (universally playable in <video>)
    "mp4", "webm", // Audio (universally playable in <audio>)
    "mp3", "flac", "ogg", "wav",
];

/// Check whether a filename has a recognised media extension.
/// O(n) linear scan is fine for ~15 extensions; only used during import scans,
/// not in hot request paths.
pub fn is_media_file(name: &str) -> bool {
    let lower = name.to_lowercase();
    MEDIA_EXTENSIONS
        .iter()
        .any(|ext| lower.ends_with(&format!(".{ext}")))
}

/// Returns `true` when the filename is either a native media format
/// OR a convertible format (HEIC, MKV, TIFF, etc.) that the conversion
/// pipeline can handle.
pub fn is_importable_file(name: &str) -> bool {
    is_media_file(name) || crate::conversion::is_convertible(name)
}

/// Returns `true` when the filename extension is a supported media format.
pub fn is_supported_extension(name: &str) -> bool {
    let ext = name.rsplit('.').next().unwrap_or("").to_lowercase();
    MEDIA_EXTENSIONS.contains(&ext.as_str())
}

// ── Google Photos Takeout "-edited" de-duplication ───────────────────────────
//
// Google Photos Takeout ships BOTH the unedited original (`IMG_1234.jpg`) and a
// baked-in edited copy (`IMG_1234-edited.jpg`) for every edited photo. We keep
// the edited pixels and drop the original. This is the single source of truth
// for that rule on the server — every import path (bulk ingest, autoscan
// registration, and the legacy import scan) routes through it so dedup behaves
// identically everywhere instead of being reimplemented per path. The web
// client mirrors it in `web/src/utils/media.ts::dedupeGooglePhotosEdits` (the
// two languages can't share code, but the rule and tests are kept in lockstep).

/// The Google Photos "-edited" suffix, matched case-insensitively immediately
/// before the file extension.
const EDITED_SUFFIX: &str = "-edited";

/// If `name` is a Google Photos Takeout "-edited" variant, return the original
/// filename it derives from (`IMG_1234.jpg` for `IMG_1234-edited.jpg`). Returns
/// `None` for anything that isn't an edited variant. The suffix match is
/// case-insensitive and must sit immediately before the extension; `get`
/// returns `None` on a non-char-boundary so this stays panic-free for multibyte
/// filenames.
pub fn original_name_for_edited(name: &str) -> Option<String> {
    let (stem, ext) = name.rsplit_once('.')?;
    let cut = stem.len().checked_sub(EDITED_SUFFIX.len())?;
    if stem.get(cut..)?.eq_ignore_ascii_case(EDITED_SUFFIX) {
        Some(format!("{}.{}", &stem[..cut], ext))
    } else {
        None
    }
}

/// Given an iterator of filenames, return the lowercased original names implied
/// by every "-edited" file present (`img_1234.jpg` for `IMG_1234-edited.jpg`).
/// Callers drop any file whose lowercased name is in this set, keeping the
/// edited copy — so an implied original that isn't actually present is simply a
/// no-op for the filter. Empty when there are no "-edited" files.
pub fn edited_shadowed_originals<'a, I>(names: I) -> std::collections::HashSet<String>
where
    I: IntoIterator<Item = &'a str>,
{
    names
        .into_iter()
        .filter_map(original_name_for_edited)
        .map(|o| o.to_lowercase())
        .collect()
}

/// Map a filename extension to its MIME type.
pub fn mime_from_extension(name: &str) -> &'static str {
    let ext = name.rsplit('.').next().unwrap_or("").to_lowercase();
    match ext.as_str() {
        "jpg" | "jpeg" => "image/jpeg",
        "png" => "image/png",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "avif" => "image/avif",
        "bmp" => "image/bmp",
        "ico" => "image/x-icon",
        "mp4" => "video/mp4",
        "webm" => "video/webm",
        "mp3" => "audio/mpeg",
        "flac" => "audio/flac",
        "ogg" => "audio/ogg",
        "wav" => "audio/wav",
        // Unknown extension — return generic binary MIME type
        _ => "application/octet-stream",
    }
}

/// Classify a database `media_type` (`photo | gif | video | audio`) from a MIME
/// type. Single source of truth for the derivation that every import path
/// previously reimplemented inline. Note this is only as reliable as the MIME
/// itself — extension-derived MIMEs miss content-renamed files, so callers with
/// the file bytes on hand should follow up with [`animated_override`].
pub fn media_type_from_mime(mime: &str) -> &'static str {
    if mime.starts_with("video/") {
        "video"
    } else if mime.starts_with("audio/") {
        "audio"
    } else if mime == "image/gif" {
        "gif"
    } else {
        "photo"
    }
}

/// The 6-byte GIF signature (`GIF87a` / `GIF89a`) that opens every GIF file.
/// `header` need only contain the leading bytes of the file.
pub fn is_gif_header(header: &[u8]) -> bool {
    header.starts_with(b"GIF87a") || header.starts_with(b"GIF89a")
}

/// True when `header` opens an **animated** WebP: a `RIFF….WEBP` container
/// whose first chunk is the extended `VP8X` header with the animation flag
/// (bit 1 of byte 20) set. Needs the first 21 bytes; anything shorter is not
/// animated. A still WebP (`VP8 `/`VP8L`, or `VP8X` without the flag) is false.
pub fn is_animated_webp_header(header: &[u8]) -> bool {
    header.len() > 20
        && &header[0..4] == b"RIFF"
        && &header[8..12] == b"WEBP"
        && &header[12..16] == b"VP8X"
        && header[20] & 0x02 != 0
}

/// Bytes of leading content [`animated_override`] needs to see.
pub const ANIMATION_SNIFF_BYTES: usize = 32;

/// Content-based rescue of **animated images** (#14, O1). `media_type = 'gif'`
/// means "animated image": the GIF album, the tile badge and grid autoplay key
/// on it. Extension- and MIME-based classification misses
/// - GIFs that were renamed (`funny.jpg`), delivered with a generic MIME, or
///   tagged by an extension-based MediaStore on the phone (#14, O1), and
/// - animated WebP, which an `image/webp` MIME classifies as a still photo
///   (O1: ≈807 of them on CT132, 12-03).
///
/// When `header` (the leading [`ANIMATION_SNIFF_BYTES`] of the content) is one
/// of those but `current_media_type` says otherwise, returns the corrected
/// `(content mime, "gif")`; `None` when no correction is needed. The MIME is
/// the content's own — `image/gif` or `image/webp` — so everything that needs
/// GIF *bytes* (ffmpeg render, animated thumbnails) can keep keying on
/// `mime_type = 'image/gif'`. Only ever upgrades an image; never touches
/// `video`/`audio`.
pub fn animated_override(
    current_media_type: &str,
    header: &[u8],
) -> Option<(&'static str, &'static str)> {
    if matches!(current_media_type, "gif" | "video" | "audio") {
        return None;
    }
    if is_gif_header(header) {
        Some(("image/gif", "gif"))
    } else if is_animated_webp_header(header) {
        Some(("image/webp", "gif"))
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn original_name_for_edited_recovers_base() {
        assert_eq!(
            original_name_for_edited("IMG_1234-edited.jpg").as_deref(),
            Some("IMG_1234.jpg")
        );
        // Case-insensitive suffix; base keeps its original casing.
        assert_eq!(
            original_name_for_edited("photo-EDITED.JPG").as_deref(),
            Some("photo.JPG")
        );
        // Plain originals aren't edited variants.
        assert_eq!(original_name_for_edited("IMG_1234.jpg"), None);
        // "-edited" must sit right before the extension, not mid-name.
        assert_eq!(original_name_for_edited("my-edited-photo.jpg"), None);
        // No extension → no match (and no panic).
        assert_eq!(original_name_for_edited("noext-edited"), None);
    }

    #[test]
    fn edited_shadowed_originals_flags_implied_originals() {
        let names = [
            "IMG_1.jpg",
            "IMG_1-edited.jpg",
            "IMG_2.jpg",
            "solo-edited.png",
        ];
        let shadowed = edited_shadowed_originals(names.iter().copied());
        // Every "-edited" file contributes its implied original (lowercased).
        assert!(shadowed.contains("img_1.jpg"));
        assert!(shadowed.contains("solo.png"));
        // A plain file with no "-edited" sibling is never in the set.
        assert!(!shadowed.contains("img_2.jpg"));
        assert_eq!(shadowed.len(), 2);
        // The point of the filter: only names actually PRESENT get dropped, so
        // `solo.png` (absent) is a no-op while `IMG_1.jpg` (present) is dropped.
        let kept: Vec<&str> = names
            .iter()
            .copied()
            .filter(|n| !shadowed.contains(&n.to_lowercase()))
            .collect();
        assert_eq!(
            kept,
            vec!["IMG_1-edited.jpg", "IMG_2.jpg", "solo-edited.png"]
        );
    }

    #[test]
    fn edited_shadowed_originals_is_case_insensitive() {
        // On-disk casing differs between the original and its edited sibling.
        let names = ["Photo.JPG", "photo-edited.jpg"];
        let shadowed = edited_shadowed_originals(names.iter().copied());
        assert!(shadowed.contains("photo.jpg"));
    }

    #[test]
    fn media_type_from_mime_classifies_all_categories() {
        assert_eq!(media_type_from_mime("image/jpeg"), "photo");
        assert_eq!(media_type_from_mime("image/png"), "photo");
        assert_eq!(media_type_from_mime("image/gif"), "gif");
        assert_eq!(media_type_from_mime("video/mp4"), "video");
        assert_eq!(media_type_from_mime("audio/mpeg"), "audio");
        // Unknown/generic MIME falls back to photo (an image we couldn't name).
        assert_eq!(media_type_from_mime("application/octet-stream"), "photo");
    }

    #[test]
    fn is_gif_header_matches_both_signatures() {
        assert!(is_gif_header(b"GIF89a\x00\x01"));
        assert!(is_gif_header(b"GIF87a rest of file"));
        // Not a GIF.
        assert!(!is_gif_header(b"\xFF\xD8\xFF\xE0JFIF")); // JPEG
        assert!(!is_gif_header(b"\x89PNG\r\n\x1a\n")); // PNG
        assert!(!is_gif_header(b"GIF")); // truncated — must be the full 6-byte magic
        assert!(!is_gif_header(b"")); // empty
    }

    /// The first 32 bytes of a WebP whose VP8X flags byte is `flags`.
    fn webp_vp8x(flags: u8) -> Vec<u8> {
        let mut h = b"RIFF".to_vec();
        h.extend_from_slice(&[0, 16, 0, 0]);
        h.extend_from_slice(b"WEBPVP8X");
        h.extend_from_slice(&[10, 0, 0, 0]);
        h.push(flags);
        h.extend_from_slice(&[0u8; 11]);
        h
    }

    #[test]
    fn animated_webp_header_needs_the_animation_flag() {
        assert!(is_animated_webp_header(&webp_vp8x(0x02)));
        assert!(is_animated_webp_header(&webp_vp8x(0x12))); // animation + alpha
        assert!(!is_animated_webp_header(&webp_vp8x(0x10))); // alpha only: still
                                                             // A simple (lossy `VP8 `) WebP is never animated, whatever byte 20 holds.
        let mut lossy = webp_vp8x(0x02);
        lossy[12..16].copy_from_slice(b"VP8 ");
        assert!(!is_animated_webp_header(&lossy));
        assert!(!is_animated_webp_header(&webp_vp8x(0x02)[..20])); // too short to tell
        assert!(!is_animated_webp_header(b"GIF89a"));
    }

    #[test]
    fn animated_override_tags_animated_webp_as_gif_keeping_its_mime() {
        assert_eq!(
            animated_override("photo", &webp_vp8x(0x02)),
            Some(("image/webp", "gif"))
        );
        assert_eq!(animated_override("photo", &webp_vp8x(0x10)), None);
        assert_eq!(animated_override("gif", &webp_vp8x(0x02)), None);
        assert_eq!(animated_override("video", &webp_vp8x(0x02)), None);
    }

    #[test]
    fn gif_override_rescues_misclassified_gif() {
        // A GIF whose extension/MIME made it look like a plain photo.
        assert_eq!(
            animated_override("photo", b"GIF89a...."),
            Some(("image/gif", "gif"))
        );
        // Already correctly a gif — no override churn.
        assert_eq!(animated_override("gif", b"GIF89a...."), None);
        // A real photo stays a photo.
        assert_eq!(animated_override("photo", b"\xFF\xD8\xFF\xE0"), None);
        // Never reclassify video/audio off a stray GIF signature.
        assert_eq!(animated_override("video", b"GIF89a...."), None);
        assert_eq!(animated_override("audio", b"GIF89a...."), None);
    }
}
