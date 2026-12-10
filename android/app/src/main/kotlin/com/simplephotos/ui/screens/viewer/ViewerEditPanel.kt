package com.simplephotos.ui.screens.viewer

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import com.simplephotos.ui.components.SpButton
import com.simplephotos.ui.components.SpButtonVariant
import com.simplephotos.ui.theme.LocalSpColors
import com.simplephotos.ui.theme.SpDarkColors
import com.simplephotos.ui.theme.Violet
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.simplephotos.R

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ViewerEditPanel(
    visible: Boolean,
    editTab: String,
    onEditTabChange: (String) -> Unit,
    brightnessValue: Float,
    onBrightnessChange: (Float) -> Unit,
    rotateValue: Int,
    onRotateLeft: () -> Unit,
    onRotateRight: () -> Unit,
    trimStart: Float,
    onTrimStartChange: (Float) -> Unit,
    trimEnd: Float,
    onTrimEndChange: (Float) -> Unit,
    mediaDuration: Float,
    /** The edited item's media type ("photo", "gif", "video", "audio"). */
    mediaType: String,
    /** The item already carries a stored edit — offers Reset. */
    hasSavedEdit: Boolean,
    onSave: () -> Unit,
    onSaveCopy: () -> Unit,
    onReset: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically { it },
        exit = slideOutVertically { it },
        modifier = modifier
    ) {
        val currentMediaType = mediaType
        val isPhoto = currentMediaType == "photo"
        val isGif = currentMediaType == "gif"
        val isVideo = currentMediaType == "video"
        val isAudio = currentMediaType == "audio"
        // GIFs support the same still-image edits (crop/brightness/rotate); no
        // trim tab. Bakes are re-encoded server-side via ffmpeg so the
        // animation survives.
        val showCrop = isPhoto || isGif || isVideo
        val showBrightness = isPhoto || isGif || isVideo
        val showRotate = isPhoto || isGif || isVideo
        val showTrim = isVideo || isAudio

        // The viewer is always dark, so neutral SpButton variants must read the
        // dark token set regardless of the app's light/dark mode.
        CompositionLocalProvider(LocalSpColors provides SpDarkColors) {
        Surface(
            color = Color(0xE6111827),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                // Tab selector — only show tabs available for this media type
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (showCrop) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (editTab == "crop") Color.White else Color.Transparent,
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .clip(RoundedCornerShape(50))
                                .clickable { onEditTabChange("crop") }
                        ) {
                            Text(
                                "Crop",
                                color = if (editTab == "crop") Color.Black else Color.White,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    if (showBrightness) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (editTab == "brightness") Color.White else Color.Transparent,
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .clip(RoundedCornerShape(50))
                                .clickable { onEditTabChange("brightness") }
                        ) {
                            Text(
                                "Brightness",
                                color = if (editTab == "brightness") Color.Black else Color.White,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    if (showRotate) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (editTab == "rotate") Color.White else Color.Transparent,
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .clip(RoundedCornerShape(50))
                                .clickable { onEditTabChange("rotate") }
                        ) {
                            Text(
                                "Rotate",
                                color = if (editTab == "rotate") Color.Black else Color.White,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                    if (showTrim) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (editTab == "trim") Color.White else Color.Transparent,
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .clip(RoundedCornerShape(50))
                                .clickable { onEditTabChange("trim") }
                        ) {
                            Text(
                                "Trim",
                                color = if (editTab == "trim") Color.Black else Color.White,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }
                }

                Spacer(Modifier.height(6.dp))

                when (editTab) {
                    "brightness" -> {
                        Text("Brightness: ${brightnessValue.toInt()}", color = Color.White, fontSize = 12.sp)
                        Slider(
                            value = brightnessValue,
                            onValueChange = onBrightnessChange,
                            valueRange = -100f..100f,
                            modifier = Modifier.fillMaxWidth(),
                            colors = SliderDefaults.colors(
                                thumbColor = Violet.v400,
                                activeTrackColor = Violet.v500
                            )
                        )
                    }
                    "crop" -> {
                        // Crop overlay is drawn on the main photo above; just show instructions here
                        Text("Drag the corner handles on the photo to adjust crop", color = Color.Gray, fontSize = 12.sp)
                    }
                    "rotate" -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Rotate left button
                            IconButton(onClick = onRotateLeft) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_back_arrow),
                                    contentDescription = "Rotate left",
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(Modifier.width(16.dp))
                            Text(
                                "${rotateValue}°",
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.width(16.dp))
                            // Rotate right button
                            IconButton(onClick = onRotateRight) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_back_arrow),
                                    contentDescription = "Rotate right",
                                    tint = Color.White,
                                    modifier = Modifier
                                        .size(20.dp)
                                        .graphicsLayer(scaleX = -1f)
                                )
                            }
                        }
                    }
                    "trim" -> {
                        if (mediaDuration > 0f) {
                            // Time labels
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(formatTrimTime(trimStart), color = Color.Gray, fontSize = 12.sp)
                                Text(
                                    "${formatTrimTime(trimEnd - trimStart)} selected",
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(formatTrimTime(trimEnd), color = Color.Gray, fontSize = 12.sp)
                            }
                            Spacer(Modifier.height(4.dp))

                            // ── Single-bar dual-thumb trim slider (matches web) ──
                            val thumbRadiusDp = 8.dp
                            val trackHeightDp = 6.dp

                            BoxWithConstraints(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(40.dp)
                            ) {
                                val trackW = constraints.maxWidth.toFloat()
                                val density = androidx.compose.ui.platform.LocalDensity.current

                                // Background track
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(trackHeightDp)
                                        .align(Alignment.Center)
                                        .clip(RoundedCornerShape(50))
                                        .background(Color.White.copy(alpha = 0.1f))
                                )

                                // Selected range highlight (blue bar between start and end)
                                val startFrac = (trimStart / mediaDuration).coerceIn(0f, 1f)
                                val endFrac = (trimEnd / mediaDuration).coerceIn(0f, 1f)
                                Box(
                                    modifier = Modifier
                                        .height(trackHeightDp)
                                        .align(Alignment.CenterStart)
                                        .offset(x = with(density) { (startFrac * trackW).toDp() })
                                        .width(with(density) { ((endFrac - startFrac) * trackW).toDp() })
                                        .clip(RoundedCornerShape(50))
                                        .background(Violet.v500.copy(alpha = 0.6f))
                                )

                                // Start thumb
                                val startThumbX = with(density) { (startFrac * trackW).toDp() }
                                Box(
                                    modifier = Modifier
                                        .offset(x = startThumbX - thumbRadiusDp, y = 0.dp)
                                        .size(thumbRadiusDp * 2)
                                        .align(Alignment.CenterStart)
                                        .clip(CircleShape)
                                        .background(Color.White)
                                        .then(
                                            Modifier.drawBehind {
                                                drawCircle(
                                                    color = Violet.v500,
                                                    radius = size.minDimension / 2f,
                                                    style = Stroke(width = 2.dp.toPx())
                                                )
                                            }
                                        )
                                        .pointerInput(mediaDuration) {
                                            detectDragGestures { change, dragAmount ->
                                                change.consume()
                                                val dx = dragAmount.x / trackW
                                                onTrimStartChange(
                                                    (trimStart + dx * mediaDuration)
                                                        .coerceIn(0f, trimEnd - 0.5f)
                                                )
                                            }
                                        }
                                )

                                // End thumb
                                val endThumbX = with(density) { (endFrac * trackW).toDp() }
                                Box(
                                    modifier = Modifier
                                        .offset(x = endThumbX - thumbRadiusDp, y = 0.dp)
                                        .size(thumbRadiusDp * 2)
                                        .align(Alignment.CenterStart)
                                        .clip(CircleShape)
                                        .background(Color.White)
                                        .then(
                                            Modifier.drawBehind {
                                                drawCircle(
                                                    color = Violet.v500,
                                                    radius = size.minDimension / 2f,
                                                    style = Stroke(width = 2.dp.toPx())
                                                )
                                            }
                                        )
                                        .pointerInput(mediaDuration) {
                                            detectDragGestures { change, dragAmount ->
                                                change.consume()
                                                val dx = dragAmount.x / trackW
                                                onTrimEndChange(
                                                    (trimEnd + dx * mediaDuration)
                                                        .coerceIn(trimStart + 0.5f, mediaDuration)
                                                )
                                            }
                                        }
                                )
                            }

                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Full duration: ${formatTrimTime(mediaDuration)}",
                                color = Color.Gray.copy(alpha = 0.6f),
                                fontSize = 11.sp,
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        } else {
                            // Duration not yet known
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CircularProgressIndicator(
                                    color = Color.Gray,
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Loading duration…", color = Color.Gray, fontSize = 12.sp)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Play the media briefly if the duration doesn't appear.",
                                color = Color.Gray.copy(alpha = 0.5f),
                                fontSize = 11.sp,
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center
                            )
                        }
                    }
                }

                Spacer(Modifier.height(6.dp))

                // Action buttons — matches web: Save, Save Copy, Reset, Cancel.
                // FlowRow so the 4th button (Cancel, when Reset is also present)
                // wraps to a second line instead of being pushed off-screen.
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // GIFs have no in-place Save. A metadata-only Save never
                    // re-bakes the animated-GIF thumbnail (the graphicsLayer tile
                    // transform is unreliable for Coil's animated drawable —
                    // issue #18), so GIF edits must go through Save Copy, which
                    // re-encodes the GIF via ffmpeg AND regenerates a cropped
                    // thumbnail. Save Copy is promoted to Primary for GIFs; users
                    // can delete the original copy manually if desired.
                    if (!isGif) {
                        SpButton("Save", onClick = onSave, variant = SpButtonVariant.Primary, fontSize = 14)
                    }
                    // Save Copy is non-destructive → theme secondary, not green (TODO #6).
                    SpButton(
                        "Save Copy",
                        onClick = onSaveCopy,
                        variant = if (isGif) SpButtonVariant.Primary else SpButtonVariant.Secondary,
                        fontSize = 14
                    )
                    if (hasSavedEdit) {
                        SpButton("Reset", onClick = onReset, variant = SpButtonVariant.Secondary, fontSize = 14)
                    }
                    SpButton("Cancel", onClick = onCancel, variant = SpButtonVariant.Secondary, fontSize = 14)
                }
            }
        }
        } // CompositionLocalProvider (dark tokens)
    }
}

/** Format seconds as MM:SS or HH:MM:SS */
private fun formatTrimTime(secs: Float): String {
    val s = secs.coerceAtLeast(0f).toInt()
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}
