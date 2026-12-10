package com.simplephotos.ui.screens.viewer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.json.JSONException
import org.json.JSONObject

/**
 * The viewer's edit session (crop / brightness / rotate / trim), shared by the
 * regular viewer and the secure viewer (V5) — extracted from
 * `PhotoViewerScreen`, which used to own it inline. Both viewers read and write
 * the same `crop_metadata` JSON shape the server and the web client use.
 */

/** Crop rect during edit, normalised 0..1, in the ROTATED frame the user draws on. */
internal data class CropCorners(val x: Float, val y: Float, val w: Float, val h: Float) {
    companion object {
        val Full = CropCorners(0f, 0f, 1f, 1f)
    }
}

/** The smallest a crop side may shrink to (fraction of the image). */
internal const val MIN_CROP_FRACTION = 0.05f

/** The edit values a session starts from, parsed out of stored `crop_metadata`. */
internal data class EditStart(
    val corners: CropCorners,
    val brightness: Float,
    val rotate: Int,
    val trimStart: Float,
    val trimEnd: Float,
)

/**
 * Parse stored `crop_metadata` into a starting edit. Missing or malformed ⇒ the
 * unedited defaults (malformed is logged). A saved `trimEnd` of 0 means "to the
 * end", so it starts at [mediaDuration].
 */
internal fun editStartFrom(cropMetadata: String?, mediaDuration: Float): EditStart {
    val defaults = EditStart(CropCorners.Full, 0f, 0, 0f, mediaDuration)
    if (cropMetadata.isNullOrEmpty()) return defaults
    return try {
        val json = JSONObject(cropMetadata)
        val savedEnd = json.optDouble("trimEnd", 0.0).toFloat()
        EditStart(
            corners = CropCorners(
                x = json.optDouble("x", 0.0).toFloat(),
                y = json.optDouble("y", 0.0).toFloat(),
                w = json.optDouble("width", 1.0).toFloat(),
                h = json.optDouble("height", 1.0).toFloat(),
            ),
            brightness = json.optDouble("brightness", 0.0).toFloat(),
            rotate = json.optInt("rotate", 0),
            trimStart = json.optDouble("trimStart", 0.0).toFloat(),
            trimEnd = if (savedEnd > 0f) savedEnd else mediaDuration,
        )
    } catch (e: JSONException) {
        android.util.Log.w("ViewerEdit", "ignoring malformed crop_metadata: ${e.message}")
        defaults
    }
}

/**
 * The `crop_metadata` JSON for an edit, or null when every value is at its
 * default (a reset — the caller clears the stored edit). Trim is written only
 * when it was moved off the full duration. Same thresholds as the web's
 * `buildEditMetadata`.
 */
internal fun buildEditMetadataJson(
    corners: CropCorners,
    brightness: Float,
    rotate: Int,
    trimStart: Float,
    trimEnd: Float,
    mediaDuration: Float,
): String? {
    val c = corners
    val isDefaultCrop = c.x <= 0.01f && c.y <= 0.01f && c.w >= 0.99f && c.h >= 0.99f
    val isDefaultBrightness = kotlin.math.abs(brightness) < 1f
    val isDefaultRotate = rotate == 0
    val isDefaultTrim = trimStart <= 0.01f &&
        (mediaDuration <= 0f || kotlin.math.abs(trimEnd - mediaDuration) < 0.5f)
    if (isDefaultCrop && isDefaultBrightness && isDefaultRotate && isDefaultTrim) return null

    return JSONObject().apply {
        put("x", c.x.toDouble().coerceIn(0.0, 1.0))
        put("y", c.y.toDouble().coerceIn(0.0, 1.0))
        put("width", c.w.toDouble().coerceIn(MIN_CROP_FRACTION.toDouble(), 1.0))
        put("height", c.h.toDouble().coerceIn(MIN_CROP_FRACTION.toDouble(), 1.0))
        put("rotate", rotate)
        put("brightness", brightness.toDouble())
        if (!isDefaultTrim) {
            put("trimStart", trimStart.toDouble())
            put("trimEnd", trimEnd.toDouble())
        }
    }.toString()
}

/** Which crop handle is being dragged. */
internal enum class CropHandle { TopLeft, TopRight, BottomLeft, BottomRight }

/**
 * Move one crop handle by (dx, dy) in fractions of the image, keeping the rect
 * inside 0..1 and at least [MIN_CROP_FRACTION] on each side. The opposite
 * corner stays put.
 */
