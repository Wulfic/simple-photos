/**
 * Justified flex-row grid — Google-Photos-style layout where photos maintain
 * their natural aspect ratios.  Each row is filled by items whose widths are
 * proportional to their aspect ratio so the row fills the container width
 * exactly.  The last (incomplete) row keeps natural widths without stretching.
 *
 * Port of the web `justifiedLayout.ts` packing rules (incl. the Q3 minimum row height).
 */
package com.simplephotos.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

// ── Data types ──────────────────────────────────────────────────────────────

/**
 * A row of several photos is never fitted shorter than this fraction of the
 * target height (Q3) — the photo that would squeeze it starts the next row.
 * Same value as the web's `justifiedLayout.ts`.
 */
internal const val MIN_ROW_FRACTION = 0.7f

/**
 * A row is never fitted taller than this × target; one that would be (a lone
 * portrait left behind) keeps natural widths instead, like the last row.
 */
internal const val MAX_ROW_FRACTION = 2f

internal data class LayoutRow(
    val startIdx: Int,
    val count: Int,
    val height: Float,   // px
    val isFull: Boolean  // true when items naturally filled the container width
)

/**
 * Compute justified rows using a greedy algorithm with look-back — the same
 * rules as the web's `justifiedLayout.ts` (shared test vectors).
 *
 * For each row the total "natural width at targetHeight" of accumulated items
 * is tracked.  Once it exceeds [containerWidthPx] the row is closed and its
 * actual height shrunk so everything fits exactly.
 *
 * Including the item that overshoots can collapse the row height — a panorama,
 * or simply a portrait plus two landscapes on a phone — and crush every photo
 * on the row. So the row height is compared *with* vs *without* that item:
 *  - with it the row would fall below [MIN_ROW_FRACTION] × target ⇒ the item
 *    starts the next row (Q3: a portrait never shrinks to a sliver);
 *  - otherwise whichever lands closer to the target wins.
 * A row left behind that would have to grow past [MAX_ROW_FRACTION] × target to
 * fill the width keeps natural widths instead, as do the last row and a row
 * flushed by [breakBefore]. Single-item rows are exempt from the minimum.
 *
 * @param breakBefore   Set of item indices that MUST start a new row (e.g. day
 *                      group boundaries).  The row currently being built is
 *                      flushed before these indices.
 */
internal fun computeRows(
    aspectRatios: List<Float>,
    containerWidthPx: Float,
    targetRowHeightPx: Float,
    gapPx: Float,
    breakBefore: Set<Int> = emptySet()
): List<LayoutRow> {
    if (containerWidthPx <= 0f || aspectRatios.isEmpty()) return emptyList()

    val minHeight = targetRowHeightPx * MIN_ROW_FRACTION
    val maxHeight = targetRowHeightPx * MAX_ROW_FRACTION
    val rows = mutableListOf<LayoutRow>()

    fun incompleteRow(start: Int, count: Int, aspectSum: Float) = LayoutRow(
        startIdx = start,
        count = count,
        height = incompleteRowHeight(aspectSum, count, containerWidthPx, targetRowHeightPx, gapPx),
        isFull = false,
    )

    /** Close `[start, start + count)` as one row that should fill the width. */
    fun closeRow(start: Int, count: Int, aspectSum: Float) {
        val fitted = fittedRowHeight(aspectSum, count, containerWidthPx, gapPx)
        rows.add(
            if (fitted <= maxHeight) LayoutRow(startIdx = start, count = count, height = fitted, isFull = true)
            else incompleteRow(start, count, aspectSum)
        )
    }

    var rowStart = 0
    var rowAspectSum = 0f

    for (i in aspectRatios.indices) {
        // Force-break: flush the current row before this item. It never
        // overshot (it would have been closed), so it can't fill the width.
        if (i in breakBefore && i > rowStart) {
            rows.add(incompleteRow(rowStart, i - rowStart, rowAspectSum))
            rowStart = i
            rowAspectSum = 0f
        }

        rowAspectSum += aspectRatios[i]
        val itemCount = i - rowStart + 1
        val totalGap = (itemCount - 1) * gapPx
        val naturalWidth = rowAspectSum * targetRowHeightPx + totalGap

        if (naturalWidth >= containerWidthPx) {
            val heightWith = fittedRowHeight(rowAspectSum, itemCount, containerWidthPx, gapPx)
            val sumWithout = rowAspectSum - aspectRatios[i]
            // Without i the row didn't overshoot, so it is never below the target.
            val heightWithout = if (itemCount > 1) {
                fittedRowHeight(sumWithout, itemCount - 1, containerWidthPx, gapPx)
            } else Float.POSITIVE_INFINITY
            val deferItem = itemCount > 1 && (
                heightWith < minHeight ||
                    abs(heightWithout - targetRowHeightPx) <= abs(heightWith - targetRowHeightPx)
                )

            if (deferItem) {
                closeRow(rowStart, itemCount - 1, sumWithout)
                rowStart = i
                rowAspectSum = aspectRatios[i]
            } else {
                closeRow(rowStart, itemCount, rowAspectSum)
                rowStart = i + 1
                rowAspectSum = 0f
            }
        }
    }

    if (rowStart < aspectRatios.size) {
        val aspectSum = aspectRatios.subList(rowStart, aspectRatios.size).sum()
        rows.add(incompleteRow(rowStart, aspectRatios.size - rowStart, aspectSum))
    }

    return rows
}

