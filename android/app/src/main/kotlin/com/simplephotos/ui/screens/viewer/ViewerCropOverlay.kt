package com.simplephotos.ui.screens.viewer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/**
 * The crop rectangle drawn over the media while the Crop tab is open: the
 * outside dimmed, a white border, and four draggable corner handles. Shared by
 * the regular and secure viewers (V5) — moved out of `PhotoViewerScreen`.
 *
 * The rect is laid over the media's contain-fit bounds inside this box, so
 * handles line up with the rendered image edges. [mediaWidth]/[mediaHeight]
 * are the UN-rotated intrinsic size; a quarter turn in [rotate] swaps them,
 * because the crop is drawn in the rotated frame.
 */
@Composable
internal fun ViewerCropOverlay(
    corners: CropCorners,
    onCornersChange: (CropCorners) -> Unit,
    mediaWidth: Float,
    mediaHeight: Float,
    rotate: Int,
    modifier: Modifier = Modifier,
) {
    // The drag detectors below are keyed on the handle and media size, not on
    // the corners — they must read the CURRENT rect on every drag event, not
    // the one captured when the detector started.
    val current by rememberUpdatedState(corners)
    val onChange by rememberUpdatedState(onCornersChange)

    BoxWithConstraints(modifier = modifier) {
        val cc = corners
        val cW = constraints.maxWidth.toFloat()
        val cH = constraints.maxHeight.toFloat()

        val rot = rotate % 360
        val isSwapped = rot == 90 || rot == 270 || rot == -90 || rot == -270
        val photoW = if (isSwapped) mediaHeight else mediaWidth
        val photoH = if (isSwapped) mediaWidth else mediaHeight

        val mL: Float   // media left offset in pixels
        val mT: Float   // media top offset in pixels
        val mW: Float   // media rendered width in pixels
        val mH: Float   // media rendered height in pixels
        if (photoW > 0f && photoH > 0f && cW > 0f && cH > 0f) {
            val imgAspect = photoW / photoH
            val containerAspect = cW / cH
            if (imgAspect > containerAspect) {
                mW = cW; mH = cW / imgAspect
            } else {
                mH = cH; mW = cH * imgAspect
            }
            mL = (cW - mW) / 2f
            mT = (cH - mH) / 2f
        } else {
            mL = 0f; mT = 0f; mW = cW; mH = cH
        }

        // Visual dot = 16dp, touch target = 40dp (easy to grab on mobile)
        val dotRadius = 8.dp
        val touchRadius = 20.dp

        // Darkened overlay outside crop + white border lines + corner dots
        Canvas(modifier = Modifier.fillMaxSize()) {
            val left = mL + cc.x * mW
            val top = mT + cc.y * mH
            val right = mL + (cc.x + cc.w) * mW
            val bottom = mT + (cc.y + cc.h) * mH

            val dimColor = Color.Black.copy(alpha = 0.5f)
            drawRect(dimColor, topLeft = Offset.Zero, size = Size(size.width, top))
            drawRect(dimColor, topLeft = Offset(0f, bottom), size = Size(size.width, size.height - bottom))
            drawRect(dimColor, topLeft = Offset(0f, top), size = Size(left, bottom - top))
            drawRect(dimColor, topLeft = Offset(right, top), size = Size(size.width - right, bottom - top))

            val strokeW = 2f
            drawLine(Color.White, Offset(left, top), Offset(right, top), strokeWidth = strokeW)
            drawLine(Color.White, Offset(right, top), Offset(right, bottom), strokeWidth = strokeW)
            drawLine(Color.White, Offset(right, bottom), Offset(left, bottom), strokeWidth = strokeW)
            drawLine(Color.White, Offset(left, bottom), Offset(left, top), strokeWidth = strokeW)

            val dotRadiusPx = dotRadius.toPx()
            for (center in listOf(
                Offset(left, top), Offset(right, top),
                Offset(left, bottom), Offset(right, bottom)
            )) {
                drawCircle(Color.Black.copy(alpha = 0.4f), radius = dotRadiusPx + 2f, center = center)
                drawCircle(Color.White, radius = dotRadiusPx, center = center)
            }
        }

        // Invisible touch targets for the 4 corners
        val handles = listOf(
            CropHandle.TopLeft to Offset(mL + cc.x * mW, mT + cc.y * mH),
            CropHandle.TopRight to Offset(mL + (cc.x + cc.w) * mW, mT + cc.y * mH),
            CropHandle.BottomLeft to Offset(mL + cc.x * mW, mT + (cc.y + cc.h) * mH),
            CropHandle.BottomRight to Offset(mL + (cc.x + cc.w) * mW, mT + (cc.y + cc.h) * mH),
        )
        val density = LocalDensity.current
        for ((handle, pos) in handles) {
            Box(
                modifier = Modifier
                    .offset(
                        x = with(density) { pos.x.toDp() } - touchRadius,
                        y = with(density) { pos.y.toDp() } - touchRadius
                    )
                    .size(touchRadius * 2)
                    .testTag("crop-handle-${handle.name}")
                    .pointerInput(handle, mW, mH) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            onChange(dragCropCorner(current, handle, dragAmount.x / mW, dragAmount.y / mH))
                        }
                    }
            )
        }
    }
}
