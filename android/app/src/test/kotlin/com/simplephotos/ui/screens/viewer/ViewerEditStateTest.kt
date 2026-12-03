package com.simplephotos.ui.screens.viewer

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V5: the edit session both viewers now share (extracted from PhotoViewerScreen,
 * where the metadata builder existed twice, once per save button).
 */
class ViewerEditStateTest {

    private fun build(
        corners: CropCorners = CropCorners.Full,
        brightness: Float = 0f,
        rotate: Int = 0,
        trimStart: Float = 0f,
        trimEnd: Float = 10f,
        duration: Float = 10f,
    ) = buildEditMetadataJson(corners, brightness, rotate, trimStart, trimEnd, duration)

    @Test
    fun `all defaults is no edit`() {
        assertNull(build())
        // Sub-threshold jitter from a drag that ended where it started is still no edit.
        assertNull(build(corners = CropCorners(0.005f, 0.005f, 0.995f, 0.995f), brightness = 0.5f))
    }

    @Test
    fun `a crop is written clamped, without trim when trim was not moved`() {
        val json = JSONObject(build(corners = CropCorners(0.1f, 0.2f, 0.01f, 0.5f))!!)
        assertEquals(0.1, json.getDouble("x"), 1e-6)
        assertEquals(0.2, json.getDouble("y"), 1e-6)
        assertEquals(MIN_CROP_FRACTION.toDouble(), json.getDouble("width"), 1e-6)
        assertEquals(0.5, json.getDouble("height"), 1e-6)
        assertEquals(0, json.getInt("rotate"))
        assertFalse(json.has("trimStart"))
        assertFalse(json.has("trimEnd"))
    }

    @Test
    fun `rotation or brightness alone is an edit`() {
        assertEquals(90, JSONObject(build(rotate = 90)!!).getInt("rotate"))
        assertEquals(-40.0, JSONObject(build(brightness = -40f)!!).getDouble("brightness"), 1e-6)
    }

    @Test
    fun `trim is written only when moved off the full duration`() {
        val json = JSONObject(build(trimStart = 2f, trimEnd = 8f)!!)
        assertEquals(2.0, json.getDouble("trimStart"), 1e-6)
        assertEquals(8.0, json.getDouble("trimEnd"), 1e-6)
        // End within half a second of the duration counts as the full clip.
        assertNull(build(trimEnd = 9.7f))
    }

    @Test
    fun `editStartFrom round-trips what buildEditMetadataJson writes`() {
        val written = build(
            corners = CropCorners(0.1f, 0.2f, 0.6f, 0.7f), brightness = 30f, rotate = 270,
            trimStart = 1f, trimEnd = 4f,
        )
        val start = editStartFrom(written, mediaDuration = 10f)
        assertEquals(CropCorners(0.1f, 0.2f, 0.6f, 0.7f), start.corners)
        assertEquals(30f, start.brightness, 1e-6f)
        assertEquals(270, start.rotate)
        assertEquals(1f, start.trimStart, 1e-6f)
        assertEquals(4f, start.trimEnd, 1e-6f)
    }

    @Test
    fun `editStartFrom treats missing, malformed and zero trimEnd as defaults`() {
        val none = editStartFrom(null, mediaDuration = 12f)
        assertEquals(CropCorners.Full, none.corners)
        assertEquals(12f, none.trimEnd, 0f)
        assertEquals(none, editStartFrom("{not json", mediaDuration = 12f))
        assertEquals(12f, editStartFrom("""{"x":0.1,"trimEnd":0}""", 12f).trimEnd, 0f)
    }

    @Test
    fun `dragging a corner moves only that corner and respects the minimum size`() {
        val c = CropCorners(0.2f, 0.2f, 0.5f, 0.5f)
        val br = dragCropCorner(c, CropHandle.BottomRight, 0.1f, 0.1f)
        assertEquals(CropCorners(0.2f, 0.2f, 0.6f, 0.6f), br)
        val tl = dragCropCorner(c, CropHandle.TopLeft, -0.1f, -0.1f)
        assertEquals(0.1f, tl.x, 1e-6f)
        assertEquals(0.6f, tl.w, 1e-6f) // right edge stayed at 0.7
        // Collapsing past the opposite corner stops at the minimum size.
        val squashed = dragCropCorner(c, CropHandle.TopRight, -1f, 1f)
        assertEquals(MIN_CROP_FRACTION, squashed.w, 1e-6f)
        assertEquals(MIN_CROP_FRACTION, squashed.h, 1e-6f)
        // And never leaves the image.
        val out = dragCropCorner(c, CropHandle.BottomLeft, -5f, 5f)
        assertEquals(0f, out.x, 0f)
        assertEquals(1f, out.y + out.h, 1e-6f)
    }

    @Test
    fun `entering edit starts from the stored edit and picks the tab by media type`() {
        val s = ViewerEditState()
        s.enter("""{"x":0.1,"y":0.1,"width":0.5,"height":0.5,"rotate":90}""", "photo", null)
        assertTrue(s.editMode)
        assertEquals("crop", s.editTab)
        assertEquals(90, s.rotate)
        assertEquals(CropCorners(0.1f, 0.1f, 0.5f, 0.5f), s.cropCorners)

        val v = ViewerEditState()
        v.enter(null, "video", 30f)
        assertEquals("trim", v.editTab)
        assertEquals(30f, v.trimEnd, 0f)
        assertNull(v.metadataJson())

        s.resetToDefaults()
        assertNull(s.metadataJson())
    }

    @Test
    fun `rotate left and right stay within 0 to 270`() {
        val s = ViewerEditState()
        s.rotateLeft()
        assertEquals(270, s.rotate)
        s.rotateRight(); s.rotateRight()
        assertEquals(90, s.rotate)
    }

    @Test
    fun `editable media types`() {
        for (t in listOf("photo", "gif", "video", "audio")) assertTrue(t, isEditableMediaType(t))
        assertFalse(isEditableMediaType(null))
        assertFalse(isEditableMediaType("document"))
    }

    @Test
    fun `O1 - an animated WebP edits like a still, GIF bytes keep the GIF rules`() {
        assertEquals("photo", editMediaType("gif", "image/webp"))
        assertEquals("gif", editMediaType("gif", "image/gif"))
        assertEquals("gif", editMediaType("gif", "image/jpeg")) // a GIF under a .jpeg name
        assertEquals("video", editMediaType("video", "video/mp4"))
        assertEquals("photo", editMediaType(null, null))
    }
}
