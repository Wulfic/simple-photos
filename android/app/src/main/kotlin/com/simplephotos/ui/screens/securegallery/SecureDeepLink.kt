/**
 * Where a `secure_item/{albumId}/{itemId}` deep link lands (V1 — a secure photo
 * opened in a new window). Pure, so the part that can be wrong is JVM-tested.
 *
 * The link is only read after the user has unlocked: `SecureGalleryScreen`
 * shows the password gate first, and the ViewModel applies the link once the
 * gallery list is in.
 */
package com.simplephotos.ui.screens.securegallery

import com.simplephotos.data.SecureSmartAlbums
import com.simplephotos.data.remote.dto.SecureGallery
import com.simplephotos.data.remote.dto.SecureGalleryItem

internal object SecureDeepLink {

    /** What the link's album id names. */
    sealed interface Target {
        /** A real secure album, or the Secure Gallery itself. */
        data class Album(val gallery: SecureGallery) : Target
        /** A built-in secure smart album (a filter over the Secure Gallery). */
        data class Smart(val id: String) : Target
        /** Nothing by that id — deleted since the link was made, or forged. */
        data object Missing : Target
    }

    fun target(albumId: String, galleries: List<SecureGallery>): Target {
        if (SecureSmartAlbums.isSmart(albumId)) return Target.Smart(albumId)
        return galleries.firstOrNull { it.id == albumId }?.let { Target.Album(it) } ?: Target.Missing
    }

    /**
     * The viewer page that shows [itemId], or null when it isn't in the view.
     *
     * The pager pages over [displayItems] (bursts collapsed to their cover), so a
     * link to a burst frame — the viewer's burst strip can show any frame — lands
     * on its burst's cover page. [allItems] is the un-collapsed list, the only
     * place a non-cover frame can be found.
     */
    fun pageFor(
        displayItems: List<SecureGalleryItem>,
        allItems: List<SecureGalleryItem>,
        itemId: String,
    ): Int? {
        val direct = displayItems.indexOfFirst { it.id == itemId }
        if (direct >= 0) return direct
        val burst = allItems.firstOrNull { it.id == itemId }?.burstId?.takeIf { it.isNotEmpty() }
            ?: return null
        return displayItems.indexOfFirst { it.burstId == burst }.takeIf { it >= 0 }
    }
}
