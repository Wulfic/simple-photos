package com.simplephotos.ui.components

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first

/**
 * Where a photo grid was scrolled to, held OUTSIDE composition (O8).
 *
 * A grid's `LazyListState` lives in composition, so anything that takes the
 * grid out of composition on a live screen — a viewer drawn in its place, a
 * picker that replaces it, a reload spinner — drops the position and the grid
 * comes back at the top. The owner scrolls through thousands of photos, so
 * that is the whole complaint. A ViewModel-owned anchor survives all of that.
 *
 * The anchor is a *photo*, not a row index or a pixel offset: after a delete,
 * a move to the Secure Gallery or a row-height change the rows are laid out
 * differently, but the same photo is still the right place to land. When the
 * anchored photo itself is gone, [index] (where it was) lands on its
 * neighbour instead of the top.
 *
 * Plain fields, not snapshot state: nothing recomposes when it changes.
 */
@Stable
class ScrollAnchor {
    /** Key (as the grid's `getKey` returns it) of the first visible photo; null = never scrolled. */
    internal var key: Any? = null
        private set

    /** That photo's index in the grid's item list when it was recorded. */
    internal var index: Int = 0
        private set

    /** Pixels scrolled past the top of the anchored slot. */
    internal var offset: Int = 0
        private set

    /** True when the anchored slot was a day header rather than a row of photos. */
    internal var onHeader: Boolean = false
        private set

    internal fun record(key: Any?, index: Int, offset: Int, onHeader: Boolean = false) {
        this.key = key
        this.index = index
        this.offset = offset
        this.onHeader = onHeader
    }

    /** Forget the position, e.g. when the grid starts showing a different set. */
    fun clear() = record(null, 0, 0)
}

/** One [ScrollAnchor] per view a screen can show (an album, a picker source …). */
class ScrollAnchors {
    private val anchors = HashMap<String, ScrollAnchor>()
    fun of(view: String): ScrollAnchor = anchors.getOrPut(view) { ScrollAnchor() }
}

/**
 * Index to restore a one-item-per-slot list into: the anchored key's index,
 * else (that photo is gone) the index it was at, clamped — its neighbour.
 * Offset applies only when the same photo was found.
 */
internal fun anchorIndex(keys: List<Any>, anchor: ScrollAnchor): Pair<Int, Int> {
    if (keys.isEmpty()) return 0 to 0
    val found = keys.indexOf(anchor.key)
    return if (found >= 0) found to anchor.offset
    else anchor.index.coerceIn(0, keys.size - 1) to 0
}

/**
 * Keeps a [LazyGridState] (one photo per cell) in step with [anchor] (O8):
 * restores it once [keys] is non-empty, then records the first visible photo.
 * Call it next to the grid; the grid's state may be fresh on every entry.
 */
@Composable
fun AnchoredGridEffect(state: LazyGridState, anchor: ScrollAnchor, keys: List<Any>) {
    val currentKeys = rememberUpdatedState(keys)
    LaunchedEffect(state, anchor) {
        if (anchor.key != null) {
            val list = snapshotFlow { currentKeys.value }.first { it.isNotEmpty() }
            val (index, offset) = anchorIndex(list, anchor)
            state.scrollToItem(index, offset)
        } else if (state.firstVisibleItemIndex != 0 || state.firstVisibleItemScrollOffset != 0) {
            state.scrollToItem(0)
        }
        snapshotFlow { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
            .collect { (index, offset) ->
                val key = currentKeys.value.getOrNull(index) ?: return@collect
                anchor.record(key, index, offset)
            }
    }
}