/** Row height for a run of items that must fill the container width exactly. */
private fun fittedRowHeight(aspectSum: Float, itemCount: Int, containerWidthPx: Float, gapPx: Float): Float =
    (containerWidthPx - (itemCount - 1) * gapPx) / aspectSum

/** One LazyColumn slot: a day header or a row of photos. */
internal data class RenderEntry(
    val isHeader: Boolean,
    val headerItemIndex: Int = 0,
    val row: LayoutRow? = null,
    val rowAspects: List<Float> = emptyList()
) {
    /** Index of the photo this slot starts with (a header's first photo). */
    val itemIndex: Int get() = if (isHeader) headerItemIndex else row!!.startIdx
}

/**
 * The LazyColumn slot to restore [anchor] into (O8): the row holding the
 * anchored photo — or its header, when the header was what sat at the top —
 * found by key; when that photo is gone, the row now at its old item index,
 * so a deleted photo lands on its neighbour rather than the top.
 * Returns the slot and the pixel offset to apply within it.
 */
internal fun anchorSlot(
    entries: List<RenderEntry>,
    itemCount: Int,
    indexOfKey: (Any?) -> Int,
    anchor: ScrollAnchor,
): Pair<Int, Int> {
    if (entries.isEmpty() || itemCount == 0) return 0 to 0
    val found = indexOfKey(anchor.key)
    val itemIdx = if (found >= 0) found else anchor.index.coerceIn(0, itemCount - 1)
    val rowSlot = entries.indexOfFirst { e ->
        val row = e.row
        !e.isHeader && row != null && itemIdx >= row.startIdx && itemIdx < row.startIdx + row.count
    }
    if (rowSlot < 0) return 0 to 0
    // A header sits directly before the row it labels.
    val header = entries.getOrNull(rowSlot - 1)
    val slot = if (anchor.onHeader && header?.isHeader == true && header.headerItemIndex == entries[rowSlot].itemIndex) {
        rowSlot - 1
    } else rowSlot
    // The offset only means something inside the same photo's slot.
    return slot to (if (found >= 0) anchor.offset else 0)
}

/**
 * LazyColumn keys for [entries], by each slot's first PHOTO rather than its
 * position (O8): a delete above the viewport renames no later row, so Compose
 * keeps the same row at the top. Strings, because LazyColumn keys must be
 * Bundle-saveable. A photo key seen twice (a data bug — e.g. one photo listed
 * under both of its ids) is logged and made unique by its slot, since a
 * repeated key crashes the LazyColumn.
 */
internal fun slotKeys(entries: List<RenderEntry>, keyOfItem: (Int) -> Any): List<String> {
    val seen = HashSet<String>(entries.size * 2)
    var duplicates = 0
    val keys = entries.mapIndexed { slot, e ->
        val base = (if (e.isHeader) "h:" else "r:") + keyOfItem(e.itemIndex)
        if (seen.add(base)) base else { duplicates++; "$base#$slot" }
    }
    if (duplicates > 0) {
        android.util.Log.w("JustifiedGrid", "$duplicates grid slots share a photo key; keyed by slot instead")
    }
    return keys
}

