package com.simplephotos.ui.screens.securegallery

import android.app.Activity
import android.graphics.BitmapFactory
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import coil.compose.AsyncImage
import coil.compose.AsyncImagePainter
import com.simplephotos.ui.components.rememberThumbnailRequest
import com.simplephotos.data.media.Rendition
import com.simplephotos.data.media.offerableRenditions
import com.simplephotos.data.media.shouldOfferPicker
import com.simplephotos.data.remote.dto.SecureGalleryItem
import com.simplephotos.data.remote.dto.toDomain
import com.simplephotos.ui.screens.viewer.MAX_PANO_DECODE_PX
import com.simplephotos.ui.screens.viewer.SlideshowControls
import com.simplephotos.ui.screens.viewer.SlideshowDriver
import com.simplephotos.ui.screens.viewer.rememberSlideshowState
import com.simplephotos.ui.screens.viewer.MediaBlobDataSource
import com.simplephotos.ui.screens.viewer.PanoramaOverlay
import com.simplephotos.ui.screens.viewer.PauseWhenHidden
import com.simplephotos.ui.screens.viewer.PlayWhileActive
import com.simplephotos.ui.screens.viewer.EnforceVideoTrim
import com.simplephotos.ui.screens.viewer.VideoControlsOverlay
import com.simplephotos.ui.screens.viewer.VideoSurface
import com.simplephotos.ui.screens.viewer.ViewerCropOverlay
import com.simplephotos.ui.screens.viewer.ViewerEditPanel
import com.simplephotos.ui.screens.viewer.ViewerEditState
import com.simplephotos.ui.screens.viewer.editBrightnessFilter
import com.simplephotos.ui.screens.viewer.editDisplay
import com.simplephotos.ui.screens.viewer.zoomContentSize
import com.simplephotos.ui.screens.viewer.editStartFrom
import com.simplephotos.ui.screens.viewer.isEditableMediaType
import com.simplephotos.ui.screens.viewer.rememberViewerEditState
import com.simplephotos.ui.screens.viewer.parseCropInfo
import com.simplephotos.ui.screens.viewer.rememberViewerZoomState
import com.simplephotos.ui.navigation.rememberCanOpenNewWindow
import com.simplephotos.ui.navigation.rememberNewWindowLauncher
import com.simplephotos.ui.screens.viewer.viewerVerticalSwipe
import com.simplephotos.ui.screens.viewer.viewerZoomGestures
import com.simplephotos.ui.screens.viewer.viewerZoomTransform
import com.simplephotos.ui.screens.viewer.describeImageBytes
import android.net.Uri
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

