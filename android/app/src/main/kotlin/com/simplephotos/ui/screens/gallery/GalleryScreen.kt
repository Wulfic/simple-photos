/**
 * Main photo gallery screen — displays a responsive grid of photos/videos
 * with multi-select support, pull-to-refresh, upload from device, and
 * long-press to enter selection mode for batch delete/share/album operations.
 */
package com.simplephotos.ui.screens.gallery

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshContainer
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil.compose.AsyncImage
import com.simplephotos.data.album.PHOTO_FEED_ORDER
import com.simplephotos.ui.components.CloudBackupBadge
import com.simplephotos.ui.components.TileSelectionCircle
import com.simplephotos.ui.components.rememberGalleryRowHeight
import com.simplephotos.ui.components.rememberThumbnailRequest
import com.simplephotos.ui.components.canCompare
import com.simplephotos.ui.components.compareTargets
import com.simplephotos.ui.components.fastScrollLabel
import com.simplephotos.data.collapseBursts
import com.simplephotos.data.excludeSecure
import com.simplephotos.data.local.AppDatabase
import com.simplephotos.data.local.entities.AlbumEntity
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.local.entities.SyncStatus
import com.simplephotos.data.remote.ApiService
import com.simplephotos.data.repository.AlbumRepository
import com.simplephotos.data.repository.AuthRepository
import com.simplephotos.data.repository.PhotoRepository
import com.simplephotos.sync.DiagnosticLogger
import com.simplephotos.ui.components.ActiveTab
import com.simplephotos.ui.components.AlbumPickerDialog
import com.simplephotos.ui.components.AppHeader
import com.simplephotos.ui.components.ConversionBanner
import com.simplephotos.ui.components.EncryptionBanner
import com.simplephotos.ui.components.GeoBanner
import com.simplephotos.ui.components.AiBanner
import com.simplephotos.ui.components.HeaderNavigation
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_DIAGNOSTIC_LOGGING
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_USERNAME
import com.simplephotos.ui.navigation.Screen
import com.simplephotos.ui.navigation.rememberNewWindowLauncher
import com.simplephotos.ui.theme.ThemeState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import javax.inject.Inject
import com.simplephotos.R
import androidx.compose.ui.res.painterResource

