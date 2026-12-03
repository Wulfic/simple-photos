package com.simplephotos.ui.screens.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mirrors `web/src/utils/thumbnailCss.faceCrop.test.ts` so both clients frame a
 * face identically.
 *
 * These assert *properties* of what the tile shows, never the formula's own
 * output. Twice the suite agreed with the bug:
 *  - #48: "centres the crop on the face centre" asserted the formula's 75 % —
 *    the face stayed where it was.
 *  - O4: "a pixel-square face stays square" asserted `zx / zy == w / h` — a
 *    window square only when the box is square in pixels. Live face boxes
 *    average 0.77 w/h, so every People tile drew stretched ~1.3× wide.
 *
 * A square tile needs: the window square IN PIXELS (no stretch), and the face
 * centre in the middle (unless an edge forbids).
 */
class FaceCropTest {

    private val eps = 1e-4f

    /**
     * Invert the produced rect: where in the tile (0–1) does image-point [c]
     * land? Tile is 1 unit wide; the image is 1/z wide and offset by
     * p·(1 − 1/z), which is exactly what the composable applies as a scale plus
     * translation.
     */
    private fun landsAt(z: Float, p: Float, c: Float): Float {
        val size = 1f / z
        val offset = p * (1f - size)
        return offset + c * size
    }

    /** Window width / height in PIXELS on an [a]-aspect image; 1 ⇒ unstretched. */
    private fun windowPixelAspect(r: FaceCropRect, a: Float) = (r.zx * a) / r.zy

    /** A box whose PIXEL shape is [faceAspect] (w/h) on an [a]-aspect image. */
    private fun box(a: Float, cx: Float, cy: Float, h: Float, faceAspect: Float = 0.77f): TileFaceBox {
        val w = h * faceAspect / a
        return TileFaceBox(cx - w / 2f, cy - h / 2f, w, h)
    }

    private val aspects = listOf(4f / 3f, 3f / 4f, 1f, 16f / 9f, 9f / 16f)

    private fun centreX(b: TileFaceBox) = b.x + b.w / 2f
    private fun centreY(b: TileFaceBox) = b.y + b.h / 2f

    @Test
    fun `null and degenerate boxes or aspects produce no rect`() {
        assertNull(faceCropRect(null, 1f))
        assertNull(faceCropRect(TileFaceBox(0f, 0f, 0f, 0.2f), 1f))
        assertNull(faceCropRect(TileFaceBox(0f, 0f, 0.2f, -1f), 1f))
        assertNull(faceCropRect(TileFaceBox(Float.NaN, 0f, 0.2f, 0.2f), 1f))
        assertNull(faceCropRect(TileFaceBox(0.4f, 0.4f, 0.2f, 0.2f), 0f))
        assertNull(faceCropRect(TileFaceBox(0.4f, 0.4f, 0.2f, 0.2f), Float.NaN))
    }

    @Test
    fun `a narrow face box is drawn unstretched on every aspect`() {
        for (a in aspects) for (h in listOf(0.05f, 0.15f, 0.3f, 0.6f, 0.95f)) {
            val tile = faceCropRect(box(a, 0.5f, 0.5f, h), a)!!
            assertEquals("tile a=$a h=$h", 1f, windowPixelAspect(tile, a), eps)
            val chip = faceCropRect(box(a, 0.5f, 0.5f, h), a, targetFraction = 1f, minVisibleFraction = 0f)!!
            assertEquals("chip a=$a h=$h", 1f, windowPixelAspect(chip, a), eps)
        }
    }

    @Test
    fun `a wide pet box is drawn unstretched on every aspect`() {
        for (a in aspects) {
            val r = faceCropRect(box(a, 0.5f, 0.5f, 0.2f, faceAspect = 2.2f), a)!!
            assertEquals("a=$a", 1f, windowPixelAspect(r, a), eps)
        }
    }

    @Test
    fun `face centre lands in the middle of the tile`() {
        val cases = listOf(
            Triple(4f / 3f, 0.5f, 0.5f),
            Triple(4f / 3f, 0.3f, 0.25f), // #48's "up and to the left"
            Triple(3f / 4f, 0.65f, 0.7f),
            Triple(1f, 0.35f, 0.4f),
        )
        for ((a, fx, fy) in cases) {
            val b = box(a, fx, fy, 0.12f)
            val r = faceCropRect(b, a)!!
            assertEquals("x for $b", 0.5f, landsAt(r.zx, r.px, centreX(b)), 1e-3f)
            assertEquals("y for $b", 0.5f, landsAt(r.zy, r.py, centreY(b)), 1e-3f)
        }
    }

    @Test
    fun `the face's longer side occupies the target fraction`() {
        for (a in aspects) {
            val b = box(a, 0.5f, 0.5f, 0.2f)
            val r = faceCropRect(b, a)!!
            assertEquals("a=$a", FACE_TARGET_FRACTION, b.h / r.zy, eps)
        }
    }

