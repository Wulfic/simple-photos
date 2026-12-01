package com.simplephotos.ui.screens.securegallery

import com.simplephotos.data.album.AlbumSort
import com.simplephotos.data.album.AlbumSortDir
import com.simplephotos.data.album.AlbumSortField
import com.simplephotos.data.remote.dto.SecureGalleryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SecureSortTest {

    private fun item(id: String, filename: String?, takenAt: String?) =
        SecureGalleryItem(id = id, blobId = "b-$id", addedAt = "2026-01-01T00:00:00Z", takenAt = takenAt, filename = filename)

    // The feed's own order: date desc.
    private val feed = listOf(
        item("a", "IMG_10.jpg", "2025-08-05T00:00:00.000Z"),
        item("b", "img_2.jpg", "2024-01-01T00:00:00+00:00"),
        item("c", "Beach.png", "2019-05-01T00:00:00.000Z"),
    )

    private fun ids(xs: List<SecureGalleryItem>) = xs.map { it.id }

    @Test
    fun `no choice keeps the feed order`() {
        assertEquals(listOf("a", "b", "c"), ids(sortSecureItems(feed, null)))
    }

    @Test
    fun `date sorts both ways across Z and offset spellings`() {
        assertEquals(listOf("c", "b", "a"), ids(sortSecureItems(feed, AlbumSort(AlbumSortField.DATE, AlbumSortDir.ASC))))
        assertEquals(listOf("a", "b", "c"), ids(sortSecureItems(feed, AlbumSort(AlbumSortField.DATE, AlbumSortDir.DESC))))
    }

    @Test
    fun `names sort naturally and case-insensitively`() {
        assertEquals(listOf("c", "b", "a"), ids(sortSecureItems(feed, AlbumSort(AlbumSortField.NAME, AlbumSortDir.ASC))))
    }

    @Test
    fun `undated and unnamed items sort to the oldest and empty end`() {
        val xs = feed + item("d", null, "not a date")
        assertEquals("d", ids(sortSecureItems(xs, AlbumSort(AlbumSortField.DATE, AlbumSortDir.DESC))).last())
        assertEquals("d", ids(sortSecureItems(xs, AlbumSort(AlbumSortField.NAME, AlbumSortDir.ASC))).first())
    }

    // ── Wiring ───────────────────────────────────────────────────────────

    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, "app/src/main/kotlin/$relative")
            if (candidate.isFile) return candidate.readText()
            val here = File(dir, "src/main/kotlin/$relative")
            if (here.isFile) return here.readText()
            dir = dir.parentFile
        }
        throw AssertionError("could not locate $relative from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `the secure album shows the shared sort menu and sorts the collapsed tiles`() {
        val view = source("com/simplephotos/ui/screens/securegallery/GalleryDetailView.kt")
        assertTrue(view.contains("AlbumSortMenu("))
        assertTrue(view.contains("sortSecureItems(collapseSecureBursts(items)"))
    }

    @Test
    fun `regular albums use the same menu, not a second copy`() {
        val album = source("com/simplephotos/ui/screens/album/AlbumDetailScreen.kt")
        assertTrue(album.contains("AlbumSortMenu("))
        assertTrue("the inline menu must be gone", !album.contains("AlbumSortField.NAME to \"Name\""))
    }

    @Test
    fun `the secure sort is persisted under the shared key helper`() {
        val vm = source("com/simplephotos/ui/screens/securegallery/SecureGalleryViewModel.kt")
        assertTrue(vm.contains("albumSortPrefKey(secureSortAlbumKey("))
    }
}
