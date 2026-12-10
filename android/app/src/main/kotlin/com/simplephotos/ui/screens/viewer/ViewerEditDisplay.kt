package com.simplephotos.ui.screens.viewer

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer

/**
 * How a still image is drawn given its stored edit and the live edit session —
 * shared by the regular viewer's `PhotoPageContent` and the secure viewer's
 * image page (V5), which before this applied NO stored crop at all.
 *
 * Moved verbatim from `PhotoPageContent`; the two identical "fit a quarter-turn
 * inside the container" blocks became [rotatedFit].
 */

/**
 * Brightness as a colour filter: the live value while editing, the stored one
 * otherwise; null when it is 0.
 */
internal fun editBrightnessFilter(saved: CropInfo?, editMode: Boolean, editBrightness: Float): ColorFilter? {
    val b = if (editMode) editBrightness else (saved?.brightness ?: 0f)
    if (b == 0f) return null
    val s = 1f + b / 100f
    return ColorFilter.colorMatrix(ColorMatrix().apply { setToScale(s, s, s, 1f) })
}

/**
 * The source size of what [editDisplay] shows at 1× — the zoom's bounds (Q7):
 * viewing with a stored crop ⇒ the crop rect (swapped on a quarter turn);
 * otherwise the whole image, swapped by the shown rotation. Keep in step with
 * [editDisplay]'s branches. Null ⇒ size unknown (the zoom falls back to the page).
 */
internal fun zoomContentSize(
    saved: CropInfo?,
    editMode: Boolean,
    editRotation: Int,
    baseW: Float,
    baseH: Float,
): Pair<Float, Float>? {
    if (!editMode && saved != null) {
        return visibleContentSize(baseW, baseH, saved.width, saved.height, saved.rotate)
    }
    return visibleContentSize(baseW, baseH, null, null, if (editMode) editRotation else 0)
}

/**
 * The draw-time transform for an image with `ContentScale.Fit` filling the
 * container:
 *
 * - viewing, with a stored crop → fit the crop rect to the viewport and clip to
 *   it ([cropFit]);
 * - viewing, rotation only → rotate, scaled so a quarter turn still fits;
 * - editing → only the LIVE rotation (the crop overlay draws on the full,
 *   uncropped image, so the stored crop must not be applied under it).
 *
 * [baseW]/[baseH] are the image's intrinsic size; [containerW]/[containerH] the
 * page's, in px.
 */
internal fun Modifier.editDisplay(
    saved: CropInfo?,
    editMode: Boolean,
    editRotation: Int,
    baseW: Float,
    baseH: Float,
    containerW: Float,
    containerH: Float,
): Modifier {
    val rotationDegrees = if (editMode) editRotation.toFloat() else (saved?.rotate ?: 0).toFloat()
    val sized = baseW > 0f && baseH > 0f && containerW > 0f && containerH > 0f

    if (!editMode && saved != null && sized) {
        // Contain-fit size of the FULL (un-rotated) image inside the container —
        // the element the crop fractions are measured against (web: elW/elH).
        val imgAspect = baseW / baseH
        val containerAspect = containerW / containerH
        val rendW: Float
        val rendH: Float
        if (imgAspect > containerAspect) {
            rendW = containerW; rendH = containerW / imgAspect
        } else {
            rendH = containerH; rendW = containerH * imgAspect
        }
        val cf = cropFit(
            saved.x, saved.y, saved.width, saved.height, saved.rotate,
            rendW, rendH, containerW, containerH
        )
        return this.graphicsLayer {
            scaleX = cf.scale
            scaleY = cf.scale
            translationX = cf.tx
            translationY = cf.ty
            rotationZ = cf.rot
            transformOrigin = TransformOrigin(0.5f, 0.5f)
            // Clip is applied in the layer's pre-transform (local) space, so it
            // confines the image to the crop rect before the fit transform runs —
            // off-crop pixels are removed, not just shifted.
            clip = true
            shape = CropInsetShape(cf.insL, cf.insT, cf.insR, cf.insB)
        }
    }
    if (rotationDegrees != 0f) {
        return rotatedFit(rotationDegrees, baseW, baseH, containerW, containerH)
    }
    return this
}

/** Rotate by [degrees]; for a quarter turn, scale so the swapped box fits the container. */
private fun Modifier.rotatedFit(
    degrees: Float,
    baseW: Float,
    baseH: Float,
    containerW: Float,
    containerH: Float,
): Modifier {
    val rot = degrees.toInt() % 360
    val isSwapped = rot == 90 || rot == 270 || rot == -90 || rot == -270
    if (isSwapped && baseW > 0f && baseH > 0f && containerW > 0f && containerH > 0f) {
        val origAspect = baseW / baseH
        val containerAspect = containerW / containerH
        val origRendW: Float
        val origRendH: Float
        if (origAspect > containerAspect) {
            origRendW = containerW; origRendH = containerW / origAspect
        } else {
            origRendH = containerH; origRendW = containerH * origAspect
        }
        val rotScale = minOf(containerW / origRendH, containerH / origRendW)
        return this.graphicsLayer {
            scaleX = rotScale; scaleY = rotScale
            rotationZ = degrees
        }
    }
    return this.graphicsLayer { rotationZ = degrees }
}
