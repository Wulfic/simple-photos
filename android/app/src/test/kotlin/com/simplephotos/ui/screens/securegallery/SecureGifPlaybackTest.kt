package com.simplephotos.ui.screens.securegallery

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.simplephotos.testutil.mainSource

class SecureGifPlaybackTest {

    private val gif = "GIF89a".toByteArray() + ByteArray(16)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(16)

    @Test
    fun `a GIF whose thumbnail is a still JPEG needs the full GIF`() {
        assertTrue(needsFullGif("gif", jpeg))
    }

    @Test
    fun `a GIF whose thumbnail is itself a GIF plays as it is`() {
        assertFalse(needsFullGif("gif", gif))
        assertFalse(needsFullGif("gif", "GIF87a".toByteArray() + ByteArray(4)))
    }

    @Test
    fun `photos and videos never load a full file into a tile`() {
        assertFalse(needsFullGif("photo", jpeg))
        assertFalse(needsFullGif("video", jpeg))
        assertFalse(needsFullGif(null, jpeg))
    }

    @Test
    fun `a truncated thumbnail is not mistaken for a GIF`() {
        assertFalse(isGifBytes("GIF".toByteArray()))
        assertTrue(needsFullGif("gif", ByteArray(0)))
    }

    // ── Wiring: the helper is only worth something if the tile calls it ────

    private val tile = mainSource("com/simplephotos/ui/screens/securegallery/SecureItemTile.kt")
    private val vm = mainSource("com/simplephotos/ui/screens/securegallery/SecureGalleryViewModel.kt")

    @Test
    fun `the secure tile loads the full GIF when its thumbnail is a still`() {
        assertTrue("tile must decide with needsFullGif", tile.contains("needsFullGif(item.mediaType"))
        assertTrue("tile must load through the VM's full-GIF cache", tile.contains("viewModel.downloadFullGif("))
    }

    @Test
    fun `full GIFs are cached in memory only and forgotten on lock`() {
        assertTrue(vm.contains("fullGifCache.getOrLoad("))
        assertTrue("onCleared (= lock) must close the full-GIF cache", vm.contains("fullGifCache.close()"))
        assertFalse("decrypted GIFs must not be written to disk by the tile", tile.contains("writeBytes"))
    }
}