// ── Screen ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun GalleryScreen(
    onPhotoClick: (String) -> Unit,
    onAlbumsClick: () -> Unit,
    onSearchClick: () -> Unit,
    onTrashClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onSecureGalleryClick: () -> Unit = {},
    onSharedAlbumsClick: () -> Unit = {},
    onDiagnosticsClick: () -> Unit = {},
    onLogout: () -> Unit,
    isAdmin: Boolean = false,
    viewModel: GalleryViewModel = hiltViewModel()
) {
    val photos by viewModel.photos.collectAsState(initial = emptyList())
    val albums by viewModel.albums.collectAsState(initial = emptyList())
    val context = LocalContext.current
    var showAlbumPicker by remember { mutableStateOf(false) }
    val isSystemDark = androidx.compose.foundation.isSystemInDarkTheme()

    // Split-screen (#21): a second *window* of the whole app. Shared launcher —
    // used here for the Compare flow (opens the paired photo in the new window)
    // and by every AppHeader's "New Window" menu item (todo1 issue 4).
    val openWindow = rememberNewWindowLauncher()

    // Filter out photos that live in a secure gallery (shared filter so the
    // album grids/counts hide the exact same set — see #16).
    val visiblePhotos = remember(photos, viewModel.secureBlobIds) {
        photos.excludeSecure(viewModel.secureBlobIds)
    }

    // Collapse burst stacks: keep only the first frame of each burstId (matches
    // web). The SHARED helper, not a fourth inline copy of it — the viewer's
    // pager resolves the gallery list through the same `excludeSecure →
    // collapseBursts` pair (AlbumPhotoResolver), and an inline re-implementation
    // here is how the two drift apart again (E3).
    val collapsedPhotos = remember(visiblePhotos) { visiblePhotos.collapseBursts() }

    // Burst frame counts per burstId (used by the badge stack indicator).
    val burstCounts = remember(visiblePhotos) {
        visiblePhotos.asSequence()
            .mapNotNull { it.burstId?.takeIf { id -> id.isNotEmpty() } }
            .groupingBy { it }
            .eachCount()
    }

    // Build day-grouped grid items
    val gridItems = remember(collapsedPhotos) { buildGridItems(groupPhotosByDay(collapsedPhotos)) }

    val pickMediaLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> -> viewModel.importFromUris(uris, context) }

    LaunchedEffect(Unit) { viewModel.syncFromServer(); viewModel.startBackups(context) }
    LaunchedEffect(Unit) { viewModel.sendDiagnosticReport(context) }

    Scaffold(
        topBar = {
            if (viewModel.isSelectionMode) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shadowElevation = 2.dp
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { viewModel.clearSelection() }, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Default.Close, contentDescription = "Cancel", modifier = Modifier.size(20.dp))
                            }
                            Spacer(Modifier.width(4.dp))
                            Text(
                                "${viewModel.selectedIds.size} selected",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(Modifier.width(8.dp))
                            TextButton(
                                onClick = { viewModel.selectAll(visiblePhotos) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text("Select All", fontSize = 12.sp)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            // Compare — only when exactly two photos are selected (#21).
                            // Opens the pair as two windows: this one shows the
                            // first photo, a second window shows the other. Each is
                            // the real viewer, so both panes keep swiping, editing
                            // and the info panel.
                            if (canCompare(viewModel.selectedIds.size)) {
                                OutlinedButton(
                                    onClick = {
                                        compareTargets(viewModel.selectedIds)?.let { (a, b) ->
                                            openWindow(Screen.PhotoViewer.createRoute(b))
                                            viewModel.clearSelection()
                                            onPhotoClick(a)
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Text("Compare", fontSize = 12.sp)
                                }
                            }
                            OutlinedButton(
                                onClick = { showAlbumPicker = true },
                                enabled = viewModel.selectedIds.isNotEmpty(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Icon(painter = painterResource(R.drawable.ic_folder), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Album", fontSize = 12.sp)
                            }
                            // Icon-only so the label can't wrap to a second line when
                            // the "N selected" count grows and squeezes this row (#23).
                            Button(
                                onClick = { viewModel.deleteSelectedPhotos(visiblePhotos) },
                                enabled = viewModel.selectedIds.isNotEmpty(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_trashcan),
                                    contentDescription = "Delete",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            } else {
                AppHeader(
                    activeTab = ActiveTab.GALLERY,
                    username = viewModel.username,
                    navigation = HeaderNavigation(
                        onGalleryClick = { /* already on gallery */ },
                        onAlbumsClick = onAlbumsClick,
                        onSearchClick = onSearchClick,
                        onTrashClick = onTrashClick,
                        onSettingsClick = onSettingsClick,
                        onSecureGalleryClick = onSecureGalleryClick,
                        onSharedAlbumsClick = onSharedAlbumsClick,
                        onDiagnosticsClick = onDiagnosticsClick,
                        onLogout = { viewModel.logout(onLogout) },
                        onToggleTheme = { ThemeState.toggle(viewModel.dataStore, ThemeState.isDark(isSystemDark)) },
                        isAdmin = isAdmin
                    ),
                    isSyncing = viewModel.isSyncing,
                    syncLabel = if (viewModel.isSyncing) "Syncing" else null
                )
            }
        },
        floatingActionButton = {
            if (!viewModel.isSelectionMode) {
                FloatingActionButton(
                    onClick = { pickMediaLauncher.launch(arrayOf("image/*", "video/*", "audio/*")) },
                    containerColor = MaterialTheme.colorScheme.primary
                ) {
                    if (viewModel.isImporting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp), strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    } else {
                        Icon(Icons.Default.Add, contentDescription = "Add photos", tint = MaterialTheme.colorScheme.onPrimary)
                    }
                }
            }
        }
    ) { padding ->
        val pullToRefreshState = rememberPullToRefreshState()
        if (pullToRefreshState.isRefreshing) {
            LaunchedEffect(true) {
                viewModel.syncFromServer()
                // Wait for sync to actually complete before ending the refresh indicator
                snapshotFlow { viewModel.isSyncing }
                    .filter { !it }
                    .first()
                pullToRefreshState.endRefresh()
            }
        }
        Box(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .nestedScroll(pullToRefreshState.nestedScrollConnection)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                viewModel.lastSyncResult?.let { msg ->
                    Text(msg, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
                }
                viewModel.error?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
                }

                if (visiblePhotos.isEmpty() && !viewModel.isSyncing && viewModel.gridReady) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("No photos yet", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(8.dp))
                            Text("Tap + to add photos or grant permissions for auto-backup", textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 32.dp))
                        }
                    }
                } else if (!viewModel.gridReady || (visiblePhotos.isEmpty() && viewModel.isSyncing)) {
                    // Show loading until the first server sync completes AND the
                    // secure filter is known (B5).
                    // The first half prevents flashing stale photos from a previous
                    // user session; the second prevents drawing THIS user's secured
                    // photos, which is what an un-answered filter used to do —
                    // `secureBlobIds` starts empty and `excludeSecure` short-circuits
                    // on empty, so "not fetched yet" rendered as "nothing is hidden".
                    // The repository persists the last known set, so this gate is
                    // cleared from disk on a cold start rather than waiting on the
                    // network — offline browsing (#3/#8) still works.
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            Spacer(Modifier.height(16.dp))
                            Text("Syncing from server...")
                        }
                    }
                } else {
                    // Day-grouped justified photo grid — aspect-ratio-preserving layout.
                    // Uses the shared REACTIVE row-height helper (TODO #14) so a
                    // Settings → Thumbnail Size change is reflected immediately,
                    // instead of the ViewModel's one-time-loaded `thumbnailSize`
                    // (which only updated on ViewModel recreation).
                    val targetRowHeight = rememberGalleryRowHeight()

                    // Build a map: photo localId → header info for the first photo in each day
                    val headerMap = remember(gridItems) {
                        val map = mutableMapOf<String, GalleryGridItem.Header>()
                        var lastHeader: GalleryGridItem.Header? = null
                        var isFirstInGroup = false
                        for (item in gridItems) {
                            when (item) {
                                is GalleryGridItem.Header -> {
                                    lastHeader = item
                                    isFirstInGroup = true
                                }
                                is GalleryGridItem.Photo -> {
                                    if (isFirstInGroup && lastHeader != null) {
                                        map[item.photo.localId] = lastHeader!!
                                        isFirstInGroup = false
                                    }
                                }
                            }
                        }
                        map
                    }

                    // Flat photo list for the grid — MUST use the burst-collapsed
                    // list (one tile per burstId) so burst stacks render as a single
                    // tile with a "BURST N" badge instead of N separate tiles.
                    val photoItems = remember(collapsedPhotos) {
                        collapsedPhotos
                            .sortedWith(PHOTO_FEED_ORDER)
                    }

                    // Compute which photo indices start a new day group
                    val dayBreakIndices = remember(photoItems, headerMap) {
                        val breaks = mutableSetOf<Int>()
                        for ((idx, photo) in photoItems.withIndex()) {
                            if (photo.localId in headerMap) breaks.add(idx)
                        }
                        breaks
                    }

                    com.simplephotos.ui.components.JustifiedGrid(
                        items = photoItems,
                        // Crop-effective aspect so cropped tiles are laid out at the
                        // shape they actually display (port of web getEffectiveAspectRatio).
                        // The grid clamps to [0.3, 4] internally.
                        getAspectRatio = { p -> effectiveAspectRatio(p) },
                        getKey = { it.localId },
                        anchor = viewModel.gridAnchor,
                        targetRowHeight = targetRowHeight,
                        gap = 2.dp,
                        breakBefore = dayBreakIndices,
                        scrollLabel = { p -> fastScrollLabel(null, p.takenAt, p.filename) },
                        // Stop the thumb above the + FAB (56dp + its 16dp margin).
                        scrollbarBottomInset = if (viewModel.isSelectionMode) 0.dp else 80.dp,
                        headerBefore = { itemIndex ->
                            val photo = photoItems[itemIndex]
                            val header = headerMap[photo.localId]
                            if (header != null) {
                                DayHeader(
                                    dateLabel = header.dateLabel,
                                    shortLabel = header.shortLabel,
                                    allSelected = header.photoIds.all { it in viewModel.selectedIds },
                                    onSelectDay = { viewModel.selectDay(header.photoIds) }
                                )
                            }
                        }
                    ) { item, widthDp, heightDp ->
                        MediaTile(
                            photo = item,
                            serverBaseUrl = viewModel.serverBaseUrl,
                            isSelectionMode = viewModel.isSelectionMode,
                            isSelected = item.localId in viewModel.selectedIds,
                            burstCount = item.burstId?.let { burstCounts[it] } ?: 0,
                            onTap = {
                                if (viewModel.isSelectionMode) viewModel.toggleSelect(item.localId)
                                else onPhotoClick(item.localId)
                            },
                            onLongPress = { viewModel.enterSelectionMode(item.localId) },
                            widthDp = widthDp,
                            heightDp = heightDp
                        )
                    }
                }
            }
            PullToRefreshContainer(state = pullToRefreshState, modifier = Modifier.align(Alignment.TopCenter))

            // Floating progress banners — overlay at bottom, above FAB
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = 16.dp, end = 16.dp, bottom = 80.dp)
                    .zIndex(50f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Ordering mirrors the web stack (top → bottom: geo, ai,
                // conversion, encryption) so the most important banner sits
                // lowest, nearest the FAB (TODO #5).
                GeoBanner(api = viewModel.apiService)
                AiBanner(api = viewModel.apiService)
                ConversionBanner(api = viewModel.apiService)
                EncryptionBanner(
                    api = viewModel.apiService,
                    reportLocalPending = { viewModel.countPendingUploads() },
                )
            }
        }
    }

    // ── Album Picker Dialog ─────────────────────────────────────────────────
    if (showAlbumPicker) {
        LaunchedEffect(Unit) { viewModel.sharedAdd.loadTargets() }
        AlbumPickerDialog(
            albums = albums,
            onDismiss = { showAlbumPicker = false },
            onAlbumSelected = { albumId ->
                viewModel.addSelectedToAlbum(albumId)
                showAlbumPicker = false
            },
            onCreateAlbum = { name ->
                viewModel.createAlbumAndAddSelected(name)
                showAlbumPicker = false
            },
            sharedAlbums = viewModel.sharedAdd.targets,
            onSharedAlbumSelected = { album ->
                viewModel.sharedAdd.add(album, viewModel.selectedIds.toSet()) { viewModel.clearSelection() }
                showAlbumPicker = false
            },
        )
    }
    com.simplephotos.ui.components.SharedAddNotice(viewModel.sharedAdd)
}

