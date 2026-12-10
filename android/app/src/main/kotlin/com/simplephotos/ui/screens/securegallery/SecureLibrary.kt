/**
 * The Secure Gallery (L1, TODO.md §4f; server migration 048) — the decisions
 * the secure screens need from it, kept pure so they are JVM-unit-testable.
 *
 * Every secured photo lives in the user's one gallery of kind `library`; custom
 * secure albums are subsets of it. Mirrors `web/src/gallery/secureLibrary.ts`
 * and the L1 branch of web's `planSecureRemoval`, so both clients agree on what
 * each view offers and what each removal means.
 */
package com.simplephotos.ui.screens.securegallery

import com.simplephotos.data.SecureSmartAlbums
import com.simplephotos.data.remote.dto.SecureGallery
import com.simplephotos.data.remote.dto.SecureGalleryItem
import com.simplephotos.data.remote.dto.isLibrary
import com.simplephotos.ui.screens.album.AlbumRemoval
import com.simplephotos.ui.screens.album.SecureRemovalVerdict

/**
 * - [LIBRARY]: the Secure Gallery — Import from the regular gallery; selection
 *   can be added to albums or moved out of Secure.
 * - [SMART]: a filter over the Secure Gallery (Photos/GIFs/…) — same actions,
 *   minus Import.
 * - [ALBUM]: a custom album — add photos FROM the Secure Gallery; selection can
 *   be added to other albums or removed from this one; the album can be deleted.
 */
enum class SecureViewKind { LIBRARY, SMART, ALBUM }

/** Which removal a confirmation describes. [LEGACY] = a server older than migration 048. */
enum class SecureRemovalMode { LIBRARY, ALBUM, LEGACY }

data class SecureRemovalDecision(
    val verdict: SecureRemovalVerdict,
    val mode: SecureRemovalMode,
)

object SecureLibrary {

    /** The Secure Gallery (null on a pre-048 server) and the custom albums, list order kept. */
    fun split(galleries: List<SecureGallery>): Pair<SecureGallery?, List<SecureGallery>> =
        galleries.firstOrNull { it.isLibrary } to galleries.filterNot { it.isLibrary }

    fun viewKind(openId: String, libraryId: String?): SecureViewKind = when {
        libraryId != null && openId == libraryId -> SecureViewKind.LIBRARY
        SecureSmartAlbums.isSmart(openId) -> SecureViewKind.SMART
        else -> SecureViewKind.ALBUM
    }

    /**
     * Secure Gallery photos not yet in the open album — what its "Add photos"
     * picker offers. Matched on `blobId`: both feeds publish the same id for one
     * photo (the server's `SECURE_ITEM_PUBLISHED_BLOB_ID`).
     */
    fun addableToAlbum(
        libraryItems: List<SecureGalleryItem>,
        albumItems: List<SecureGalleryItem>,
    ): List<SecureGalleryItem> {
        val inAlbum = albumItems.mapTo(HashSet()) { it.blobId }
        return libraryItems.filter { it.blobId !in inAlbum }
    }

    /**
     * What removing [expanded] (already burst-expanded) means, and the prompt
     * that says so.
     *
     * With a Secure Gallery the answer needs no membership counting: rows that
     * all live in the library = "Move out of Secure" (the server drops every
     * membership and the photos return); rows that all live in albums = un-file
     * (the library keeps them secure). Anything else — no library, a row with no
     * owning gallery, or a batch mixing both — falls back to the Z1e count path,
     * which refuses on unknown membership rather than guessing.
     *
     * [fallbackGalleryId] is the open real gallery, for a row that predates
     * `gallery_id`; [albumName] names the open album (null in a smart view).
     */
    fun removalDecision(
        expanded: List<SecureGalleryItem>,
        libraryId: String?,
        fallbackGalleryId: String?,
        albumName: String?,
    ): SecureRemovalDecision {
        val owning = expanded.map { it.galleryId ?: fallbackGalleryId }
        if (libraryId != null && expanded.isNotEmpty() && owning.all { it != null }) {
            if (owning.all { it == libraryId }) {
                return SecureRemovalDecision(
                    AlbumRemoval.moveOutOfSecurePrompt(expanded.size),
                    SecureRemovalMode.LIBRARY,
                )
            }
            if (owning.none { it == libraryId }) {
                return SecureRemovalDecision(
                    AlbumRemoval.secureAlbumRemovalPrompt(expanded.size, albumName),
                    SecureRemovalMode.ALBUM,
                )
            }
        }
        val memberships = expanded.mapIndexed { i, item ->
            // No owning album means we cannot even name the membership set to
            // count, which is unknown — not zero.
            owning[i]?.let { AlbumRemoval.otherSecureAlbumCount(item.galleries, it) }
        }
        val legacyName = albumName ?: expanded.mapNotNull { it.galleryName }.distinct().singleOrNull()
        return SecureRemovalDecision(
            AlbumRemoval.secureRemovalPrompt(memberships, legacyName),
            SecureRemovalMode.LEGACY,
        )
    }
}
