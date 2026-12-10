package com.simplephotos.ui.screens.album

import com.simplephotos.data.album.albumCover
import com.simplephotos.data.album.coverManifestId
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.ui.screens.album.AlbumMenuItem.DELETE
import com.simplephotos.ui.screens.album.AlbumMenuItem.LEAVE
import com.simplephotos.ui.screens.album.AlbumMenuItem.RENAME
import com.simplephotos.ui.screens.album.AlbumMenuItem.SET_COVER
import com.simplephotos.ui.screens.album.AlbumMenuItem.SLIDESHOW
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Q4: the album ⋮ entries per album kind (the same table as web's
 * `albumMenu.test.ts`) and the cover rule shared with `albumCover.ts`.
 */
class AlbumMenuTest {

    @Test
    fun `Slideshow on every kind of album that has photos`() {
        for (kind in AlbumMenuKind.entries) {
            assertEquals(kind.name, SLIDESHOW, albumMenuItems(kind, slides = 3, items = 4).first())
        }
    }

    @Test
    fun `Rename, Set cover and Delete only on albums the user made`() {
        assertEquals(listOf(SLIDESHOW, RENAME, SET_COVER, DELETE), albumMenuItems(AlbumMenuKind.USER, 3, 4))
        assertEquals(listOf(SLIDESHOW, RENAME, SET_COVER, DELETE), albumMenuItems(AlbumMenuKind.SECURE_ALBUM, 3, 4))
        assertEquals(listOf(SLIDESHOW), albumMenuItems(AlbumMenuKind.SMART, 3, 4))
        assertEquals(listOf(SLIDESHOW), albumMenuItems(AlbumMenuKind.SECURE_LIBRARY, 3, 4))
        assertEquals(listOf(SLIDESHOW), albumMenuItems(AlbumMenuKind.SECURE_SMART, 3, 4))
    }

    @Test
    fun `shared albums - Delete for the owner, Leave for a member, never Rename or Set cover (Q12c)`() {
        assertEquals(listOf(SLIDESHOW, DELETE), albumMenuItems(AlbumMenuKind.SHARED_OWNER, 3, 4))
        assertEquals(listOf(SLIDESHOW, LEAVE), albumMenuItems(AlbumMenuKind.SHARED_MEMBER, 3, 4))
        assertEquals(listOf(DELETE), albumMenuItems(AlbumMenuKind.SHARED_OWNER, 0, 0))
        assertEquals(listOf(LEAVE), albumMenuItems(AlbumMenuKind.SHARED_MEMBER, 0, 0))
    }

    @Test
    fun `no Slideshow without photos, no Set cover without items`() {
        assertEquals(listOf(RENAME, DELETE), albumMenuItems(AlbumMenuKind.USER, 0, 0))
        assertEquals(listOf(RENAME, SET_COVER, DELETE), albumMenuItems(AlbumMenuKind.SECURE_ALBUM, 0, 2))
        assertEquals(emptyList<AlbumMenuItem>(), albumMenuItems(AlbumMenuKind.SMART, 0, 2))
    }

    private fun photo(id: String, blob: String? = "enc-$id", server: String? = "srv-$id") =
        PhotoEntity(
            localId = id, serverBlobId = blob, serverPhotoId = server, filename = "$id.jpg",
            takenAt = 0L, mimeType = "image/jpeg", width = 4, height = 3,
        )

    @Test
    fun `the chosen cover while it is a visible member, else the first`() {
        val a = photo("a"); val b = photo("b"); val c = photo("c")
        assertEquals(c, albumCover(listOf(a, b, c), "c"))
        assertEquals("cover left the album / was secured", a, albumCover(listOf(a, b), "c"))
        assertEquals(a, albumCover(listOf(a, b), null))
        assertNull(albumCover(emptyList(), "c"))
    }

    @Test
    fun `the cover is written under the id the manifest lists the photo by (O9)`() {
        val p = photo("p")
        assertEquals("web-made manifest: photo ids", "srv-p", coverManifestId(p, listOf("srv-x", "srv-p")))
        assertEquals("android-made manifest: blob ids", "enc-p", coverManifestId(p, listOf("enc-p")))
        assertEquals("not listed: its blob id, as before", "enc-p", coverManifestId(p, listOf("other")))
    }
}
