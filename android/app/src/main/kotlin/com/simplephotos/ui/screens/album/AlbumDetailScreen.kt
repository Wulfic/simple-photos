/**
 * Composable screen displaying the contents of a single album with photo grid,
 * selection management, and album editing capabilities.
 */
package com.simplephotos.ui.screens.album

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import com.simplephotos.ui.components.JustifiedGrid
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import com.simplephotos.ui.components.AlbumPickerDialog
import com.simplephotos.ui.components.AlbumSortMenu
import com.simplephotos.ui.components.CloudBackupBadge
import com.simplephotos.ui.components.FastScroller
import com.simplephotos.ui.components.asFastScrollTarget
import com.simplephotos.ui.components.fastScrollLabel
import com.simplephotos.ui.components.TileSelectionCircle
import com.simplephotos.ui.components.rememberThumbnailRequest
import com.simplephotos.ui.navigation.DetailNavBar
import com.simplephotos.ui.screens.viewer.SlideshowPlan
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.local.entities.SyncStatus
import java.io.File
import com.simplephotos.R
import androidx.compose.ui.res.painterResource

// ── Screen ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun AlbumDetailScreen(
    onBack: () -> Unit,
    onPhotoClick: (String) -> Unit = {},
    /** ⋮ → Slideshow (Q4): open the viewer on [startPhotoId] in slideshow mode. */
    onSlideshow: (startPhotoId: String) -> Unit = {},
    viewModel: AlbumDetailViewModel = hiltViewModel()
) {
    val context = LocalContext.current

    Scaffold(
        topBar = {
          Column {
            // Persistent main navbar across the albums section (#35).
            DetailNavBar()
            if (viewModel.isSelectionMode) {
                // ── Selection mode top bar ─────────────────────────
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shadowElevation = 2.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            // AppHeader (DetailNavBar) above already consumed the
                            // status-bar inset, so no statusBarsPadding here (#35).
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        // weight(1f) so a large count truncates instead of shoving
                        // the Remove button off-screen (#36).
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = { viewModel.clearSelection() }, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Default.Close, contentDescription = "Cancel", modifier = Modifier.size(20.dp))
                            }
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "${viewModel.selectedIds.size} selected",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Spacer(Modifier.width(8.dp))
                            TextButton(
                                onClick = { viewModel.selectAll() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text("Select All", fontSize = 12.sp, maxLines = 1)
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        // Z1: the header offered a Remove and nothing else — no
                        // way to file the selection into another album, which is
                        // the divergence the report names from the regular side.
                        // Hidden for smart albums, which have no manifest to add
                        // to (and no other album to add *from*).
                        if (!viewModel.isSmartAlbum) {
                            OutlinedButton(
                                onClick = { viewModel.showAddToAlbum = true },
                                enabled = viewModel.selectedIds.isNotEmpty(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Add to album", fontSize = 12.sp, maxLines = 1)
                            }
                            Spacer(Modifier.width(8.dp))
                        }
                        Button(
                            // Confirms now (Z1). It also un-files rather than
                            // deletes, which is what the dialog body says — the
                            // trash icon alone would make it look destructive.
                            onClick = { viewModel.showRemoveConfirm = true },
                            enabled = viewModel.selectedIds.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "Remove from album",
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Remove", fontSize = 12.sp)
                        }
                    }
                }
            } else {
                TopAppBar(
                    title = {
                        Text(
                            if (viewModel.isSmartAlbum) viewModel.smartAlbumLabel
                            else (viewModel.album?.name ?: "Album")
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                painter = painterResource(R.drawable.ic_back_arrow),
                                contentDescription = "Back",
                                // 24dp = standard Material action-icon glyph. Was
                                // 12dp, which rendered a tiny, hard-to-hit icon.
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    },
                    // Add-items `+` and the shared ⋮ (Q4): Slideshow on every
                    // album; Rename · Set cover · Delete on the user's own (#35).
                    actions = {
                        // Sort control (#52) — shown for every album kind; shared
                        // with secure albums (N9).
                        AlbumSortMenu(viewModel.displaySort) { viewModel.selectSortField(it) }
                        if (!viewModel.isSmartAlbum) {
                            IconButton(onClick = { viewModel.openAddPanel() }) {
                                Icon(
                                    Icons.Default.Add,
                                    contentDescription = "Add photos",
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }
                        AlbumOverflowMenu(
                            albumMenuItems(
                                if (viewModel.isSmartAlbum) AlbumMenuKind.SMART else AlbumMenuKind.USER,
                                slides = viewModel.photos.count { SlideshowPlan.isSlide(it.mediaType) },
                                items = viewModel.photos.size,
                            )
                        ) { item ->
                            when (item) {
                                AlbumMenuItem.SLIDESHOW ->
                                    viewModel.photos.firstOrNull()?.let { onSlideshow(it.localId) }
                                AlbumMenuItem.RENAME -> viewModel.showRenameDialog = true
                                AlbumMenuItem.SET_COVER -> {
                                    viewModel.clearSelection()
                                    viewModel.pickingCover = true
                                }
                                AlbumMenuItem.DELETE -> viewModel.showDeleteConfirm = true
                                // Only shared albums offer Leave (albumMenuItems).
                                AlbumMenuItem.LEAVE ->
                                    android.util.Log.e("AlbumDetailScreen", "Leave picked on a non-shared album ${viewModel.albumId}")
                            }
                        }
                    },
                    // AppHeader above already consumed the status-bar inset.
                    windowInsets = WindowInsets(0),
                )
            }
          } // end Column (navbar + album/selection bar)
        }
    ) { padding ->
        Box(modifier = Modifier.padding(padding).fillMaxSize()) {
            when {
                // Spinner only for a first, empty load: a reload after an add
                // or remove keeps the grid on screen, and its place (O8).
                viewModel.loading && viewModel.photos.isEmpty() -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
                viewModel.showAddPanel && !viewModel.isSmartAlbum -> {
                    // ── Add Photos Panel (full content area) ─────────────
                    Column(modifier = Modifier.fillMaxSize()) {
                        // Header bar at top of page
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shadowElevation = 1.dp
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                // weight(1f) so a large count truncates instead of shoving
                                // the Add button off-screen (#36).
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    IconButton(onClick = { viewModel.showAddPanel = false }, modifier = Modifier.size(32.dp)) {
                                        Icon(Icons.Default.Close, contentDescription = "Cancel", modifier = Modifier.size(20.dp))
                                    }
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        "${viewModel.selectedToAdd.size} selected",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    TextButton(
                                        onClick = { viewModel.selectAllAvailable() },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                    ) {
                                        Text("Select All", fontSize = 12.sp, maxLines = 1)
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                                Button(
                                    onClick = { viewModel.confirmAdd() },
                                    enabled = viewModel.selectedToAdd.isNotEmpty(),
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Add ${if (viewModel.selectedToAdd.isNotEmpty()) viewModel.selectedToAdd.size else ""}", fontSize = 13.sp)
                                }
                            }
                        }

                        // Photo grid
                        if (viewModel.allPhotos.isEmpty()) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    "All photos are already in this album.",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            val pickerGrid = rememberLazyGridState()
                            com.simplephotos.ui.components.AnchoredGridEffect(
                                state = pickerGrid,
                                anchor = viewModel.pickerAnchor,
                                keys = remember(viewModel.allPhotos) { viewModel.allPhotos.map { it.localId } },
                            )
                            Box(modifier = Modifier.fillMaxSize()) {
                                LazyVerticalGrid(
                                    columns = GridCells.Adaptive(100.dp),
                                    state = pickerGrid,
                                    contentPadding = PaddingValues(2.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    items(viewModel.allPhotos, key = { it.localId }) { photo ->
                                        val selected = photo.localId in viewModel.selectedToAdd
                                        AddPhotoTile(
                                            photo = photo,
                                            serverBaseUrl = viewModel.serverBaseUrl,
                                            isSelected = selected,
                                            onClick = { viewModel.toggleSelection(photo.localId) }
                                        )
                                    }
                                }
                                // N6: the picker lists the whole library.
                                FastScroller(
                                    target = remember(pickerGrid) { pickerGrid.asFastScrollTarget() },
                                    modifier = Modifier.matchParentSize(),
                                    labelFor = { i ->
                                        viewModel.allPhotos.getOrNull(i)
                                            ?.let { fastScrollLabel(null, it.takenAt, it.filename) }
                                    }
                                )
                            }
                        }
                    }
                }
                viewModel.photos.isEmpty() -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_folder),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                            modifier = Modifier.size(64.dp)
                        )
                        Spacer(Modifier.height(16.dp))
                        Text(
                            if (viewModel.isSmartAlbum) "No ${viewModel.smartAlbumLabel.lowercase()} found."
                            else "No photos in this album.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        if (!viewModel.isSmartAlbum) {
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = { viewModel.openAddPanel() }) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Add Photos")
                            }
                        }
                    }
                }
                else -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        // #35: the photo-count text and the separate Add-Photos
                        // header row are gone — adding is the header `+`.
                        if (viewModel.pickingCover) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text("Tap a photo to make it the album cover", fontSize = 13.sp)
                                    TextButton(onClick = { viewModel.pickingCover = false }) { Text("Cancel") }
                                }
                            }
                        }

                        // Justified grid matches the main gallery layout so
                        // albums look the same as the Photos page.
                        JustifiedGrid(
                            items = viewModel.photos,
                            getAspectRatio = { p ->
                                if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height
                                else 1f
                            },
                            getKey = { it.localId },
                            anchor = viewModel.gridAnchor,
                            targetRowHeight = com.simplephotos.ui.components.rememberGalleryRowHeight(),
                            gap = 2.dp,
                            scrollLabel = { p -> fastScrollLabel(viewModel.displaySort, p.takenAt, p.filename) },
                        ) { photo, widthDp, heightDp ->
                            AlbumPhotoTile(
                                photo = photo,
                                serverBaseUrl = viewModel.serverBaseUrl,
                                isSelectionMode = viewModel.isSelectionMode,
                                isSelected = photo.localId in viewModel.selectedIds,
                                onTap = {
                                    when {
                                        viewModel.pickingCover -> viewModel.setCover(photo)
                                        viewModel.isSelectionMode -> viewModel.toggleSelect(photo.localId)
                                        else -> onPhotoClick(photo.localId)
                                    }
                                },
                                onLongPress = { viewModel.enterSelectionMode(photo.localId) },
                                modifier = Modifier.size(widthDp, heightDp),
                            )
                        }
                    }
                }
            }

            viewModel.error?.let { err ->
                Snackbar(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
                ) {
                    Text(err)
                }
            }
        }
    }

    // Rename album dialog (#35)
    if (viewModel.showRenameDialog) {
        var name by remember(viewModel.album?.localId) {
            mutableStateOf(viewModel.album?.name ?: "")
        }
        AlertDialog(
            onDismissRequest = { viewModel.showRenameDialog = false },
            title = { Text("Rename Album") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text("Name") },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.renameAlbum(name) },
                    enabled = name.trim().isNotEmpty(),
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.showRenameDialog = false }) { Text("Cancel") }
            }
        )
    }

    // Remove-from-album confirmation (Z1). The wording is shared with the secure
    // side and with web via [AlbumRemoval] — the second sentence is the one that
    // earns the dialog, because "Remove" behind a trash icon reads as a delete
    // and this un-files the photo without deleting anything.
    if (viewModel.showRemoveConfirm && viewModel.selectedIds.isNotEmpty()) {
        val prompt = AlbumRemoval.albumRemovalPrompt(
            viewModel.selectedIds.size,
            if (viewModel.isSmartAlbum) viewModel.smartAlbumLabel else viewModel.album?.name,
        )
        AlertDialog(
            onDismissRequest = { viewModel.showRemoveConfirm = false },
            title = { Text(prompt.title) },
            text = { Text(prompt.body) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.showRemoveConfirm = false
                    viewModel.removeSelectedFromAlbum()
                }) { Text("Remove") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.showRemoveConfirm = false }) { Text("Cancel") }
            }
        )
    }

    // "+ Add to album" for the current selection (Z1). The photos stay in THIS
    // album — the picker merges into the target's manifest and touches no other.
    if (viewModel.showAddToAlbum && viewModel.selectedIds.isNotEmpty()) {
        LaunchedEffect(Unit) { viewModel.sharedAdd.loadTargets() }
        AlbumPickerDialog(
            albums = viewModel.addToAlbumTargets,
            subtitle = "${if (viewModel.selectedIds.size != 1) "They stay" else "It stays"} in " +
                "\"${viewModel.album?.name ?: "this album"}\" as well.",
            onDismiss = { viewModel.showAddToAlbum = false },
            onAlbumSelected = { viewModel.addSelectedToAlbum(it) },
            onCreateAlbum = { viewModel.createAlbumAndAddSelected(it) },
            sharedAlbums = viewModel.sharedAdd.targets,
            onSharedAlbumSelected = { album ->
                viewModel.showAddToAlbum = false
                viewModel.sharedAdd.add(album, viewModel.selectedIds.toSet()) { viewModel.clearSelection() }
            },
        )
    }
    com.simplephotos.ui.components.SharedAddNotice(viewModel.sharedAdd)

    // Delete album confirmation
    if (viewModel.showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { viewModel.showDeleteConfirm = false },
            title = { Text("Delete Album") },
            text = { Text("Are you sure you want to delete \"${viewModel.album?.name}\"? Photos will not be deleted.") },
            confirmButton = {
                TextButton(onClick = { viewModel.deleteAlbum(onBack) }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.showDeleteConfirm = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

// ── Add Photo Tile ──────────────────────────────────────────────────────────

@Composable
private fun AddPhotoTile(
    photo: PhotoEntity,
    serverBaseUrl: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val context = LocalContext.current

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
    ) {
        val isGif = photo.mediaType == "gif"
        // GIFs animate from whatever source can (G) — see GifTileSource.
        val imageModel: Any? = com.simplephotos.ui.components.rememberGridImageModel(
            mediaType = photo.mediaType,
            localPath = photo.localPath,
            thumbnailPath = photo.thumbnailPath,
            serverBlobId = photo.serverBlobId,
            fallback = when {
                photo.thumbnailPath != null -> File(photo.thumbnailPath)
                photo.localPath != null -> photo.localPath
                else -> null
            },
        )

        if (imageModel != null) {
            AsyncImage(
                model = rememberThumbnailRequest(data = imageModel, size = if (isGif) null else 256),
                contentDescription = photo.filename,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(photo.filename.take(3), style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        // Selection circle (top-right)
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(6.dp)
                .size(24.dp)
                .clip(CircleShape)
                .background(if (isSelected) Color(0xFF22C55E) else Color.White.copy(alpha = 0.8f))
                .border(
                    width = 2.dp,
                    color = if (isSelected) Color(0xFF22C55E) else Color.Gray.copy(alpha = 0.5f),
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            if (isSelected) {
                Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
            }
        }
    }
}

// ── Album Photo Tile ────────────────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumPhotoTile(
    photo: PhotoEntity,
    serverBaseUrl: String,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier.aspectRatio(1f),
) {
    val context = LocalContext.current

    Box(
        modifier = modifier
            .clip(MaterialTheme.shapes.small)
            .combinedClickable(
                onClick = onTap,
                onLongClick = onLongPress
            )
    ) {
        val isGif = photo.mediaType == "gif"
        // GIFs animate from whatever source can (G) — see GifTileSource.
        val imageModel: Any? = com.simplephotos.ui.components.rememberGridImageModel(
            mediaType = photo.mediaType,
            localPath = photo.localPath,
            thumbnailPath = photo.thumbnailPath,
            serverBlobId = photo.serverBlobId,
            fallback = when {
                photo.thumbnailPath != null -> File(photo.thumbnailPath)
                photo.localPath != null -> photo.localPath
                else -> null
            },
        )

        if (imageModel != null) {
            AsyncImage(
                model = rememberThumbnailRequest(data = imageModel, size = if (isGif) null else 256),
                contentDescription = photo.filename,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(photo.filename.take(4), style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        // Media type badge — moved to BottomStart so the cloud-backup badge
        // can own BottomEnd without overlapping.
        if (photo.mediaType == "video") {
            val durationStr = photo.durationSecs?.let { secs ->
                val m = (secs / 60).toInt()
                val s = (secs % 60).toInt()
                "%d:%02d".format(m, s)
            } ?: "\u25B6"
            Surface(
                modifier = Modifier.align(Alignment.BottomStart).padding(4.dp),
                color = Color.Black.copy(alpha = 0.6f),
                shape = MaterialTheme.shapes.extraSmall
            ) {
                Text(durationStr, color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
            }
        } else if (photo.mediaType == "gif") {
            Surface(
                modifier = Modifier.align(Alignment.BottomStart).padding(4.dp),
                color = Color.Black.copy(alpha = 0.6f),
                shape = MaterialTheme.shapes.extraSmall
            ) {
                Text("GIF", color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
            }
        }

        // Cloud-backup badge — backed up to server AND still on device.
        if (photo.syncStatus == SyncStatus.SYNCED && photo.localPath != null) {
            CloudBackupBadge()
        }

        // Selection circle (top-right) — only visible in selection mode
        if (isSelectionMode) {
            TileSelectionCircle(isSelected = isSelected)
        }
    }
}
