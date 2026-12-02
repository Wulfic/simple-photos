/**
 * The one place a video frame is put on screen — upright, letterboxed, and with
 * any saved crop / rotation / brightness applied. Shared by the regular viewer
 * ([VideoPlayerPage]) and the secure viewer (`SecurePhotoViewer`) (V3).
 *
 * V3's root cause was a second, simpler copy: the secure viewer drew a bare
 * `fillMaxSize` TextureView. A TextureView does not apply the container's
 * rotation (`unappliedRotationDegrees`) and stretches to fill, so a portrait
 * phone video — stored as landscape frames tagged rotate=90 — played sideways
 * and squashed. There is now one surface, so the two viewers cannot drift again.
 */
package com.simplephotos.ui.screens.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer

/**
 * How a decoded frame must be drawn to appear upright and fit the container.
 *
 * @property textureAspect aspect of the UN-rotated frame (what the TextureView
 *   receives), or 0 when nothing is known yet — the caller then fills.
 * @property rotation total clockwise rotation: the container's unapplied
 *   rotation plus the user's saved/edit rotation, normalised to 0..359.
 * @property rotScale scale applied with a 90/270 rotation so the rotated
 *   letterbox still fits the container (1 otherwise).
 */
internal data class VideoSurfaceGeometry(
    val textureAspect: Float,
    val rotation: Int,
    val rotScale: Float,
)

/**
 * Pure geometry for [VideoSurface] — kept free of Compose so it is JVM-tested.
 *
 * The frame size the player reports wins; the photo row's dimensions are only a
 * fallback until the first frame arrives. Rotation is ADDITIVE: a phone video
 * the decoder left unrotated (rotate=90 in the container) that the user also
 * rotated 90° in the editor ends up at 180°.
 */
internal fun videoSurfaceGeometry(
    frameW: Int,
    frameH: Int,
    fallbackW: Int,
    fallbackH: Int,
    unappliedRotation: Int,
    userRotation: Int,
    containerW: Float,
    containerH: Float,
): VideoSurfaceGeometry {
    val rotation = (((unappliedRotation + userRotation) % 360) + 360) % 360
    val swapped = rotation == 90 || rotation == 270
    val textureAspect = when {
        frameW > 0 && frameH > 0 -> frameW.toFloat() / frameH.toFloat()
        fallbackW > 0 && fallbackH > 0 -> fallbackW.toFloat() / fallbackH.toFloat()
        else -> 0f
    }
    val rotScale = when {
        !swapped || containerW <= 0f || containerH <= 0f -> 1f
        textureAspect > 0f -> {
            // Contain-fit of the UN-rotated frame, then the scale that makes the
            // rotated box (its w and h exchanged) fit the container again.
            val containerAspect = containerW / containerH
            val rendW: Float
            val rendH: Float
            if (textureAspect > containerAspect) {
                rendW = containerW; rendH = containerW / textureAspect
            } else {
                rendH = containerH; rendW = containerH * textureAspect
            }
            minOf(containerW / rendH, containerH / rendW)
        }
        // Unknown media dimensions — a container-based scale at least stops
        // the rotated surface overflowing.
        else -> minOf(containerW / containerH, containerH / containerW)
    }
    return VideoSurfaceGeometry(textureAspect, rotation, rotScale)
}

/**
 * Draws [player]'s video into a TextureView, upright and contain-fit.
 *
 * A raw TextureView, not PlayerView's SurfaceView: SurfaceView is a separate
 * window surface that ignores Compose `graphicsLayer` transforms (rotation,
 * scale) and crashes or misrenders on many devices.
 *
 * @param rotation the user's saved (or live edit) rotation in degrees.
 * @param brightness saved (or live edit) brightness, -100..100, as on web.
 * @param crop the saved metadata crop; applied only when [editMode] is false
 *   (edit mode shows the full frame so a new crop can be drawn).
 * @param photoWidth/photoHeight the row's dimensions — a fallback until the
 *   player reports the real frame size.
 */
