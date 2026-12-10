/**
 * The shared-album viewer (TODO.md §2b Q12c; web `pages/SharedViewer.tsx`).
 *
 * NOT the main [com.simplephotos.ui.screens.viewer.PhotoViewerScreen]: that one
 * is keyed on local photo rows and carries owner-only actions (edit, favorite,
 * tags, info, trash), and a member has no local row for someone else's photo.
 * Here every page is the server's `/api/photos/{ref}/file` (served to the owner
 * and every member): photos and GIFs through Coil, videos through a per-page
 * ExoPlayer on the app's OkHttp client (whose interceptor adds the host + bearer;
 * the route answers Range, so it streams and seeks).
 *
 * Actions: swipe, pinch / double-tap zoom, Download (to Downloads), Remove from
 * the album when the server says `canRemove` (confirmed), "Added by", and a
 * slideshow MODE (the shared [SlideshowDriver] / [SlideshowControls]).
 */
package com.simplephotos.ui.screens.sharing

import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.simplephotos.data.remote.dto.SharedAlbumPhoto
import com.simplephotos.data.sharing.SharedViewKind
import com.simplephotos.data.sharing.addedByLabel
import com.simplephotos.data.sharing.indexOfRef
import com.simplephotos.data.sharing.viewKind
import com.simplephotos.ui.components.rememberThumbnailRequest
import com.simplephotos.ui.screens.securegallery.rememberSecureTileCrop
import com.simplephotos.ui.screens.securegallery.secureEffectiveAspect
import com.simplephotos.ui.screens.viewer.PauseWhenHidden
import com.simplephotos.ui.screens.viewer.PlayWhileActive
import com.simplephotos.ui.screens.viewer.SlideshowControls
import com.simplephotos.ui.screens.viewer.SlideshowDriver
import com.simplephotos.ui.screens.viewer.rememberSlideshowState
import com.simplephotos.ui.screens.viewer.rememberViewerZoomState
import com.simplephotos.ui.screens.viewer.viewerZoomGestures
import com.simplephotos.ui.screens.viewer.viewerZoomTransform
import kotlinx.coroutines.launch

private const val TAG = "SharedViewer"

