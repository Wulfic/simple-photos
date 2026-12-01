/**
 * Draggable fast scroller for the photo grids (N6).
 *
 * The owner had to swipe repeatedly to reach the bottom of an 11k-photo grid.
 * This is one right-edge thumb shared by every photo grid: it appears while the
 * grid scrolls, fades out shortly after, and while visible can be dragged to
 * jump anywhere in the list, with an optional bubble ("Nov 2026") naming where
 * the drag will land.
 *
 * The math and the label are pure ([FastScrollMath], [fastScrollLabel]) so they
 * are JVM-tested; the composable only wires them to a [FastScrollTarget], which
 * adapts both `LazyListState` (the justified grids) and `LazyGridState`.
 */
package com.simplephotos.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.simplephotos.data.album.AlbumSort
import com.simplephotos.data.album.AlbumSortField
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

// ── Pure logic ──────────────────────────────────────────────────────────────

internal object FastScrollMath {

    /** Lists shorter than this many screens scroll fine by hand. */
    private const val MIN_SCREENS = 2

    fun isWorthShowing(total: Int, visible: Int): Boolean =
        visible > 0 && total > visible * MIN_SCREENS

    /**
     * Where the thumb sits, 0 (top) … 1 (last screen). The scrollable range is
     * `total − visible` items: at the last screen the first visible item is
     * `total − visible`, so that maps to 1.
     */
    fun thumbFraction(firstIndex: Int, firstOffsetFraction: Float, visible: Int, total: Int): Float {
        val scrollable = total - visible
        if (scrollable <= 0) return 0f
        val pos = firstIndex + firstOffsetFraction.coerceIn(0f, 1f)
        return (pos / scrollable).coerceIn(0f, 1f)
    }

    /** The item a drag to [fraction] jumps to. 1 means the very last item. */
    fun targetIndex(fraction: Float, visible: Int, total: Int): Int {
        if (total <= 0) return 0
        val f = fraction.coerceIn(0f, 1f)
        if (f >= 1f) return total - 1
        val scrollable = (total - visible).coerceAtLeast(0)
        return (f * scrollable).toInt().coerceIn(0, total - 1)
    }

    /** The thumb's top edge travels the track minus its own height. */
    fun thumbTop(fraction: Float, trackPx: Float, thumbPx: Float): Float =
        fraction.coerceIn(0f, 1f) * (trackPx - thumbPx).coerceAtLeast(0f)

    fun fractionForThumbTop(topPx: Float, trackPx: Float, thumbPx: Float): Float {
        val travel = trackPx - thumbPx
        if (travel <= 0f) return 0f
        return (topPx / travel).coerceIn(0f, 1f)
    }
}

/**
 * The bubble text for an item: its first letter under a Name sort ("#" for a
 * digit), otherwise its month and year in the viewer's zone. Null when there is
 * nothing honest to show (no date, no name) — no bubble beats a wrong one.
 */
