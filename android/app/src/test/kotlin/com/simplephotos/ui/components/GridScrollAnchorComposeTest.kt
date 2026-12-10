package com.simplephotos.ui.components

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTopPositionInRootIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * O8, composed for real (Robolectric): a photo grid keeps its place through
 * the things that used to send it to the top — leaving composition (a viewer
 * or picker drawn in its place, a reload spinner) and deletes above the
 * viewport. Square items in a 360dp-wide grid at a 100dp target height lay
 * out 4 per row, so row 50 starts at "p200".
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w400dp-h800dp")
class GridScrollAnchorComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private var show by mutableStateOf(true)
    private var items by mutableStateOf((0 until 400).map { "p$it" })
    private var anchor by mutableStateOf(ScrollAnchor())
    private lateinit var state: LazyListState
    private lateinit var scope: CoroutineScope

    private fun setGrid() {
        compose.setContent {
            scope = rememberCoroutineScope()
            Box(Modifier.size(360.dp, 600.dp)) {
                if (show) {
                    // A fresh state on every entry, exactly like the default
                    // `rememberLazyListState()` of a grid that left composition.
                    state = rememberLazyListState()
                    JustifiedGrid(
                        items = items,
                        getAspectRatio = { 1f },
                        getKey = { it },
                        targetRowHeight = 100.dp,
                        gap = 2.dp,
                        listState = state,
                        anchor = anchor,
                        fastScroll = false,
                    ) { item, w, h ->
                        Box(Modifier.size(w, h).testTag(item))
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun scrollToRow(slot: Int) {
        compose.runOnIdle { scope.launch { state.scrollToItem(slot) } }
        compose.waitForIdle()
    }

    private fun assertAtTop(tag: String) =
        compose.onNodeWithTag(tag).assertTopPositionInRootIsEqualTo(0.dp)

    private fun leaveAndReturn(whileAway: () -> Unit = {}) {
        show = false
        compose.waitForIdle()
        whileAway()
        compose.waitForIdle()
        show = true
        compose.waitForIdle()
    }

    @Test
    fun `a grid that leaves composition comes back at the same photo`() {
        setGrid()
        scrollToRow(50)
        assertAtTop("p200")

        leaveAndReturn()

        assertAtTop("p200")
        compose.onNodeWithTag("p0").assertDoesNotExist()
    }

    @Test
    fun `a delete above the viewport keeps the same photo at the top`() {
        setGrid()
        scrollToRow(50)

        items = items - listOf("p8", "p9", "p10", "p11")
        compose.waitForIdle()

        assertAtTop("p200")
    }

    @Test
    fun `when the anchored photo is deleted the grid lands on its neighbour, not the top`() {
        setGrid()
        scrollToRow(50)

        leaveAndReturn { items = items - listOf("p200", "p201", "p202", "p203") }

        assertAtTop("p204")
        compose.onNodeWithTag("p0").assertDoesNotExist()
    }

    @Test
    fun `a photo listed twice does not crash the grid`() {
        // Rows are keyed by photo now; a repeated key used to be impossible
        // (positional keys) and would throw inside LazyColumn once both rows
        // are composed. Rows hold 4, so "p4" starts row 1 AND (appended at
        // index 8) row 2 — all three rows on screen.
        items = (0 until 8).map { "p$it" } + "p4"
        setGrid()

        compose.onNodeWithTag("p0").assertExists()
    }

    @Test
    fun `the position is restored once the photos arrive after the grid`() {
        setGrid()
        scrollToRow(50)
        val all = items

        leaveAndReturn { items = emptyList() }
        items = all
        compose.waitForIdle()

        assertAtTop("p200")
    }

    @Test
    fun `switching to a view never scrolled starts at its top`() {
        setGrid()
        scrollToRow(50)

        anchor = ScrollAnchor() // e.g. the picker switched to another source
        compose.waitForIdle()

        assertAtTop("p0")
    }

    // ── One-photo-per-cell grids (the album + picker) ───────────────────────

    private lateinit var gridState: LazyGridState

    private fun setCellGrid() {
        compose.setContent {
            scope = rememberCoroutineScope()
            Box(Modifier.size(360.dp, 600.dp)) {
                if (show) {
                    gridState = rememberLazyGridState()
                    AnchoredGridEffect(gridState, anchor, items)
                    LazyVerticalGrid(columns = GridCells.Fixed(4), state = gridState) {
                        items(items, key = { it }) { item ->
                            Box(Modifier.size(90.dp).testTag(item))
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `a picker reopened returns to the same photo`() {
        setCellGrid()
        compose.runOnIdle { scope.launch { gridState.scrollToItem(200) } }
        compose.waitForIdle()
        assertAtTop("p200")

        leaveAndReturn()

        assertAtTop("p200")
        compose.onNodeWithTag("p0").assertDoesNotExist()
    }

    @Test
    fun `a picker whose anchored photo was added lands on its neighbour`() {
        setCellGrid()
        compose.runOnIdle { scope.launch { gridState.scrollToItem(200) } }
        compose.waitForIdle()

        // The album + picker lists only photos not yet in the album.
        leaveAndReturn { items = items - listOf("p200", "p201", "p202", "p203") }

        assertAtTop("p204")
    }
}
