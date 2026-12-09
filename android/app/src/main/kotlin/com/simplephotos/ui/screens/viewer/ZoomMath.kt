/**
 * The viewer's zoom model (Q7) — pure, so [ViewerZoomState] only feeds it input.
 *
 * State is a scale `s` ∈ [VIEWER_MIN_ZOOM, VIEWER_MAX_ZOOM] and a translation in
 * screen px, drawn as a centre-origin `graphicsLayer` (scale, then translate).
 * Every step is clamped so the photo's visible box can never leave the screen:
 * per axis |t| ≤ max(0, (s·box − container)/2). Zooming out shrinks that bound,
 * which pulls the photo back in; at 1× it is exactly centred.
 *
 * Before Q7 the offset was never bounded: pinch-centroid motion and zoomed pans
 * accumulated, and a pinch back to e.g. 1.3× kept them — the photo drifted off
 * screen. The web twin is `web/src/utils/zoomPan.ts`; both test files share vectors.
 */
package com.simplephotos.ui.screens.viewer

import kotlin.math.max
import kotlin.math.min

internal const val VIEWER_MIN_ZOOM = 1f

/** A gesture that ends below this scale snaps back to fit. */
internal const val VIEWER_ZOOM_SNAP = 1.05f

internal data class ZoomValue(val scale: Float, val x: Float, val y: Float) {
    companion object {
        val IDENTITY = ZoomValue(1f, 0f, 0f)
    }
}

/** [boxW]×[boxH] = the photo's visible box at 1×, inside a [containerW]×[containerH] viewer. */
internal data class ZoomBounds(
    val boxW: Float,
    val boxH: Float,
    val containerW: Float,
    val containerH: Float,
)

/** Contain-fit of a content box into the container. Unknown content ⇒ the container. */
internal fun zoomBounds(contentW: Float, contentH: Float, containerW: Float, containerH: Float): ZoomBounds {
    if (contentW <= 0f || contentH <= 0f || containerW <= 0f || containerH <= 0f) {
        return ZoomBounds(max(containerW, 0f), max(containerH, 0f), max(containerW, 0f), max(containerH, 0f))
    }
    val k = min(containerW / contentW, containerH / contentH)
    return ZoomBounds(contentW * k, contentH * k, containerW, containerH)
}

/**
 * The size (in source px) of what the viewer shows at 1×: the crop rect
 * ([cropW]×[cropH] as 0–1 fractions, null = whole image), swapped on a quarter
 * turn. Only its aspect matters. Unknown image size ⇒ null.
 */
internal fun visibleContentSize(
    natW: Float,
    natH: Float,
    cropW: Float?,
    cropH: Float?,
    rotate: Int,
): Pair<Float, Float>? {
    if (natW <= 0f || natH <= 0f) return null
    val w = if (cropW != null && cropW > 0f) cropW * natW else natW
    val h = if (cropH != null && cropH > 0f) cropH * natH else natH
    val rot = ((rotate % 360) + 360) % 360
    return if (rot == 90 || rot == 270) h to w else w to h
}

private fun clampAbs(v: Float, bound: Float): Float {
    val c = v.coerceIn(-bound, bound)
    return if (c == 0f) 0f else c // never -0
}

/** Scale into [VIEWER_MIN_ZOOM]…[VIEWER_MAX_ZOOM], translation into the visible-box bound. */
internal fun clampZoom(z: ZoomValue, b: ZoomBounds): ZoomValue {
    val s = z.scale.coerceIn(VIEWER_MIN_ZOOM, VIEWER_MAX_ZOOM)
    val mx = max(0f, (s * b.boxW - b.containerW) / 2f)
    val my = max(0f, (s * b.boxH - b.containerH) / 2f)
    return ZoomValue(s, clampAbs(z.x, mx), clampAbs(z.y, my))
}

/** Zoom to [scale] keeping the content under ([fx], [fy]) — centre-relative — fixed. */
internal fun zoomAbout(z: ZoomValue, scale: Float, fx: Float, fy: Float, b: ZoomBounds): ZoomValue {
    val s = scale.coerceIn(VIEWER_MIN_ZOOM, VIEWER_MAX_ZOOM)
    val k = s / z.scale
    return clampZoom(ZoomValue(s, fx - (fx - z.x) * k, fy - (fy - z.y) * k), b)
}

/** Move a zoomed photo. At 1× nothing moves (the bound is 0). */
internal fun panBy(z: ZoomValue, dx: Float, dy: Float, b: ZoomBounds): ZoomValue =
    clampZoom(ZoomValue(z.scale, z.x + dx, z.y + dy), b)

/** Double tap: zoomed ⇒ fit; at fit ⇒ [VIEWER_DOUBLE_TAP_ZOOM] about the tap point. */
internal fun doubleTapStep(z: ZoomValue, fx: Float, fy: Float, b: ZoomBounds): ZoomValue =
    if (z.scale > VIEWER_MIN_ZOOM) ZoomValue.IDENTITY
    else zoomAbout(ZoomValue.IDENTITY, VIEWER_DOUBLE_TAP_ZOOM, fx, fy, b)

/** End of a gesture: a near-fit scale snaps to exactly fit, centred. */
internal fun snapToFit(z: ZoomValue): ZoomValue =
    if (z.scale <= VIEWER_ZOOM_SNAP) ZoomValue.IDENTITY else z
