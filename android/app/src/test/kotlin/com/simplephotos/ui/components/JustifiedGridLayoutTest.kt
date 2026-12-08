package com.simplephotos.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The production [computeRows] (JustifiedGrid.kt) — this used to test a private
 * COPY of the algorithm, which is how Android went without the web's look-back
 * for months (Q3). The vectors match the web's `justifiedLayout.test.ts`.
 *
 * Q3: a row of several photos is never squeezed below MIN_ROW_FRACTION × target;
 * the photo that would squeeze it starts the next row instead.
 */
class JustifiedGridLayoutTest {

    private val phoneW = 411f
    private val gap = 4f
    private val p = 0.75f   // 3:4 portrait
    private val l = 1.33f   // 4:3 landscape
    private val eps = 0.01f

    /** Every invariant the layout promises, for any input. */
    private fun assertInvariants(rows: List<LayoutRow>, aspects: List<Float>, width: Float, target: Float) {
        var next = 0
        for (row in rows) {
            assertEquals("rows must be contiguous", next, row.startIdx)
            assertTrue(row.count > 0)
            next += row.count
            val ars = aspects.subList(row.startIdx, row.startIdx + row.count)
            val used = ars.sumOf { (it * row.height).toDouble() }.toFloat() + (row.count - 1) * gap
            if (row.count > 1) {
                assertTrue(
                    "row @${row.startIdx} $ars squeezed to ${row.height} (w=$width t=$target)",
                    row.height >= target * MIN_ROW_FRACTION - eps,
                )
            }
            if (row.isFull) {
                assertEquals("full row must fill the width", width, used, 0.5f)
                assertTrue(row.height <= target * MAX_ROW_FRACTION + eps)
            } else {
                assertTrue("row @${row.startIdx} overflows: $used > $width", used <= width + 0.5f)
                assertTrue(row.height <= target * MAX_ROW_FRACTION + eps)
            }
        }
        assertEquals(aspects.size, next)
    }

    /** Deterministic library-like sequence (LCG) — same pool and generator as the web test. */
    private fun library(n: Int, seed: Long): List<Float> {
        val pool = listOf(0.45f, 0.56f, p, p, p, 1f, l, l, 1.78f, 3f)
        var s = seed
        return List(n) {
            s = (s * 1103515245L + 12345L) % 2147483648L
            pool[(s % pool.size).toInt()]
        }
    }

    @Test
    fun portraitPlusTwoLandscapes_onPhone_secondLandscapeMovesDown() {
        // Before Q3 Android kept all three at 118 dp (target 180).
        val rows = computeRows(listOf(p, l, l), phoneW, 180f, gap)
        assertEquals(0, rows[0].startIdx); assertEquals(2, rows[0].count); assertTrue(rows[0].isFull)
        assertEquals(407f / (p + l), rows[0].height, eps)
        assertEquals(2, rows[1].startIdx); assertEquals(1, rows[1].count); assertFalse(rows[1].isFull)
    }

    @Test
    fun twoPortraitsPlusPanorama_panoramaGetsItsOwnRow() {
        val rows = computeRows(listOf(p, p, 4f), phoneW, 180f, gap)
        assertEquals(listOf(2, 1), rows.map { it.count })
        assertEquals(407f / (2 * p), rows[0].height, eps)
        // The last row, but a panorama: as tall as fits the width, not the target.
        assertFalse(rows[1].isFull)
        assertEquals(phoneW / 4f, rows[1].height, eps)
    }

    @Test
    fun lonePortraitBeforeWidePhoto_keepsItsSizeInsteadOfFillingTheWidth() {
        // With the wide photo the row would be 114 dp (< 126); alone at full
        // width the portrait would be 734 dp tall — so it renders like a last row.
        val rows = computeRows(listOf(0.56f, 3f), phoneW, 180f, gap)
        assertEquals(1, rows[0].count); assertFalse(rows[0].isFull)
        assertEquals(phoneW * 0.35f / 0.56f, rows[0].height, eps)
        assertEquals(1, rows[1].startIdx); assertFalse(rows[1].isFull)   // last row
        assertEquals(phoneW / 3f, rows[1].height, eps)
    }

    @Test
    fun neverSqueezesAMultiPhotoRow_onAnyWidthOrThumbnailSize() {
        for (width in listOf(360f, 411f, 800f, 1400f)) {
            for (target in listOf(120f, 180f, 240f, 280f, 320f, 400f)) {
                for (seed in listOf(1L, 7L, 42L)) {
                    val aspects = library(400, seed)
                    assertInvariants(computeRows(aspects, width, target, gap), aspects, width, target)
                }
            }
        }
    }

    @Test
    fun panoramaLookBack_wideRowDefersThePanorama() {
        // With the panorama: 1380 / 11.5 = 120; without: 1384 / 7.5 = 184.5.
        val rows = computeRows(listOf(1.5f, 1.5f, 1.5f, 1.5f, 1.5f, 4f), 1400f, 180f, gap)
        assertEquals(5, rows[0].count); assertTrue(rows[0].isFull)
        assertEquals(1384f / 7.5f, rows[0].height, eps)
        assertEquals(5, rows[1].startIdx)
    }

    @Test
    fun emptyInputAndZeroWidth_returnNoRows() {
        assertTrue(computeRows(emptyList(), phoneW, 180f, gap).isEmpty())
        assertTrue(computeRows(listOf(1f, 1f), 0f, 180f, gap).isEmpty())
    }

    // ── breakBefore (day groups) ─────────────────────────────────────────────

    @Test
    fun breakBefore_forcesNewRow_andKeepsInvariants() {
        val aspects = library(60, 3)
        val breaks = setOf(5, 17, 18, 40)
        val rows = computeRows(aspects, phoneW, 180f, gap, breakBefore = breaks)
        for (b in breaks) assertTrue("index $b must start a row", rows.any { it.startIdx == b })
        assertInvariants(rows, aspects, phoneW, 180f)
    }

    @Test
    fun breakBefore_atZero_noEmptyRow() {
        val rows = computeRows(List(4) { 1f }, 1080f, 240f, gap, breakBefore = setOf(0))
        assertEquals(4, rows.sumOf { it.count })
        assertTrue(rows.first().count > 0)
    }

    @Test
    fun breakBefore_flushedShortRow_isNotFullAndCapped() {
        val target = 240f
        val rows = computeRows(listOf(0.5f, 0.5f, 1f, 1f, 1f), 1080f, target, gap, breakBefore = setOf(2))
        val first = rows.first()
        assertEquals(0, first.startIdx); assertEquals(2, first.count)
        assertFalse("flushed incomplete row should not be full", first.isFull)
        assertTrue(first.height <= target * MAX_ROW_FRACTION)
    }
}
