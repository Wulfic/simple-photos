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
import androidx.media3.exoplayer.ExoPlayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * O5, composed for real (Robolectric): swiping onto a video in the main viewer
 * starts it. The pages are the real [VideoPlayerPage] in a real pager with a
 * real ExoPlayer, wired to [loadSharedVideo] exactly as PhotoViewerScreen
 * wires it. `playWhenReady` is the player's app-side state, so nothing has to
 * decode for the assertions to mean "the user would see it play".
 *
 * The bug: the page being left paused the shared player when its own
 * `activeVideoUri` parameter — captured at composition, so still its own URI —
 * matched, even after the incoming page had already loaded and started the
 * next video. Whether that ran before or after the load depended on effect
 * order.
 */
@OptIn(ExperimentalFoundationApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, qualifiers = "w400dp-h800dp")
class VideoAutoplayOnSwipeTest {

    @get:Rule
    val compose = createComposeRule()

    private val pages = listOf("a", "b", "photo", "c")
    private fun uriOf(name: String) = Uri.parse("file:///o5-test/$name.mp4")

    private lateinit var player: ExoPlayer
    private lateinit var pager: PagerState

    private fun setViewer(startPage: Int) {
        compose.setContent {
            val context = LocalContext.current
            player = remember { ExoPlayer.Builder(context).build() }
            DisposableEffect(Unit) { onDispose { player.release() } }
            var activeVideoUri by remember { mutableStateOf<Uri?>(null) }
            pager = rememberPagerState(initialPage = startPage) { pages.size }
            HorizontalPager(
                state = pager,
                beyondBoundsPageCount = 0,
                modifier = Modifier.fillMaxSize().testTag("pager"),
            ) { page ->
                val name = pages[page]
                if (name == "photo") {
                    Box(Modifier.fillMaxSize())
                } else {
                    VideoPlayerPage(
                        uri = uriOf(name),
                        sharedPlayer = player,
                        activeVideoUri = activeVideoUri,
                        isActivePage = pager.currentPage == page,
                        filename = "$name.mp4",
                        onVideoUriReady = { uri, _, resume ->
                            if (uri != activeVideoUri) {
                                activeVideoUri = uri
                                loadSharedVideo(player, uri, resume)
                            }
                        },
                        playerError = null,
                    )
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
        assertEquals("loaded item", uriOf(name), player.currentMediaItem?.localConfiguration?.uri)
        assertTrue("$name should autoplay after the swipe", player.playWhenReady)
    }

    @Test
    fun openingOnAVideoPlaysIt() {
        setViewer(startPage = 0)
        assertPlaying("a")
    }

    @Test
    fun swipingForwardFromAVideoOntoAVideoPlaysIt() {
        setViewer(startPage = 0)
        swipe(forward = true)
        compose.runOnIdle { assertEquals(1, pager.currentPage) }
        assertPlaying("b")
    }

    @Test
    fun swipingBackFromAVideoOntoAVideoPlaysIt() {
        setViewer(startPage = 1)
        swipe(forward = false)
        compose.runOnIdle { assertEquals(0, pager.currentPage) }
        assertPlaying("a")
    }

    @Test
    fun swipingFromAPhotoOntoAVideoPlaysIt() {
        setViewer(startPage = 2)
        swipe(forward = true)
        compose.runOnIdle { assertEquals(3, pager.currentPage) }
        assertPlaying("c")
    }

    /** The ordering that failed before the fix: b's leave-pause ran after a had loaded. */
    @Test
    fun aPausedVideoSwipedAwayAndBackPlaysAgain() {
        setViewer(startPage = 0)
        compose.runOnIdle { player.playWhenReady = false }
        swipe(forward = true)
        swipe(forward = false)
        compose.runOnIdle { assertEquals(0, pager.currentPage) }
        assertPlaying("a")
    }

    @Test
    fun swipingBackAndForthBetweenVideosKeepsPlaying() {
        setViewer(startPage = 0)
        swipe(forward = true)
        assertPlaying("b")
        swipe(forward = false)
        assertPlaying("a")
        swipe(forward = true)
        assertPlaying("b")
    }

    /** The guard stays: leaving a video for a page that loads nothing still stops its sound. */
    @Test
    fun swipingFromAVideoOntoAPhotoPausesIt() {
        setViewer(startPage = 1)
        assertPlaying("b")
        swipe(forward = true)
        compose.runOnIdle {
            assertEquals(2, pager.currentPage)
            assertEquals(uriOf("b"), player.currentMediaItem?.localConfiguration?.uri)
            assertFalse("the video swiped away from must pause", player.playWhenReady)
        }
    }
}
