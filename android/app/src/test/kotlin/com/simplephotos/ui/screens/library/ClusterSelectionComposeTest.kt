package com.simplephotos.ui.screens.library

import android.app.Application
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O2: People/Pets selection — long-press starts it, taps toggle, Merge hands
 *  over exactly the selected items; without a merge handler nothing selects. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ClusterSelectionComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private data class C(val id: Long, val name: String)

    private val items = listOf(C(1, "Ann"), C(2, "Bob"), C(3, "Cat"))

    private fun show(onMerge: ((List<C>) -> Unit)?, opened: MutableList<C> = mutableListOf()) {
        compose.setContent {
            GridScaffold(
                title = "People",
                onBack = {},
                loading = false,
                error = null,
                items = items,
                keyOf = { it.id },
                label = { it.name },
                subtitle = { "2 photos" },
                thumbUrl = { null },
                onItemClick = { opened += it },
                emptyHint = "none",
                onMergeSelected = onMerge,
            )
        }
    }

    @Test
    fun `long-press then taps select, and Merge gets exactly those`() {
        val merged = mutableListOf<List<C>>()
        show({ merged += it })

        compose.onNodeWithText("Ann").performTouchInput { longClick() }
        compose.onNodeWithText("1 selected").assertExists()
        compose.onNodeWithText("Merge").assertIsNotEnabled()

        compose.onNodeWithText("Cat").performClick()
        compose.onNodeWithText("2 selected").assertExists()
        compose.onNodeWithText("Bob").performClick()
        compose.onNodeWithText("Bob").performClick() // toggled off again
        compose.onNodeWithText("Merge").assertIsEnabled().performClick()

        assertEquals(listOf(listOf(C(1, "Ann"), C(3, "Cat"))), merged)
    }

    @Test
    fun `outside selection a tap opens the person`() {
        val opened = mutableListOf<C>()
        show({}, opened)
        compose.onNodeWithText("Select").performClick()
        compose.onNodeWithText("0 selected").assertExists()
        compose.onNodeWithContentDescription("Cancel selection").performClick()
        compose.onNodeWithText("People").assertExists()
        compose.onNodeWithText("Bob").performClick()
        assertEquals(listOf(C(2, "Bob")), opened)
    }

    @Test
    fun `without a merge handler nothing selects`() {
        val opened = mutableListOf<C>()
        show(null, opened)
        compose.onNodeWithText("Select").assertDoesNotExist()
        // With no long-press handler a long press is a tap — as the plain
        // `clickable` tile always behaved (assign mode, Trips, Memories).
        compose.onNodeWithText("Ann").performTouchInput { longClick() }
        compose.onNodeWithText("1 selected").assertDoesNotExist()
        compose.onNodeWithText("Ann").performClick()
        assertEquals(listOf(C(1, "Ann"), C(1, "Ann")), opened)
    }
}
