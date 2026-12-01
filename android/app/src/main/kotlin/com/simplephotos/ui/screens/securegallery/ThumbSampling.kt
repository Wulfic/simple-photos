package com.simplephotos.ui.screens.securegallery

/** Longest edge, in px, a secure grid/cover/filmstrip thumbnail is decoded to. */
const val THUMB_DECODE_MAX_EDGE = 768

/**
 * `BitmapFactory.Options.inSampleSize` for decoding a [width]×[height] image so
 * its longest edge is at most [maxEdge] — the largest power of two that still
 * keeps the longest edge ≥ [maxEdge], i.e. never below what the tile shows.
 *
 * Secure tiles decoded every thumbnail at full size on the main thread (N3);
 * thumbnails are normally ≤ 512 px (sample 1, nothing changes), but a legacy
 * row whose "thumbnail" is really a photo must not allocate a 48 MB bitmap per
 * tile. Unknown bounds (≤ 0) decode as-is.
 */
fun thumbSampleSize(width: Int, height: Int, maxEdge: Int = THUMB_DECODE_MAX_EDGE): Int {
    if (width <= 0 || height <= 0 || maxEdge <= 0) return 1
    val longest = maxOf(width, height)
    var sample = 1
    while (longest / (sample * 2) >= maxEdge) sample *= 2
    return sample
}
