package com.simplephotos.ui.screens.securegallery

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Q11 (owner): after a screen-off lock the phone shows the regular gallery
 * with a short-lived "Secure Gallery locked · Unlock" bar. Its countdown
 * must only run while the app is on screen — the lock happens with the screen
 * off, and a bar that timed out in the dark would never be seen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SecureLockedBarTest {

    @get:Rule
    val compose = createComposeRule()

    private class HandOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private val owner = HandOwner()
    private var visible by mutableStateOf(true)
    private var unlocks = 0

    private fun compose(state: Lifecycle.State) {
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { owner.registry.currentState = state }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                SecureLockedBar(
                    visible = visible,
                    onUnlock = { unlocks++; visible = false },
                    onDismiss = { visible = false },
                )
            }
        }
        compose.mainClock.advanceTimeByFrame()
    }

    @Test
    fun showsTheMessageAndUnlockOpensTheGate() {
        compose(Lifecycle.State.RESUMED)
        compose.onNodeWithText("Secure Gallery locked").assertIsDisplayed()
        compose.onNodeWithText("Unlock").performClick()
        compose.mainClock.advanceTimeByFrame()
        assertEquals(1, unlocks)
        assertFalse(visible)
    }

    @Test
    fun closeDismissesIt() {
        compose(Lifecycle.State.RESUMED)
        compose.onNodeWithContentDescription("Dismiss").performClick()
        compose.mainClock.advanceTimeByFrame()
        assertFalse(visible)
        assertEquals(0, unlocks)
    }

    @Test
    fun hidesByItselfOnlyAfterBeingOnScreen() {
        compose(Lifecycle.State.CREATED) // screen still off: activity stopped
        compose.mainClock.advanceTimeBy(SECURE_LOCKED_BAR_MS * 3)
        assertTrue("must not time out while nobody can see it", visible)

        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle() // flush the state write so the countdown can (re)start
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(SECURE_LOCKED_BAR_MS - 1_000)
        assertTrue("still up before its time on screen is over", visible)
        compose.mainClock.advanceTimeBy(2_000)
        assertFalse("gone after its time on screen", visible)
    }
}