fun fastScrollLabel(
    sort: AlbumSort?,
    takenAtMillis: Long,
    name: String?,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String? {
    if (sort?.field == AlbumSortField.NAME) {
        val c = name?.firstOrNull { it.isLetterOrDigit() } ?: return null
        return if (c.isDigit()) "#" else c.uppercaseChar().toString()
    }
    if (takenAtMillis <= 0L) return null
    return DateTimeFormatter.ofPattern("MMM yyyy", locale)
        .format(Instant.ofEpochMilli(takenAtMillis).atZone(zone))
}

// ── What the scroller drives ────────────────────────────────────────────────

/** A lazy container the scroller can read and jump. Reads are snapshot state. */
@Stable
interface FastScrollTarget {
    val totalItems: Int
    val visibleItems: Int
    val firstIndex: Int
    /** How far past [firstIndex] the viewport is, in items (0 … <1 per row). */
    val firstOffsetFraction: Float
    val isScrolling: Boolean
    suspend fun jumpTo(index: Int)
}

fun LazyListState.asFastScrollTarget(): FastScrollTarget = object : FastScrollTarget {
    private val s = this@asFastScrollTarget
    override val totalItems get() = s.layoutInfo.totalItemsCount
    override val visibleItems get() = s.layoutInfo.visibleItemsInfo.size
    override val firstIndex get() = s.firstVisibleItemIndex
    override val firstOffsetFraction: Float get() {
        val first = s.layoutInfo.visibleItemsInfo.firstOrNull() ?: return 0f
        return if (first.size > 0) s.firstVisibleItemScrollOffset.toFloat() / first.size else 0f
    }
    override val isScrolling get() = s.isScrollInProgress
    override suspend fun jumpTo(index: Int) = s.scrollToItem(index)
}

fun LazyGridState.asFastScrollTarget(): FastScrollTarget = object : FastScrollTarget {
    private val s = this@asFastScrollTarget
    override val totalItems get() = s.layoutInfo.totalItemsCount
    override val visibleItems get() = s.layoutInfo.visibleItemsInfo.size
    override val firstIndex get() = s.firstVisibleItemIndex
    override val firstOffsetFraction: Float get() {
        val items = s.layoutInfo.visibleItemsInfo
        val first = items.firstOrNull() ?: return 0f
        val h = first.size.height
        if (h <= 0) return 0f
        // A grid scrolls a whole row of items at a time.
        val perRow = items.count { it.row == first.row }.coerceAtLeast(1)
        return s.firstVisibleItemScrollOffset.toFloat() / h * perRow
    }
    override val isScrolling get() = s.isScrollInProgress
    override suspend fun jumpTo(index: Int) = s.scrollToItem(index)
}

// ── Composable ──────────────────────────────────────────────────────────────

/** Test tag on the draggable thumb (Robolectric compose tests). */
const val FAST_SCROLL_THUMB_TAG = "fastScrollThumb"

private val THUMB_HEIGHT = 48.dp
private val TOUCH_WIDTH = 36.dp
private const val HIDE_AFTER_MS = 1_500L

/**
 * Overlay this on the grid (`Modifier.matchParentSize()` inside the grid's Box).
 * It consumes touches only on the visible thumb, so a hidden scroller never
 * steals a tap from the tile under it.
 *
 * @param bottomInset keeps the thumb clear of a FAB at the bottom-end.
 * @param labelFor bubble text for an item index of the target; null = no bubble.
 */
@Composable
fun FastScroller(
    target: FastScrollTarget,
    modifier: Modifier = Modifier,
    bottomInset: Dp = 0.dp,
    labelFor: ((index: Int) -> String?)? = null,
) {
    val density = LocalDensity.current
    val thumbPx = with(density) { THUMB_HEIGHT.toPx() }

    var trackPx by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    var dragTop by remember { mutableFloatStateOf(0f) }
    var shown by remember { mutableStateOf(false) }

    val worth by remember(target) {
        derivedStateOf { FastScrollMath.isWorthShowing(target.totalItems, target.visibleItems) }
    }
    val fraction by remember(target) {
        derivedStateOf {
            FastScrollMath.thumbFraction(
                target.firstIndex, target.firstOffsetFraction, target.visibleItems, target.totalItems
            )
        }
    }

    val active = dragging || target.isScrolling
    LaunchedEffect(active) {
        if (active) shown = true else { delay(HIDE_AFTER_MS); shown = false }
    }
    val alpha by animateFloatAsState(if (shown && worth) 1f else 0f, label = "fastScrollAlpha")

    // While dragging, jump to wherever the thumb is. collectLatest drops stale
    // positions, so a fast drag over 11k photos never queues jumps.
    LaunchedEffect(target) {
        snapshotFlow { if (dragging) dragTop else null }
            .filterNotNull()
            .collectLatest { top ->
                val f = FastScrollMath.fractionForThumbTop(top, trackPx, thumbPx)
                target.jumpTo(FastScrollMath.targetIndex(f, target.visibleItems, target.totalItems))
            }
    }

    val dragState = rememberDraggableState { delta ->
        dragTop = (dragTop + delta).coerceIn(0f, (trackPx - thumbPx).coerceAtLeast(0f))
    }

    if (!worth) return

    Box(
        modifier
            .padding(bottom = bottomInset)
            .onSizeChanged { trackPx = it.height.toFloat() }
    ) {
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .offset {
                    val top = if (dragging) dragTop else FastScrollMath.thumbTop(fraction, trackPx, thumbPx)
                    IntOffset(0, top.roundToInt())
                }
                .size(width = TOUCH_WIDTH, height = THUMB_HEIGHT)
                .testTag(FAST_SCROLL_THUMB_TAG)
                .graphicsLayer { this.alpha = alpha }
                // Attached only while shown: `draggable(enabled = false)` still
                // swallowed taps on the photo under the hidden thumb (caught by
                // FastScrollerComposeTest). Keep the drag alive past `shown`.
                .then(
                    if (shown || dragging) Modifier.draggable(
                        state = dragState,
                        orientation = Orientation.Vertical,
                        startDragImmediately = true,
                        onDragStarted = {
                            dragTop = FastScrollMath.thumbTop(fraction, trackPx, thumbPx)
                            dragging = true
                        },
                        onDragStopped = { dragging = false },
                    ) else Modifier
                )
        ) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 4.dp)
                    .size(width = if (dragging) 8.dp else 6.dp, height = THUMB_HEIGHT - 8.dp)
                    .background(
                        if (dragging) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        RoundedCornerShape(50)
                    )
            )
        }

        if (dragging && labelFor != null) {
            val f = FastScrollMath.fractionForThumbTop(dragTop, trackPx, thumbPx)
            val label = labelFor(FastScrollMath.targetIndex(f, target.visibleItems, target.totalItems))
            if (label != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shadowElevation = 4.dp,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .offset {
                            IntOffset(
                                -(TOUCH_WIDTH + 8.dp).roundToPx(),
                                (dragTop + thumbPx / 2 - 18.dp.toPx()).roundToInt()
                            )
                        }
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                }
            }
        }
    }
}
