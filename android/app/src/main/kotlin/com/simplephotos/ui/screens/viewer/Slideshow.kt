/**
 * Slideshow MODE for the viewers (Q4). Android had no slideshow at all; rather
 * than a second screen that re-implements decrypting, paging, GIFs, bursts and
 * crops, a slideshow is the viewer's own pager advanced on a timer. Both the
 * regular [PhotoViewerScreen] and the Secure Gallery's viewer use these pieces.
 *
 * Web parity (`useSlideshow.ts`): photos and GIFs only — videos and audio are
 * skipped —, it loops, shuffle and speed (3 / 5 / 8 / 10 s, default 5) are
 * remembered. A manual swipe restarts the countdown on the new page.
 */
package com.simplephotos.ui.screens.viewer

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.random.Random

private const val TAG = "Slideshow"

/** Speeds offered, in ms — the web's SPEED_OPTIONS. */
internal val SLIDESHOW_SPEEDS = listOf(3_000L, 5_000L, 8_000L, 10_000L)
internal const val SLIDESHOW_DEFAULT_SPEED = 5_000L

/**
 * The order a slideshow walks the viewer's pages in. Pure, so the rules are
 * unit-tested without a pager.
 */
internal class SlideshowPlan private constructor(
    /** Page indices in play order. */
    val order: List<Int>,
    private val shuffled: Boolean,
) {
    val isEmpty: Boolean get() = order.isEmpty()

    /** The page to show first, or null when there is nothing to show. */
    fun first(): Int? = order.firstOrNull()

    /**
     * The page after [current]. Loops. A page outside the plan (the user swiped
     * onto a video) continues with the next slide after it in grid order, or
     * from the start of a shuffled order.
     */
    fun next(current: Int): Int? {
        if (order.isEmpty()) return null
        val i = order.indexOf(current)
        if (i >= 0) return order[(i + 1) % order.size]
        if (shuffled) return order[0]
        return order.firstOrNull { it > current } ?: order[0]
    }

    companion object {
        /** What a slideshow shows: photos and GIFs, not videos or audio. */
        fun isSlide(mediaType: String?): Boolean =
            mediaType.isNullOrEmpty() || mediaType == "photo" || mediaType == "gif"

        /**
         * Pages of [mediaTypes] (one per pager page) that are slides, starting at
         * [startPage] — or the next slide after it — so a slideshow opened on a
         * photo begins there. Shuffled: that start, then the rest in random order.
         */
        fun build(
            mediaTypes: List<String?>,
            startPage: Int,
            shuffle: Boolean,
            random: Random = Random.Default,
        ): SlideshowPlan {
            val slides = mediaTypes.indices.filter { isSlide(mediaTypes[it]) }
            if (slides.isEmpty()) return SlideshowPlan(emptyList(), shuffle)
            val startAt = slides.indexOfFirst { it >= startPage }.let { if (it < 0) 0 else it }
            val rotated = slides.drop(startAt) + slides.take(startAt)
            if (!shuffle) return SlideshowPlan(rotated, false)
            return SlideshowPlan(listOf(rotated[0]) + rotated.drop(1).shuffled(random), true)
        }
    }
}

/** The slideshow's live settings; speed + shuffle persist across sessions. */
@Stable
internal class SlideshowState(private val prefs: android.content.SharedPreferences?) {
    var playing by mutableStateOf(true)
    var controlsVisible by mutableStateOf(true)
    var intervalMs by mutableLongStateOf(
        prefs?.getLong(KEY_SPEED, SLIDESHOW_DEFAULT_SPEED)?.takeIf { it in SLIDESHOW_SPEEDS }
            ?: SLIDESHOW_DEFAULT_SPEED
    )
        private set
    var shuffle by mutableStateOf(prefs?.getBoolean(KEY_SHUFFLE, false) ?: false)
        private set

    /** Bumped by any control, so the auto-hide countdown restarts. */
    var interaction by mutableIntStateOf(0)

