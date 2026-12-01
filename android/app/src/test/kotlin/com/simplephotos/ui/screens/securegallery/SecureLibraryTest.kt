package com.simplephotos.ui.screens.securegallery

import com.simplephotos.data.SecureSmartAlbums
import com.simplephotos.data.remote.dto.SecureGallery
import com.simplephotos.data.remote.dto.SecureGalleryItem
import com.simplephotos.data.remote.dto.SecureGalleryRef
import com.simplephotos.ui.screens.album.SecureRemovalVerdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L1 (TODO §4f): the Secure Gallery decisions. Mirrors web's
 * `secureLibrary.test.ts` and the L1 cases of `secureRemoval.test.ts`.
 */
class SecureLibraryTest {

    private fun gallery(id: String, kind: String?) = SecureGallery(
        id = id, name = "n-$id", createdAt = "2026-12-01T00:00:00Z", itemCount = 0, kind = kind,
    )

    private fun item(
        id: String,
        galleryId: String?,
        blobId: String = "b-$id",
        galleries: List<SecureGalleryRef>? = null,
    ) = SecureGalleryItem(
        id = id,
        blobId = blobId,
        addedAt = "2026-12-01T00:00:00Z",
        galleryId = galleryId,
        galleries = galleries,
    )

    @Test
    fun `split finds the library and keeps album order`() {
        val (lib, albums) = SecureLibrary.split(
            listOf(gallery("lib-u", "library"), gallery("a", "album"), gallery("b", null)),
        )
        assertEquals("lib-u", lib?.id)
        assertEquals(listOf("a", "b"), albums.map { it.id })
    }

    @Test
    fun `split on a pre-048 server has no library`() {
        val (lib, albums) = SecureLibrary.split(listOf(gallery("a", null)))
        assertNull(lib)
        assertEquals(listOf("a"), albums.map { it.id })
    }

    @Test
    fun `viewKind tells library, smart and album apart`() {
        assertEquals(SecureViewKind.LIBRARY, SecureLibrary.viewKind("lib-u", "lib-u"))
        assertEquals(SecureViewKind.SMART, SecureLibrary.viewKind(SecureSmartAlbums.VIDEOS, "lib-u"))
        assertEquals(SecureViewKind.ALBUM, SecureLibrary.viewKind("a", "lib-u"))
        // No library (old server): nothing is the library.
        assertEquals(SecureViewKind.ALBUM, SecureLibrary.viewKind("lib-u", null))
    }

    @Test
    fun `addableToAlbum offers library photos the album lacks, matched on blobId`() {
        val lib = listOf(item("l1", "lib-u", "p1"), item("l2", "lib-u", "p2"), item("l3", "lib-u", "p3"))
        // Album rows have their own ids; only blobId says "same photo".
        val album = listOf(item("a1", "a", "p2"))
        assertEquals(listOf("l1", "l3"), SecureLibrary.addableToAlbum(lib, album).map { it.id })
    }

    @Test
    fun `removing library rows is Move out of Secure`() {
        val d = SecureLibrary.removalDecision(
            listOf(item("l1", "lib-u"), item("l2", "lib-u")),
            libraryId = "lib-u", fallbackGalleryId = null, albumName = null,
        )
        assertEquals(SecureRemovalMode.LIBRARY, d.mode)
        assertTrue(d.verdict is SecureRemovalVerdict.Confirm)
        assertEquals("Move 2 photos out of Secure?", d.verdict.prompt.title)
    }

    @Test
    fun `a smart view's rows come from the library, so removal there moves out too`() {
        // Smart views read the library feed (L1); its rows carry the library id.
        // If they ever read the aggregate feed again, the representative row is
        // an ALBUM row and this would silently become a mere un-file.
        val d = SecureLibrary.removalDecision(
            listOf(item("l1", "lib-u")),
            libraryId = "lib-u", fallbackGalleryId = null, albumName = null,
        )
        assertEquals(SecureRemovalMode.LIBRARY, d.mode)
    }

    @Test
    fun `removing album rows un-files and keeps the photos secure`() {
        val d = SecureLibrary.removalDecision(
            listOf(item("a1", "a")),
            libraryId = "lib-u", fallbackGalleryId = "a", albumName = "Trip",
        )
        assertEquals(SecureRemovalMode.ALBUM, d.mode)
        assertEquals("Remove 1 photo from “Trip”?", d.verdict.prompt.title)
        assertTrue(d.verdict.prompt.body.contains("Secure Gallery"))
    }

    @Test
    fun `a row with no gallery id uses the open gallery`() {
        val d = SecureLibrary.removalDecision(
            listOf(item("a1", null)),
            libraryId = "lib-u", fallbackGalleryId = "a", albumName = "Trip",
        )
        assertEquals(SecureRemovalMode.ALBUM, d.mode)
    }

    @Test
    fun `no library falls back to the Z1e count path and refuses on unknown membership`() {
        val d = SecureLibrary.removalDecision(
            listOf(item("a1", "a", galleries = null)),
            libraryId = null, fallbackGalleryId = "a", albumName = "Trip",
        )
        assertEquals(SecureRemovalMode.LEGACY, d.mode)
        assertTrue("unknown membership must block, not guess", d.verdict is SecureRemovalVerdict.Blocked)
    }

    @Test
    fun `a batch mixing library and album rows never takes a shortcut`() {
        // Cannot be produced by one view today; if it ever is, the prompt must
        // not describe half the batch.
        val d = SecureLibrary.removalDecision(
            listOf(
                item("l1", "lib-u", galleries = listOf(SecureGalleryRef("lib-u", "Secure Gallery"))),
                item("a1", "a", galleries = listOf(SecureGalleryRef("a", "Trip"))),
            ),
            libraryId = "lib-u", fallbackGalleryId = null, albumName = null,
        )
        assertEquals(SecureRemovalMode.LEGACY, d.mode)
    }
}
