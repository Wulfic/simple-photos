package com.simplephotos.ui.screens.viewer

import android.app.Application
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * O5 in the Secure Gallery viewer, composed for real (Robolectric): every page
 * owns its own ExoPlayer, created idle and unprepared exactly like
 * `SecureVideoPage`'s, in a real pager swiped by touch. Before the fix the page
 * only prepared, so a secure video never started without a tap.
 */
@OptIn(ExperimentalFoundationApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w400dp-h800dp")
class PlayWhileActiveTest {

    @get:Rule
    val compose = createComposeRule()

    private val pages = listOf("a", "b", "photo", "c")
    private val players = mutableMapOf<String, ExoPlayer>()
    private lateinit var pager: PagerState
    private var failedPage by mutableStateOf<String?>(null)

    private fun setViewer(startPage: Int) {
        compose.setContent {
            val context = LocalContext.current
            pager = rememberPagerState(initialPage = startPage) { pages.size }
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize().testTag("pager")) { page ->
                val name = pages[page]
                if (name == "photo") {
                    Box(Modifier.fillMaxSize())
                } else {
                    val player = remember(name) {
                        ExoPlayer.Builder(context).build().apply {
                            setMediaItem(MediaItem.fromUri(Uri.parse("file:///o5-secure/$name.mp4")))
                            playWhenReady = false
                        }
                    }
                    players[name] = player
                    DisposableEffect(player) { onDispose { player.release() } }
                    PlayWhileActive(player, isActivePage = pager.currentPage == page, canPlay = failedPage != name)
                    Box(Modifier.fillMaxSize())
                }
            }
        }
        compose.waitForIdle()
    }

    private fun swipe(forward: Boolean) {
        compose.onNodeWithTag("pager").performTouchInput { if (forward) swipeLeft() else swipeRight() }
        compose.waitForIdle()
    }

    private fun assertPlaying(name: String) = compose.runOnIdle {
        val p = players.getValue(name)
        assertTrue("$name should have been prepared", p.playbackState != Player.STATE_IDLE || p.playerError != null)
        assertTrue("$name should autoplay", p.playWhenReady)
    }

    @Test
    fun openingOnASecureVideoPlaysIt() {
        setViewer(startPage = 0)
        assertPlaying("a")
    }

    @Test
    fun swipingOntoASecureVideoPlaysItAndPausesTheOneLeft() {
        setViewer(startPage = 0)
        swipe(forward = true)
        compose.runOnIdle { assertEquals(1, pager.currentPage) }
        assertPlaying("b")
        // a was paused the moment b became active (mid-swipe, while both pages
        // were composed), not merely released when the pager dropped it.
        compose.runOnIdle { assertFalse("a must pause on leaving", players.getValue("a").playWhenReady) }
    }

    @Test
    fun swipingBackAndFromAPhotoPlays() {
        setViewer(startPage = 1)
        swipe(forward = false)
        assertPlaying("a")
        swipe(forward = true)
        swipe(forward = true)
        swipe(forward = true)
        compose.runOnIdle { assertEquals(3, pager.currentPage) }
        assertPlaying("c")
    }

    @Test
    fun aTapPauseOnTheActivePageStands() {
        setViewer(startPage = 0)
        compose.runOnIdle { players.getValue("a").playWhenReady = false }
        // An unrelated recomposition of the page must not restart it.
        failedPage = "nothing"
        compose.waitForIdle()
        compose.runOnIdle { assertFalse("the user's pause must stand", players.getValue("a").playWhenReady) }
    }

    @Test
    fun aFailedVideoIsNotPreparedAgain() {
        failedPage = "a"
        setViewer(startPage = 0)
        compose.runOnIdle {
            val a = players.getValue("a")
            assertEquals(Player.STATE_IDLE, a.playbackState)
            assertFalse(a.playWhenReady)
        }
    }

    /** The policy above is only worth anything if the secure page uses it. */
    @Test
    fun theSecureVideoPageUsesIt() {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        var src: File? = null
        while (dir != null && src == null) {
            src = listOf("app/src/main/kotlin", "src/main/kotlin")
                .map { File(dir, "$it/com/simplephotos/ui/screens/securegallery/SecurePhotoViewer.kt") }
                .firstOrNull { it.isFile }
            dir = dir.parentFile
        }
        val text = (src ?: throw AssertionError("SecurePhotoViewer.kt not found")).readText()
        assertTrue(text.contains("PlayWhileActive(player, isActivePage, canPlay = !failed)"))
    }
}
