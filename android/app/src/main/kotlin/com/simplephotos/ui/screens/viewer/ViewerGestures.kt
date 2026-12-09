/**
 * The viewer's gesture layer — pinch / double-tap zoom, zoomed pan, single-tap
 * chrome toggle, and the vertical swipe commands (up = info, down = close).
 * Shared by the regular viewer ([PhotoViewerScreen] / [PhotoPageContent]) and the
 * secure viewer (`SecurePhotoViewer`) (V4).
 *
 * Before V4 this lived inline in the regular viewer and the secure viewer had
 * none of it: no zoom, and no swipe commands. Moving it here instead of copying
 * it means a fix to one viewer's gestures is a fix to both.
 */
package com.simplephotos.ui.screens.viewer

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import kotlin.math.abs

/** Zoom bounds and the double-tap step (the minimum, fit, is VIEWER_MIN_ZOOM in ZoomMath.kt). */
internal const val VIEWER_MAX_ZOOM = 5f
internal const val VIEWER_DOUBLE_TAP_ZOOM = 2f

/**
 * Distance (px) a single-finger vertical drag must travel to count as a swipe
 * command. Raw px, as it always was in the regular viewer — kept so V4 is a
 * move, not a behaviour change.
 */
internal const val VIEWER_SWIPE_THRESHOLD_PX = 100f

/** Vertical travel (px) after which a vertical-dominant drag is claimed from the pager. */
internal const val VIEWER_SWIPE_LOCK_PX = 24f

/** How much more vertical than horizontal a drag must be to count as vertical. */
internal const val VIEWER_SWIPE_DOMINANCE = 1.5f

/**
 * Zoom + pan of one viewer page. One instance per page.
 *
 * Bounded (Q7): every step goes through `ZoomMath.kt`, so the photo's visible
 * box can never be zoomed or panned off screen, and zooming out pulls it back.
 * The viewer feeds the bounds with [updateBounds]; until it does, the gesture
 * layer's own size bounds it (box = container — never unbounded).
 */
@Stable
class ViewerZoomState {
    var scale by mutableFloatStateOf(1f)
        private set
    var offsetX by mutableFloatStateOf(0f)
        private set
    var offsetY by mutableFloatStateOf(0f)
        private set

    private var contentW = 0f
    private var contentH = 0f
    private var containerW = 0f
    private var containerH = 0f

    val isZoomed: Boolean get() = scale > 1f

    private val bounds: ZoomBounds get() = zoomBounds(contentW, contentH, containerW, containerH)
    private val value: ZoomValue get() = ZoomValue(scale, offsetX, offsetY)

    private fun set(z: ZoomValue) {
        scale = z.scale
        offsetX = z.x
        offsetY = z.y
    }

    /**
     * The source size of what the page shows at 1× (see [zoomContentSize]) and
     * the page's size. Re-clamps the current zoom when either changes (rotation,
     * the full image replacing a preview).
     */
    fun updateBounds(contentW: Float, contentH: Float, containerW: Float, containerH: Float) {
        if (contentW == this.contentW && contentH == this.contentH &&
            containerW == this.containerW && containerH == this.containerH
        ) return
        this.contentW = contentW
        this.contentH = contentH
        this.containerW = containerW
        this.containerH = containerH
        if (isZoomed) set(clampZoom(value, bounds))
    }

    /** The gesture layer's size, used only until the viewer has called [updateBounds]. */
    internal fun ensureContainer(width: Float, height: Float) {
        if (containerW <= 0f || containerH <= 0f) {
            containerW = width
            containerH = height
        }
    }

    fun reset() = set(ZoomValue.IDENTITY)

    /** Double-tap: zoomed → back to 1×; at 1× → [VIEWER_DOUBLE_TAP_ZOOM] about [focal] (centre-relative). */
    fun toggleDoubleTap(focal: Offset = Offset.Zero) =
        set(doubleTapStep(value, focal.x, focal.y, bounds))

    /**
     * One pinch step: multiply by [factor] about [focal] (the centroid, relative
     * to the page centre) and follow the centroid's [pan] — bounded. Back at 1×
     * the image is centred.
     */
    fun pinch(factor: Float, pan: Offset, focal: Offset = Offset.Zero) {
        val b = bounds
        set(panBy(zoomAbout(value, scale * factor, focal.x, focal.y, b), pan.x, pan.y, b))
    }

    /** Single-finger pan of a zoomed image, bounded. Ignored at 1× (the pager owns that drag). */
    fun pan(delta: Offset) {
        if (!isZoomed) return
        set(panBy(value, delta.x, delta.y, bounds))
    }

    /** End of a gesture: a near-1× scale snaps to exactly 1×, centred. */
    fun settle() = set(snapToFit(value))
}

/**
 * The page's zoom state. Resets when the page stops being the active one (so a
 * page never comes back still zoomed in) and reports `isActivePage && zoomed` to
 * [onZoomChange] — the screen uses that to switch the swipe commands off, so
 * panning a zoomed image never closes the viewer. Keyed on the boolean, so it
 * fires on a toggle, not on every pinch increment. (#9)
 */
@Composable
fun rememberViewerZoomState(
    isActivePage: Boolean = true,
    onZoomChange: (Boolean) -> Unit = {},
): ViewerZoomState {
    val state = remember { ViewerZoomState() }
    val isZoomed = state.isZoomed
    LaunchedEffect(isActivePage, isZoomed) {
        if (!isActivePage && isZoomed) state.reset()
        onZoomChange(isActivePage && state.isZoomed)
    }
    return state
}

