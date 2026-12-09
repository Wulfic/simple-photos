package com.simplephotos.ui.screens.viewer

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * V4: the gesture layer both viewers now share. Composed for real (Robolectric)
 * so the pointer-input code itself runs, not just the arithmetic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w400dp-h800dp")
class ViewerGesturesTest {

    @get:Rule
    val compose = createComposeRule()

    // ── Zoom ────────────────────────────────────────────────────────────

    private lateinit var zoom: ViewerZoomState
    private var taps = 0
    private val zoomReports = mutableListOf<Boolean>()

    private fun setZoomPage() {
        compose.setContent {
            zoom = rememberViewerZoomState(isActivePage = true, onZoomChange = { zoomReports += it })
            Box(
                Modifier.size(300.dp)
                    .testTag("page")
                    .viewerZoomGestures(zoom, onTap = { taps++ })
            )
        }
    }

    @Test
    fun `double tap zooms in to 2x and a second double tap zooms back out`() {
        setZoomPage()
        compose.onNodeWithTag("page").performTouchInput { doubleClick() }
        compose.waitForIdle()
        assertEquals(VIEWER_DOUBLE_TAP_ZOOM, zoom.scale, 0f)
        assertEquals(true, zoomReports.last())

        compose.onNodeWithTag("page").performTouchInput { doubleClick() }
        compose.waitForIdle()
        assertEquals(1f, zoom.scale, 0f)
        assertEquals(false, zoomReports.last())
        assertEquals("a double tap is not also a chrome toggle", 0, taps)
    }

    @Test
    fun `pinch out zooms in and pinch zoom is clamped to the max`() {
        setZoomPage()
        compose.onNodeWithTag("page").performTouchInput {
            pinch(
                start0 = center - Offset(20f, 0f), end0 = center - Offset(400f, 0f),
                start1 = center + Offset(20f, 0f), end1 = center + Offset(400f, 0f),
            )
        }
        compose.waitForIdle()
        assertEquals(VIEWER_MAX_ZOOM, zoom.scale, 0.001f)
    }

    @Test
    fun `a one finger drag at 1x does not pan - the pager keeps it`() {
        setZoomPage()
        compose.onNodeWithTag("page").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(1f, zoom.scale, 0f)
        assertEquals(0f, zoom.offsetX, 0f)
    }

    @Test
    fun `a one finger drag while zoomed pans the image`() {
        setZoomPage()
        compose.onNodeWithTag("page").performTouchInput { doubleClick() }
        compose.waitForIdle()
        compose.onNodeWithTag("page").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertTrue("zoomed pan moved left, offsetX=${zoom.offsetX}", zoom.offsetX < 0f)
    }

    @Test
    fun `pinching back below 1x re-centres the image`() {
        val s = ViewerZoomState()
        s.updateBounds(4000f, 3000f, 400f, 800f) // 3× bound: x ±400, y ±50
        s.pinch(3f, Offset(50f, 40f))
        assertEquals(50f, s.offsetX, 0f)
        s.pinch(0.1f, Offset(10f, 10f))
        assertEquals(1f, s.scale, 0f)
        assertEquals(0f, s.offsetX, 0f)
        assertEquals(0f, s.offsetY, 0f)
        assertFalse(s.isZoomed)
    }

    // ── Q7: zoom-out never leaves the photo off screen ────────────────────

    @Test
    fun `Q7 - pan far while zoomed, pinch part way out - the photo stays on screen`() {
        setZoomPage()
        val w = compose.onNodeWithTag("page").fetchSemanticsNode().size.width.toFloat()
        compose.onNodeWithTag("page").performTouchInput { doubleClick() } // 2× about the centre
        compose.waitForIdle()
        repeat(4) {
            compose.onNodeWithTag("page").performTouchInput { swipeLeft() }
            compose.waitForIdle()
        }
        // 2× of a page-sized box: at most half the page of slack on each side.
        assertEquals("pan stops at the photo's edge", -w / 2f, zoom.offsetX, 1f)

        compose.onNodeWithTag("page").performTouchInput {
            pinch(
                start0 = center - Offset(100f, 0f), end0 = center - Offset(70f, 0f),
                start1 = center + Offset(100f, 0f), end1 = center + Offset(70f, 0f),
            )
        }
        compose.waitForIdle()
        val bound = (zoom.scale - 1f) * w / 2f
        assertTrue("zoomed out (scale=${zoom.scale})", zoom.scale in 1.06f..1.9f)
        assertTrue(
            "offsetX ${zoom.offsetX} within ±$bound at scale ${zoom.scale}",
            kotlin.math.abs(zoom.offsetX) <= bound + 0.5f,
        )
    }

