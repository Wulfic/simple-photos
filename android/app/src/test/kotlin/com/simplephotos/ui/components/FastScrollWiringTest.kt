package com.simplephotos.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * N6: the owner had to swipe repeatedly to reach the bottom of a grid. The
 * scroller is wanted on EVERY photo grid (main, album, secure, search, smart
 * albums). Compose can't be composed in a JVM test, so this guards the source:
 * the shared grid carries the scroller, nobody opts out, and the photo grids
 * that are not justified grids wire it themselves. A tested helper with no
 * call site is the failure this file exists to catch.
 */
class FastScrollWiringTest {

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

    @Test
    fun `the shared justified grid draws the scroller by default`() {
        val grid = source("ui/components/JustifiedGrid.kt")
        assertTrue(grid.contains("fastScroll: Boolean = true"))
        assertTrue(grid.contains("FastScroller("))
        assertTrue(grid.contains("listState.asFastScrollTarget()") || grid.contains("asFastScrollTarget(listState)"))
    }

    @Test
    fun `every justified photo grid keeps it`() {
        val callers = main.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "JustifiedGrid.kt" }
            .filter { it.readText().contains("JustifiedGrid(") }
            .toList()
        // main, album, secure (3), search, trash — fewer means a screen moved off
        // the shared grid and must wire the scroller itself.
        assertTrue("only ${callers.map { it.name }}", callers.size >= 5)
        val optedOut = callers.filter { it.readText().contains("fastScroll = false") }.map { it.name }
        assertEquals(emptyList<String>(), optedOut)
    }

    @Test
    fun `the main grid keeps its thumb above the add button and labels by date`() {
        val gallery = source("ui/screens/gallery/GalleryScreen.kt")
        assertTrue(gallery.contains("scrollbarBottomInset ="))
        assertTrue(gallery.contains("scrollLabel = { p -> fastScrollLabel("))
    }

    @Test
    fun `sorted grids label by the active sort`() {
        assertTrue(source("ui/screens/album/AlbumDetailScreen.kt")
            .contains("fastScrollLabel(viewModel.displaySort,"))
        assertTrue(source("ui/screens/securegallery/GalleryDetailView.kt")
            .contains("fastScrollLabel(viewModel.secureSort,"))
    }

    @Test
    fun `smart-album and album-picker photo grids wire the scroller themselves`() {
        for (screen in listOf(
            "ui/screens/library/LibraryFeatureScreens.kt",
            "ui/screens/album/AlbumDetailScreen.kt",
        )) {
            val src = source(screen)
            assertTrue("$screen has no scroller", src.contains("FastScroller("))
            assertTrue("$screen scroller is not driven by its grid", src.contains(".asFastScrollTarget()"))
        }
    }
}