// ─────────────────────────────────────────────────────────────────────────────
// Secure Photo Viewer — full-screen pager for encrypted items only
// ─────────────────────────────────────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SecurePhotoViewer(
    items: List<SecureGalleryItem>,
    initialIndex: Int,
    viewModel: SecureGalleryViewModel,
    onBack: () -> Unit,
    onRemove: ((SecureGalleryItem) -> Unit)? = null,
    // The FULL (un-collapsed) item list, so the burst filmstrip can resolve
    // every frame of a burst (the pager only swipes between covers).
    allItems: List<SecureGalleryItem> = items,
    // V1: the route that reopens [item] in a new window (through the secure
    // password gate), or null when there is none to offer.
    newWindowRoute: (SecureGalleryItem) -> String? = { null },
    // V2: file the photo into another SECURE album (never a regular one).
    onAddToAlbum: ((SecureGalleryItem) -> Unit)? = null,
    // Q4: opened from the album's ⋮ → Slideshow — the pager advances on a
    // timer, the chrome stays hidden, a tap shows the slideshow controls.
    slideshow: Boolean = false,
) {
    val openNewWindow = rememberNewWindowLauncher()
    val canOpenNewWindow = rememberCanOpenNewWindow()
    val pagerState = rememberPagerState(
        initialPage = initialIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0)),
        pageCount = { items.size }
    )
    var overflowOpen by remember { mutableStateOf(false) }
    // Info panel + Download parity with the regular viewer (#31).
    var showInfo by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // When a panorama / 360 page enters Live (pan) mode we must stop the pager
    // from stealing the horizontal drag (otherwise panning flips pages). Reset
    // whenever the page changes so a swipe away always re-enables paging.
    var panoLive by remember { mutableStateOf(false) }
    // True only when that live view also consumes the VERTICAL axis (360° sphere,
    // tall pano) — the swipe commands step aside then. A wide pano pans
    // horizontally and stays dismissable, as in the regular viewer.
    var panoLiveVertical by remember { mutableStateOf(false) }
    // The active page is zoomed in: its single-finger pan must not read as a
    // swipe command (V4, #9). Reported by the active page only.
    var pageZoomed by remember { mutableStateOf(false) }
    // Single tap on a photo hides / shows the chrome, as in the regular viewer.
    var showChrome by remember { mutableStateOf(!slideshow) }
    val slideshowState = if (slideshow) rememberSlideshowState() else null
    if (slideshowState != null) {
        val mediaTypes = remember(items) { items.map { it.mediaType } }
        SlideshowDriver(slideshowState, pagerState, mediaTypes)
    }
    // The regular viewer's edit session (V5, shared ViewerEditState.kt).
    val edit = rememberViewerEditState()
    // Q1: system Back leaves the edit first, then closes the viewer back to its
    // album — never pops the Secure Gallery route (that landed in the regular
    // gallery). The info sheet and dialogs are windows with their own Back.
    BackHandler {
        if (edit.editMode) edit.editMode = false else onBack()
    }
    // Intrinsic size of the active page's image, for the crop overlay; -1 = unknown.
    var activeMediaW by remember { mutableFloatStateOf(-1f) }
    var activeMediaH by remember { mutableFloatStateOf(-1f) }
    // The item on screen, by id. A save refreshes the live list, and a copy
    // shares its original's date, so the list can shift under the pager: keep
    // showing the same item rather than whatever now sits at this index.
    var anchorId by remember { mutableStateOf(items.getOrNull(pagerState.currentPage)?.id) }
    LaunchedEffect(pagerState.currentPage) {
        panoLive = false
        panoLiveVertical = false
        edit.editMode = false
        // Per item, as the regular viewer resets it per photo: `enter` only fills
        // an unknown duration, so a previous video's would otherwise carry over.
        edit.mediaDuration = 0f
        activeMediaW = -1f
        activeMediaH = -1f
        anchorId = items.getOrNull(pagerState.currentPage)?.id
    }
    LaunchedEffect(items) {
        val id = anchorId ?: return@LaunchedEffect
        val page = SecureDeepLink.pageFor(items, allItems, id) ?: return@LaunchedEffect
        if (page != pagerState.currentPage) pagerState.scrollToPage(page)
    }

    // Immersive full-screen parity with the regular viewer
    // (PhotoViewerScreen): hide the system bars so the video controls (and the
    // back/remove buttons) aren't overlapped by the phone's on-screen nav bar.
    // Bars return transiently on swipe; controls carry navigationBarsPadding so
    // they stay reachable then (todo1 issue 1).
    val view = LocalView.current
    DisposableEffect(Unit) {
        val activity = view.context as? Activity ?: return@DisposableEffect onDispose {}
        val window = activity.window
        val controller = WindowCompat.getInsetsController(window, view)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // Per-burst selected frame (cover-itemId → frame-itemId). The pager swipes
    // between burst covers; selecting a frame in the filmstrip swaps the image
    // shown on that page WITHOUT making each frame its own page.
    var burstSelections by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    fun framesFor(cover: SecureGalleryItem): List<SecureGalleryItem> {
        val bid = cover.burstId
        return if (bid.isNullOrEmpty()) emptyList() else allItems.filter { it.burstId == bid }
    }

    fun effectiveItem(cover: SecureGalleryItem): SecureGalleryItem {
        val frames = framesFor(cover)
        if (frames.isEmpty()) return cover
        val selId = burstSelections[cover.id]
        return frames.firstOrNull { it.id == selId } ?: cover
    }

    // Save a decrypted secure item to the device Downloads folder (#31). Mirrors
    // the regular viewer's MediaStore write; the decrypted plaintext leaves the
    // app only on this explicit, user-initiated export.
    fun downloadCurrent(item: SecureGalleryItem) {
        scope.launch {
            try {
                val bytes = viewModel.downloadAndDecrypt(item.blobId)
                val ext = when (item.mediaType) {
                    "video" -> "mp4"; "gif" -> "gif"; "audio" -> "m4a"; else -> "jpg"
                }
                val mime = when (item.mediaType) {
                    "video" -> "video/mp4"; "gif" -> "image/gif"; "audio" -> "audio/mp4"
                    else -> "image/jpeg"
                }
                val name = "secure_${item.id.take(8)}.$ext"
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        put(
                            android.provider.MediaStore.MediaColumns.RELATIVE_PATH,
                            android.os.Environment.DIRECTORY_DOWNLOADS,
                        )
                    }
                }
                val collection =
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q)
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
                    else android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val uri = context.contentResolver.insert(collection, values)
                if (uri == null) {
                    android.widget.Toast.makeText(context, "Download failed", android.widget.Toast.LENGTH_SHORT).show()
                    return@launch
                }
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                android.widget.Toast.makeText(context, "Saved to Downloads", android.widget.Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                android.util.Log.e("SecurePhotoViewer", "download failed for ${item.blobId}", e)
                android.widget.Toast.makeText(context, "Download failed", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    if (showInfo) {
        val current = items.getOrNull(pagerState.currentPage)?.let { effectiveItem(it) }
        AlertDialog(
            onDismissRequest = { showInfo = false },
            confirmButton = { TextButton(onClick = { showInfo = false }) { Text("Close") } },
            title = { Text("Info") },
            text = {
                Column {
                    val rows = buildList {
                        current?.mediaType?.takeIf { it.isNotEmpty() }?.let { add("Type" to it) }
                        current?.photoSubtype?.takeIf { it.isNotEmpty() }?.let { add("Subtype" to it) }
                        val w = current?.width; val h = current?.height
                        if (w != null && h != null && w > 0 && h > 0) add("Dimensions" to "$w × $h")
                        current?.durationSecs?.let { d ->
                            val m = (d / 60).toInt(); val s = (d % 60).toInt()
                            add("Duration" to "$m:${s.toString().padStart(2, '0')}")
                        }
                        current?.addedAt?.takeIf { it.isNotEmpty() }?.let { add("Added" to it) }
                        if (current?.cropMetadata != null) add("Edited" to "Yes (cropped)")
                    }
                    rows.forEach { (label, value) ->
                        Text("$label: $value", fontSize = 13.sp)
                    }
                }
            }
        )
    }

    // The removal confirmation used to live HERE, and it stated "will return to
    // your regular gallery" unconditionally — false since Z1, whenever another
    // secure album still holds the photo. It is not restated accurately here:
    // the overflow item hands the photo to [onRemove], which raises the one
    // shared dialog `GalleryDetailView` also uses for the grid selection. A
    // second copy of a conditional outcome is a second thing to get wrong, and
    // this one had already drifted once. That dialog is a window of its own, so
    // it renders over the pager and a cancel leaves the page where it was.

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            // The regular viewer's swipe commands (V4, shared ViewerGestures.kt):
            // up → Info, down → back. Off while the page owns vertical drags.
            .viewerVerticalSwipe(
                enabled = !(panoLiveVertical || pageZoomed || showInfo || edit.editMode),
                onSwipeUp = { if (items.isNotEmpty()) showInfo = true },
                onSwipeDown = onBack,
            )
    ) {
        // Room around the media so the crop handles at its edges stay grabbable
        // (the regular viewer's 32dp).
        val cropPadding by animateDpAsState(
            targetValue = if (edit.editMode && edit.editTab == "crop") 32.dp else 0.dp,
            label = "secureCropPadding",
        )
        HorizontalPager(
            state = pagerState,
            userScrollEnabled = !panoLive && !edit.editMode,
            modifier = Modifier.fillMaxSize().padding(cropPadding)
        ) { page ->
            val isActive = pagerState.currentPage == page
            SecureMediaPage(
                item = effectiveItem(items[page]),
                viewModel = viewModel,
                isActivePage = isActive,
                // Only the active page previews the live edit.
                edit = edit.takeIf { isActive && it.editMode },
                onMediaSizeLoaded = { w, h ->
                    if (isActive) { activeMediaW = w; activeMediaH = h }
                },
                // The player's measured length fills the Trim range when the
                // item has no stored duration (V5 follow-up).
                onDurationKnown = { d -> if (isActive) edit.durationKnown(d) },
                onPanoLiveModeChange = { live, usesVertical ->
                    if (pagerState.currentPage == page) {
                        panoLive = live
                        panoLiveVertical = live && usesVertical
                    }
                },
                // Only the active page drives the gate, so an adjacent page
                // resetting its zoom can't clobber it. (#9)
                onZoomChange = { z -> if (pagerState.currentPage == page) pageZoomed = z },
                onTap = {
                    if (slideshowState != null) slideshowState.controlsVisible = !slideshowState.controlsVisible
                    else showChrome = !showChrome
                },
            )
        }

        val editTarget = items.getOrNull(pagerState.currentPage)?.let { effectiveItem(it) }
        if (edit.editMode && edit.editTab == "crop" && editTarget != null) {
            ViewerCropOverlay(
                corners = edit.cropCorners,
                onCornersChange = { edit.cropCorners = it },
                mediaWidth = if (activeMediaW > 0f) activeMediaW else (editTarget.width ?: 0).toFloat(),
                mediaHeight = if (activeMediaH > 0f) activeMediaH else (editTarget.height ?: 0).toFloat(),
                rotate = edit.rotate,
                modifier = Modifier.fillMaxSize().padding(cropPadding),
            )
        }

        // Chrome (back, Edit, ⋮) — hidden / shown by a single tap on a photo;
        // always shown while editing, so Done stays reachable.
        if (showChrome || edit.editMode) {
            // Back button overlay
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(8.dp)
                    .align(Alignment.TopStart)
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White
                )
            }

            // Overflow (⋮) menu — Info + Download (read-only parity with the
            // regular/web viewers, #31) plus Remove when the album is editable.
            if (items.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .statusBarsPadding()
                        .padding(8.dp)
                        .align(Alignment.TopEnd)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (editTarget != null && isEditableMediaType(editTarget.mediaType)) {
                            TextButton(onClick = {
                                if (edit.editMode) {
                                    edit.editMode = false
                                } else {
                                    edit.enter(editTarget.cropMetadata, editTarget.mediaType, editTarget.durationSecs)
                                }
                            }) {
                                Text(
                                    if (edit.editMode) "Done" else "Edit",
                                    color = Color.White,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                        IconButton(onClick = { overflowOpen = true }) {
                            Icon(
                                Icons.Default.MoreVert,
                                contentDescription = "More options",
                                tint = Color.White
                            )
                        }
                    }
                    MaterialTheme(
                        shapes = MaterialTheme.shapes.copy(extraSmall = RoundedCornerShape(16.dp))
                    ) {
                        DropdownMenu(
                            expanded = overflowOpen,
                            onDismissRequest = { overflowOpen = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Info") },
                                onClick = { overflowOpen = false; showInfo = true },
                                leadingIcon = {
                                    Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                            )
                            val current = items.getOrNull(pagerState.currentPage)
                            val windowRoute = current?.let(newWindowRoute)
                            if (windowRoute != null) {
                                DropdownMenuItem(
                                    text = { Text("Open in new window") },
                                    enabled = canOpenNewWindow,
                                    onClick = {
                                        overflowOpen = false
                                        openNewWindow(windowRoute)
                                    },
                                    leadingIcon = {
                                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                                    }
                                )
                            }
                            if (onAddToAlbum != null && current != null) {
                                DropdownMenuItem(
                                    text = { Text("Add to album") },
                                    onClick = {
                                        overflowOpen = false
                                        onAddToAlbum(current)
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Download") },
                                onClick = {
                                    overflowOpen = false
                                    items.getOrNull(pagerState.currentPage)?.let { downloadCurrent(effectiveItem(it)) }
                                },
                                leadingIcon = {
                                    Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                            )
                            if (onRemove != null) {
                                DropdownMenuItem(
                                    text = { Text("Remove from secure album", color = MaterialTheme.colorScheme.error) },
                                    onClick = {
                                        overflowOpen = false
                                        // Raises the shared confirmation in
                                        // GalleryDetailView — see the note where this
                                        // viewer's own dialog used to be.
                                        items.getOrNull(pagerState.currentPage)
                                            ?.let { onRemove.invoke(it) }
                                    },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Burst filmstrip — step through the frames of the current burst.
        val curCover = items.getOrNull(pagerState.currentPage)
        if (curCover != null && !panoLive && showChrome && !edit.editMode) {
            val frames = framesFor(curCover)
            if (frames.size > 1) {
                SecureBurstStrip(
                    frames = frames,
                    currentItemId = effectiveItem(curCover).id,
                    viewModel = viewModel,
                    onSelect = { fid -> burstSelections = burstSelections + (curCover.id to fid) }
                )
            }
        }

        slideshowState?.let { ss ->
            SlideshowControls(
                state = ss,
                position = "${pagerState.currentPage + 1} / ${items.size}",
                onClose = onBack,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        // Edit panel (V5) — the regular viewer's, saving through the secure
        // paths: Save → the item's crop_metadata; Save Copy → a rendered copy
        // filed in the Secure Gallery + the original's secure albums.
        ViewerEditPanel(
            visible = edit.editMode && editTarget != null,
            editTab = edit.editTab,
            onEditTabChange = { edit.editTab = it },
            brightnessValue = edit.brightness,
            onBrightnessChange = { edit.brightness = it },
            rotateValue = edit.rotate,
            onRotateLeft = { edit.rotateLeft() },
            onRotateRight = { edit.rotateRight() },
            trimStart = edit.trimStart,
            onTrimStartChange = { edit.trimStart = it },
            trimEnd = edit.trimEnd,
            onTrimEndChange = { edit.trimEnd = it },
            mediaDuration = edit.mediaDuration,
            mediaType = editTarget?.mediaType ?: "photo",
            hasSavedEdit = editTarget?.cropMetadata != null,
            onSave = { editTarget?.let { saveSecureEdit(it, edit, viewModel, context) } },
            onSaveCopy = { editTarget?.let { saveSecureCopy(it, edit, viewModel, context) } },
            onReset = {
                editTarget?.let { viewModel.setItemCrop(it, null) }
                edit.resetToDefaults()
            },
            onCancel = { edit.editMode = false },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

/**
 * Save the edit onto the secure item (its `crop_metadata`; applied at display
 * time). A GIF edit becomes a Save Copy instead, exactly as in the regular
 * viewer: a metadata-only edit never re-bakes the animated tile (#18). A reset
 * (no edit) clears the stored one.
 */
private fun saveSecureEdit(
    item: SecureGalleryItem,
    edit: ViewerEditState,
    viewModel: SecureGalleryViewModel,
    context: android.content.Context,
) {
    val meta = edit.metadataJson()
    if (item.mediaType == "gif" && meta != null) {
        saveSecureCopy(item, edit, viewModel, context)
        return
    }
    viewModel.setItemCrop(item, meta) { edit.editMode = false }
}

/**
 * Save Copy (V5): the server renders the edit into a new photo filed in the
 * Secure Gallery + every secure album holding this one. Edit mode stays open
 * on failure so the edit is not lost; the error is also in the album's banner.
 */
private fun saveSecureCopy(
    item: SecureGalleryItem,
    edit: ViewerEditState,
    viewModel: SecureGalleryViewModel,
    context: android.content.Context,
) {
    viewModel.saveSecureCopy(item, edit.metadataJson()) { ok ->
        if (ok) edit.editMode = false
        android.widget.Toast.makeText(
            context,
            if (ok) "Copy saved to Secure Gallery" else "Save Copy failed",
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Secure burst filmstrip — horizontal frame picker for one burst
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Filmstrip shown at the bottom of the secure viewer while a burst is open.
 * The pager only swipes between burst COVERS, so this strip is the only way to
 * step through the individual frames of a secure burst. Tapping a frame swaps
 * the displayed image in place (via [onSelect]). Mirrors the regular viewer's
 * BurstStripOverlay and the web's BurstStrip.
 */
@Composable
private fun SecureBurstStrip(
    frames: List<SecureGalleryItem>,
    currentItemId: String,
    viewModel: SecureGalleryViewModel,
    onSelect: (String) -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(currentItemId, frames) {
        val idx = frames.indexOfFirst { it.id == currentItemId }
        if (idx >= 0) try { listState.animateScrollToItem(idx) } catch (_: Exception) {}
    }
    Box(
        modifier = Modifier.fillMaxSize().navigationBarsPadding(),
        contentAlignment = Alignment.BottomCenter
    ) {
        Surface(
            modifier = Modifier
                .padding(bottom = 24.dp)
                .widthIn(max = 340.dp)
                .clip(RoundedCornerShape(12.dp)),
            color = Color.Black.copy(alpha = 0.7f),
            shape = RoundedCornerShape(12.dp)
        ) {
            LazyRow(
                state = listState,
                modifier = Modifier.padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                itemsIndexed(frames, key = { _, f -> f.id }) { idx, frame ->
                    SecureBurstThumb(
                        item = frame,
                        index = idx,
                        isActive = frame.id == currentItemId,
                        viewModel = viewModel,
                        onClick = { onSelect(frame.id) }
                    )
                }
            }
        }
    }
}

/** One decrypted 48dp thumbnail in the secure burst filmstrip. */
@Composable
private fun SecureBurstThumb(
    item: SecureGalleryItem,
    index: Int,
    isActive: Boolean,
    viewModel: SecureGalleryViewModel,
    onClick: () -> Unit,
) {
    var bitmap by remember(item.blobId) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(item.blobId) {
        try {
            val data = viewModel.downloadThumb(item.blobId, item.encryptedThumbBlobId)
            bitmap = decodeThumbBitmap(data)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("SecurePhotoViewer", "burst thumb failed for ${item.blobId}", e)
            bitmap = null
        }
    }
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .border(2.dp, if (isActive) Color.White else Color.Transparent, RoundedCornerShape(8.dp))
            .background(Color.Gray.copy(alpha = 0.4f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = "Burst frame ${index + 1}",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        } else {
            Text("${index + 1}", color = Color.White, fontSize = 10.sp)
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Secure media page — type-aware renderer for one pager page
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Renders one secure item full-screen, branching on its type so the secure
 * viewer matches the main gallery:
 *   - video    → decrypt to a temp file, play with ExoPlayer + controls
 *   - pano/360 → still image + interactive [PanoramaOverlay] (reused from viewer)
 *   - motion   → still image + LIVE overlay (embedded MP4 extracted client-side)
 *   - photo/gif→ Coil image (Coil sniffs GIF / AVIF / etc.)
 *
 * Image types are decrypted to a ByteArray and handed to Coil, which downsamples
 * safely (panoramas capped to [MAX_PANO_DECODE_PX] to dodge the "too large
 * bitmap" crash). Videos / motion trailers go to disk and are wiped on dispose
 * so the decrypted plaintext doesn't linger in the cache.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun SecureMediaPage(
    item: SecureGalleryItem,
    viewModel: SecureGalleryViewModel,
    isActivePage: Boolean,
    // The live edit session when THIS page is being edited, else null (V5).
    edit: ViewerEditState?,
    // The media's intrinsic size once known — the crop overlay's frame.
    onMediaSizeLoaded: (Float, Float) -> Unit,
    // A video's length (seconds) once its player knows it.
    onDurationKnown: (Float) -> Unit,
    onPanoLiveModeChange: (live: Boolean, usesVerticalDrag: Boolean) -> Unit,
    onZoomChange: (Boolean) -> Unit,
    onTap: () -> Unit,
) {
    val sub = item.photoSubtype
    val isVideo = item.mediaType == "video"
    val isPano = sub == "panorama" || sub == "equirectangular"
    val isMotion = sub == "motion" && !isVideo

    if (isVideo) {
        SecureVideoPage(item, viewModel, isActivePage, edit, onMediaSizeLoaded, onDurationKnown)
        return
    }

    val context = LocalContext.current
    var decrypted by remember(item.blobId) { mutableStateOf<ByteArray?>(null) }
    var loading by remember(item.blobId) { mutableStateOf(true) }
    var failed by remember(item.blobId) { mutableStateOf(false) }
    // Coil decode error (distinct from a decrypt failure). Previously a decode
    // failure on the base image was swallowed → pure black. Surface it so a
    // black 360/pano can be diagnosed instead of looking like a blank page.
    var imageError by remember(item.blobId) { mutableStateOf<String?>(null) }

    LaunchedEffect(item.blobId) {
        loading = true; failed = false
        try {
            val data = viewModel.downloadAndDecrypt(item.blobId)
            android.util.Log.d(
                "SecureMediaPage",
                "decrypted blobId=${item.blobId} sub=$sub → ${describeImageBytes(data)}"
            )
            // AVIF/HEIF are handled by the app's AvifCoilDecoder (libavif), so the
            // raw decrypted bytes can go straight to Coil — no temp file / no
            // plaintext on disk.
            decrypted = data
        } catch (e: Exception) {
            android.util.Log.e("SecureMediaPage", "decrypt failed blobId=${item.blobId}", e)
            failed = true
        } finally {
            loading = false
        }
    }

    // Pinch / double-tap zoom and tap-for-chrome: the regular viewer's gesture
    // layer, shared (V4). Videos keep their own tap-for-controls, as in the
    // regular viewer, which doesn't zoom video either.
    val zoom = rememberViewerZoomState(isActivePage, onZoomChange)

    // The stored edit, drawn as the regular viewer draws it (V5 — this page used
    // to ignore it, so a cropped secure photo opened uncropped); while editing,
    // the live rotation / brightness instead.
    val saved = remember(item.cropMetadata) { parseCropInfo(item.cropMetadata) }
    var intrinsicW by remember(item.blobId) { mutableFloatStateOf(-1f) }
    var intrinsicH by remember(item.blobId) { mutableFloatStateOf(-1f) }
    val editing = edit != null

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .viewerZoomGestures(zoom, onTap = onTap),
        contentAlignment = Alignment.Center,
    ) {
        val baseW = if (intrinsicW > 0f) intrinsicW else (item.width ?: 0).toFloat()
        val baseH = if (intrinsicH > 0f) intrinsicH else (item.height ?: 0).toFloat()
        val containerW = constraints.maxWidth.toFloat()
        val containerH = constraints.maxHeight.toFloat()
        val display = Modifier.editDisplay(saved, editing, edit?.rotate ?: 0, baseW, baseH, containerW, containerH)
        // Zoom bounds = what is visible at 1× (Q7).
        val zoomContent = zoomContentSize(saved, editing, edit?.rotate ?: 0, baseW, baseH)
        SideEffect {
            zoom.updateBounds(zoomContent?.first ?: 0f, zoomContent?.second ?: 0f, containerW, containerH)
        }
        val brightnessFilter = editBrightnessFilter(saved, editing, edit?.brightness ?: 0f)
        when {
            loading -> CircularProgressIndicator(color = Color.White)
            failed || decrypted == null -> Text("Failed to decrypt", color = Color.White)
            else -> {
                val data = decrypted!!
                AsyncImage(
                    // Capped decode (NOT ORIGINAL) for wide panos/360 — see MAX_PANO_DECODE_PX.
                    model = rememberThumbnailRequest(
                        data = data,
                        size = if (isPano) MAX_PANO_DECODE_PX else null,
                        allowHardware = !isPano,
                    ),
                    contentDescription = "Secure photo",
                    // Zoom OUTSIDE the crop fit: screen-px pan on the shown photo (Q7).
                    modifier = Modifier.fillMaxSize().viewerZoomTransform(zoom).then(display),
                    contentScale = ContentScale.Fit,
                    colorFilter = brightnessFilter,
                    onState = { state ->
                        if (state is AsyncImagePainter.State.Error) {
                            val t = state.result.throwable
                            android.util.Log.w(
                                "SecureMediaPage",
                                "Coil decode failed blobId=${item.blobId} sub=$sub: ${t.message}",
                                t
                            )
                            imageError = "Unable to display this image"
                        } else if (state is AsyncImagePainter.State.Success) {
                            imageError = null
                            val size = state.painter.intrinsicSize
                            if (size.width > 0f && size.height > 0f) {
                                intrinsicW = size.width
                                intrinsicH = size.height
                                onMediaSizeLoaded(size.width, size.height)
                            }
                        }
                    }
                )

                // Visible fallback for a base-image decode failure (was: black).
                if (imageError != null) {
                    Text(imageError!!, color = Color.White)
                }

                if (isPano) {
                    PanoramaOverlay(
                        imageData = data,
                        intrinsicWidth = (item.width ?: 0).toFloat(),
                        intrinsicHeight = (item.height ?: 0).toFloat(),
                        is360 = sub == "equirectangular",
                        contentDescription = "Secure panorama",
                        onLiveModeChange = onPanoLiveModeChange,
                    )
                } else if (isMotion) {
                    SecureMotionOverlay(jpegBytes = decrypted!!, blobKey = item.blobId)
                }
            }
        }
    }
}

/**
 * Plays a secure video by STREAMING it (`spblob://` → the server's decrypting
 * Range route, see `MediaBlobDataSource`) — O11. It used to decrypt the whole
 * blob to a temp file before the first frame (and a second whole file per
 * quality switch); now playback starts after the first few MiB and no
 * plaintext copy is ever written to the cache dir.
 *
 * The player is prepared only once its page is on screen: a neighbouring page
 * would otherwise buffer up to ExoPlayer's default 50 s of a video nobody is
 * watching (hundreds of MB at 4K) — the old path downloaded neighbours whole.
 * Becoming the active page also starts playback, and leaving it pauses (O5,
 * [PlayWhileActive]) — a secure video used to start only on a tap.
 *
 * ## The quality picker (#49 remainder)
 *
 * A quality switch re-points the same player at the rung's blob, starting at the
 * current position and keeping play/pause — a change that restarts the video
 * reads as the player crashing. A rung that fails to play falls back to the
 * original at the same position instead of an error screen.
 *
 * Selecting "Original" (`isSource`) means *this item's own payload*, not the
 * source rung's `blobId` — that id names the hidden original's blob, which is a
 * different object from the secure clone this page is showing.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun SecureVideoPage(
    item: SecureGalleryItem,
    viewModel: SecureGalleryViewModel,
    isActivePage: Boolean,
    edit: ViewerEditState?,
    onMediaSizeLoaded: (Float, Float) -> Unit,
    onDurationKnown: (Float) -> Unit,
) {
    val context = LocalContext.current
    var ready by remember(item.blobId) { mutableStateOf(false) }
    var failed by remember(item.blobId) { mutableStateOf(false) }

    // Which rung is on screen; null = this item's own payload ("Original").
    var selectedRendition by remember(item.blobId) { mutableStateOf<Rendition?>(null) }
    var switching by remember(item.blobId) { mutableStateOf(false) }

    val crop = remember(item.cropMetadata) { parseCropInfo(item.cropMetadata) }
    // The saved trim (seconds; 0 = unset). editStartFrom with no duration keeps
    // an unset end at 0, i.e. "to the end of the clip".
    val savedTrim = remember(item.cropMetadata) { editStartFrom(item.cropMetadata, 0f) }
    val ladder = remember(item.blobId, item.renditions) { item.renditions.toDomain() }
    val offerable = remember(ladder) { offerableRenditions(ladder) }
    val hasPicker = remember(ladder) { shouldOfferPicker(ladder) }

    val player = remember(item.blobId) {
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    MediaBlobDataSource.Factory(
                        context, viewModel.encryptedBlobStream, viewModel.okHttpClient,
                    )
                )
            )
            .build()
            .apply {
                setMediaItem(MediaItem.fromUri(MediaBlobDataSource.uriFor(item.blobId)))
                // Loop instead of stopping after one play (#22), matching the
                // main gallery video viewer.
                repeatMode = Player.REPEAT_MODE_ALL
                playWhenReady = false
            }
    }
    DisposableEffect(player) {
        val detachTelemetry = viewModel.playbackTelemetry.attach(player, "secure")
        onDispose {
            detachTelemetry()
            player.release()
        }
    }
    // Load and play when the page is on screen (see the class note); pause when
    // it is swiped away (O5).
    PlayWhileActive(player, isActivePage, canPlay = !failed)
    // Q10: screen off / Home pauses it; it stays paused on return.
    PauseWhenHidden(player)
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    ready = true
                    switching = false
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                val rung = selectedRendition
                if (rung != null) {
                    // A rung that cannot play must not strand the page: back to
                    // the original where the rung stopped.
                    android.util.Log.e(
                        "SecureVideoPage",
                        "${rung.shortEdge}p rung failed for ${item.blobId} — back to the original",
                        error,
                    )
                    val position = player.currentPosition
                    val playing = player.playWhenReady
                    selectedRendition = null
                    switching = false
                    player.setMediaItem(MediaItem.fromUri(MediaBlobDataSource.uriFor(item.blobId)), position)
                    player.prepare()
                    player.playWhenReady = playing
                } else {
                    android.util.Log.e("SecureVideoPage", "secure video failed blobId=${item.blobId}", error)
                    switching = false
                    failed = true
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }

    // Frame size for the crop overlay — the raw size, as the regular player reports it.
    // Also the length, for the Trim range. Re-keyed on isActivePage: the viewer
    // drops reports from a page that isn't on screen, so a page that got ready
    // while it was still the neighbour must report again when it is swiped to.
    val sizeCallback by rememberUpdatedState(onMediaSizeLoaded)
    val durationCallback by rememberUpdatedState(onDurationKnown)
    DisposableEffect(player, isActivePage) {
        val p = player
        fun report(w: Int, h: Int) { if (w > 0 && h > 0) sizeCallback(w.toFloat(), h.toFloat()) }
        fun reportDuration() { if (p.duration > 0) durationCallback(p.duration / 1000f) }
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                report(videoSize.width, videoSize.height)
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) reportDuration()
            }
        }
        p.addListener(listener)
        report(p.videoSize.width, p.videoSize.height)
        if (p.playbackState == Player.STATE_READY) reportDuration()
        onDispose { p.removeListener(listener) }
    }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        when {
            failed -> Text("Unable to play this video", color = Color.White)
            else -> {
                val activePlayer = player
                // Custom controls parity with the regular viewer
                // (VideoPlayer.kt): a raw TextureView + the shared
                // VideoControlsOverlay instead of media3's stock controller,
                // whose settings-gear button rendered under the on-screen nav
                // bar and was unclickable (todo1 issue 1). TextureView also
                // avoids SurfaceView's transform issues.
                var showControls by remember { mutableStateOf(true) }
                val playerIsPlaying = remember { mutableStateOf(activePlayer.isPlaying) }
                DisposableEffect(activePlayer) {
                    val listener = object : Player.Listener {
                        override fun onIsPlayingChanged(playing: Boolean) {
                            playerIsPlaying.value = playing
                        }
                    }
                    activePlayer.addListener(listener)
                    onDispose { activePlayer.removeListener(listener) }
                }
                // Auto-hide the controls 3s after they appear while playing.
                LaunchedEffect(showControls, playerIsPlaying.value) {
                    if (showControls && playerIsPlaying.value) {
                        delay(3000)
                        showControls = false
                    }
                }

                // The regular viewer's surface, not a bare TextureView: a bare
                // one ignores the container rotation and stretches to fill, so a
                // portrait phone video (landscape frames + rotate=90) played
                // sideways and squashed (V3). Saved crop/rotate/brightness on
                // the secure item apply here exactly as on a regular video.
                // While editing: the live rotation / brightness on the full frame.
                VideoSurface(
                    player = activePlayer,
                    rotation = edit?.rotate ?: crop?.rotate ?: 0,
                    brightness = edit?.brightness ?: crop?.brightness ?: 0f,
                    crop = crop,
                    photoWidth = item.width ?: 0,
                    photoHeight = item.height ?: 0,
                    editMode = edit != null,
                )

                // The saved trim, or the live one while editing — the regular
                // viewer's enforcement (V5 follow-up: this page used to play
                // and loop the whole clip regardless). Active page only: a
                // neighbour's paused player needs no poll, and becoming active
                // re-runs the effect, which seeks a ready player to the start.
                if (isActivePage) {
                    EnforceVideoTrim(
                        player = activePlayer,
                        trimStart = edit?.trimStart ?: savedTrim.trimStart,
                        trimEnd = edit?.trimEnd ?: savedTrim.trimEnd,
                        editMode = edit != null,
                    )
                }

                // Tap catcher toggles the controls (sits above the video,
                // below the controls overlay so its widgets stay tappable).
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { showControls = !showControls }
                )

                // Until the first frames arrive (and during a quality switch).
                if (isActivePage && (!ready || switching)) {
                    CircularProgressIndicator(color = Color.White)
                }

                VideoControlsOverlay(
                    player = activePlayer,
                    visible = showControls,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding(),
                    renditions = if (hasPicker) offerable else emptyList(),
                    selectedRendition = selectedRendition,
                    onSelectRendition = { target ->
                        val alreadyOnSource = selectedRendition == null && target.isSource
                        val alreadyOnTarget = target.shortEdge == selectedRendition?.shortEdge
                        // Re-picking what is already playing must be a no-op, or
                        // the player re-buffers to arrive where it already was.
                        if (switching || alreadyOnSource || alreadyOnTarget) return@VideoControlsOverlay

                        // "Original" is this item's own payload, NOT the source
                        // rung's blobId (which names the hidden original's blob).
                        val targetBlob = if (target.isSource) item.blobId else target.blobId
                        if (targetBlob == null) {
                            // A null blobId means an unencrypted install, where
                            // the bytes live behind the file route. Offerable
                            // rungs are filtered on exactly this — so reaching
                            // here is a bug in the filter, not a user state.
                            android.util.Log.w(
                                "SecureVideoPage",
                                "rung ${target.shortEdge} has no blob to stream; ignoring"
                            )
                            return@VideoControlsOverlay
                        }
                        // Re-point, starting where the user was; ExoPlayer seeks
                        // as part of the new item, so nothing restarts.
                        val position = activePlayer.currentPosition
                        val playing = activePlayer.isPlaying
                        switching = true
                        selectedRendition = target.takeIf { !it.isSource }
                        activePlayer.setMediaItem(
                            MediaItem.fromUri(MediaBlobDataSource.uriFor(targetBlob)),
                            position,
                        )
                        activePlayer.prepare()
                        activePlayer.playWhenReady = playing
                    }
                )
            }
        }
    }
}

/**
 * Plays the motion-photo trailer embedded inside a decrypted JPEG, muted and
 * looping, on top of the still. The MP4 is extracted client-side (the secure
 * clone has no separate motion-video blob) and wiped on dispose. Renders
 * nothing extra if no embedded video is found — the still already shows.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun SecureMotionOverlay(
    jpegBytes: ByteArray,
    blobKey: String,
) {
    val context = LocalContext.current
    var videoFile by remember(blobKey) { mutableStateOf<File?>(null) }
    var available by remember(blobKey) { mutableStateOf(true) }
    var playing by remember(blobKey) { mutableStateOf(true) }

    LaunchedEffect(blobKey) {
        val file = withContext(Dispatchers.IO) {
            val mp4 = extractEmbeddedMp4(jpegBytes) ?: return@withContext null
            File.createTempFile("secure_motion_", ".mp4", context.cacheDir).apply { writeBytes(mp4) }
        }
        if (file == null) available = false else videoFile = file
    }
    DisposableEffect(videoFile) {
        val f = videoFile
        onDispose { f?.delete() }
    }

    if (!available) return  // no embedded video — the still already shows

    val player = remember(videoFile) {
        videoFile?.let { f ->
            ExoPlayer.Builder(context).build().apply {
                setMediaItem(MediaItem.fromUri(Uri.fromFile(f)))
                repeatMode = Player.REPEAT_MODE_ALL
                volume = 0f
                prepare()
                playWhenReady = true
            }
        }
    }
    DisposableEffect(player) { onDispose { player?.release() } }
    // Q10: the muted loop stops while hidden and picks up again on return.
    PauseWhenHidden(player, resumeOnReturn = true)
    LaunchedEffect(playing, player) { player?.playWhenReady = playing }

    Box(modifier = Modifier.fillMaxSize()) {
        if (player != null && playing) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx -> PlayerView(ctx).apply { useController = false; this.player = player } }
            )
        }
        // LIVE toggle pill (mirrors the main viewer's MotionPhotoOverlay).
        // navigationBarsPadding keeps it clear of transient bars now that the
        // secure viewer runs immersive (todo1 issue 1).
        Box(
            modifier = Modifier.fillMaxSize().navigationBarsPadding(),
            contentAlignment = Alignment.BottomCenter
        ) {
            Surface(
                modifier = Modifier
                    .padding(bottom = 80.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .clickable { playing = !playing },
                color = if (playing) Color.White else Color.Black.copy(alpha = 0.6f),
                shape = androidx.compose.foundation.shape.CircleShape
            ) {
                Text(
                    text = if (playing) "LIVE ●" else "LIVE ○",
                    color = if (playing) Color.Black else Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                )
            }
        }
    }
}

/**
 * Find an embedded MP4 trailer in a motion-photo JPEG by scanning for the
 * `ftyp` box signature (the ISO base-media marker). The MP4 begins 4 bytes
 * before `ftyp` (the box-size prefix). Mirrors the server's ftyp confirmation
 * in `extract_motion_video`. Returns null if no plausible trailer is found.
 */
private fun extractEmbeddedMp4(data: ByteArray): ByteArray? {
    var i = 4
    val end = data.size - 4
    while (i <= end) {
        if (data[i] == 'f'.code.toByte() && data[i + 1] == 't'.code.toByte() &&
            data[i + 2] == 'y'.code.toByte() && data[i + 3] == 'p'.code.toByte()
        ) {
            val start = i - 4
            // Require a real trailer to skip a stray 'ftyp' inside the JPEG data.
            if (start > 0 && data.size - start > 4096) {
                return data.copyOfRange(start, data.size)
            }
        }
        i++
    }
    return null
}
