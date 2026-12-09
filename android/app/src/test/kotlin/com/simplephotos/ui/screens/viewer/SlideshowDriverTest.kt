package com.simplephotos.ui.screens.viewer

import android.app.Application
import android.content.Context
import android.view.View
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Q4: the slideshow driver advances a REAL pager on its timer, skips videos,
 * stops when paused, keeps the screen on only while it runs, and remembers
 * speed + shuffle.
 */
@OptIn(ExperimentalFoundationApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SlideshowDriverTest {

    @get:Rule
    val compose = createComposeRule()

    // 0 photo, 1 video, 2 gif, 3 photo
    private val types = listOf("photo", "video", "gif", "photo")

    private lateinit var pager: PagerState
    private lateinit var view: View

    private fun start(state: SlideshowState, running: () -> Boolean = { true }) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            pager = rememberPagerState(pageCount = { types.size })
            view = LocalView.current
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize()) }
            if (running()) SlideshowDriver(state, pager, types)
        }
        compose.mainClock.advanceTimeByFrame()
    }

    private fun advance(ms: Long) {
        compose.mainClock.advanceTimeBy(ms)
        compose.waitForIdle()
    }

    @Test
    fun `advances on the timer, skipping the video, and loops`() {
        val state = SlideshowState(null)
        start(state)
        assertEquals(0, pager.currentPage)
        advance(SLIDESHOW_DEFAULT_SPEED + 1_000)
        assertEquals("video page 1 skipped", 2, pager.currentPage)
        advance(SLIDESHOW_DEFAULT_SPEED + 1_000)
        assertEquals(3, pager.currentPage)
        advance(SLIDESHOW_DEFAULT_SPEED + 1_000)
        assertEquals("loops", 0, pager.currentPage)
    }

    @Test
    fun `paused does not advance`() {
        val state = SlideshowState(null)
        start(state)
        compose.runOnIdle { state.togglePlaying() }
        advance(3 * SLIDESHOW_DEFAULT_SPEED)
        assertEquals(0, pager.currentPage)
    }

    @Test
    fun `the screen stays on only while the slideshow runs`() {
        val state = SlideshowState(null)
        var running by mutableStateOf(true)
        start(state) { running }
        assertTrue(view.keepScreenOn)
        compose.mainClock.autoAdvance = true
        running = false
        compose.waitForIdle()
        assertFalse(view.keepScreenOn)
    }

    @Test
    fun `speed cycles through the web's options and is remembered with shuffle`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences(SlideshowState.PREFS, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val s = SlideshowState(prefs)
        assertEquals(5_000L, s.intervalMs)
        s.nextSpeed(); assertEquals(8_000L, s.intervalMs)
        s.nextSpeed(); s.nextSpeed(); assertEquals("wraps", 3_000L, s.intervalMs)
        s.toggleShuffle()
        val again = SlideshowState(prefs)
        assertEquals(3_000L, again.intervalMs)
        assertTrue(again.shuffle)
        // A corrupt stored speed falls back to the default instead of a 0 ms spin.
        prefs.edit().putLong(SlideshowState.KEY_SPEED, 0L).commit()
        assertEquals(SLIDESHOW_DEFAULT_SPEED, SlideshowState(prefs).intervalMs)
    }
}