/**
 * Height of a row that does not fill the width (the last row, a flushed day
 * group, a lone portrait left behind): items span at least 35 % of the
 * container, never below the target, capped at [MAX_ROW_FRACTION] × target —
 * and never so tall that natural widths overflow the container (a panorama
 * alone on the last row used to render wider than the screen).
 */
private fun incompleteRowHeight(
    aspectSum: Float,
    itemCount: Int,
    containerWidthPx: Float,
    targetRowHeightPx: Float,
    gapPx: Float,
): Float {
    val totalGapPx = (itemCount - 1) * gapPx
    val desiredHeight = (containerWidthPx * 0.35f - totalGapPx) / aspectSum
    val balanced = desiredHeight.coerceIn(targetRowHeightPx, targetRowHeightPx * MAX_ROW_FRACTION)
    return minOf(balanced, fittedRowHeight(aspectSum, itemCount, containerWidthPx, gapPx))
}

// ── Composable ──────────────────────────────────────────────────────────────

/**
 * A Google-Photos-style justified grid that lays out items in rows,
 * maintaining natural aspect ratios with no square cropping.
 *
 * @param items         Items to lay out.
 * @param getAspectRatio Extract width/height ratio from an item (default 1f).
 * @param getKey        Stable unique key per item.
 * @param targetRowHeight Desired row height — actual height varies to fill width.
 * @param gap           Gap between items and rows.
 * @param breakBefore   Set of item indices that must start a new row (e.g. day
 *                      group boundaries). Headers are emitted for these indices.
 * @param headerBefore  Optional composable for section headers; receives the
 *                      item index and should emit content only when appropriate.
 * @param listState     Optional LazyListState for scroll position restoration.
 * @param fastScroll    Draw the draggable [FastScroller] (N6). On for every photo grid.
 * @param scrollLabel   Bubble text for an item while the thumb is dragged; null = no bubble.
 * @param scrollbarBottomInset Keeps the thumb clear of a bottom-end FAB.
 * @param itemContent   Content for a single item; receives the item, width in dp,
 *                      and height in dp so it can size itself.
 */
