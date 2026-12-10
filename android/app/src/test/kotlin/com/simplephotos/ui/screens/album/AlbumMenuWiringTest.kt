package com.simplephotos.ui.screens.album

import com.simplephotos.testutil.mainSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q4: every opened album has the shared ⋮ with Slideshow, and Slideshow really
 * reaches a viewer in slideshow mode. Source-level, because these screens take
 * Hilt view models and can't be composed on the JVM (same reason as
 * SecureEditWiringTest); the behaviour behind them is tested directly in
 * AlbumMenuTest, SlideshowPlanTest and SlideshowDriverTest.
 */
class AlbumMenuWiringTest {

    private fun src(path: String) = mainSource("com/simplephotos/$path")

    @Test
    fun `album detail offers the shared menu for user and smart albums`() {
        val s = src("ui/screens/album/AlbumDetailScreen.kt")
        assertTrue(s.contains("AlbumOverflowMenu("))
        assertTrue(s.contains("if (viewModel.isSmartAlbum) AlbumMenuKind.SMART else AlbumMenuKind.USER"))
        assertTrue(s.contains("AlbumMenuItem.SLIDESHOW ->"))
        assertTrue(s.contains("viewModel.pickingCover -> viewModel.setCover(photo)"))
        // The old hand-rolled Rename/Delete-only dropdown is gone.
        assertFalse(s.contains("var menuExpanded"))
    }

    @Test
    fun `People, Pets, Memories and Trips get the menu and forward Slideshow`() {
        val s = src("ui/screens/library/LibraryFeatureScreens.kt")
        assertTrue(s.contains("albumMenuItems(AlbumMenuKind.SMART"))
        assertTrue(s.contains("onSlideshow(grid.viewerIds)"))
        assertTrue(Regex("onSlideshow = onSlideshow,").findAll(s).count() == 4)
        val nav = src("ui/navigation/NavGraph.kt")
        assertTrue(Regex("onSlideshow = \\{ photoIds -> navController.startSlideshow\\(photoIds\\) \\}").findAll(nav).count() == 4)
        assertTrue(nav.contains("Screen.PhotoViewer.createRoute(photoId, albumId, slideshow = true)"))
        // The viewer's arguments are declared once in ViewerNavigation.kt (Q9) and NavGraph uses them.
        assertTrue(nav.contains("arguments = photoViewerArguments"))
        assertTrue(
            src("ui/navigation/ViewerNavigation.kt")
                .contains("navArgument(\"slideshow\") { type = NavType.BoolType; defaultValue = false }"),
        )
    }

    @Test
    fun `the Secure album menu covers all three secure kinds and opens the viewer in slideshow mode`() {
        val s = src("ui/screens/securegallery/GalleryDetailView.kt")
        for (k in listOf("AlbumMenuKind.SECURE_ALBUM", "AlbumMenuKind.SECURE_LIBRARY", "AlbumMenuKind.SECURE_SMART")) {
            assertTrue(k, s.contains(k))
        }
        assertTrue(s.contains("slideshow = viewerSlideshow"))
        assertTrue(s.contains("viewModel.renameGallery(openAlbum, name)"))
        assertTrue(s.contains("openAlbum?.let { viewModel.setGalleryCover(it, item) }"))
        assertFalse("the Delete-only dropdown is gone", s.contains("showAlbumMenu"))
    }

    @Test
    fun `both viewers run the shared slideshow driver`() {
        val regular = src("ui/screens/viewer/PhotoViewerScreen.kt")
        assertTrue(regular.contains("if (viewModel.startSlideshow) rememberSlideshowState() else null"))
        assertTrue(regular.contains("SlideshowDriver(slideshow, pagerState, mediaTypes)"))
        assertTrue(regular.contains("SlideshowControls("))
        val secure = src("ui/screens/securegallery/SecurePhotoViewer.kt")
        assertTrue(secure.contains("SlideshowDriver(slideshowState, pagerState, mediaTypes)"))
        assertTrue(secure.contains("mutableStateOf(!slideshow)"))
        assertTrue(src("ui/screens/viewer/PhotoViewerViewModel.kt").contains("savedStateHandle[\"slideshow\"]"))
    }

    @Test
    fun `album lists show the chosen cover and the manifest writes it under the listed id`() {
        assertTrue(src("ui/screens/album/AlbumViewModel.kt").contains("albumCover("))
        val repo = src("data/repository/AlbumRepository.kt")
        assertTrue(repo.contains("coverManifestId(it, current.photoBlobIds)"))
        assertTrue(repo.contains("suspend fun setCover("))
    }
}