@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
fun SharedViewerScreen(
    initialRef: String,
    slideshow: Boolean,
    onBack: () -> Unit,
    viewModel: SharedAlbumViewModel = hiltViewModel(),
) {
    val photos = viewModel.photos
    // The photo on screen, by ref — survives a reload that re-indexes the list.
    var currentRef by rememberSaveable { mutableStateOf(initialRef) }

    LaunchedEffect(viewModel.gone) { if (viewModel.gone) onBack() }
    // The last photo was removed (or none is viewable any more): back to the album.
    val emptied = !viewModel.loading && photos.isEmpty() && viewModel.error == null
    LaunchedEffect(emptied) { if (emptied) onBack() }

    if (photos.isEmpty()) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            if (viewModel.loading) CircularProgressIndicator(color = Color.White)
            else Text(viewModel.error ?: "Nothing to show", color = Color.White)
        }
        return
    }

    val startIndex = indexOfRef(photos, currentRef).coerceAtLeast(0)
    val pagerState = rememberPagerState(initialPage = startIndex) { photos.size }
    // A removal / reload shifts indices: follow the ref, or the nearest page.
    LaunchedEffect(photos) {
        val i = indexOfRef(photos, currentRef)
        val target = if (i >= 0) i else pagerState.currentPage.coerceAtMost(photos.lastIndex)
        if (target != pagerState.currentPage) pagerState.scrollToPage(target)
    }
    LaunchedEffect(pagerState.currentPage, photos) {
        photos.getOrNull(pagerState.currentPage)?.let { currentRef = it.photoRef }
    }

    val ss = if (slideshow) rememberSlideshowState() else null
    if (ss != null) SlideshowDriver(ss, pagerState, remember(photos) { photos.map { it.mediaType } })

    var chrome by remember { mutableStateOf(!slideshow) }
    var zoomed by remember { mutableStateOf(false) }
    var pendingRemove by remember { mutableStateOf<SharedAlbumPhoto?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            state = pagerState,
            userScrollEnabled = !zoomed,
            key = { photos[it].id },
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val photo = photos[page]
            val active = page == pagerState.currentPage
            val onTap: () -> Unit = {
                if (ss != null) {
                    ss.controlsVisible = !ss.controlsVisible
                    ss.interaction++
                } else {
                    chrome = !chrome
                }
            }
            when (viewKind(photo.mediaType, photo.mimeType)) {
                SharedViewKind.IMAGE -> SharedImagePage(
                    photo, viewModel.mediaUrl(photo.photoRef, "file"), viewModel.mediaUrl(photo.photoRef, "thumb"),
                    active, onTap, onZoomChange = { if (active) zoomed = it },
                )
                SharedViewKind.VIDEO, SharedViewKind.AUDIO -> SharedVideoPage(
                    photo, viewModel.mediaUrl(photo.photoRef, "file"), viewModel, active,
                    onControlsVisible = { if (ss == null && active) chrome = it },
                )
            }
        }

        val current = photos.getOrNull(pagerState.currentPage)
        if (ss == null && chrome && current != null) {
            Row(
                Modifier.fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent)))
                    .statusBarsPadding()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        current.filename ?: "",
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val caption = listOfNotNull(
                        "${pagerState.currentPage + 1} / ${photos.size}",
                        addedByLabel(current.addedByUsername, viewModel.username),
                    ).joinToString(" · ")
                    Text(caption, color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp)
                }
                IconButton(onClick = {
                    scope.launch {
                        val msg = saveToDownloads(context, viewModel, current)
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                }) {
                    Icon(Icons.Default.Download, "Download", tint = Color.White)
                }
                if (current.canRemove) {
                    IconButton(onClick = { pendingRemove = current }) {
                        Icon(Icons.Default.RemoveCircleOutline, "Remove from album", tint = Color.White)
                    }
                }
            }
        }

        if (ss != null) {
            SlideshowControls(
                state = ss,
                position = "${pagerState.currentPage + 1} / ${photos.size}",
                onClose = onBack,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        viewModel.error?.let { msg ->
            Text(
                msg,
                color = Color.White,
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(MaterialTheme.colorScheme.error.copy(alpha = 0.85f))
                    .clickable { viewModel.error = null }
                    .padding(12.dp),
            )
        }
    }

    pendingRemove?.let { photo ->
        AlertDialog(
            onDismissRequest = { pendingRemove = null },
            title = { Text("Remove from album?") },
            text = { Text("\"${photo.filename}\" leaves this shared album. The photo itself is not deleted.") },
            confirmButton = {
                TextButton(onClick = {
                    pendingRemove = null
                    viewModel.removePhoto(photo) {
                        Toast.makeText(context, "Removed from album", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingRemove = null }) { Text("Cancel") } },
        )
    }
}

/** A photo or GIF: the full file over its thumb, framed at the crop-effective aspect, zoomable. */
@Composable
private fun SharedImagePage(
    photo: SharedAlbumPhoto,
    fileUrl: String,
    thumbUrl: String,
    isActivePage: Boolean,
    onTap: () -> Unit,
    onZoomChange: (Boolean) -> Unit,
) {
    val zoom = rememberViewerZoomState(isActivePage, onZoomChange)
    val aspect = secureEffectiveAspect(photo.width, photo.height, photo.cropMetadata)
    val crop = rememberSecureTileCrop(photo.cropMetadata)
    var fullLoaded by remember(photo.id) { mutableStateOf(false) }
    val density = LocalDensity.current
    BoxWithConstraints(
        Modifier.fillMaxSize().clipToBounds().viewerZoomGestures(zoom, onTap = onTap),
        contentAlignment = Alignment.Center,
    ) {
        val cw = with(density) { maxWidth.toPx() }
        val ch = with(density) { maxHeight.toPx() }
        LaunchedEffect(aspect, cw, ch) { zoom.updateBounds(aspect, 1f, cw, ch) }
        // Contain-fit the crop-effective box (the same aspect the grid tile used).
        val wide = ch > 0f && aspect >= cw / ch
        val boxW = if (wide) maxWidth else maxHeight * aspect
        val boxH = if (wide) maxWidth / aspect else maxHeight
        Box(Modifier.size(boxW, boxH).viewerZoomTransform(zoom).clipToBounds()) {
            if (!fullLoaded) {
                AsyncImage(
                    model = rememberThumbnailRequest(thumbUrl, size = 512),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize().then(crop.modifier),
                    contentScale = crop.scale,
                    colorFilter = crop.colorFilter,
                )
            }
            AsyncImage(
                model = rememberThumbnailRequest(fileUrl, crossfade = false),
                contentDescription = photo.filename,
                modifier = Modifier.fillMaxSize().then(crop.modifier),
                contentScale = crop.scale,
                colorFilter = crop.colorFilter,
                onSuccess = { fullLoaded = true },
                onError = { state ->
                    Log.e(TAG, "full image failed for ${photo.photoRef}", state.result.throwable)
                },
            )
        }
    }
}

/** A video (or audio) page with its own player, streaming `/photos/{ref}/file`. */
@OptIn(UnstableApi::class)
@Composable
private fun SharedVideoPage(
    photo: SharedAlbumPhoto,
    fileUrl: String,
    viewModel: SharedAlbumViewModel,
    isActivePage: Boolean,
    /** The player's own controls showed / hid — the viewer's top bar follows them. */
    onControlsVisible: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    var failed by remember(photo.id) { mutableStateOf<String?>(null) }
    val player = remember(photo.id) {
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(viewModel.okHttpClient)))
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(Uri.parse(fileUrl)))
                repeatMode = Player.REPEAT_MODE_ALL
                playWhenReady = false
            }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "video failed for ${photo.photoRef} (${photo.mimeType})", error)
                failed = "Can't play this video"
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    PlayWhileActive(player, isActivePage, canPlay = failed == null)
    PauseWhenHidden(player)

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = true
                    this.player = player
                    // PlayerView takes the taps (for its controls), so the top bar follows them.
                    setControllerVisibilityListener(
                        PlayerView.ControllerVisibilityListener { v -> onControlsVisible(v == android.view.View.VISIBLE) }
                    )
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        failed?.let { Text(it, color = Color.White) }
    }
}

