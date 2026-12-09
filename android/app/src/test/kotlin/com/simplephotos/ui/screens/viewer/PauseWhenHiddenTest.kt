package com.simplephotos.ui.screens.viewer

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * Q10: a video kept playing with the screen off (and after Home), because no
 * player in the app listened to the lifecycle. Composed for real (Robolectric)
 * with a real ExoPlayer and a lifecycle driven by hand, the way the activity's
 * would move on screen-off / Home / split-screen focus loss.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PauseWhenHiddenTest {

    @get:Rule
    val compose = createComposeRule()

    private class HandOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private val owner = HandOwner()
    private lateinit var player: ExoPlayer
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun setScreenOn(on: Boolean) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setIsInteractive(on)
    }

    private fun compose(resumeOnReturn: Boolean) {
        setScreenOn(true)
        compose.runOnIdle {
            owner.registry.currentState = Lifecycle.State.RESUMED
            player = ExoPlayer.Builder(context).build().apply {
                setMediaItem(MediaItem.fromUri(Uri.parse("file:///q10/clip.mp4")))
                playWhenReady = true
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalContext provides context) {
                PauseWhenHidden(player, resumeOnReturn = resumeOnReturn)
            }
        }
        compose.waitForIdle()
    }

    private fun move(vararg events: Lifecycle.Event) = compose.runOnIdle {
        events.forEach { owner.registry.handleLifecycleEvent(it) }
    }

    private fun playing(): Boolean = compose.runOnIdle { player.playWhenReady }

    @After
    fun release() {
        if (::player.isInitialized) compose.runOnIdle { player.release() }
    }

    @Test
    fun homeOrScreenOffStopsTheActivity_thePlayingVideoPauses_andStaysPausedOnReturn() {
        compose(resumeOnReturn = false)
        move(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP)
        assertFalse("a stopped app must not keep playing", playing())
        move(Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME)
        assertFalse("owner: the video stays paused on return", playing())
    }

    @Test
    fun screenOffPausesAtOnPause_evenBeforeOnStop() {
        compose(resumeOnReturn = false)
        setScreenOn(false)
        move(Lifecycle.Event.ON_PAUSE)
        assertFalse("screen off must pause at once", playing())
    }

    @Test
    fun splitScreenFocusLossKeepsPlaying() {
        compose(resumeOnReturn = false)
        move(Lifecycle.Event.ON_PAUSE) // still visible, screen on
        assertTrue("a visible app in split screen keeps playing", playing())
    }

    @Test
    fun aMutedLoopResumesOnReturn() {
        compose(resumeOnReturn = true)
        move(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP)
        assertFalse(playing())
        move(Lifecycle.Event.ON_START)
        assertTrue("a Live-photo loop picks up again by itself", playing())
    }

    @Test
    fun aUserPauseIsNeverUndoneByReturning() {
        compose(resumeOnReturn = true)
        compose.runOnIdle { player.playWhenReady = false }
        move(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_START)
        assertFalse("only what WE paused may be resumed", playing())
    }

    @Test
    fun theRuleTable() {
        assertTrue(pausesOn(Lifecycle.Event.ON_STOP, screenInteractive = true))
        assertTrue(pausesOn(Lifecycle.Event.ON_STOP, screenInteractive = false))
        assertTrue(pausesOn(Lifecycle.Event.ON_PAUSE, screenInteractive = false))
        assertFalse(pausesOn(Lifecycle.Event.ON_PAUSE, screenInteractive = true))
        assertFalse(pausesOn(Lifecycle.Event.ON_START, screenInteractive = false))
        assertFalse(pausesOn(Lifecycle.Event.ON_RESUME, screenInteractive = true))
    }

    /** Only worth anything if every player in the app goes through it. */
    @Test
    fun everyPlayerInTheAppUsesIt() {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        var root: File? = null
        while (dir != null && root == null) {
            root = listOf("app/src/main/kotlin", "src/main/kotlin")
                .map { File(dir, "$it/com/simplephotos") }
                .firstOrNull { it.isDirectory }
            dir = dir.parentFile
        }
        val sources = (root ?: throw AssertionError("main sources not found")).walkTopDown()
            .filter { it.isFile && it.extension == "kt" }.toList()
        val builders = sources.sumOf { f -> Regex("""ExoPlayer\.Builder\(""").findAll(f.readText()).count() }
        val guarded = sources.sumOf { f -> Regex("""\bPauseWhenHidden\((?!player: Player)""").findAll(f.readText()).count() }
        assertEquals("every ExoPlayer.Builder needs a PauseWhenHidden next to it", builders, guarded)
        assertTrue("expected the four known players", builders >= 4)
    }
}
