package com.simplephotos.ui.screens.sharing

import com.simplephotos.data.remote.dto.SharedAlbumInfo
import com.simplephotos.testutil.mainSource
import com.simplephotos.ui.screens.album.AlbumMenuKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q12c wiring. Source-level where the screens take Hilt view models and can't be
 * composed on the JVM (as AlbumMenuWiringTest); the behaviour behind them is
 * tested in SharedAlbumsTest, SharingRepositoryTest and AlbumPickerSharedTest.
 */
class SharedAlbumsWiringTest {

    private fun src(path: String) = mainSource("com/simplephotos/$path")

    @Test
    fun `every add-to-album picker offers the shared albums`() {
        for (path in listOf(
            "ui/screens/gallery/GalleryScreen.kt",
            "ui/screens/album/AlbumDetailScreen.kt",
            "ui/screens/viewer/PhotoViewerScreen.kt",
        )) {
            val s = src(path)
            assertTrue(path, s.contains("sharedAlbums = viewModel.sharedAdd.targets"))
            assertTrue(path, s.contains("viewModel.sharedAdd.add(album,"))
            assertTrue(path, s.contains("viewModel.sharedAdd.loadTargets()"))
            assertTrue(path, s.contains("SharedAddNotice(viewModel.sharedAdd)"))
        }
    }

    @Test
    fun `shared albums open their own detail and viewer, not the list`() {
        val nav = src("ui/navigation/NavGraph.kt")
        assertTrue(nav.contains("onSharedAlbumClick = { id -> navController.navigate(Screen.SharedAlbumDetail.createRoute(id)) }"))
        assertFalse(nav.contains("onSharedAlbumClick = { navController.navigateTopLevel(Screen.SharedAlbums.route) }"))
        assertTrue(nav.contains("route = Screen.SharedAlbumDetail.route"))
        assertTrue(nav.contains("route = Screen.SharedViewer.route"))
        assertTrue(nav.contains("Screen.SharedViewer.createRoute(albumId, ref, slideshow)"))
    }

    @Test
    fun `the shared screens call only sharing routes and the media file`() {
        val s = src("ui/screens/sharing/SharedViewerScreen.kt") +
            src("ui/screens/sharing/SharedAlbumViewModel.kt") +
            src("ui/screens/sharing/SharedAlbumDetailScreen.kt")
        val calls = Regex("""\b(?:api|sharing)\.(\w+)\(""").findAll(s).map { it.groupValues[1] }.toSet()
        val allowed = setOf(
            "listAlbums", "listPhotos", "listMembers", "listUsersForSharing", "addMember", "removeMember",
            "removePhoto", "deleteAlbum", "photoFile",
        )
        assertTrue("calls found: $calls", calls.isNotEmpty())
        assertTrue("owner-only routes reached: ${calls - allowed}", (calls - allowed).isEmpty())
        assertTrue(s.contains("if (current.canRemove)"))
    }

    @Test
    fun `menu kind follows ownership`() {
        fun album(owner: Boolean) = SharedAlbumInfo("a", "A", "o", owner, 0, 0, null, "")
        assertEquals(AlbumMenuKind.SHARED_OWNER, sharedMenuKind(album(true)))
        assertEquals(AlbumMenuKind.SHARED_MEMBER, sharedMenuKind(album(false)))
        assertEquals("unknown yet → the safer member menu", AlbumMenuKind.SHARED_MEMBER, sharedMenuKind(null))
        assertEquals("1:05", formatSharedDuration(65.4))
        assertEquals("0:00", formatSharedDuration(-1.0))
    }
}
