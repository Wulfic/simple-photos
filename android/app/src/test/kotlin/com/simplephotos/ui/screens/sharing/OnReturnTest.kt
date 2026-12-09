package com.simplephotos.ui.screens.sharing

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Q12c: the shared list / grid reload when the user comes BACK to them (a photo
 * removed in the viewer, an album left or deleted) — but not on first show,
 * where the view model already loads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class OnReturnTest {

    @get:Rule
    val compose = createComposeRule()

    private class HandOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun `fires on each return, not on the first resume`() {
        val owner = HandOwner()
        var returns = 0
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                OnReturn { returns++ }
            }
        }
        fun move(vararg e: Lifecycle.Event) = compose.runOnIdle { e.forEach { owner.registry.handleLifecycleEvent(it) } }

        move(Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME)
        assertEquals("first show: the view model loads by itself", 0, compose.runOnIdle { returns })
        move(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME)
        assertEquals(1, compose.runOnIdle { returns })
        move(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_RESUME)
        assertEquals(2, compose.runOnIdle { returns })
    }
}
