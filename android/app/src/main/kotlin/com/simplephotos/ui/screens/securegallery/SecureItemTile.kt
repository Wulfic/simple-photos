package com.simplephotos.ui.screens.securegallery

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.simplephotos.ui.components.rememberThumbnailRequest
import com.simplephotos.R
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.remote.dto.SecureGalleryItem

// ─────────────────────────────────────────────────────────────────────────────
// Secure Item Tile — downloads and shows decrypted thumbnail
// ─────────────────────────────────────────────────────────────────────────────

@Composable
internal fun SecureItemTile(
    item: SecureGalleryItem,
    viewModel: SecureGalleryViewModel,
    onClick: (() -> Unit)? = null,
    burstCount: Int = 0
) {
    var bitmap by remember(item.blobId) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var gifBytes by remember(item.blobId) { mutableStateOf<ByteArray?>(null) }
    var loading by remember(item.blobId) { mutableStateOf(true) }

    // Apply the secure item's own crop non-destructively at draw time (#31),
    // exactly like the main gallery tile — no re-decode of the encrypted blob.
    val crop = rememberSecureTileCrop(item.cropMetadata)

    LaunchedEffect(item.blobId) {
        // Scroll-back to a GIF whose full file is already in the session cache.
        viewModel.peekFullGif(item.blobId)?.let {
            gifBytes = it
            loading = false
            return@LaunchedEffect
        }
        // Already in the session cache (scroll-back): no spinner frame.
        loading = viewModel.peekThumb(item.blobId) == null
        val thumb: ByteArray = try {
            viewModel.downloadThumb(item.blobId, item.encryptedThumbBlobId).also { data ->
                if (isGifBytes(data)) {
                    gifBytes = data
                } else {
                    // Off the main thread (N3): this ran in the composition's
                    // coroutine — the UI thread — once per tile while scrolling.
                    bitmap = decodeThumbBitmap(data)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e // tile scrolled away — not a failure
        } catch (e: Exception) {
            android.util.Log.e("SecureItemTile", "Failed to load thumb for blobId=${item.blobId}", e)
            bitmap = null
            gifBytes = null
            return@LaunchedEffect
        } finally {
            loading = false
        }
        // A GIF whose thumbnail is a still (phone uploads store the first
        // frame as JPEG): the still shows now, the full GIF replaces it (N10).
        if (needsFullGif(item.mediaType, thumb)) {
            try {
                gifBytes = viewModel.downloadFullGif(item.blobId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // tile scrolled away before its turn — not a failure
            } catch (e: Exception) {
                android.util.Log.w("SecureItemTile", "Full GIF failed for blobId=${item.blobId}; keeping the still", e)
            }
        }
    }

    Box(
        modifier = Modifier
            // Fill the JustifiedGrid cell (which is already aspect-sized) instead
            // of forcing a square — a square inside a wide/tall cell left gaps and
            // made the grid look "scattered". Crop fills it cleanly.
            .fillMaxSize()
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center
    ) {
        when {
            loading -> CircularProgressIndicator(
                modifier = Modifier.size(24.dp),
                strokeWidth = 2.dp
            )
            gifBytes != null -> AsyncImage(
                model = rememberThumbnailRequest(
                    data = java.nio.ByteBuffer.wrap(gifBytes!!),
                    crossfade = false,
                ),
                contentDescription = "Secure photo",
                modifier = Modifier.fillMaxSize().then(crop.modifier),
                contentScale = crop.scale,
                colorFilter = crop.colorFilter,
            )
            bitmap != null -> Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = "Secure photo",
                modifier = Modifier.fillMaxSize().then(crop.modifier),
                contentScale = crop.scale,
                colorFilter = crop.colorFilter,
            )
            else -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        painter = painterResource(R.drawable.ic_locks),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        "Encrypted",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // ── Subtype / media badges (mirror the main gallery tiles) ──────────
        MediaTileBadges(
            mediaType = item.mediaType,
            photoSubtype = item.photoSubtype,
            burstId = item.burstId,
            burstCount = burstCount,
            durationSecs = item.durationSecs,
        )
    }
}

/**
 * Decode a decrypted secure thumbnail on [Dispatchers.Default], sampled so its
 * longest edge is at most [THUMB_DECODE_MAX_EDGE] (see [thumbSampleSize]).
 * Returns null — and logs — when the bytes are not a decodable image.
 */
internal suspend fun decodeThumbBitmap(data: ByteArray): android.graphics.Bitmap? =
    withContext(Dispatchers.Default) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = thumbSampleSize(bounds.outWidth, bounds.outHeight)
        }
        BitmapFactory.decodeByteArray(data, 0, data.size, opts).also {
            if (it == null) {
                android.util.Log.w("SecureItemTile", "thumbnail of ${data.size} B did not decode")
            }
        }
    }

/**
 * Subtype / media badge overlay shared by the secure grid tiles AND the
 * "Add Photos" picker tiles, so a burst/live/360/pano/video reads the same in
 * both. Renders a bottom-start media badge (video/gif/audio + duration) and a
 * top-start subtype badge (360°/PANO/LIVE/BURST n).
 */
@Composable
internal fun BoxScope.MediaTileBadges(
    mediaType: String?,
    photoSubtype: String?,
    burstId: String?,
    burstCount: Int,
    durationSecs: Float?,
) {
    val durLabel = durationSecs?.let { d ->
        val m = (d / 60).toInt(); val s = (d % 60).toInt(); "$m:${s.toString().padStart(2, '0')}"
    }
    when (mediaType) {
        "video" -> SecureTileBadge("▶" + (durLabel?.let { " $it" } ?: ""), Alignment.BottomStart)
        "gif" -> SecureTileBadge("GIF", Alignment.BottomStart)
        "audio" -> SecureTileBadge("♫" + (durLabel?.let { " $it" } ?: ""), Alignment.BottomStart)
    }
    val topLabel = when {
        photoSubtype == "equirectangular" -> "360°"
        photoSubtype == "panorama" -> "PANO"
        photoSubtype == "motion" -> "LIVE"
        burstCount > 1 -> "BURST $burstCount"
        !burstId.isNullOrEmpty() -> "BURST"
        else -> null
    }
    if (topLabel != null) SecureTileBadge(topLabel, Alignment.TopStart, bold = true)
}

/** Small translucent badge used on secure tiles (matches the gallery style). */
@Composable
internal fun BoxScope.SecureTileBadge(
    text: String,
    alignment: Alignment,
    bold: Boolean = false
) {
    Surface(
        modifier = Modifier.align(alignment).padding(4.dp),
        shape = MaterialTheme.shapes.extraSmall,
        color = Color.Black.copy(alpha = 0.6f)
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = if (bold) 9.sp else 10.sp,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
        )
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Photo Thumbnail helper
// ─────────────────────────────────────────────────────────────────────────────

@Composable
internal fun PhotoThumbnail(photo: PhotoEntity) {
    val isGif = photo.mediaType == "gif"
    when {
        isGif && photo.localPath != null -> {
            AsyncImage(
                model = rememberThumbnailRequest(
                    data = android.net.Uri.parse(photo.localPath),
                    crossfade = false,
                ),
                contentDescription = photo.filename,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        }
        photo.thumbnailPath != null -> {
            val bitmap = remember(photo.thumbnailPath) {
                try { BitmapFactory.decodeFile(photo.thumbnailPath) } catch (_: Exception) { null }
            }
            bitmap?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = photo.filename,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            }
        }
        else -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    photo.filename.take(6),
                    fontSize = 9.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}
