package com.simplephotos.ui.components

import android.app.Application
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * O6: the Settings thumbnail size is a four-way menu (Small / Normal / Large /
 * Huge), and a value saved by the old Normal/Large switch still means the same.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ThumbnailSizeTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `offers Small, Normal, Large, Huge in that order with Normal the default`() {
        assertEquals(listOf("Small", "Normal", "Large", "Huge"), ThumbnailSize.entries.map { it.label })
        assertEquals(ThumbnailSize.NORMAL, ThumbnailSize.DEFAULT)
    }

    @Test
    fun `values saved by the old switch keep their meaning and row height`() {
        assertEquals(ThumbnailSize.NORMAL, ThumbnailSize.fromStored("normal"))
        assertEquals(ThumbnailSize.LARGE, ThumbnailSize.fromStored("large"))
        assertEquals(180.dp, ThumbnailSize.fromStored("normal").rowHeight)
        assertEquals(240.dp, ThumbnailSize.fromStored("large").rowHeight)
    }

    @Test
    fun `every size reads back from what it stores`() {
        ThumbnailSize.entries.forEach { assertEquals(it, ThumbnailSize.fromStored(it.stored)) }
        assertEquals(120.dp, ThumbnailSize.fromStored("small").rowHeight)
        assertEquals(320.dp, ThumbnailSize.fromStored("huge").rowHeight)
    }

    @Test
    fun `missing or unknown values fall back to Normal`() {
        listOf(null, "", "LARGE", "gigantic").forEach {
            assertEquals(ThumbnailSize.NORMAL, ThumbnailSize.fromStored(it))
        }
    }

    @Test
    fun `row heights grow with the size`() {
        ThumbnailSize.entries.zipWithNext().forEach { (a, b) ->
            assertTrue("$a < $b", a.rowHeight < b.rowHeight)
        }
    }

    @Test
    fun `menu lists every size, marks the current one and reports the pick`() {
        var picked: ThumbnailSize? = null
        compose.setContent {
            ThumbnailSizeMenu(selected = ThumbnailSize.LARGE, onSelect = { picked = it })
        }
        compose.onNodeWithTag("thumbnailSizeButton").assertTextContains("Large").performClick()

        // Each size is a menu item; Large also labels the button.
        ThumbnailSize.entries.forEach {
            val expected = if (it == ThumbnailSize.LARGE) 2 else 1
            assertEquals(it.label, expected, compose.onAllNodesWithText(it.label).fetchSemanticsNodes().size)
        }
        // Exactly one checkmark, on Large.
        assertEquals(1, compose.onAllNodesWithContentDescription("Selected").fetchSemanticsNodes().size)

        compose.onNodeWithText("Huge").performClick()
        compose.waitForIdle()
        assertEquals(ThumbnailSize.HUGE, picked)
        // The menu closes after a pick.
        compose.onNodeWithText("Huge").assertDoesNotExist()
    }
}
