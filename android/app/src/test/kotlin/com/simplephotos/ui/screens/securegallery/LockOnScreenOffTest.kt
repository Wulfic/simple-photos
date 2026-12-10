package com.simplephotos.ui.screens.securegallery

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Q11: turning the screen off while the Secure Gallery was open left it open
 * and unlocked — only the ~1 h token expiry (O7) ever locked it. Composed for
 * real (Robolectric), with the lifecycle driven by hand the way the activity's
 * moves, the screen state set on the PowerManager, and a real `SCREEN_OFF`
 * broadcast.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LockOnScreenOffTest {

    @get:Rule
    val compose = createComposeRule()

    private class HandOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private val owner = HandOwner()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val locks = mutableListOf<String>()
    private var present by mutableStateOf(true)

    private fun setScreenOn(on: Boolean) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setIsInteractive(on)
    }

    private fun compose() {
        setScreenOn(true)
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalContext provides context) {
                if (present) LockOnScreenOff { reason -> locks += reason }
            }
        }
        compose.waitForIdle()
    }

    private fun move(vararg events: Lifecycle.Event) = compose.runOnIdle {
        events.forEach { owner.registry.handleLifecycleEvent(it) }
    }

    private fun screenOffBroadcast() {
        compose.runOnIdle { context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)) }
        shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    @Test
    fun screenOffWhileInFront_locksAtOnPause() {
        compose()
        setScreenOn(false)
        move(Lifecycle.Event.ON_PAUSE)
        assertEquals("screen off in front must lock at once", 1, locks.size)
    }

    @Test
    fun screenOffWhereOnStopComesFirst_stillLocks() {
        compose()
        move(Lifecycle.Event.ON_PAUSE) // screen still on: nothing yet
        setScreenOn(false)
        move(Lifecycle.Event.ON_STOP)
        assertEquals(1, locks.size)
    }

    @Test
    fun appSwitchWithTheScreenOn_doesNotLock_O7RuleStands() {
        compose()
        move(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP)
        move(Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME)
        assertTrue("app switch / Home / split screen keep the 1 h rule (owner)", locks.isEmpty())
    }

    @Test
    fun screenOffAfterTheAppWasAlreadyInTheBackground_locksFromTheBroadcast() {
        compose()
        move(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP) // Home, screen on
        assertTrue(locks.isEmpty())
        setScreenOn(false)
        screenOffBroadcast() // no lifecycle event left to see it
        assertEquals("a backgrounded unlocked gallery must lock on screen-off too", 1, locks.size)
    }

    @Test
    fun leavingTheScreen_unregistersTheReceiver() {
        compose()
        compose.runOnIdle { present = false }
        compose.waitForIdle()
        screenOffBroadcast()
        assertTrue("a disposed screen must not act (or leak its receiver)", locks.isEmpty())
    }

    @Test
    fun theRuleTable() {
        assertTrue(locksOn(Lifecycle.Event.ON_PAUSE, screenInteractive = false))
        assertTrue(locksOn(Lifecycle.Event.ON_STOP, screenInteractive = false))
        assertFalse(locksOn(Lifecycle.Event.ON_PAUSE, screenInteractive = true))
        assertFalse(locksOn(Lifecycle.Event.ON_STOP, screenInteractive = true))
        assertFalse(locksOn(Lifecycle.Event.ON_START, screenInteractive = false))
        assertFalse(locksOn(Lifecycle.Event.ON_RESUME, screenInteractive = false))
    }
}
