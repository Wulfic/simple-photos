package com.simplephotos.ui.screens.securegallery

import com.simplephotos.ui.navigation.Screen
import androidx.activity.compose.BackHandler
import android.graphics.BitmapFactory
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.simplephotos.data.collapseBursts
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.remote.dto.SecureGalleryItem
import com.simplephotos.ui.screens.album.AlbumMenuItem
import com.simplephotos.ui.screens.album.AlbumMenuKind
import com.simplephotos.ui.screens.album.AlbumOverflowMenu
import com.simplephotos.ui.screens.album.AlbumRemoval
import com.simplephotos.ui.screens.album.albumMenuItems
import com.simplephotos.ui.screens.viewer.SlideshowPlan
import com.simplephotos.ui.screens.album.SecureRemovalVerdict
import com.simplephotos.ui.theme.Violet
import com.simplephotos.ui.components.AlbumSortMenu
import com.simplephotos.ui.components.fastScrollLabel

// ─────────────────────────────────────────────────────────────────────────────
// Gallery Detail View
// ─────────────────────────────────────────────────────────────────────────────

/** Top-level source tabs in the "Add Photos" picker (mirrors the web flow). */
private enum class PickerTab { All, Recents, Albums }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun GalleryDetailView(
    title: String,
    items: List<SecureGalleryItem>,
    itemsLoading: Boolean,
    error: String?,
    onBack: () -> Unit,
    onAddPhotos: (List<String>) -> Unit,
    viewModel: SecureGalleryViewModel,
) {
    // L1: what this view offers depends on what it is — the Secure Gallery
    // (Import from the regular gallery), a smart filter over it (nothing to
    // add into), or a custom album (filled FROM the Secure Gallery, deletable).
    val viewKind = viewModel.viewKind ?: SecureViewKind.ALBUM
    val libraryId = viewModel.libraryGallery?.id
    var showAddPhotos by remember { mutableStateOf(false) }
    var selectedBlobIds by remember { mutableStateOf(emptySet<String>()) }
    // Internal viewer state — show secure items only, not the main gallery
    var viewerIndex by remember { mutableStateOf<Int?>(null) }
    // Q4: the viewer was opened by ⋮ → Slideshow.
    var viewerSlideshow by remember { mutableStateOf(false) }
    // Q4: ⋮ → Set cover — the next tile tap picks the album's cover.
    var pickingCover by remember { mutableStateOf(false) }
    var showRename by remember { mutableStateOf(false) }

    // An album's "Add photos" picker (L1): Secure Gallery photos not yet in it.
    // Replaced the #31 move picker — a photo is added to albums, never moved.
    var showMovePicker by remember { mutableStateOf(false) }
    var moveSelectedIds by remember { mutableStateOf(emptySet<String>()) }
    val addableFromLibrary = viewModel.addableFromLibrary
    // Album menu → Delete album, confirmed with a count (no per-tile trash icon).
    var confirmDeleteAlbum by remember { mutableStateOf(false) }

    // ── Add-photos picker source state ──────────────────────────────────────
    var pickerTab by remember { mutableStateOf(PickerTab.All) }
    // When the Albums tab has an album open, this is its id (else browse list).
    var browsingAlbumId by remember { mutableStateOf<String?>(null) }

    // ── Grid multi-select (for deleting) state ──────────────────────────────
    var selectionMode by remember { mutableStateOf(false) }
    var selectedItemIds by remember { mutableStateOf(emptySet<String>()) }
    // Items the user has ASKED to remove, awaiting the confirmation below (Z1e).
    // Held as state rather than removed inline because the question is now
    // conditional: what removal does depends on how many OTHER secure albums
    // hold each photo, and one of the three answers is "we don't know, so don't
    // ask". Also fed by the viewer, so a removal requested from the pager can be
    // declined without losing the page.
    var pendingRemoval by remember { mutableStateOf<List<SecureGalleryItem>?>(null) }
    // Push (#43, an ADD since Z1): pick another secure album for these item ids —
    // the grid selection, or the viewer's ⋮ "Add to album" (V2). Null = closed.
    var addTargetItemIds by remember { mutableStateOf<List<String>?>(null) }
    // Exiting selection mode whenever the album's items change keeps the bar
    // honest (e.g. after a delete the selection is gone).
    fun exitSelection() { selectionMode = false; selectedItemIds = emptySet() }

    // Q1: system Back peels one layer; only the last closes the album (to the
    // Secure Gallery list). Without this the route popped → regular gallery.
    // Registered before the viewer's early return; the viewer has its own.
    BackHandler(enabled = viewerIndex == null) {
        // Q4: a pending "tap a photo for the cover" is the top layer.
        if (pickingCover) {
            pickingCover = false
            return@BackHandler
        }
        when (SecureBack.detailBackStep(
            addPickerOpen = showAddPhotos,
            pickerAlbumOpen = browsingAlbumId != null,
            libraryPickerOpen = showMovePicker,
            selecting = selectionMode,
        )) {
            SecureBackStep.CLOSE_PICKER_ALBUM -> browsingAlbumId = null
            SecureBackStep.CLOSE_ADD_PICKER -> { showAddPhotos = false; selectedBlobIds = emptySet() }
            SecureBackStep.CLOSE_LIBRARY_PICKER -> { showMovePicker = false; moveSelectedIds = emptySet() }
            SecureBackStep.EXIT_SELECTION -> exitSelection()
            SecureBackStep.CLOSE_ALBUM -> onBack()
        }
    }

    // Picker source: full library ("all") or a specific album / smart album.
    val pickerPhotos = viewModel.pickerPhotos
    val pickerAlbums = viewModel.pickerAlbums
    val secureBlobIds = viewModel.secureBlobIds
    // Picker excludes anything already secured (in ANY secure album — same id
    // set the main gallery hides), then collapses bursts so the user picks one
    // tile per burst (matching the main gallery picker).
    val availablePhotos = remember(pickerPhotos, secureBlobIds) {
        pickerPhotos.filter {
            it.serverBlobId != null &&
                it.serverBlobId !in secureBlobIds &&
                (it.serverPhotoId == null || it.serverPhotoId !in secureBlobIds)
        }.collapseBursts()
    }
    // Burst frame counts (from the UN-collapsed source) so a picker burst cover
    // can badge "BURST n" the same way the album grid does.
    val pickerBurstCounts = remember(pickerPhotos) {
        pickerPhotos.mapNotNull { it.burstId }.filter { it.isNotEmpty() }
            .groupingBy { it }.eachCount()
    }

    // Collapse burst stacks → one tile / pager page per burst. The album still
    // physically holds every frame; we just display the cover. Counts come from
    // the FULL list so the tile can badge "BURST n".
    // Sorted AFTER the collapse (N9; #52's rule) — the grid and the pager read this.
    val displayItems = remember(items, viewModel.secureSort) {
        sortSecureItems(collapseSecureBursts(items), viewModel.secureSort)
    }
    val burstCounts = remember(items) {
        items.mapNotNull { it.burstId }.filter { it.isNotEmpty() }
            .groupingBy { it }.eachCount()
    }

    // ── Removal confirmation (Z1e) ──────────────────────────────────────────
    //
    // Emitted BEFORE the viewer's early return on purpose: an AlertDialog is its
    // own window, so this renders over the pager too, and a removal requested
    // from the viewer can be cancelled without closing it.
    //
    // Until Z1e this dialog said "The selected photos will return to your
    // regular gallery" unconditionally, and the viewer's remove had no
    // confirmation at all. Since Z1 a photo may live in several secure albums,
    // so that sentence is false whenever another album still holds it — the user
    // is told they un-secured something they did not. The verdict now comes from
    // `AlbumRemoval`, shared with web, and has a third arm: refuse when the
    // server did not publish membership, because guessing is the Z1 bug
    // restated.
    pendingRemoval?.let { targets ->
        // The SAME expansion `removeItems` will apply, so the prompt counts the
        // batch that is actually removed rather than the tiles that were tapped.
        val expanded = SecureMovePlan.expandForRemoval(items, targets)
        // L1: from the Secure Gallery or a smart view = Move out of Secure; from
        // an album = un-file. No library (older server) = the Z1e count path.
        // The album NAME is the open album's; a smart view's title ("Videos") is
        // never the owning album, so it passes none.
        val decision = SecureLibrary.removalDecision(
            expanded = expanded,
            libraryId = libraryId,
            fallbackGalleryId = viewModel.selectedGallery?.id,
            albumName = if (viewKind == SecureViewKind.ALBUM) title else null,
        )
        val verdict = decision.verdict
        AlertDialog(
            onDismissRequest = { pendingRemoval = null },
            title = { Text(verdict.prompt.title) },
            text = { Text(verdict.prompt.body) },
            confirmButton = {
                when (verdict) {
                    is SecureRemovalVerdict.Confirm -> TextButton(onClick = {
                        pendingRemoval = null
                        viewModel.removeItems(targets)
                        exitSelection()
                        viewerIndex = null
                    }) {
                        Text(if (decision.mode == SecureRemovalMode.LIBRARY) "Move out of Secure" else "Remove")
                    }
                    // Recovery, not just a refusal — re-fetching the feeds is the
                    // only thing that can resolve the unknown.
                    is SecureRemovalVerdict.Blocked -> TextButton(onClick = {
                        pendingRemoval = null
                        viewModel.refreshFeeds()
                    }) { Text("Refresh") }
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemoval = null }) { Text("Cancel") }
            }
        )
    }

    // Deleting the open album (L1): its photos stay in the Secure Gallery, and
    // the prompt says so with the count.
    val openAlbum = viewModel.selectedGallery
    if (confirmDeleteAlbum && openAlbum != null && viewKind == SecureViewKind.ALBUM) {
        val prompt = AlbumRemoval.secureAlbumDeletePrompt(openAlbum.name, openAlbum.itemCount)
        AlertDialog(
            onDismissRequest = { confirmDeleteAlbum = false },
            title = { Text(prompt.title) },
            text = { Text(prompt.body) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteAlbum = false
                    viewModel.deleteGallery(openAlbum)
                }) { Text("Delete album", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteAlbum = false }) { Text("Cancel") }
            }
        )
    }

    if (showRename && openAlbum != null && viewKind == SecureViewKind.ALBUM) {
        var name by remember(openAlbum.id) { mutableStateOf(openAlbum.name) }
        AlertDialog(
            onDismissRequest = { showRename = false },
            title = { Text("Rename album") },
            text = {
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true)
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRename = false
                        viewModel.renameGallery(openAlbum, name)
                    },
                    enabled = name.isNotBlank(),
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showRename = false }) { Text("Cancel") } },
        )
    }

    // V1 deep link: once the album's items are on screen, open the viewer on the
    // linked item. Gives up (logged) only when the album has loaded and the item
    // isn't in it — an empty list may simply not have arrived yet.
    val pendingItemId = viewModel.pendingOpenItemId
    LaunchedEffect(pendingItemId, displayItems, itemsLoading) {
        val itemId = pendingItemId ?: return@LaunchedEffect
        val page = SecureDeepLink.pageFor(displayItems, items, itemId)
        if (page != null) {
            viewerIndex = page
            viewModel.consumeOpenItem()
        } else if (!itemsLoading && displayItems.isNotEmpty()) {
            android.util.Log.w("GalleryDetailView", "Deep-linked item $itemId is not in \"$title\" — not opening")
            viewModel.consumeOpenItem()
        }
    }

    // The ONE add-to-album picker (#43 push, an ADD since Z1): the selection bar
    // and the viewer's ⋮ "Add to album" (V2) both open it. Emitted before the
    // viewer's early return so it shows over the pager too. Secure albums only —
    // a secured photo is never offered a regular album (that would un-hide it).
    addTargetItemIds?.let { ids ->
        SecureAddToAlbumDialog(
            count = ids.size,
            sourceTitle = title,
            targets = viewModel.addTargets,
            onPick = { targetId ->
                viewModel.pushItemsTo(ids, targetId)
                addTargetItemIds = null
                exitSelection()
            },
            onDismiss = { addTargetItemIds = null },
        )
    }

    // Full-screen viewer for secure items only
    if (viewerIndex != null) {
        val openAlbumId = viewModel.openAlbumId
        SecurePhotoViewer(
            items = displayItems,
            allItems = items,
            initialIndex = viewerIndex!!,
            viewModel = viewModel,
            onBack = { viewerIndex = null; viewerSlideshow = false },
            slideshow = viewerSlideshow,
            newWindowRoute = { item ->
                openAlbumId?.let { Screen.SecureItem.createRoute(it, item.id) }
            },
            onAddToAlbum = { item -> addTargetItemIds = listOf(item.id) },
            onRemove = { item ->
                // Ask first (Z1e). Burst-aware: the confirmation and the removal
                // share one expansion, so a burst cover asks about the stack.
                pendingRemoval = listOf(item)
            }
        )
        return
    }

    Scaffold(
        topBar = {
            if (selectionMode) {
                // Contextual selection bar — count + delete, X to exit.
                TopAppBar(
                    title = { Text("${selectedItemIds.size} selected", maxLines = 1) },
                    navigationIcon = {
                        IconButton(onClick = { exitSelection() }) {
                            Icon(Icons.Default.Close, contentDescription = "Cancel selection")
                        }
                    },
                    actions = {
                        // Select all / deselect all the items in this album (#25),
                        // matching the regular gallery's multi-select affordance.
                        val allSelected = displayItems.isNotEmpty() &&
                            displayItems.all { it.id in selectedItemIds }
                        TextButton(onClick = {
                            selectedItemIds = if (allSelected) emptySet()
                                else displayItems.map { it.id }.toSet()
                            if (selectedItemIds.isEmpty()) selectionMode = false
                        }) {
                            Text(if (allSelected) "Deselect all" else "Select all")
                        }
                        // File the selection into another secure album (#43) —
                        // only when there is somewhere to add it to. The verb is
                        // "Add", not "Move": since Z1 the photo stays here too,
                        // and "Move" is the verb this item was filed to kill.
                        if (viewModel.addTargets.isNotEmpty()) {
                            TextButton(
                                onClick = { if (selectedItemIds.isNotEmpty()) addTargetItemIds = selectedItemIds.toList() },
                                enabled = selectedItemIds.isNotEmpty()
                            ) {
                                Text("Add to album")
                            }
                        }
                        IconButton(
                            onClick = {
                                if (selectedItemIds.isNotEmpty()) {
                                    pendingRemoval = displayItems.filter { it.id in selectedItemIds }
                                }
                            },
                            enabled = selectedItemIds.isNotEmpty()
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = if (viewKind == SecureViewKind.ALBUM) "Remove from album"
                                    else "Move out of Secure",
                            )
                        }
                    }
                )
            } else {
                TopAppBar(
                    title = {
                        Column {
                            Text(title, maxLines = 1)
                            Text(
                                "${displayItems.size} items",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                    actions = {
                        if (displayItems.size > 1 && !showAddPhotos && !showMovePicker) {
                            AlbumSortMenu(viewModel.displaySecureSort) { viewModel.selectSecureSortField(it) }
                        }
                        if (!showAddPhotos && !showMovePicker) {
                            when (viewKind) {
                                // Photos come IN from the regular gallery here.
                                SecureViewKind.LIBRARY -> IconButton(onClick = {
                                    showAddPhotos = true
                                    selectedBlobIds = emptySet()
                                    pickerTab = PickerTab.All
                                    browsingAlbumId = null
                                    viewModel.selectPickerSource("all")
                                }) {
                                    Icon(Icons.Default.Add, contentDescription = "Import photos")
                                }
                                // An album is filled FROM the Secure Gallery.
                                SecureViewKind.ALBUM -> {
                                    IconButton(onClick = {
                                        showMovePicker = true
                                        moveSelectedIds = emptySet()
                                    }) {
                                        Icon(Icons.Default.Add, contentDescription = "Add photos from Secure Gallery")
                                    }
                                }
                                SecureViewKind.SMART -> Unit
                            }
                            // Q4: the shared ⋮ — Slideshow on every secure view;
                            // Rename · Set cover · Delete on a custom album.
                            AlbumOverflowMenu(
                                albumMenuItems(
                                    when (viewKind) {
                                        SecureViewKind.ALBUM -> AlbumMenuKind.SECURE_ALBUM
                                        SecureViewKind.LIBRARY -> AlbumMenuKind.SECURE_LIBRARY
                                        SecureViewKind.SMART -> AlbumMenuKind.SECURE_SMART
                                    },
                                    slides = displayItems.count { SlideshowPlan.isSlide(it.mediaType) },
                                    items = displayItems.size,
                                )
                            ) { item ->
                                when (item) {
                                    AlbumMenuItem.SLIDESHOW -> if (displayItems.isNotEmpty()) {
                                        viewerSlideshow = true
                                        viewerIndex = 0
                                    }
                                    AlbumMenuItem.RENAME -> showRename = true
                                    AlbumMenuItem.SET_COVER -> {
                                        exitSelection()
                                        pickingCover = true
                                    }
                                    AlbumMenuItem.DELETE -> confirmDeleteAlbum = true
                                    // Only shared albums offer Leave (albumMenuItems).
                                    AlbumMenuItem.LEAVE ->
                                        android.util.Log.e("GalleryDetailView", "Leave picked on a secure album")
                                }
                            }
                        }
                    }
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            if (pickingCover) {
                Surface(modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.secondaryContainer) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("Tap a photo to make it the album cover", fontSize = 13.sp)
                        TextButton(onClick = { pickingCover = false }) { Text("Cancel") }
                    }
                }
            }

            if (showMovePicker) {
                AddFromLibraryPanel(
                    items = addableFromLibrary,
                    selectedIds = moveSelectedIds,
                    viewModel = viewModel,
                    onToggle = { id ->
                        moveSelectedIds = if (id in moveSelectedIds)
                            moveSelectedIds - id else moveSelectedIds + id
                    },
                    onAdd = {
                        viewModel.addFromLibrary(moveSelectedIds.toList())
                        showMovePicker = false
                        moveSelectedIds = emptySet()
                    },
                    onCancel = {
                        showMovePicker = false
                        moveSelectedIds = emptySet()
                    },
                )
            } else if (showAddPhotos) {
                AddPhotosPanel(
                    availablePhotos = availablePhotos,
                    pickerAlbums = pickerAlbums,
                    pickerBurstCounts = pickerBurstCounts,
                    pickerTab = pickerTab,
                    browsingAlbumId = browsingAlbumId,
                    selectedBlobIds = selectedBlobIds,
                    anchor = viewModel.anchors.of("import:${viewModel.pickerPhotosSource}"),
                    onSelectTab = { tab ->
                        pickerTab = tab
                        browsingAlbumId = null
                        when (tab) {
                            PickerTab.All -> viewModel.selectPickerSource("all")
                            PickerTab.Recents -> viewModel.selectPickerSource("smart-recents")
                            PickerTab.Albums -> { /* show browser; no source change yet */ }
                        }
                    },
                    onOpenAlbum = { albumId ->
                        browsingAlbumId = albumId
                        viewModel.selectPickerSource(albumId)
                    },
                    onCloseAlbum = { browsingAlbumId = null },
                    onToggle = { blobId ->
                        selectedBlobIds = if (blobId in selectedBlobIds)
                            selectedBlobIds - blobId else selectedBlobIds + blobId
                    },
                    onSelectAll = {
                        // Select-all toggles the *current source's* photos into the
                        // running selection (which persists across tabs/albums), so
                        // adding a whole album to a secure gallery is one tap (#25).
                        val ids = availablePhotos.mapNotNull { it.serverBlobId }.toSet()
                        val allSelected = ids.isNotEmpty() && selectedBlobIds.containsAll(ids)
                        selectedBlobIds = if (allSelected)
                            selectedBlobIds - ids else selectedBlobIds + ids
                    },
                    onAdd = {
                        // Expand burst representatives to their full stack
                        // (pickerPhotos is the un-collapsed source).
                        onAddPhotos(expandBurstBlobIds(selectedBlobIds, pickerPhotos))
                        showAddPhotos = false
                        selectedBlobIds = emptySet()
                    },
                    onCancel = {
                        showAddPhotos = false
                        selectedBlobIds = emptySet()
                    }
                )
            } else {
                // Items grid
                if (itemsLoading) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (items.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                when (viewKind) {
                                    SecureViewKind.LIBRARY ->
                                        "Nothing in your Secure Gallery yet. Import photos to hide them here."
                                    SecureViewKind.ALBUM -> "This album is empty."
                                    SecureViewKind.SMART -> "Nothing here."
                                },
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 24.dp),
                            )
                            if (viewKind != SecureViewKind.SMART) {
                                Spacer(Modifier.height(8.dp))
                                Button(onClick = {
                                    if (viewKind == SecureViewKind.LIBRARY) {
                                        showAddPhotos = true
                                        selectedBlobIds = emptySet()
                                        pickerTab = PickerTab.All
                                        browsingAlbumId = null
                                        viewModel.selectPickerSource("all")
                                    } else {
                                        showMovePicker = true
                                        moveSelectedIds = emptySet()
                                    }
                                }) {
                                    Text(if (viewKind == SecureViewKind.LIBRARY) "Import photos" else "Add photos")
                                }
                            }
                        }
                    }
                } else {
                    com.simplephotos.ui.components.JustifiedGrid(
                        items = displayItems,
                        getAspectRatio = { it ->
                            // Crop-effective aspect (#31) so a cropped tile lays
                            // out at the right shape and FillBounds shows cleanly.
                            secureEffectiveAspect(it.width, it.height, it.cropMetadata)
                        },
                        getKey = { it.id },
                        // Outlives the grid: the viewer and the pickers are
                        // drawn in its place (O8).
                        anchor = viewModel.itemsView?.let { viewModel.anchors.of("grid:$it") },
                        targetRowHeight = com.simplephotos.ui.components.rememberGalleryRowHeight(),
                        gap = 2.dp,
                        scrollLabel = {
                            fastScrollLabel(viewModel.secureSort, secureTakenAtMillis(it.takenAt), it.filename)
                        },
                    ) { item, widthDp, heightDp ->
                        val isSelected = item.id in selectedItemIds
                        Box(
                            modifier = Modifier
                                .size(widthDp, heightDp)
                                .combinedClickable(
                                    onClick = {
                                        if (pickingCover) {
                                            pickingCover = false
                                            openAlbum?.let { viewModel.setGalleryCover(it, item) }
                                        } else if (selectionMode) {
                                            selectedItemIds = if (isSelected)
                                                selectedItemIds - item.id
                                            else selectedItemIds + item.id
                                            // Leaving nothing selected exits the mode.
                                            if (selectedItemIds.isEmpty()) selectionMode = false
                                        } else {
                                            viewerIndex = displayItems.indexOfFirst { it.id == item.id }
                                                .coerceAtLeast(0)
                                        }
                                    },
                                    onLongClick = {
                                        selectionMode = true
                                        selectedItemIds = selectedItemIds + item.id
                                    }
                                )
                        ) {
                            SecureItemTile(
                                item = item,
                                burstCount = item.burstId?.let { burstCounts[it] } ?: 0,
                                viewModel = viewModel
                            )
                            if (selectionMode) {
                                if (isSelected) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(Violet.v500.copy(alpha = 0.35f))
                                    )
                                }
                                Surface(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(6.dp)
                                        .size(22.dp),
                                    shape = androidx.compose.foundation.shape.CircleShape,
                                    color = if (isSelected) Violet.v600 else Color.Black.copy(alpha = 0.35f),
                                    border = androidx.compose.foundation.BorderStroke(1.5.dp, Color.White)
                                ) {
                                    if (isSelected) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text("✓", color = Color.White, fontSize = 13.sp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Add Photos panel — source tabs + album browser + picker grid
// ─────────────────────────────────────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun ColumnScope.AddPhotosPanel(
    availablePhotos: List<PhotoEntity>,
    pickerAlbums: List<PickerAlbum>,
    pickerBurstCounts: Map<String, Int>,
    pickerTab: PickerTab,
    browsingAlbumId: String?,
    selectedBlobIds: Set<String>,
    anchor: com.simplephotos.ui.components.ScrollAnchor,
    onSelectTab: (PickerTab) -> Unit,
    onOpenAlbum: (String) -> Unit,
    onCloseAlbum: () -> Unit,
    onToggle: (String) -> Unit,
    onSelectAll: () -> Unit,
    onAdd: () -> Unit,
    onCancel: () -> Unit,
) {
    // Selection action bar.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f))
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Selected ${selectedBlobIds.size}",
                style = MaterialTheme.typography.bodyMedium
            )
            // Select all / deselect all the current source's photos (#25).
            val ids = availablePhotos.mapNotNull { it.serverBlobId }
            val allSelected = ids.isNotEmpty() && selectedBlobIds.containsAll(ids)
            TextButton(
                onClick = onSelectAll,
                enabled = ids.isNotEmpty(),
                contentPadding = PaddingValues(horizontal = 8.dp)
            ) {
                Text(if (allSelected) "Deselect all" else "Select all")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onAdd, enabled = selectedBlobIds.isNotEmpty()) { Text("Add") }
            OutlinedButton(onClick = onCancel) { Text("Cancel") }
        }
    }

    // Source tabs: All Photos | Recently Added | Albums (mirrors the web flow).
    androidx.compose.foundation.lazy.LazyRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
    ) {
        item {
            FilterChip(
                selected = pickerTab == PickerTab.All,
                onClick = { onSelectTab(PickerTab.All) },
                label = { Text("All Photos") }
            )
        }
        item {
            FilterChip(
                selected = pickerTab == PickerTab.Recents,
                onClick = { onSelectTab(PickerTab.Recents) },
                label = { Text("Recently Added") }
            )
        }
        item {
            FilterChip(
                selected = pickerTab == PickerTab.Albums,
                onClick = { onSelectTab(PickerTab.Albums) },
                label = { Text("Albums") }
            )
        }
    }

    if (pickerTab == PickerTab.Albums && browsingAlbumId == null) {
        // Album browser — pick which album to add from (like the web Albums menu).
        if (pickerAlbums.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("No albums yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                lazyItems(pickerAlbums, key = { it.id }) { album ->
                    AlbumBrowserRow(album = album, onClick = { onOpenAlbum(album.id) })
                }
            }
        }
        return
    }

    // Picker grid (for All / Recently Added / a chosen album).
    if (pickerTab == PickerTab.Albums && browsingAlbumId != null) {
        val name = pickerAlbums.firstOrNull { it.id == browsingAlbumId }?.name ?: "Album"
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onCloseAlbum)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to albums",
                modifier = Modifier.size(18.dp))
            Text(name, style = MaterialTheme.typography.titleSmall, maxLines = 1)
        }
    }

    if (availablePhotos.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Text("No photos available to add.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else {
        // Aspect-correct justified grid (matches the album/gallery grids) so
        // wide/tall photos read correctly while picking.
        Box(modifier = Modifier.weight(1f)) {
            com.simplephotos.ui.components.JustifiedGrid(
                items = availablePhotos,
                getAspectRatio = { p ->
                    if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height.toFloat() else 1f
                },
                getKey = { it.localId },
                anchor = anchor,
                targetRowHeight = com.simplephotos.ui.components.rememberGalleryRowHeight(),
                gap = 2.dp,
                scrollLabel = { p -> fastScrollLabel(null, p.takenAt, p.filename) },
            ) { photo, widthDp, heightDp ->
                val blobId = photo.serverBlobId
                val isSelected = blobId != null && blobId in selectedBlobIds
                Box(
                    modifier = Modifier
                        .size(widthDp, heightDp)
                        .clip(RoundedCornerShape(4.dp))
                        .clickable(enabled = blobId != null) {
                            if (blobId != null) onToggle(blobId)
                        }
                ) {
                    PhotoThumbnail(photo)
                    // Subtype / media badges (BURST n, LIVE, 360°, PANO, video…).
                    MediaTileBadges(
                        mediaType = photo.mediaType,
                        photoSubtype = photo.photoSubtype,
                        burstId = photo.burstId,
                        burstCount = photo.burstId?.let { pickerBurstCounts[it] } ?: 0,
                        durationSecs = photo.durationSecs,
                    )
                    if (isSelected) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Violet.v500.copy(alpha = 0.3f))
                        )
                        Surface(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(4.dp)
                                .size(20.dp),
                            shape = androidx.compose.foundation.shape.CircleShape,
                            color = Violet.v600
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text("✓", color = Color.White, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Add-from-library panel — an album picks from the Secure Gallery (L1)
// ─────────────────────────────────────────────────────────────────────────────

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ColumnScope.AddFromLibraryPanel(
    items: List<SecureGalleryItem>,
    selectedIds: Set<String>,
    viewModel: SecureGalleryViewModel,
    onToggle: (String) -> Unit,
    onAdd: () -> Unit,
    onCancel: () -> Unit,
) {
    // Collapse bursts so one tile represents a stack. Picking it adds the WHOLE
    // stack — the view model expands it through SecureMovePlan, as a removal
    // does — because carrying only the cover split bursts (TODO.md S5).
    val display = remember(items) { collapseSecureBursts(items) }
    val burstCounts = remember(items) {
        items.mapNotNull { it.burstId }.filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
    }

    // Action bar.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f))
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Selected ${selectedIds.size}", style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onAdd, enabled = selectedIds.isNotEmpty()) { Text("Add here") }
            OutlinedButton(onClick = onCancel) { Text("Cancel") }
        }
    }

    if (display.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(32.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                "Everything in your Secure Gallery is already in this album. " +
                    "Import more photos into the Secure Gallery first.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    Box(modifier = Modifier.weight(1f)) {
        com.simplephotos.ui.components.JustifiedGrid(
            items = display,
            getAspectRatio = { secureEffectiveAspect(it.width, it.height, it.cropMetadata) },
            getKey = { it.id },
            anchor = viewModel.itemsView?.let { viewModel.anchors.of("library-picker:$it") },
            targetRowHeight = com.simplephotos.ui.components.rememberGalleryRowHeight(),
            gap = 2.dp,
            scrollLabel = { fastScrollLabel(null, secureTakenAtMillis(it.takenAt), it.filename) },
        ) { item, widthDp, heightDp ->
            val isSelected = item.id in selectedIds
            Box(
                modifier = Modifier
                    .size(widthDp, heightDp)
                    .clip(RoundedCornerShape(4.dp))
                    .clickable { onToggle(item.id) }
            ) {
                SecureItemTile(
                    item = item,
                    burstCount = item.burstId?.let { burstCounts[it] } ?: 0,
                    viewModel = viewModel,
                )
                if (isSelected) {
                    Box(modifier = Modifier.fillMaxSize().background(Violet.v500.copy(alpha = 0.3f)))
                    Surface(
                        modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(20.dp),
                        shape = androidx.compose.foundation.shape.CircleShape,
                        color = Violet.v600
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text("✓", color = Color.White, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

/** One album row in the secure add-photos "Albums" browser. */
@Composable
private fun AlbumBrowserRow(album: PickerAlbum, onClick: () -> Unit) {
    val cover = remember(album.coverThumbPath) {
        album.coverThumbPath?.let { try { BitmapFactory.decodeFile(it) } catch (_: Exception) { null } }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            if (cover != null) {
                Image(
                    bitmap = cover.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            } else {
                Icon(
                    Icons.Default.Folder,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Text(album.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
    }
}

/** Collapse burst stacks in secure items: keep the first frame per burstId. */
internal fun collapseSecureBursts(items: List<SecureGalleryItem>): List<SecureGalleryItem> {
    val seen = HashSet<String>()
    return items.filter { item ->
        val bid = item.burstId
        if (bid.isNullOrEmpty()) true else seen.add(bid)
    }
}

/**
 * Expand a set of selected server blob IDs so that any selected burst
 * representative also pulls in the rest of its burst frames. The picker grid
 * collapses bursts to one tile, so a selection only holds the cover frame's
 * blobId — without this, only the cover would move into the secure album.
 *
 * [allPhotos] is the un-collapsed picker source, so it still carries every
 * burst frame; non-burst selections pass through unchanged.
 */
internal fun expandBurstBlobIds(
    selected: Set<String>,
    allPhotos: List<PhotoEntity>,
): List<String> {
    if (selected.isEmpty()) return emptyList()
    val byBlob = allPhotos.filter { it.serverBlobId != null }.associateBy { it.serverBlobId!! }
    val burstIds = selected.mapNotNull { byBlob[it]?.burstId }
        .filter { it.isNotEmpty() }
        .toSet()
    if (burstIds.isEmpty()) return selected.toList()
    val members = allPhotos
        .filter { !it.burstId.isNullOrEmpty() && it.burstId in burstIds && it.serverBlobId != null }
        .mapNotNull { it.serverBlobId }
    return (selected + members).distinct()
}
