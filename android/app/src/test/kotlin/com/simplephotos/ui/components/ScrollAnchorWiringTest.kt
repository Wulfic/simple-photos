package com.simplephotos.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * O8: the owner lost their place after adding to an album, deleting, moving to
 * the Secure Gallery and coming back from the viewer. [GridScrollAnchorComposeTest]
 * proves the anchor works; this guards that the screens the owner named hand
 * their grids a ViewModel-owned anchor. Without it the grid falls back to its
 * own in-composition state and every one of those paths goes back to the top.
 */
class ScrollAnchorWiringTest {

    private val main: File by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            listOf("app/src/main/kotlin", "src/main/kotlin").forEach {
                val f = File(dir, it)
                if (f.isDirectory) return@lazy f
            }
            dir = dir.parentFile
        }
        throw AssertionError("could not locate main sources from ${System.getProperty("user.dir")}")
    }

    private fun source(relative: String): String {
        val f = File(main, "com/simplephotos/$relative")
        assertTrue("missing $f — this test cannot pass without reading it", f.isFile)
        return f.readText()
    }

    private fun count(src: String, needle: String) = src.split(needle).size - 1

    @Test
    fun `the main grid keeps its place in the view model`() {
        assertTrue(source("ui/screens/gallery/GalleryScreen.kt").contains("anchor = viewModel.gridAnchor"))
        assertTrue(source("ui/screens/gallery/GalleryViewModel.kt").contains("val gridAnchor = "))
    }

    @Test
    fun `the album grid and its picker keep their places, and a reload keeps the grid`() {
        val screen = source("ui/screens/album/AlbumDetailScreen.kt")
        assertTrue(screen.contains("anchor = viewModel.gridAnchor"))
        assertTrue(screen.contains("anchor = viewModel.pickerAnchor"))
        // A reload (after every add/remove) must not swap the grid for a spinner.
        assertTrue(screen.contains("viewModel.loading && viewModel.photos.isEmpty() ->"))
        val vm = source("ui/screens/album/AlbumDetailViewModel.kt")
        assertTrue(vm.contains("val gridAnchor = ") && vm.contains("val pickerAnchor = "))
    }

    @Test
    fun `every secure grid keeps its place`() {
        val detail = source("ui/screens/securegallery/GalleryDetailView.kt")
        // Album/library grid, import picker, add-from-library picker.
        assertEquals(3, count(detail, "JustifiedGrid("))
        assertEquals(3, count(detail, "viewModel.anchors.of(\""))
        // Anchors follow the view the LOADED list belongs to, not the selection.
        assertTrue(detail.contains("viewModel.itemsView?.let { viewModel.anchors.of(\"grid:"))
        assertTrue(detail.contains("viewModel.anchors.of(\"import:\${viewModel.pickerPhotosSource}\")"))
    }

    @Test
    fun `rows are keyed by photo, not position`() {
        val grid = source("ui/components/JustifiedGrid.kt")
        assertTrue(grid.contains("key = { idx -> slotKeys[idx] }"))
        assertTrue(!grid.contains("\"row_\${"))
    }
}
