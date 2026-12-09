package com.simplephotos.ui.screens.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Q7 zoom model. Vectors are shared with web's `utils/zoomPan.test.ts` — change both.
 * Container 400×800 (a phone in portrait); landscape photo 4000×3000 ⇒ 1× box 400×300.
 */
class ZoomMathTest {

    private val landscape = zoomBounds(4000f, 3000f, 400f, 800f)
    private val portrait = zoomBounds(3000f, 4000f, 400f, 800f)

    private fun assertZoom(expected: ZoomValue, actual: ZoomValue) {
        assertEquals("scale", expected.scale, actual.scale, 0.001f)
        assertEquals("x", expected.x, actual.x, 0.001f)
        assertEquals("y", expected.y, actual.y, 0.001f)
    }

    @Test
    fun `fits the photo's box into the container`() {
        assertEquals(400f, landscape.boxW, 0.001f)
        assertEquals(300f, landscape.boxH, 0.001f)
        assertEquals(533.333f, portrait.boxH, 0.01f)
        val unknown = zoomBounds(0f, 0f, 400f, 800f)
        assertEquals(400f, unknown.boxW, 0f)
        assertEquals(800f, unknown.boxH, 0f)
    }

    @Test
    fun `a pan cannot push the photo past its edges`() {
        val z = panBy(ZoomValue(2f, 0f, 0f), 500f, 300f, landscape)
        assertZoom(ZoomValue(2f, 200f, 0f), z)
        assertZoom(ZoomValue(2f, -200f, 0f), panBy(z, -5000f, -5000f, landscape))
    }

    @Test
    fun `zooming in keeps the point under the fingers fixed`() {
        assertZoom(ZoomValue(2f, -100f, 0f), zoomAbout(ZoomValue.IDENTITY, 2f, 100f, 0f, landscape))
    }

    @Test
    fun `zooming OUT pulls a far-panned photo back on screen - the drift`() {
        assertZoom(ZoomValue(2f, 200f, 0f), zoomAbout(ZoomValue(4f, 600f, 0f), 2f, 0f, 0f, landscape))
    }

    @Test
    fun `back at fit the photo is exactly centred`() {
        assertEquals(ZoomValue.IDENTITY, zoomAbout(ZoomValue(3f, 400f, 0f), 1f, 150f, -90f, landscape))
    }

    @Test
    fun `a portrait photo pans both ways once it outgrows the screen`() {
        assertZoom(ZoomValue(3f, 400f, -400f), clampZoom(ZoomValue(3f, 9999f, -9999f), portrait))
    }

    @Test
    fun `scale stays within fit to max`() {
        assertEquals(VIEWER_MAX_ZOOM, clampZoom(ZoomValue(9f, 0f, 0f), landscape).scale, 0f)
        assertEquals(ZoomValue.IDENTITY, clampZoom(ZoomValue(0.2f, 50f, 50f), landscape))
    }

    @Test
    fun `double tap toggles fit and 2x about the tap point`() {
        val z = doubleTapStep(ZoomValue.IDENTITY, 100f, 0f, landscape)
        assertZoom(ZoomValue(2f, -100f, 0f), z)
        assertEquals(ZoomValue.IDENTITY, doubleTapStep(z, 0f, 0f, landscape))
    }

    @Test
    fun `a gesture ending near fit snaps to fit`() {
        assertEquals(ZoomValue.IDENTITY, snapToFit(ZoomValue(1.04f, 7f, 3f)))
        assertEquals(ZoomValue(1.2f, 7f, 0f), snapToFit(ZoomValue(1.2f, 7f, 0f)))
    }

    @Test
    fun `the visible box is the saved crop, swapped on a quarter turn`() {
        assertEquals(4000f to 3000f, visibleContentSize(4000f, 3000f, null, null, 0))
        assertEquals(3000f to 2000f, visibleContentSize(4000f, 3000f, 0.5f, 1f, 90))
        assertEquals(3000f to 4000f, visibleContentSize(4000f, 3000f, null, null, -90))
        assertNull(visibleContentSize(0f, 0f, null, null, 0))
    }

    @Test
    fun `zoom content follows editDisplay - stored crop while viewing, live rotation while editing`() {
        val saved = CropInfo(x = 0f, y = 0f, width = 0.5f, height = 1f, brightness = 0f, rotate = 90)
        assertEquals(3000f to 2000f, zoomContentSize(saved, editMode = false, editRotation = 0, baseW = 4000f, baseH = 3000f))
        // Editing draws the full, uncropped image with the LIVE rotation.
        assertEquals(4000f to 3000f, zoomContentSize(saved, editMode = true, editRotation = 0, baseW = 4000f, baseH = 3000f))
        assertEquals(3000f to 4000f, zoomContentSize(null, editMode = true, editRotation = 270, baseW = 4000f, baseH = 3000f))
        assertEquals(4000f to 3000f, zoomContentSize(null, editMode = false, editRotation = 90, baseW = 4000f, baseH = 3000f))
    }
}
