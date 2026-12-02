package com.simplephotos.ui.screens.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * V3 — secure videos played sideways/stretched. The geometry is pure and tested
 * here; the wiring half (that the secure viewer actually USES the shared
 * surface) is a source check, because Compose UI cannot be asserted on the JVM
 * and "a tested helper with no call site" is how Z1 shipped half-wired.
 */
class VideoSurfaceTest {

    private val eps = 1e-3f

    @Test
    fun `a portrait phone video stored landscape with rotate=90 is turned upright and fills the width`() {
        // S21-style portrait clip: 1920x1080 frames, container rotation 90,
        // played full-screen on a 1080x2400 portrait screen.
        val g = videoSurfaceGeometry(
            frameW = 1920, frameH = 1080, fallbackW = 0, fallbackH = 0,
            unappliedRotation = 90, userRotation = 0,
            containerW = 1080f, containerH = 2400f,
        )
        assertEquals(90, g.rotation)
        assertEquals(1920f / 1080f, g.textureAspect, eps)
        // Contain-fit of the unrotated frame is 1080x607.5; rotated it must
        // become 607.5*s wide = 1080 ⇒ s = 1080/607.5.
        assertEquals(1080f / 607.5f, g.rotScale, eps)
        val shownW = (1080f / g.textureAspect) * g.rotScale
        val shownH = 1080f * g.rotScale
        assertEquals("fills the width", 1080f, shownW, 0.5f)
        assertTrue("never taller than the screen", shownH <= 2400f + 0.5f)
    }

    @Test
    fun `no rotation leaves the frame aspect alone and does not scale`() {
        val g = videoSurfaceGeometry(1080, 1920, 0, 0, 0, 0, 1080f, 2400f)
        assertEquals(0, g.rotation)
        assertEquals(1080f / 1920f, g.textureAspect, eps)
        assertEquals(1f, g.rotScale, eps)
    }

    @Test
    fun `container rotation and the user's edit rotation add`() {
        assertEquals(180, videoSurfaceGeometry(1920, 1080, 0, 0, 90, 90, 1080f, 2400f).rotation)
        assertEquals(0, videoSurfaceGeometry(1920, 1080, 0, 0, 270, 90, 1080f, 2400f).rotation)
        assertEquals(270, videoSurfaceGeometry(1920, 1080, 0, 0, 0, -90, 1080f, 2400f).rotation)
    }

    @Test
    fun `the row's dimensions stand in until the player reports a frame`() {
        val g = videoSurfaceGeometry(0, 0, 1280, 720, 0, 0, 1080f, 2400f)
        assertEquals(1280f / 720f, g.textureAspect, eps)
        val unknown = videoSurfaceGeometry(0, 0, 0, 0, 90, 0, 1080f, 2400f)
        assertEquals("unknown ⇒ fill", 0f, unknown.textureAspect, eps)
        assertEquals("but a rotated fill still fits", 1080f / 2400f, unknown.rotScale, eps)
    }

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
    fun `both viewers draw video through the one shared surface`() {
        val secure = source("com/simplephotos/ui/screens/securegallery/SecurePhotoViewer.kt")
        val regular = source("com/simplephotos/ui/screens/viewer/VideoPlayer.kt")
        assertTrue("secure viewer must call VideoSurface (V3)", secure.contains("VideoSurface("))
        assertTrue("regular viewer must call VideoSurface", regular.contains("VideoSurface("))
        assertFalse(
            "a bare TextureView in the secure viewer is the V3 bug — no rotation, stretched",
            secure.contains("TextureView("),
        )
        assertFalse(
            "the regular viewer must not keep a second copy of the surface",
            regular.contains("TextureView("),
        )
        assertTrue(
            "the secure video must apply the item's saved crop/rotation",
            secure.contains("parseCropInfo(item.cropMetadata)"),
        )
    }
}