    @Test
    fun `Q7 - a landscape photo smaller than the screen cannot be dragged vertically`() {
        val s = ViewerZoomState()
        s.updateBounds(4000f, 3000f, 400f, 800f)
        s.toggleDoubleTap() // 2× ⇒ 800×600 in an 800-tall page
        s.pan(Offset(500f, 300f))
        assertEquals(200f, s.offsetX, 0.001f)
        assertEquals(0f, s.offsetY, 0f)
    }

    @Test
    fun `Q7 - a viewer rotation re-clamps an existing zoom`() {
        val s = ViewerZoomState()
        s.updateBounds(4000f, 3000f, 400f, 800f)
        s.pinch(3f, Offset(400f, 0f)) // 3×, at the right edge (+400)
        assertEquals(400f, s.offsetX, 0.001f)
        s.updateBounds(4000f, 3000f, 800f, 400f) // box 533×400 ⇒ 3× bound (1600 − 800)/2 = 400: kept
        assertEquals(400f, s.offsetX, 0.5f)
        s.updateBounds(4000f, 3000f, 1600f, 400f) // box 533×400 ⇒ 3× bound (1600 − 1600)/2 = 0
        assertEquals(0f, s.offsetX, 0.001f)
    }

    @Test
    fun `Q7 wiring - both viewers feed the bounds and zoom outside the crop fit`() {
        val regular = com.simplephotos.testutil.mainSource("com/simplephotos/ui/screens/viewer/PhotoViewerComponents.kt")
        val secure = com.simplephotos.testutil.mainSource("com/simplephotos/ui/screens/securegallery/SecurePhotoViewer.kt")
        for (src in listOf(regular, secure)) {
            assertTrue(src.contains("zoomContentSize("))
            assertTrue(src.contains("zoom.updateBounds("))
        }
        assertTrue(Regex("""\.viewerZoomTransform\(zoom\)\s*\.editDisplay\(""").containsMatchIn(regular))
        assertTrue(secure.contains(".viewerZoomTransform(zoom).then(display)"))
        assertFalse(secure.contains(".then(display).viewerZoomTransform(zoom)"))
    }

    @Test
    fun `a page that stops being active resets its zoom`() {
        var active by mutableStateOf(true)
        compose.setContent {
            zoom = rememberViewerZoomState(isActivePage = active, onZoomChange = { zoomReports += it })
        }
        compose.runOnIdle { zoom.toggleDoubleTap() }
        compose.waitForIdle()
        assertTrue(zoom.isZoomed)
        compose.runOnIdle { active = false }
        compose.waitForIdle()
        assertFalse(zoom.isZoomed)
        assertEquals(false, zoomReports.last())
    }

    // ── Vertical swipe commands ────────────────────────────────────────

    private var ups = 0
    private var downs = 0

    private fun setSwipeScreen(enabled: Boolean) {
        compose.setContent {
            Box(
                Modifier.size(400.dp, 800.dp)
                    .testTag("screen")
                    .viewerVerticalSwipe(enabled, onSwipeUp = { ups++ }, onSwipeDown = { downs++ })
            )
        }
    }

    @Test
    fun `swipe up opens info and swipe down closes`() {
        setSwipeScreen(enabled = true)
        compose.onNodeWithTag("screen").performTouchInput { swipeUp() }
        compose.waitForIdle()
        assertEquals(1, ups)
        assertEquals(0, downs)

        compose.onNodeWithTag("screen").performTouchInput { swipeDown() }
        compose.waitForIdle()
        assertEquals(1, ups)
        assertEquals(1, downs)
    }

    @Test
    fun `a horizontal swipe is a page flip, not a command`() {
        setSwipeScreen(enabled = true)
        compose.onNodeWithTag("screen").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(0, ups + downs)
    }

    @Test
    fun `a short vertical drag is not a command`() {
        setSwipeScreen(enabled = true)
        compose.onNodeWithTag("screen").performTouchInput {
            swipe(center, center + Offset(0f, VIEWER_SWIPE_THRESHOLD_PX / 2))
        }
        compose.waitForIdle()
        assertEquals(0, ups + downs)
    }

    @Test
    fun `switched off - zoomed, panel open, live pano - no swipe does anything`() {
        setSwipeScreen(enabled = false)
        compose.onNodeWithTag("screen").performTouchInput { swipeUp() }
        compose.onNodeWithTag("screen").performTouchInput { swipeDown() }
        compose.waitForIdle()
        assertEquals(0, ups + downs)
    }

    @Test
    fun `classification needs distance, vertical dominance and one finger`() {
        assertEquals(VerticalSwipe.UP, classifyVerticalSwipe(0f, -150f, multiTouch = false))
        assertEquals(VerticalSwipe.DOWN, classifyVerticalSwipe(20f, 150f, multiTouch = false))
        assertNull("too short", classifyVerticalSwipe(0f, 100f, multiTouch = false))
        assertNull("not 1.5x vertical", classifyVerticalSwipe(110f, 150f, multiTouch = false))
        assertNull("pinch", classifyVerticalSwipe(0f, 300f, multiTouch = true))
    }
}