/** Stream [photo]'s original into Downloads; returns the line to show. */
private suspend fun saveToDownloads(
    context: android.content.Context,
    viewModel: SharedAlbumViewModel,
    photo: SharedAlbumPhoto,
): String {
    val name = photo.filename?.takeIf { it.isNotBlank() } ?: "${photo.photoRef}.bin"
    val mime = photo.mimeType?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
    }
    // MediaStore.Downloads needs API 29; older devices use the per-type collections.
    val collection = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
        mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    }
    val resolver = context.contentResolver
    val dest = resolver.insert(collection, values)
    if (dest == null) {
        Log.e(TAG, "download ${photo.photoRef}: MediaStore insert returned null")
        return "Download failed"
    }
    return try {
        val bytes = resolver.openOutputStream(dest)?.use { viewModel.download(photo, it) }
            ?: throw java.io.IOException("no output stream for $dest")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            resolver.update(dest, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        }
        Log.i(TAG, "downloaded ${photo.photoRef} → $dest ($bytes bytes)")
        "Saved to Downloads"
    } catch (e: kotlinx.coroutines.CancellationException) {
        resolver.delete(dest, null, null)
        throw e
    } catch (e: Exception) {
        // Remove the half-written entry we created (our own row, just inserted).
        val removed = resolver.delete(dest, null, null)
        Log.e(TAG, "download ${photo.photoRef} failed; removed partial entry ($removed row)", e)
        "Download failed"
    }
}
