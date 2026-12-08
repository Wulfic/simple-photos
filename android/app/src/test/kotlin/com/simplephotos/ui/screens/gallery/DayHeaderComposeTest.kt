package com.simplephotos.ui.screens.gallery

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import com.simplephotos.ui.components.SelectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Q2: the gallery day header carries a select-all circle that is there while
 * browsing (not only in selection mode) and selects the whole day in one tap.
 * The old header showed a "Select <day>" text chip only inside selection mode,
 * so none of these nodes existed until the user long-pressed a tile first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DayHeaderComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private val day = setOf("a", "b", "c")

    @Test
    fun `one tap outside selection mode selects the whole day, a second tap clears it`() {
        val selection = SelectionState()
        compose.setContent {
            DayHeader(
                dateLabel = "Monday, December 8, 2026",
                shortLabel = "Dec 8",
                allSelected = day.all { it in selection.selectedIds },
                onSelectDay = { selection.toggleGroup(day) }
            )
        }
        assertFalse(selection.isSelectionMode)

        compose.onNodeWithContentDescription("Select all on Dec 8")
            .assertIsOff()
            .performClick()
        compose.waitForIdle()
        assertTrue("one tap must enter selection mode", selection.isSelectionMode)
        assertEquals(day, selection.selectedIds)

        compose.onNodeWithContentDescription("Deselect all on Dec 8")
            .assertIsOn()
            .performClick()
        compose.waitForIdle()
        assertTrue(selection.selectedIds.isEmpty())
        assertFalse(selection.isSelectionMode)
    }

    @Test
    fun `a partly selected day shows an empty circle and fills the rest of the day`() {
        val selection = SelectionState().apply { enter("b") }
        var taps by mutableStateOf(0)
        compose.setContent {
            DayHeader(
                dateLabel = "Monday, December 8, 2026",
                shortLabel = "Dec 8",
                allSelected = day.all { it in selection.selectedIds },
                onSelectDay = { taps++; selection.toggleGroup(day) }
            )
        }
        compose.onNodeWithContentDescription("Select all on Dec 8")
            .assertIsOff()
            .performClick()
        compose.waitForIdle()
        assertEquals(1, taps)
        assertEquals(day, selection.selectedIds)
        compose.onNodeWithContentDescription("Deselect all on Dec 8").assertIsOn()
    }
}
