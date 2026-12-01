package com.simplephotos.ui.components

import com.simplephotos.data.album.AlbumSort
import com.simplephotos.data.album.AlbumSortDir
import com.simplephotos.data.album.AlbumSortField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale

/** N6: the pure half of the photo-grid fast scroller. */
class FastScrollMathTest {

    private val eps = 1e-4f

    // ── When the scroller is offered at all ─────────────────────────────────

    @Test
    fun `a list that fits in two screens gets no scroller`() {
        assertFalse(FastScrollMath.isWorthShowing(total = 20, visible = 10))
        assertFalse(FastScrollMath.isWorthShowing(total = 5, visible = 10))
    }

    @Test
    fun `a long list gets one`() {
        assertTrue(FastScrollMath.isWorthShowing(total = 21, visible = 10))
        assertTrue(FastScrollMath.isWorthShowing(total = 3000, visible = 12))
    }

    @Test
    fun `before the first layout there is nothing to judge`() {
        assertFalse(FastScrollMath.isWorthShowing(total = 3000, visible = 0))
    }

    // ── Scroll position → thumb ─────────────────────────────────────────────

    @Test
    fun `the top of the list puts the thumb at the top`() {
        assertEquals(0f, FastScrollMath.thumbFraction(0, 0f, visible = 10, total = 1000), eps)
    }

    @Test
    fun `the last screen puts the thumb at the bottom`() {
        assertEquals(1f, FastScrollMath.thumbFraction(990, 0f, visible = 10, total = 1000), eps)
        // Over-scrolled measurements clamp instead of leaving the track.
        assertEquals(1f, FastScrollMath.thumbFraction(995, 0.5f, visible = 10, total = 1000), eps)
    }

    @Test
    fun `halfway includes the part of the first row already scrolled past`() {
        assertEquals(0.5f, FastScrollMath.thumbFraction(495, 0f, visible = 10, total = 1000), eps)
        assertEquals(
            (495 + 0.5f) / 990f,
            FastScrollMath.thumbFraction(495, 0.5f, visible = 10, total = 1000),
            eps
        )
    }

    @Test
    fun `a list shorter than the screen never divides by zero`() {
        assertEquals(0f, FastScrollMath.thumbFraction(0, 0f, visible = 10, total = 10), eps)
        assertEquals(0f, FastScrollMath.thumbFraction(0, 0f, visible = 10, total = 3), eps)
    }

    // ── Drag → where the list jumps ─────────────────────────────────────────

    @Test
    fun `dragging to the top jumps to the first item`() {
        assertEquals(0, FastScrollMath.targetIndex(0f, visible = 10, total = 1000))
        assertEquals(0, FastScrollMath.targetIndex(-3f, visible = 10, total = 1000))
    }

    @Test
    fun `dragging to the bottom reaches the very last item`() {
        // The owner's complaint: reaching the bottom took repeated swipes.
        assertEquals(999, FastScrollMath.targetIndex(1f, visible = 10, total = 1000))
        assertEquals(999, FastScrollMath.targetIndex(1.4f, visible = 10, total = 1000))
    }

    @Test
    fun `dragging is the inverse of the thumb position`() {
        for (first in listOf(0, 1, 250, 495, 989)) {
            val f = FastScrollMath.thumbFraction(first, 0f, visible = 10, total = 1000)
            assertEquals(first, FastScrollMath.targetIndex(f + 1e-6f, visible = 10, total = 1000))
        }
    }

    @Test
    fun `an empty list has a safe target`() {
        assertEquals(0, FastScrollMath.targetIndex(0.5f, visible = 0, total = 0))
    }

    // ── Thumb pixels ⇄ fraction ─────────────────────────────────────────────

    @Test
    fun `the thumb travels the track minus its own height`() {
        assertEquals(0f, FastScrollMath.thumbTop(0f, trackPx = 1000f, thumbPx = 100f), eps)
        assertEquals(900f, FastScrollMath.thumbTop(1f, trackPx = 1000f, thumbPx = 100f), eps)
        assertEquals(0.5f, FastScrollMath.fractionForThumbTop(450f, trackPx = 1000f, thumbPx = 100f), eps)
        assertEquals(1f, FastScrollMath.fractionForThumbTop(5000f, trackPx = 1000f, thumbPx = 100f), eps)
    }

    @Test
    fun `a track shorter than the thumb pins it to the top`() {
        assertEquals(0f, FastScrollMath.thumbTop(1f, trackPx = 50f, thumbPx = 100f), eps)
        assertEquals(0f, FastScrollMath.fractionForThumbTop(30f, trackPx = 50f, thumbPx = 100f), eps)
    }

    // ── Bubble label ────────────────────────────────────────────────────────

    private fun millis(y: Int, m: Int, d: Int) =
        ZonedDateTime.of(y, m, d, 12, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun `a date-ordered grid shows month and year`() {
        assertEquals("Nov 2026", fastScrollLabel(null, millis(2026, 11, 3), "x.jpg", ZoneOffset.UTC, Locale.US))
        val dateAsc = AlbumSort(AlbumSortField.DATE, AlbumSortDir.ASC)
        assertEquals("Jan 2019", fastScrollLabel(dateAsc, millis(2019, 1, 31), "x.jpg", ZoneOffset.UTC, Locale.US))
    }

    @Test
    fun `the month follows the viewer's zone, not UTC`() {
        val lateUtc = ZonedDateTime.of(2026, 12, 1, 2, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals("Nov 2026", fastScrollLabel(null, lateUtc, null, ZoneOffset.ofHours(-5), Locale.US))
    }

    @Test
    fun `a photo with no date gets no bubble`() {
        assertNull(fastScrollLabel(null, 0L, "x.jpg", ZoneOffset.UTC, Locale.US))
    }

    @Test
    fun `a name-ordered grid shows the first letter`() {
        val byName = AlbumSort(AlbumSortField.NAME, AlbumSortDir.ASC)
        assertEquals("I", fastScrollLabel(byName, millis(2026, 1, 1), "img_0042.jpg", ZoneOffset.UTC, Locale.US))
        assertEquals("#", fastScrollLabel(byName, 0L, "20240101_120000.jpg", ZoneOffset.UTC, Locale.US))
        assertEquals("P", fastScrollLabel(byName, 0L, "_Photo.png", ZoneOffset.UTC, Locale.US))
        assertNull(fastScrollLabel(byName, millis(2026, 1, 1), "", ZoneOffset.UTC, Locale.US))
        assertNull(fastScrollLabel(byName, millis(2026, 1, 1), null, ZoneOffset.UTC, Locale.US))
    }
}
