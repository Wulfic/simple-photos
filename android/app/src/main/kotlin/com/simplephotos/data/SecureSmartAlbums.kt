/**
 * Secure smart albums — the built-in synthetic albums (Recently Added / Photos /
 * GIFs / Videos / Audio) derived from the Secure Gallery feed (L1; the aggregate
 * feed on a server older than migration 048). Membership is a pure function of
 * each item's `media_type` — except Recently Added (Q8), which is the main
 * library's rule: the [RECENT_TILE_LIMIT] most recently added tiles. Nothing is
 * stored.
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
    /** Tiles in Recently Added — the main library's limit (web `smart-recent`). */
    const val RECENT_TILE_LIMIT = 100

    const val RECENT = "secure-smart-recent"
    const val PHOTOS = "secure-smart-photos"
    const val GIFS = "secure-smart-gifs"
    const val VIDEOS = "secure-smart-videos"
    const val AUDIO = "secure-smart-audio"

    private data class Def(
        val id: String,
        val label: String,
        /** Order by `added_at` DESC and keep [RECENT_TILE_LIMIT] tiles (Q8). */
        val recent: Boolean = false,
        // Last, so the defs below can pass it as a trailing lambda.
        val matches: (SecureGalleryItem) -> Boolean,
    )

    // Ordered: Recently Added (pinned first, like the main library's) → Photos →
    // GIFs → Videos → Audio. `PHOTOS` mirrors
    // the main gallery's `smart-photos` (includes GIFs) and adopts NULL
    // media_type (backup servers with no clone photos row) so nothing vanishes.
    private val DEFS = listOf(
        // No derived "Secure Gallery" (L1): it is a real gallery the server
        // always lists; these are filters over its items.
        Def(RECENT, "Recently Added", recent = true) { true },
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
        return if (def.recent) recentlyAdded(items) else items.filter(def.matches)
    }

    /**
     * Recently Added's members (Q8): stable-sorted by `added_at` DESC, then the
     * first [RECENT_TILE_LIMIT] TILES — a burst is one tile, as on screen — with
     * every frame of a kept burst, so the screen's burst collapse and frame count
     * still see the whole burst. A burst first reached past the limit is dropped
     * whole. `added_at` is compared as text: RFC 3339 UTC from the server, whose
     * own `ORDER BY gi.added_at` compares it the same way; ties keep feed order.
     */
    private fun recentlyAdded(items: List<SecureGalleryItem>): List<SecureGalleryItem> {
        val kept = HashSet<String>()
        val out = ArrayList<SecureGalleryItem>()
        for (item in items.sortedByDescending { it.addedAt }) {
            val tile = item.burstId?.let { "burst:$it" } ?: "item:${item.id}"
            if (tile !in kept) {
                if (kept.size >= RECENT_TILE_LIMIT) continue
                kept.add(tile)
            }
            out.add(item)
        }
        return out
    }

    /** Tiles in a member list: a burst counts once. */
    private fun tileCount(items: List<SecureGalleryItem>): Int =
        items.count { it.burstId == null } + items.mapNotNullTo(HashSet()) { it.burstId }.size

    /**
     * Compute the visible smart albums from the aggregate feed. Only non-empty
     * types are returned. [items] is assumed to be in the server's feed order —
     * the photo's date, newest first (TODO §4c P2; it was `added_at DESC`) — so the
     * first match per def is the newest photo = cover.
     * `count` is the raw membership count (bursts NOT collapsed) — except
     * Recently Added, like the main library's: its count is the tiles it shows
     * (≤ [RECENT_TILE_LIMIT]) and its cover the newest added.
     */
    fun compute(items: List<SecureGalleryItem>): List<SecureSmartAlbum> {
        val out = mutableListOf<SecureSmartAlbum>()
        for (def in DEFS) {
            if (def.recent) {
                val members = recentlyAdded(items)
                if (members.isNotEmpty()) {
                    out.add(SecureSmartAlbum(def.id, def.label, tileCount(members), members.first()))
                }
                continue
            }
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
