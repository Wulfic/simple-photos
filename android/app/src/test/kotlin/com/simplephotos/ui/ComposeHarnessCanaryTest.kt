package com.simplephotos.ui

import android.app.Application
import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.compose.LifecycleResumeEffect
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Proves the JVM compose harness can see the class of bug that shipped as N12:
 * a call that compiles but throws on first composition. If this ever stops
 * throwing, either the Compose BOM was bumped past UI 1.7 (then delete this and
 * relax LifecycleComposeGuardTest) or the harness stopped composing for real —
 * and every compose test in this suite is suspect.
 *
 * `application = Application` keeps Hilt's app (and its startup work) out of
 * every Robolectric test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ComposeHarnessCanaryTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the harness composes for real`() {
        compose.setContent { BasicText("hello") }
        compose.onNodeWithText("hello").assertExists()
    }

    @Test
    fun `the harness reproduces the N12 Settings crash`() {
        val thrown = runCatching {
            compose.setContent {
                LifecycleResumeEffect(Unit) { onPauseOrDispose { } }
            }
            compose.waitForIdle()
        }.exceptionOrNull()
        assertTrue(
            "expected the N12 crash, got $thrown",
            thrown is IllegalStateException &&
                thrown.message.orEmpty().contains("LocalLifecycleOwner not present")
        )
    }
}
