/**
 * Secure smart albums — the built-in synthetic albums (Photos / GIFs / Videos /
 * Audio) derived from the Secure Gallery feed (L1; the aggregate feed on a server
 * older than migration 048). Membership
 * is a pure function of each item's `media_type`; nothing is stored.
 *
 * Mirrors the web `secureSmartAlbums.ts`. The `secure-smart-*` id namespace
 * deliberately never collides with the main gallery's `smart-*` ids.
 */
package com.simplephotos.data

import com.simplephotos.data.remote.dto.SecureGalleryItem

/** A computed, visible secure smart album (only produced when count > 0). */
data class SecureSmartAlbum(
    val id: String,
    val label: String,
    val count: Int,
    /** Newest matching item — its thumbnail becomes the album cover. */
    val coverItem: SecureGalleryItem,
)

object SecureSmartAlbums {
    const val PHOTOS = "secure-smart-photos"
    const val GIFS = "secure-smart-gifs"
    const val VIDEOS = "secure-smart-videos"
    const val AUDIO = "secure-smart-audio"

    private data class Def(
        val id: String,
        val label: String,
        val matches: (SecureGalleryItem) -> Boolean,
    )

    // Ordered: Photos → GIFs → Videos → Audio. `PHOTOS` mirrors
    // the main gallery's `smart-photos` (includes GIFs) and adopts NULL
    // media_type (backup servers with no clone photos row) so nothing vanishes.
    private val DEFS = listOf(
        // No derived "Secure Gallery" (L1): it is a real gallery the server
        // always lists; these are filters over its items.
        Def(PHOTOS, "Photos") {
            it.mediaType == "photo" || it.mediaType == "gif" || it.mediaType == null
        },
        Def(GIFS, "GIFs") { it.mediaType == "gif" },
        Def(VIDEOS, "Videos") { it.mediaType == "video" },
        Def(AUDIO, "Audio") { it.mediaType == "audio" },
    )

    /** True when [id] names one of the built-in secure smart albums. */
    fun isSmart(id: String?): Boolean = id != null && DEFS.any { it.id == id }

    /** Display label for a smart album id, or null if not a smart id. */
    fun labelOf(id: String): String? = DEFS.firstOrNull { it.id == id }?.label

    /** Filter the aggregate feed down to one smart album's members. */
    fun filter(items: List<SecureGalleryItem>, id: String): List<SecureGalleryItem> {
        val def = DEFS.firstOrNull { it.id == id } ?: return emptyList()
        return items.filter(def.matches)
    }

    /**
     * Compute the visible smart albums from the aggregate feed. Only non-empty
     * types are returned. [items] is assumed to be in the server's feed order —
     * the photo's date, newest first (TODO §4c P2; it was `added_at DESC`) — so the
     * first match per def is the newest photo = cover.
     * `count` is the raw membership count (bursts NOT collapsed).
     */
    fun compute(items: List<SecureGalleryItem>): List<SecureSmartAlbum> {
        val out = mutableListOf<SecureSmartAlbum>()
        for (def in DEFS) {
            var count = 0
            var cover: SecureGalleryItem? = null
            for (item in items) {
                if (!def.matches(item)) continue
                count++
                if (cover == null) cover = item // first match = newest
            }
            val c = cover
            if (count > 0 && c != null) {
                out.add(SecureSmartAlbum(def.id, def.label, count, c))
            }
        }
        return out
    }
}
