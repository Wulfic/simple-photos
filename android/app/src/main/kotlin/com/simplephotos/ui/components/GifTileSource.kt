/**
 * What a grid tile should load so a GIF ANIMATES (G, TODO.md §4f).
 *
 * Owner, 2026-12-01: GIFs autoplay in every grid. A tile animates only when
 * Coil is handed GIF bytes, and the cheap sources are not always GIFs:
 * phone uploads store a still JPEG first frame as the thumbnail (N10), and
 * `PhotoRepository.saveThumbnailToDisk` names a thumbnail `.gif` only when its
 * bytes ARE a GIF — so the extension is a free, exact answer.
 *
 * Mirrors web `ThumbnailTile`'s `needsFullGifLoad`: when no cheap source
 * animates, load the full GIF. Pure, so the order is JVM-tested.
 */
package com.simplephotos.ui.components

sealed interface GifTileSource {
    /** The original on this device (`content://` or a file path). */
    data class Local(val path: String) : GifTileSource

    /** The cached thumbnail, which is itself an animated GIF. */
    data class AnimatedThumb(val path: String) : GifTileSource

    /**
     * Nothing cheap animates: fetch the full GIF. [stillThumbPath] is shown
     * until it arrives (and if it never does).
     */
    data class NeedsFull(val serverBlobId: String, val stillThumbPath: String?) : GifTileSource

    /** Not a GIF, or a GIF with no way to animate it: the normal thumbnail path. */
    data object NotAnimatable : GifTileSource

    companion object {
        fun resolve(
            mediaType: String?,
            localPath: String?,
            thumbnailPath: String?,
            serverBlobId: String?,
        ): GifTileSource {
            if (mediaType != "gif") return NotAnimatable
            if (!localPath.isNullOrEmpty()) return Local(localPath)
            if (thumbnailPath != null && thumbnailPath.endsWith(".gif", ignoreCase = true)) {
                return AnimatedThumb(thumbnailPath)
            }
            if (!serverBlobId.isNullOrEmpty()) return NeedsFull(serverBlobId, thumbnailPath)
            return NotAnimatable
        }
    }
}
