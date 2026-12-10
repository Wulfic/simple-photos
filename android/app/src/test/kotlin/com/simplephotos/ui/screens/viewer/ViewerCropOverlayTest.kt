package com.simplephotos.ui.screens.viewer

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * V5: the crop overlay moved out of PhotoViewerScreen into a shared composable
 * that takes the rect as a PARAMETER. Its drag detectors are keyed on the handle
 * and media size only, so without `rememberUpdatedState` a second drag would
 * start from the rect captured at composition — the first drag silently undone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w400dp-h400dp")
class ViewerCropOverlayTest {

    @get:Rule
    val rule = createComposeRule()

    @Test
    fun `successive drags of one handle accumulate`() {
        var corners by mutableStateOf(CropCorners.Full)
        rule.setContent {
            ViewerCropOverlay(
                corners = corners,
                onCornersChange = { corners = it },
                mediaWidth = 1000f,
                mediaHeight = 1000f,
                rotate = 0,
                modifier = Modifier.fillMaxSize(),
            )
        }

        fun dragBottomRightInwards() {
            rule.onNodeWithTag("crop-handle-BottomRight").performTouchInput {
                down(center)
                moveBy(Offset(-40f, -40f))
                moveBy(Offset(-40f, -40f))
                up()
            }
            rule.waitForIdle()
        }

        dragBottomRightInwards()
        val afterFirst = corners
        assertTrue("first drag must shrink the rect: $afterFirst", afterFirst.w < 1f && afterFirst.h < 1f)

        dragBottomRightInwards()
        val afterSecond = corners
        assertTrue(
            "second drag must start from the first one's result: $afterFirst → $afterSecond",
            afterSecond.w < afterFirst.w - 0.01f,
        )
        // The opposite corner never moved.
        assertEquals(0f, afterSecond.x, 0f)
        assertEquals(0f, afterSecond.y, 0f)
    }
}
