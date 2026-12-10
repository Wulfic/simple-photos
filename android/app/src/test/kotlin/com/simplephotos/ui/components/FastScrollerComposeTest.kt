package com.simplephotos.ui.components

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * N6, composed for real (Robolectric): the scroller inside the shared
 * JustifiedGrid. Square items in a 360dp-wide grid at a 100dp target height
 * lay out 4 per row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w400dp-h800dp")
class FastScrollerComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private val taps = mutableListOf<Int>()
    private lateinit var state: LazyListState

    private fun setGrid(count: Int) {
        compose.setContent {
            state = rememberLazyListState()
            Box(Modifier.size(360.dp, 600.dp).testTag("grid")) {
                JustifiedGrid(
                    items = (0 until count).toList(),
                    getAspectRatio = { 1f },
                    getKey = { it },
                    targetRowHeight = 100.dp,
                    gap = 2.dp,
                    listState = state,
                    scrollLabel = { "Item $it" },
                ) { item, w, h ->
                    Box(Modifier.size(w, h).clickable { taps += item })
                }
            }
        }
    }

    private val thumb get() = compose.onNodeWithTag(FAST_SCROLL_THUMB_TAG, useUnmergedTree = true)

    @Test
    fun `a grid that fits on screen has no scrollbar`() {
        setGrid(12) // 3 rows
        compose.waitForIdle()
        thumb.assertDoesNotExist()
    }

    @Test
    fun `dragging the thumb to the bottom reaches the last photo`() {
        setGrid(4000) // 1,000 rows
        compose.mainClock.autoAdvance = false
        // A normal swipe reveals the thumb.
        compose.onNodeWithTag("grid").performTouchInput { swipeUp() }
        compose.mainClock.advanceTimeBy(300)
        thumb.assertExists()

        thumb.performTouchInput {
            down(center)
            repeat(20) { moveBy(Offset(0f, 200f)) }
        }
        compose.mainClock.advanceTimeBy(100)
        // The bubble names where the drag lands.
        assertTrue(
            "no bubble while dragging",
            compose.onAllNodes(hasText("Item ", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        )
        thumb.performTouchInput { up() }
        compose.mainClock.advanceTimeBy(300)

        val info = state.layoutInfo
        assertEquals(
            "last visible slot after dragging to the bottom",
            info.totalItemsCount - 1,
            info.visibleItemsInfo.last().index
        )
    }

    @Test
    fun `dragging back to the top returns to the first photo`() {
        setGrid(4000)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("grid").performTouchInput { swipeUp() }
        compose.mainClock.advanceTimeBy(300)
        thumb.performTouchInput { down(center); repeat(20) { moveBy(Offset(0f, 200f)) }; up() }
        compose.mainClock.advanceTimeBy(300)
        assertTrue(state.firstVisibleItemIndex > 900)

        thumb.performTouchInput { down(center); repeat(20) { moveBy(Offset(0f, -200f)) }; up() }
        compose.mainClock.advanceTimeBy(300)
        assertEquals(0, state.firstVisibleItemIndex)
    }

    @Test
    fun `a hidden thumb never steals a tap from the photo under it`() {
        setGrid(4000)
        compose.waitForIdle()
        // Control: photo 3 (top-right) is tappable left of the thumb's 36dp zone.
        compose.onNodeWithTag("grid").performTouchInput {
            click(Offset(width - 60.dp.toPx(), 20.dp.toPx()))
        }
        compose.waitForIdle()
        assertEquals("control tap missed photo 3", listOf(3), taps)
        // The thumb's resting place is the top-right corner — over photo 3.
        compose.onNodeWithTag("grid").performTouchInput {
            click(Offset(width - 4.dp.toPx(), 20.dp.toPx()))
        }
        compose.waitForIdle()
        assertEquals(listOf(3, 3), taps)
    }
}