@Composable
internal fun VideoSurface(
    player: ExoPlayer,
    rotation: Int,
    brightness: Float,
    crop: CropInfo?,
    photoWidth: Int,
    photoHeight: Int,
    editMode: Boolean,
) {
    // The frame size and any container rotation the TextureView will NOT
    // apply by itself (unlike PlayerView/SurfaceView).
    var frameW by remember { mutableIntStateOf(0) }
    var frameH by remember { mutableIntStateOf(0) }
    var unappliedRotation by remember { mutableIntStateOf(0) }
    DisposableEffect(player) {
        fun take(size: VideoSize) {
            if (size.width > 0 && size.height > 0) {
                frameW = size.width
                frameH = size.height
                unappliedRotation = size.unappliedRotationDegrees
            }
        }
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) = take(videoSize)
        }
        player.addListener(listener)
        // Already prepared before we subscribed — read the current size.
        take(player.videoSize)
        onDispose { player.removeListener(listener) }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val containerW = constraints.maxWidth.toFloat()
        val containerH = constraints.maxHeight.toFloat()
        val geo = videoSurfaceGeometry(
            frameW, frameH, photoWidth, photoHeight,
            unappliedRotation, rotation, containerW, containerH,
        )

        val rotationModifier = if (geo.rotation != 0) {
            Modifier.graphicsLayer {
                scaleX = geo.rotScale; scaleY = geo.rotScale
                rotationZ = geo.rotation.toFloat()
            }
        } else Modifier

        // Constrain the TextureView to the frame's aspect so it letterboxes
        // instead of stretching to fill.
        val textureModifier = if (geo.textureAspect > 0f) {
            Modifier.aspectRatio(geo.textureAspect, matchHeightConstraintsFirst = geo.textureAspect < 1f)
        } else {
            Modifier.fillMaxSize()
        }

        // ── Crop display (saved metadata crop, non-edit mode) ───────────
        // Mirror of the photo path's cropFit: fit the crop sub-rect to the
        // viewport, centre it, and CLIP to it. Without this a cropped video
        // plays back at its full (uncropped) frame.
        val cropW = crop?.width ?: 1f
        val cropH = crop?.height ?: 1f
        val isCropped = cropW < 0.999f || cropH < 0.999f
        val density = LocalDensity.current
        // Contain-fit size of the UN-rotated frame — the element the crop
        // fractions are measured against, and the exact size the TextureView
        // gets when cropped, so the two agree.
        val containerAspect = if (containerH > 0f) containerW / containerH else 1f
        val elW: Float
        val elH: Float
        if (geo.textureAspect > 0f && containerW > 0f && containerH > 0f) {
            if (geo.textureAspect > containerAspect) {
                elW = containerW; elH = containerW / geo.textureAspect
            } else {
                elH = containerH; elW = containerH * geo.textureAspect
            }
        } else {
            elW = containerW; elH = containerH
        }
        val cropFitData = if (!editMode && isCropped && geo.textureAspect > 0f &&
            containerW > 0f && containerH > 0f
        ) {
            cropFit(
                crop?.x ?: 0f, crop?.y ?: 0f, cropW, cropH, geo.rotation,
                elW, elH, containerW, containerH
            )
        } else null

        // When cropped, cropFit carries rotation + scale + clip; otherwise the
        // plain rotation handling applies.
        val containerModifier = if (cropFitData != null) {
            Modifier.graphicsLayer {
                scaleX = cropFitData.scale
                scaleY = cropFitData.scale
                translationX = cropFitData.tx
                translationY = cropFitData.ty
                rotationZ = cropFitData.rot
                transformOrigin = TransformOrigin(0.5f, 0.5f)
                clip = true
                shape = CropInsetShape(cropFitData.insL, cropFitData.insT, cropFitData.insR, cropFitData.insB)
            }
        } else rotationModifier
        val activeTextureModifier = if (cropFitData != null) {
            with(density) { Modifier.width(elW.toDp()).height(elH.toDp()) }
        } else textureModifier

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(containerModifier),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(
                factory = { ctx -> android.view.TextureView(ctx) },
                update = { view -> player.setVideoTextureView(view) },
                modifier = activeTextureModifier
            )
            // Brightness overlay: positive = brighten (white overlay),
            // negative = darken (black overlay). Matches CSS brightness().
            if (brightness != 0f) {
                val overlayColor = if (brightness > 0f) {
                    Color.White.copy(alpha = (brightness / 200f).coerceIn(0f, 0.5f))
                } else {
                    Color.Black.copy(alpha = (-brightness / 150f).coerceIn(0f, 0.7f))
                }
                Box(modifier = activeTextureModifier.background(overlayColor))
            }
        }
    }
}