internal fun dragCropCorner(c: CropCorners, handle: CropHandle, dx: Float, dy: Float): CropCorners {
    val m = MIN_CROP_FRACTION
    return when (handle) {
        CropHandle.TopLeft -> {
            val newX = (c.x + dx).coerceIn(0f, c.x + c.w - m)
            val newY = (c.y + dy).coerceIn(0f, c.y + c.h - m)
            CropCorners(newX, newY, c.w + (c.x - newX), c.h + (c.y - newY))
        }
        CropHandle.TopRight -> {
            val newR = (c.x + c.w + dx).coerceIn(c.x + m, 1f)
            val newY = (c.y + dy).coerceIn(0f, c.y + c.h - m)
            CropCorners(c.x, newY, newR - c.x, c.h + (c.y - newY))
        }
        CropHandle.BottomLeft -> {
            val newX = (c.x + dx).coerceIn(0f, c.x + c.w - m)
            val newB = (c.y + c.h + dy).coerceIn(c.y + m, 1f)
            CropCorners(newX, c.y, c.w + (c.x - newX), newB - c.y)
        }
        CropHandle.BottomRight -> {
            val newR = (c.x + c.w + dx).coerceIn(c.x + m, 1f)
            val newB = (c.y + c.h + dy).coerceIn(c.y + m, 1f)
            CropCorners(c.x, c.y, newR - c.x, newB - c.y)
        }
    }
}

/**
 * The media type the EDIT rules use (O1). `gif` means "animated image" and an
 * animated WebP is one (its MIME stays `image/webp`) — but the GIF edit rules
 * (Save Copy only, server ffmpeg render) are about GIF *bytes*, so WebP edits
 * take the still-image path exactly as before it was tagged `gif`.
 */
internal fun editMediaType(mediaType: String?, mimeType: String?): String =
    if (mediaType == "gif" && mimeType == "image/webp") "photo" else mediaType ?: "photo"

/** Media types the viewer's Edit button applies to. */
internal fun isEditableMediaType(mediaType: String?): Boolean =
    mediaType == "photo" || mediaType == "gif" || mediaType == "video" || mediaType == "audio"

/**
 * The live edit session. One per viewer; `enter` (re)starts it from the
 * displayed item's stored edit.
 */
@Stable
internal class ViewerEditState {
    var editMode by mutableStateOf(false)
    /** "crop" | "brightness" | "rotate" | "trim" */
    var editTab by mutableStateOf("crop")
    var cropCorners by mutableStateOf(CropCorners.Full)
    var brightness by mutableFloatStateOf(0f)
    /** 0, 90, 180, 270 */
    var rotate by mutableIntStateOf(0)
    var trimStart by mutableFloatStateOf(0f)
    var trimEnd by mutableFloatStateOf(0f)
    var mediaDuration by mutableFloatStateOf(0f)

    /** Start editing an item whose stored edit is [cropMetadata]. */
    fun enter(cropMetadata: String?, mediaType: String?, durationSecs: Float?) {
        val dur = durationSecs ?: 0f
        if (dur > 0f && mediaDuration <= 0f) mediaDuration = dur
        val start = editStartFrom(cropMetadata, mediaDuration)
        cropCorners = start.corners
        brightness = start.brightness
        rotate = start.rotate
        trimStart = start.trimStart
        trimEnd = start.trimEnd
        // Match the web: media opens on Trim, everything else on Crop.
        editTab = if (mediaType == "video" || mediaType == "audio") "trim" else "crop"
        editMode = true
    }

    /**
     * The player measured the media's length. Fills the Trim slider's range and
     * an unset end handle, so an item without a stored `duration_secs` (common on
     * secure items) still gets a usable Trim tab. A set end is never moved.
     */
    fun durationKnown(dur: Float) {
        if (dur <= 0f) return
        mediaDuration = dur
        if (trimEnd <= 0f) trimEnd = dur
    }

    /** The edit as `crop_metadata`, or null for "no edit". */
    fun metadataJson(): String? =
        buildEditMetadataJson(cropCorners, brightness, rotate, trimStart, trimEnd, mediaDuration)

    /** Back to the unedited defaults (the Reset button). */
    fun resetToDefaults() {
        cropCorners = CropCorners.Full
        brightness = 0f
        rotate = 0
        trimStart = 0f
        trimEnd = mediaDuration
    }

    fun rotateLeft() { rotate = ((rotate - 90) % 360 + 360) % 360 }
    fun rotateRight() { rotate = (rotate + 90) % 360 }
}

@Composable
internal fun rememberViewerEditState(): ViewerEditState = remember { ViewerEditState() }
