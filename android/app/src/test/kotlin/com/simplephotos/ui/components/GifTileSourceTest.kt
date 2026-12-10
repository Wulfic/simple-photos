package com.simplephotos.ui.components

import org.junit.Assert.assertEquals
import org.junit.Test

class GifTileSourceTest {

    @Test
    fun `non-GIFs are never touched`() {
        assertEquals(
            GifTileSource.NotAnimatable,
            GifTileSource.resolve("photo", "content://x", "/t/a.gif", "b1"),
        )
    }

    @Test
    fun `a local original wins`() {
        assertEquals(
            GifTileSource.Local("content://media/1"),
            GifTileSource.resolve("gif", "content://media/1", "/t/a.jpg", "b1"),
        )
    }

    @Test
    fun `an animated thumbnail is used as is`() {
        assertEquals(
            GifTileSource.AnimatedThumb("/t/a.GIF"),
            GifTileSource.resolve("gif", null, "/t/a.GIF", "b1"),
        )
    }

    @Test
    fun `a still JPEG thumbnail means the full GIF is needed (the N10 phone-upload case)`() {
        assertEquals(
            GifTileSource.NeedsFull("b1", "/t/a.jpg"),
            GifTileSource.resolve("gif", null, "/t/a.jpg", "b1"),
        )
        assertEquals(
            GifTileSource.NeedsFull("b1", null),
            GifTileSource.resolve("gif", "", null, "b1"),
        )
    }

    @Test
    fun `no blob to fetch falls back to the normal path`() {
        assertEquals(GifTileSource.NotAnimatable, GifTileSource.resolve("gif", null, "/t/a.jpg", null))
    }
}