/**
 * Pinch-to-zoom, zoomed single-finger pan, double-tap zoom and single tap.
 *
 * At 1× a single finger is never consumed, so the enclosing HorizontalPager
 * still swipes pages. While zoomed, a single-finger pan is consumed only once it
 * passes touch slop — consuming earlier swallows a stationary double-tap (the
 * tap detector sees the consumed move as a cancel) and the user cannot zoom back
 * out. (#2)
 */
fun Modifier.viewerZoomGestures(
    state: ViewerZoomState,
    onTap: () -> Unit = {},
): Modifier = composed {
    val currentOnTap by rememberUpdatedState(onTap)
    // Keyed on the state object, never on the scale — a scale key restarts the
    // coroutine on every change and kills a pinch mid-flight.
    pointerInput(state) {
        awaitEachGesture {
            val firstDown = awaitFirstDown(requireUnconsumed = false)
            var prevCentroid = firstDown.position
            var initialDist = 0f
            var panTriggered = false
            var panAccum = Offset.Zero
            val touchSlop = viewConfiguration.touchSlop
            val centre = Offset(size.width / 2f, size.height / 2f)
            state.ensureContainer(size.width.toFloat(), size.height.toFloat())
            var pinched = false

            while (true) {
                val event = awaitPointerEvent()
                val pressed = event.changes.filter { it.pressed }
                if (pressed.isEmpty()) {
                    if (pinched) state.settle()
                    break
                }

                if (pressed.size >= 2) {
                    val c1 = pressed[0].position
                    val c2 = pressed[1].position
                    val dist = (c1 - c2).getDistance()
                    val centroid = Offset((c1.x + c2.x) / 2f, (c1.y + c2.y) / 2f)
                    if (initialDist == 0f) {
                        initialDist = dist
                        prevCentroid = centroid
                    }
                    val factor = if (initialDist > 0f) dist / initialDist else 1f
                    state.pinch(factor, centroid - prevCentroid, prevCentroid - centre)
                    pinched = true
                    initialDist = dist
                    prevCentroid = centroid
                    event.changes.forEach { it.consume() }
                } else if (state.isZoomed) {
                    val current = pressed[0].position
                    val pan = current - prevCentroid
                    prevCentroid = current
                    if (!panTriggered) {
                        panAccum += pan
                        if (panAccum.getDistance() > touchSlop) panTriggered = true
                    }
                    if (panTriggered) {
                        state.pan(pan)
                        event.changes.forEach { it.consume() }
                    }
                } else {
                    // 1×, one finger: leave it for the pager.
                    prevCentroid = pressed[0].position
                }
            }
        }
    }.pointerInput(state) {
        detectTapGestures(
            onTap = { currentOnTap() },
            onDoubleTap = { at -> state.toggleDoubleTap(at - Offset(size.width / 2f, size.height / 2f)) },
        )
    }
}

/** Draws the page's content at the state's zoom and pan. A no-op at 1×. */
fun Modifier.viewerZoomTransform(state: ViewerZoomState): Modifier =
    if (state.isZoomed) {
        graphicsLayer {
            scaleX = state.scale
            scaleY = state.scale
            translationX = state.offsetX
            translationY = state.offsetY
        }
    } else this

/** A finished vertical swipe command. */
enum class VerticalSwipe { UP, DOWN }

/**
 * Classifies a finished single-finger drag of total travel ([totalX], [totalY]).
 * `null` = not a swipe command (too short, too horizontal, or multi-touch).
 */
internal fun classifyVerticalSwipe(
    totalX: Float,
    totalY: Float,
    multiTouch: Boolean,
    threshold: Float = VIEWER_SWIPE_THRESHOLD_PX,
): VerticalSwipe? {
    if (multiTouch) return null
    if (abs(totalY) <= threshold) return null
    if (abs(totalY) <= abs(totalX) * VIEWER_SWIPE_DOMINANCE) return null
    return if (totalY < 0) VerticalSwipe.UP else VerticalSwipe.DOWN
}

/**
 * Vertical swipe commands for a whole viewer screen: swipe up → [onSwipeUp]
 * (info), swipe down → [onSwipeDown] (close).
 *
 * Reads on the Initial (tunnelling) pass so it sees a drag before the pager
 * child does, and consumes the drag once it is clearly vertical so the pager
 * does not also flip pages. Because it reads first it would steal drags the
 * content needs, so the caller switches it off ([enabled] = false) whenever the
 * content owns vertical drags: edit mode, an open info/edit panel (its scroll),
 * a zoomed photo (its pan), a 360°/tall pano in live mode (its look-around).
 */
fun Modifier.viewerVerticalSwipe(
    enabled: Boolean,
    onSwipeUp: () -> Unit,
    onSwipeDown: () -> Unit,
): Modifier = composed {
    val currentUp by rememberUpdatedState(onSwipeUp)
    val currentDown by rememberUpdatedState(onSwipeDown)
    pointerInput(enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var totalY = 0f
            var totalX = 0f
            var multiTouch = false
            var verticalLocked = false
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull() ?: break
                if (!change.pressed) {
                    when (classifyVerticalSwipe(totalX, totalY, multiTouch)) {
                        VerticalSwipe.UP -> currentUp()
                        VerticalSwipe.DOWN -> currentDown()
                        null -> Unit
                    }
                    break
                }
                if (event.changes.count { it.pressed } == 1) {
                    val delta = change.positionChange()
                    totalY += delta.y
                    totalX += delta.x
                    if (!verticalLocked &&
                        abs(totalY) > VIEWER_SWIPE_LOCK_PX &&
                        abs(totalY) > abs(totalX) * VIEWER_SWIPE_DOMINANCE
                    ) {
                        verticalLocked = true
                    }
                    if (verticalLocked) change.consume()
                } else {
                    multiTouch = true
                }
            }
        }
    }
}
