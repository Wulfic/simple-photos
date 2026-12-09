package com.simplephotos.ui.components

import android.app.Application
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onAllNodesWithText
import com.simplephotos.ui.navigation.AppWindows
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Q5: at the window cap the profile menu's "New Window" is greyed out (disabled)
 * and keeps its plain label. It used to relabel itself "New Window (limit
 * reached)", which the owner asked to drop.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NewWindowMenuComposeTest {

    @get:Rule
    val compose = createComposeRule()

    /** Windows this test registered on the process-wide counter; undone in [restore]. */
    private var opened = 0

    @After
    fun restore() {
        repeat(opened) { AppWindows.counter.closed() }
        opened = 0
    }

    private fun fillToCap() {
        while (AppWindows.counter.canOpenAnother()) {
            AppWindows.counter.opened()
            opened++
        }
    }

    private fun openMenu() {
        compose.setContent {
            UserMenu(
                username = "owner",
                isSyncing = false,
                inactiveTextColor = Color.Gray,
                onSecureGalleryClick = {},
                onSettingsClick = {},
                onLogout = {},
            )
        }
        // The avatar shows the username's initial; tapping it opens the menu.
        compose.onNodeWithText("O").performClick()
        compose.waitForIdle()
    }

    private val newWindowItem = hasText("New Window") and hasClickAction()

    @Test
    fun `at the window cap New Window is greyed out and says nothing else`() {
        fillToCap()
        openMenu()

        compose.onNode(newWindowItem).assertIsNotEnabled()
        assertEquals(
            "the label must not change at the cap",
            0,
            compose.onAllNodesWithText("limit reached", substring = true).fetchSemanticsNodes().size,
        )
    }

    @Test
    fun `below the cap New Window is enabled`() {
        assertEquals(true, AppWindows.counter.canOpenAnother())
        openMenu()

        compose.onNode(newWindowItem).assertIsEnabled()
    }
}