@Composable
fun <T> JustifiedGrid(
    items: List<T>,
    getAspectRatio: (T) -> Float,
    getKey: (T) -> Any,
    targetRowHeight: Dp = 180.dp,
    gap: Dp = 4.dp,
    breakBefore: Set<Int> = emptySet(),
    headerBefore: (@Composable (itemIndex: Int) -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
    anchor: ScrollAnchor? = null,
    fastScroll: Boolean = true,
    scrollLabel: ((item: T) -> String?)? = null,
    scrollbarBottomInset: Dp = 0.dp,
    itemContent: @Composable (item: T, widthDp: Dp, heightDp: Dp) -> Unit
) {
    val density = LocalDensity.current
    val gapPx = with(density) { gap.toPx() }
    val targetRowHeightPx = with(density) { targetRowHeight.toPx() }

    // Clamp aspect ratios to [0.3, 4.0] to avoid degenerate rows
    val aspectRatios = remember(items) {
        items.map { getAspectRatio(it).coerceIn(0.3f, 4.0f) }
    }

    // Lay out against the grid's ACTUAL width, not the physical screen width.
    // LocalConfiguration.screenWidthDp is whole-screen and is wrong whenever the
    // grid doesn't span the screen — most importantly in a split-screen /
    // multi-window pane (#21), where rows and day-group headers were sized to
    // the full screen and spilled off the window (todo1 #2).
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val containerWidthPx = constraints.maxWidth.toFloat()

        val rows = remember(aspectRatios, containerWidthPx, targetRowHeightPx, gapPx, breakBefore) {
            computeRows(aspectRatios, containerWidthPx, targetRowHeightPx, gapPx, breakBefore)
        }

        // Build a flat list of "render entries" so headers and rows each get a
        // LazyColumn slot.  This collapses to O(rows + headers).
        val renderEntries = remember(rows, aspectRatios, breakBefore) {
            val entries = mutableListOf<RenderEntry>()
            for (row in rows) {
                // Emit header entries only for items that start a new group
                if (headerBefore != null && row.startIdx in breakBefore) {
                    entries.add(RenderEntry(isHeader = true, headerItemIndex = row.startIdx))
                }
                entries.add(RenderEntry(
                    isHeader = false,
                    row = row,
                    rowAspects = aspectRatios.subList(row.startIdx, row.startIdx + row.count)
                ))
            }
            entries
        }

        val slotKeys = remember(renderEntries, items) { slotKeys(renderEntries) { getKey(items[it]) } }

        if (anchor != null) {
            val currentEntries = rememberUpdatedState(renderEntries)
            val currentItems = rememberUpdatedState(items)
            val currentGetKey = rememberUpdatedState(getKey)
            LaunchedEffect(listState, anchor) {
                // 1. Restore — once there is a layout to restore into. Until
                //    this is done nothing is recorded, so the fresh state's
                //    (0, 0) can't overwrite the saved place.
                if (anchor.key != null) {
                    val entries = snapshotFlow { currentEntries.value }.first { it.isNotEmpty() }
                    val list = currentItems.value
                    val keyOf = currentGetKey.value
                    val (slot, offset) = anchorSlot(entries, list.size, { k -> list.indexOfFirst { keyOf(it) == k } }, anchor)
                    listState.scrollToItem(slot, offset)
                } else if (listState.firstVisibleItemIndex != 0 || listState.firstVisibleItemScrollOffset != 0) {
                    // A view never scrolled (e.g. a picker switched to another
                    // source) starts at its top, not at the last view's offset.
                    listState.scrollToItem(0)
                }
                // 2. Record the first visible photo from here on.
                snapshotFlow {
                    Triple(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, currentEntries.value)
                }.collect { (slot, offset, entries) ->
                    val entry = entries.getOrNull(slot) ?: return@collect
                    val item = currentItems.value.getOrNull(entry.itemIndex) ?: return@collect
                    anchor.record(currentGetKey.value(item), entry.itemIndex, offset, entry.isHeader)
                }
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth()
        ) {
            items(
                count = renderEntries.size,
                // Keyed by the slot's first PHOTO, not its position (O8): a
                // delete above the viewport renames no later row, so Compose
                // keeps the same row at the top. Always a String — LazyColumn
                // keys must be Bundle-saveable.
                key = { idx -> slotKeys[idx] }
            ) { idx ->
                val entry = renderEntries[idx]
                if (entry.isHeader && headerBefore != null) {
                    headerBefore(entry.headerItemIndex)
                } else if (entry.row != null) {
                    val row = entry.row
                    val rowHeightDp = with(density) { row.height.toDp() }
                    val isFullRow = row.isFull

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(rowHeightDp)
                    ) {
                        for (i in 0 until row.count) {
                            val globalIdx = row.startIdx + i
                            val item = items[globalIdx]
                            val ar = entry.rowAspects[i]

                            if (i > 0) {
                                Spacer(Modifier.width(gap))
                            }

                            val itemWidthDp = if (isFullRow) {
                                // Full row: width proportional to aspect ratio
                                // We calculate the exact pixel width and convert
                                val totalGapPx = (row.count - 1) * gapPx
                                val availableWidthPx = containerWidthPx - totalGapPx
                                val rowAspectSum = entry.rowAspects.sum()
                                val itemWidthPx = (ar / rowAspectSum) * availableWidthPx
                                with(density) { itemWidthPx.toDp() }
                            } else {
                                // Last row: fixed width based on aspect ratio × row height
                                with(density) { (ar * row.height).toDp() }
                            }

                            Box(
                                modifier = Modifier
                                    .width(itemWidthDp)
                                    .height(rowHeightDp)
                            ) {
                                itemContent(item, itemWidthDp, rowHeightDp)
                            }
                        }
                    }
                    Spacer(Modifier.height(gap))
                }
            }
        }

        if (fastScroll) {
            // The scroller works in LazyColumn slots (rows + headers); the bubble
            // names the first photo of the slot the drag lands on.
            val target = remember(listState) { listState.asFastScrollTarget() }
            FastScroller(
                target = target,
                modifier = Modifier.matchParentSize(),
                bottomInset = scrollbarBottomInset,
                labelFor = scrollLabel?.let { label ->
                    { slot ->
                        renderEntries.getOrNull(slot)?.let { e ->
                            val itemIdx = if (e.isHeader) e.headerItemIndex else e.row?.startIdx
                            itemIdx?.let { items.getOrNull(it) }?.let(label)
                        }
                    }
                }
            )
        }
    }
}
