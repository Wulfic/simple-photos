package com.simplephotos.ui.screens.securegallery

import com.simplephotos.data.SecureSmartAlbums
import com.simplephotos.data.remote.dto.SecureGallery
import com.simplephotos.data.remote.dto.SecureGalleryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** V1: where a secure "Open in new window" link lands after unlock. */
class SecureDeepLinkTest {

    private fun item(id: String, burstId: String? = null) =
        SecureGalleryItem(id = id, blobId = "blob-$id", addedAt = "", burstId = burstId)

    private fun gallery(id: String) = SecureGallery(id = id, name = "G $id", createdAt = "", itemCount = 0)

    @Test
    fun `an album id names that album, a smart id the smart album, anything else nothing`() {
        val galleries = listOf(gallery("lib"), gallery("a1"))
        assertEquals(SecureDeepLink.Target.Album(galleries[1]), SecureDeepLink.target("a1", galleries))
        assertEquals(
            SecureDeepLink.Target.Smart(SecureSmartAlbums.VIDEOS),
            SecureDeepLink.target(SecureSmartAlbums.VIDEOS, galleries),
        )
        assertEquals(SecureDeepLink.Target.Missing, SecureDeepLink.target("deleted", galleries))
    }

    @Test
    fun `an item on its own page opens that page`() {
        val display = listOf(item("x"), item("y"), item("z"))
        assertEquals(1, SecureDeepLink.pageFor(display, display, "y"))
    }

    @Test
    fun `a burst frame opens its burst's cover page`() {
        val all = listOf(item("x"), item("cover", "b1"), item("frame2", "b1"), item("z"))
        val display = listOf(all[0], all[1], all[3]) // bursts collapsed to the cover
        assertEquals(1, SecureDeepLink.pageFor(display, all, "frame2"))
    }

    @Test
    fun `an item not in the view opens nothing`() {
        val display = listOf(item("x"))
        assertNull(SecureDeepLink.pageFor(display, display, "gone"))
        assertNull(SecureDeepLink.pageFor(emptyList(), emptyList(), "x"))
    }
}