    fun nextSpeed() {
        val i = SLIDESHOW_SPEEDS.indexOf(intervalMs)
        intervalMs = SLIDESHOW_SPEEDS[(i + 1) % SLIDESHOW_SPEEDS.size]
        prefs?.edit()?.putLong(KEY_SPEED, intervalMs)?.apply()
        interaction++
    }

    fun toggleShuffle() {
        shuffle = !shuffle
        prefs?.edit()?.putBoolean(KEY_SHUFFLE, shuffle)?.apply()
        interaction++
    }

    fun togglePlaying() {
        playing = !playing
        interaction++
    }

    companion object {
        const val PREFS = "slideshow"
        const val KEY_SPEED = "speed_ms"
        const val KEY_SHUFFLE = "shuffle"
    }
}

@Composable
internal fun rememberSlideshowState(): SlideshowState {
    val context = LocalContext.current
    return remember {
        SlideshowState(context.getSharedPreferences(SlideshowState.PREFS, Context.MODE_PRIVATE))
    }
}

/**
 * Drives [pagerState] through [mediaTypes]' slides while the slideshow plays,
 * and keeps the screen on for as long as it is composed. The plan is rebuilt
 * from the current page when shuffle changes or the list does.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SlideshowDriver(
    state: SlideshowState,
    pagerState: PagerState,
    mediaTypes: List<String?>,
) {
    val plan = remember(mediaTypes, state.shuffle) {
        SlideshowPlan.build(mediaTypes, pagerState.currentPage, state.shuffle)
    }
    LaunchedEffect(plan) {
        val first = plan.first()
        if (first == null) {
            android.util.Log.w(TAG, "nothing to show: ${mediaTypes.size} pages, no photos or GIFs")
            return@LaunchedEffect
        }
        if (first != pagerState.currentPage) pagerState.scrollToPage(first)
    }
    LaunchedEffect(pagerState.currentPage, state.playing, state.intervalMs, plan) {
        if (!state.playing) return@LaunchedEffect
        kotlinx.coroutines.delay(state.intervalMs)
        val current = pagerState.currentPage
        val next = plan.next(current) ?: return@LaunchedEffect
        if (next == current) return@LaunchedEffect
        // A neighbour slides in like a swipe; a jump (shuffle, skipped videos)
        // cuts — animating across 500 pages would scroll through all of them.
        if (abs(next - current) == 1) pagerState.animateScrollToPage(next)
        else pagerState.scrollToPage(next)
    }
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    // Controls fade after 3 s, like the viewer's own chrome.
    LaunchedEffect(state.controlsVisible, state.interaction) {
        if (state.controlsVisible) {
            kotlinx.coroutines.delay(3_000)
            state.controlsVisible = false
        }
    }
}

/** Bottom bar: close · play/pause · speed · shuffle, and the position. */
@Composable
internal fun SlideshowControls(
    state: SlideshowState,
    position: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = state.controlsVisible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier,
    ) {
        Surface(color = Color.Black.copy(alpha = 0.7f), modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, contentDescription = "Stop slideshow", tint = Color.White)
                }
                Text(position, color = Color.White)
                IconButton(onClick = { state.togglePlaying() }) {
                    Icon(
                        if (state.playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (state.playing) "Pause slideshow" else "Play slideshow",
                        tint = Color.White,
                    )
                }
                TextButton(onClick = { state.nextSpeed() }) {
                    Text("${state.intervalMs / 1000}s", color = Color.White)
                }
                IconButton(onClick = { state.toggleShuffle() }) {
                    Icon(
                        Icons.Default.Shuffle,
                        contentDescription = if (state.shuffle) "Shuffle on" else "Shuffle off",
                        tint = if (state.shuffle) Color(0xFF60A5FA) else Color.White.copy(alpha = 0.6f),
                    )
                }
            }
        }
    }
}