    @Test
    fun `a tiny face is not magnified past the zoom cap`() {
        for (a in aspects) {
            val r = faceCropRect(box(a, 0.5f, 0.5f, 0.01f), a)!!
            assertEquals("a=$a", minOf(a, 1f) / FACE_MAX_ZOOM, r.zy, eps)
        }
    }

    @Test
    fun `the window never runs off the photo`() {
        for (a in aspects) {
            val r = faceCropRect(box(a, 0.5f, 0.5f, 0.95f, faceAspect = 1.5f), a)!!
            assertTrue("zx=${r.zx}", r.zx <= 1f + eps)
            assertTrue("zy=${r.zy}", r.zy <= 1f + eps)
            // The short side binds and is fully used.
            assertEquals("a=$a", 1f, maxOf(r.zx, r.zy), eps)
        }
    }

    @Test
    fun `a corner face still covers the tile completely`() {
        // It cannot be centred without panning off the photo, so the position
        // clamps — but no tile may end up showing background.
        for (a in aspects) for ((fx, fy) in listOf(0.05f to 0.05f, 0.95f to 0.95f, 0.92f to 0.08f)) {
            val b = box(a, fx, fy, 0.1f)
            val r = faceCropRect(b, a)!!
            assertTrue("left edge for $b", landsAt(r.zx, r.px, 0f) <= eps)
            assertTrue("right edge for $b", landsAt(r.zx, r.px, 1f) >= 1f - eps)
            assertTrue("top edge for $b", landsAt(r.zy, r.py, 0f) <= eps)
            assertTrue("bottom edge for $b", landsAt(r.zy, r.py, 1f) >= 1f - eps)
        }
    }

    @Test
    fun `a box larger than the photo is clamped rather than inverting the window`() {
        val r = faceCropRect(TileFaceBox(0f, 0f, 1.5f, 1.5f), 1f)!!
        assertNotNull(r)
        assertEquals(1f, r.zx, eps)
        assertEquals(1f, r.zy, eps)
    }

    // ── tileFraming — the tile's one decision ──

    @Test
    fun `no box draws the plain crop`() {
        assertEquals(TileFraming.Plain, tileFraming(null, null))
        assertEquals(TileFraming.Plain, tileFraming(null, 1.5f))
    }

    @Test
    fun `a box waits for the image size instead of drawing a crop that jumps`() {
        assertEquals(TileFraming.Waiting, tileFraming(TileFaceBox(0.4f, 0.4f, 0.1f, 0.15f), null))
    }

    @Test
    fun `a loaded image with no usable size falls back to the plain crop`() {
        // The tile stores NaN for "loaded, size unknown": it must never stay invisible.
        assertEquals(TileFraming.Plain, tileFraming(TileFaceBox(0.4f, 0.4f, 0.1f, 0.15f), Float.NaN))
        assertNull(intrinsicAspect(Float.NaN, 100f))
        assertNull(intrinsicAspect(0f, 100f))
        assertEquals(1.5f, intrinsicAspect(300f, 200f)!!, eps)
    }

    @Test
    fun `a box with a known aspect is framed`() {
        val b = TileFaceBox(0.4f, 0.4f, 0.1f, 0.15f)
        assertEquals(TileFraming.Framed(faceCropRect(b, 4f / 3f)!!), tileFraming(b, 4f / 3f))
    }

    // ── tileFaceBoxOf — the DTO guard shared by the People and Pets tiles ──

    @Test
    fun `a cluster with no extent yields no box`() {
        // Both People and Pets legitimately receive all-null rep_bbox_*: a
        // secured-out cluster, or a pet processed before migration 039. The
        // caller must get null and draw a plain crop, not a degenerate window.
        assertNull(tileFaceBoxOf(null, null, null, null))
        assertNull(tileFaceBoxOf(0.1, 0.2, null, 0.4))
        assertNull(tileFaceBoxOf(0.1, 0.2, 0.3, null))
    }

    @Test
    fun `a missing origin is a real zero, not a missing box`() {
        // An animal flush against the top-left corner has x = y = 0, which JSON
        // may or may not carry. Treating that as "no box" would drop framing on
        // exactly the photos where it matters most.
        val b = tileFaceBoxOf(null, null, 0.3, 0.4)!!
        assertEquals(0f, b.x, eps)
        assertEquals(0f, b.y, eps)
        assertEquals(0.3f, b.w, eps)
        assertEquals(0.4f, b.h, eps)
    }

    @Test
    fun `a complete box passes through unchanged`() {
        val b = tileFaceBoxOf(0.1, 0.2, 0.3, 0.4)!!
        assertEquals(TileFaceBox(0.1f, 0.2f, 0.3f, 0.4f), b)
    }
}