// ── Day Header ──────────────────────────────────────────────────────────────

/**
 * Day header with a select-all-for-day circle (Q2, port of the web Gallery's
 * day circle). The circle is always shown — one tap selects every item of the
 * day and enters selection mode; tapping a fully-selected day deselects it
 * (both via [onSelectDay] → `SelectionState.toggleGroup`).
 */
@Composable
internal fun DayHeader(
    dateLabel: String,
    shortLabel: String,
    allSelected: Boolean,
    onSelectDay: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            dateLabel,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        // Name the day so a screen reader (and the test) knows which day the
        // circle selects mid-scroll — same labels as the web aria-label.
        val description = if (allSelected) "Deselect all on $shortLabel" else "Select all on $shortLabel"
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .toggleable(
                    value = allSelected,
                    role = Role.Checkbox,
                    onValueChange = { onSelectDay() }
                )
                .semantics { contentDescription = description },
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(if (allSelected) DaySelectGreen else Color.Transparent)
                    .border(
                        width = 2.dp,
                        color = if (allSelected) DaySelectGreen
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        shape = CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (allSelected) {
                    Icon(
                        Icons.Default.Check,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
        }
    }
}

/** Same green as the tile selection circle / web accent. */
private val DaySelectGreen = Color(0xFF22C55E)

/**
 * Visual (width/height) aspect ratio of a photo, accounting for a saved crop and
 * rotation in cropMetadata. 90°/270° rotations swap the raw dims first, then the
 * crop fractions scale them. Used to lay each tile out at the shape it actually
 * displays. Port of web getEffectiveAspectRatio. Returns 1 when dims unknown.
 */
private fun effectiveAspectRatio(photo: PhotoEntity): Float {
    if (photo.width <= 0 || photo.height <= 0) return 1f
    var w = photo.width.toFloat()
    var h = photo.height.toFloat()
    val crop = photo.cropMetadata ?: return w / h
    try {
        val c = org.json.JSONObject(crop)
        val cropW = c.optDouble("width", 1.0).toFloat().let { if (it <= 0f) 1f else it }
        val cropH = c.optDouble("height", 1.0).toFloat().let { if (it <= 0f) 1f else it }
        val rot = ((c.optInt("rotate", 0) % 360) + 360) % 360
        if (rot % 180 != 0) { val t = w; w = h; h = t }
        w *= cropW
        h *= cropH
    } catch (_: Exception) { /* malformed JSON — ignore, fall back to raw dims */ }
    return if (h > 0f) w / h else 1f
}

// ── Media Tile ──────────────────────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaTile(
    photo: PhotoEntity,
    serverBaseUrl: String,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    burstCount: Int = 0,
    widthDp: Dp = 100.dp,
    heightDp: Dp = 100.dp
) {
    Box(
        modifier = Modifier
            .size(widthDp, heightDp)
            .clip(MaterialTheme.shapes.small)
            .combinedClickable(
                onClick = onTap,
                onLongClick = onLongPress
            )
    ) {
        val isGif = photo.mediaType == "gif"
        // GIFs animate from whatever source can (G): the local original, an
        // animated thumbnail, or — for a phone upload whose thumbnail is a still
        // JPEG — the full GIF, cached once on disk. See GifTileSource.
        val imageModel: Any? = com.simplephotos.ui.components.rememberGridImageModel(
            mediaType = photo.mediaType,
            localPath = photo.localPath,
            thumbnailPath = photo.thumbnailPath,
            serverBlobId = photo.serverBlobId,
            fallback = when {
                photo.thumbnailPath != null -> File(photo.thumbnailPath)
                photo.localPath != null -> Uri.parse(photo.localPath)
                else -> null
            },
        )

        if (imageModel != null) {
            val density = LocalDensity.current
            // Parse cropMetadata for thumbnail transforms (crop rect + rotation + brightness)
            val cropMeta = remember(photo.cropMetadata) {
                photo.cropMetadata?.let {
                    try { org.json.JSONObject(it) } catch (_: Exception) { null }
                }
            }
            val rot = ((cropMeta?.optInt("rotate", 0) ?: 0) % 360 + 360) % 360
            val brightness = (cropMeta?.optDouble("brightness", 0.0) ?: 0.0).toFloat()
            val cw = (cropMeta?.optDouble("width", 1.0) ?: 1.0).toFloat().let { if (it <= 0f) 1f else it }
            val ch = (cropMeta?.optDouble("height", 1.0) ?: 1.0).toFloat().let { if (it <= 0f) 1f else it }
            val x0 = (cropMeta?.optDouble("x", 0.0) ?: 0.0).toFloat()
            val y0 = (cropMeta?.optDouble("y", 0.0) ?: 0.0).toFloat()
            val cropped = cw < 0.999f || ch < 0.999f

            val brightnessFilter = if (brightness != 0f) {
                val b = 1f + brightness / 100f
                ColorFilter.colorMatrix(ColorMatrix().apply { setToScale(b, b, b, 1f) })
            } else null

            // A metadata crop is rendered by drawing the *whole* image oversized so
            // its crop sub-rect exactly fills the tile, then offsetting/rotating so
            // that sub-rect lands at the tile origin. The root Box's clip discards
            // the overflow. Port of web computeCropCoverTransform / getCropFillStyle —
            // rot==0 is just the non-swapped case of the same formula. FillBounds is
            // exact because the tile is laid out at the crop-effective aspect.
            val thumbModifier: Modifier
            val thumbScale: ContentScale
            when {
                cropped && rot == 0 -> {
                    // Fill the tile with only the crop sub-rect. The image is laid
                    // out at the tile size (FillBounds) and a draw-time graphicsLayer
                    // scales it up about the top-left (1/cw, 1/ch) then translates so
                    // the crop origin lands at (0,0). Same proven technique as the
                    // viewer cropFit — no layout overflow (requiredSize+offset does
                    // not overflow-and-clip reliably inside a fixed-size Box).
                    thumbModifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            transformOrigin = TransformOrigin(0f, 0f)
                            scaleX = 1f / cw
                            scaleY = 1f / ch
                            translationX = -(x0 / cw) * size.width
                            translationY = -(y0 / ch) * size.height
                        }
                    thumbScale = ContentScale.FillBounds
                }
                cropped -> {
                    // Rotated crop (90/180/270): scale the crop rect to fill the tile
                    // about the top-left, then rotate about the tile centre.
                    val swapped = rot == 90 || rot == 270
                    thumbModifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            rotationZ = rot.toFloat()
                            // After rotation the long axis maps to the other tile
                            // dimension; scale so the crop rect covers the tile.
                            transformOrigin = TransformOrigin(0.5f, 0.5f)
                            scaleX = if (swapped) 1f / ch else 1f / cw
                            scaleY = if (swapped) 1f / cw else 1f / ch
                        }
                    thumbScale = ContentScale.FillBounds
                }
                else -> {
                    // Uncropped (incl. full-frame rotation): cover-fit the tile.
                    thumbModifier = if (rot != 0) {
                        Modifier.fillMaxSize().graphicsLayer { rotationZ = rot.toFloat() }
                    } else {
                        Modifier.fillMaxSize()
                    }
                    thumbScale = ContentScale.Crop
                }
            }

            // Decode-size cap (option 7 — scroll perf). Decode each thumbnail at
            // roughly its on-screen pixel size instead of a fixed 512: small tiles
            // in dense rows over-decoded (≈2× wasted CPU + bitmap memory), which
            // starved the UI thread and caused dropped frames on fast scroll over a
            // large library. Cropped tiles draw a zoomed sub-rect, so they need
            // proportionally more source resolution to stay sharp.
            val decodePx = remember(widthDp, heightDp, cropped, cw, ch, density) {
                val tilePx = with(density) { maxOf(widthDp, heightDp).toPx() }
                val cropZoom = if (cropped) (1f / minOf(cw, ch)).coerceAtMost(3f) else 1f
                (tilePx * cropZoom).toInt().coerceIn(256, 720)
            }

            AsyncImage(
                // GIFs: no size cap — Coil's GifDecoder needs the full data to
                // produce an animated Drawable. crossfade=false on the grid: the
                // per-tile fade-in triggered a recomposition cascade during scroll
                // (GPU was idle at ~2ms while frames still missed vsync).
                model = rememberThumbnailRequest(
                    data = imageModel,
                    size = if (isGif) null else decodePx,
                    crossfade = false,
                ),
                contentDescription = photo.filename,
                contentScale = thumbScale,
                modifier = thumbModifier,
                colorFilter = brightnessFilter
            )
            // Filename overlay — only shown for audio files (images/videos rely on visual thumbnail)
            if (photo.mediaType == "audio") {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.6f))
                            )
                        )
                        .padding(start = 4.dp, end = 4.dp, top = 12.dp, bottom = 2.dp)
                ) {
                    Text(
                        text = photo.filename,
                        color = Color.White,
                        fontSize = 8.sp,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
        } else {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceVariant) {
                Box(contentAlignment = Alignment.Center) {
                    Text(photo.filename.take(8), style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center, modifier = Modifier.padding(4.dp))
                }
            }
        }

        // Media type badges (moved to BottomStart so the cloud-backup badge can
        // own BottomEnd without overlapping).
        if (photo.mediaType == "video") {
            Surface(modifier = Modifier.align(Alignment.BottomStart).padding(4.dp), shape = MaterialTheme.shapes.extraSmall, color = Color.Black.copy(alpha = 0.6f)) {
                Text(
                    text = if (photo.durationSecs != null) { val m = (photo.durationSecs / 60).toInt(); val s = (photo.durationSecs % 60).toInt(); "\u25B6 $m:${s.toString().padStart(2, '0')}" } else "\u25B6",
                    color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                )
            }
        } else if (photo.mediaType == "gif") {
            Surface(modifier = Modifier.align(Alignment.BottomStart).padding(4.dp), shape = MaterialTheme.shapes.extraSmall, color = Color.Black.copy(alpha = 0.6f)) {
                Text("GIF", color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
            }
        } else if (photo.mediaType == "audio") {
            Surface(modifier = Modifier.align(Alignment.BottomStart).padding(4.dp), shape = MaterialTheme.shapes.extraSmall, color = Color.Black.copy(alpha = 0.6f)) {
                Text(
                    text = if (photo.durationSecs != null) { val m = (photo.durationSecs / 60).toInt(); val s = (photo.durationSecs % 60).toInt(); "\u266B $m:${s.toString().padStart(2, '0')}" } else "\u266B",
                    color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                )
            }
        }

        // Cloud-backup badge — shown at bottom-right when the photo has been
        // backed up to the server AND still exists on the device. Gives the
        // user an at-a-glance signal that the original is safely synced and
        // could be freed up locally if needed.
        if (photo.syncStatus == SyncStatus.SYNCED && photo.localPath != null) {
            CloudBackupBadge()
        }

        // Sync status indicator (only when not in selection mode)
        if (photo.syncStatus != SyncStatus.SYNCED && !isSelectionMode) {
            Surface(
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                shape = MaterialTheme.shapes.extraSmall,
                color = when (photo.syncStatus) {
                    SyncStatus.UPLOADING -> Color.Blue.copy(alpha = 0.7f)
                    SyncStatus.FAILED -> Color.Red.copy(alpha = 0.7f)
                    else -> Color.Gray.copy(alpha = 0.7f)
                }
            ) {
                Text(
                    text = when (photo.syncStatus) { SyncStatus.UPLOADING -> "\u2191"; SyncStatus.FAILED -> "!"; else -> "\u2026" },
                    color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                )
            }
        }

        // Photo subtype badges (top-left): panorama / 360 / burst / motion
        run {
            val sub = photo.photoSubtype
            val burstBadge = photo.burstId != null || sub == "burst"
            val motionBadge = photo.motionVideoBlobId != null || sub == "motion"
            val panoBadge = sub == "panorama" || sub == "equirectangular"
            val label = when {
                panoBadge && sub == "equirectangular" -> "360°"
                panoBadge -> "PANO"
                motionBadge -> "LIVE"
                burstBadge -> if (burstCount > 1) "BURST $burstCount" else "BURST"
                else -> null
            }
            if (label != null) {
                Surface(
                    modifier = Modifier.align(Alignment.TopStart).padding(4.dp),
                    shape = MaterialTheme.shapes.extraSmall,
                    color = Color.Black.copy(alpha = 0.6f)
                ) {
                    Text(
                        text = label,
                        color = Color.White,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
            }
        }

        // Selection circle (top-right) — sized to match web (~20% smaller than original)
        if (isSelectionMode) {
            TileSelectionCircle(isSelected = isSelected, padding = 5.dp, size = 19.dp, checkSize = 13.dp)
        }
    }
}
