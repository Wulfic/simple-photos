/**
 * One shared album (TODO.md §2b Q12c; web `pages/SharedAlbumDetail.tsx`): a
 * justified grid of the album's photos — date taken, newest first, as the
 * server lists them — drawn from the server's thumbs (the photos may be other
 * users'), a members panel (the owner adds / removes), and the ⋮: Slideshow,
 * then Delete for the owner or Leave for a member. Tapping a photo opens
 * [SharedViewerScreen]; removing a photo lives there.
 */
package com.simplephotos.ui.screens.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.AsyncImage
import com.simplephotos.data.remote.dto.SharedAlbumInfo
import com.simplephotos.data.remote.dto.SharedAlbumPhoto
import com.simplephotos.ui.components.JustifiedGrid
import com.simplephotos.ui.components.rememberThumbnailRequest
import com.simplephotos.ui.screens.album.AlbumMenuItem
import com.simplephotos.ui.screens.album.AlbumMenuKind
import com.simplephotos.ui.screens.album.AlbumOverflowMenu
import com.simplephotos.ui.screens.album.albumMenuItems
import com.simplephotos.ui.screens.securegallery.rememberSecureTileCrop
import com.simplephotos.ui.screens.securegallery.secureEffectiveAspect
import com.simplephotos.ui.screens.viewer.SlideshowPlan

/** The ⋮ kind for a shared album: the owner deletes, a member leaves. */
internal fun sharedMenuKind(album: SharedAlbumInfo?): AlbumMenuKind =
    if (album?.isOwner == true) AlbumMenuKind.SHARED_OWNER else AlbumMenuKind.SHARED_MEMBER

/** "m:ss" for a video tile. */
internal fun formatSharedDuration(secs: Double): String {
    val total = secs.toInt().coerceAtLeast(0)
    return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedAlbumDetailScreen(
    onBack: () -> Unit,
    /** Open the viewer on [photoRef]; [slideshow] starts it in slideshow mode. */
    onOpenPhoto: (photoRef: String, slideshow: Boolean) -> Unit,
    viewModel: SharedAlbumViewModel = hiltViewModel(),
) {
    val album = viewModel.album
    var confirm by remember { mutableStateOf<AlbumMenuItem?>(null) }
    var membersOpen by rememberSaveable { mutableStateOf(false) }

    // Left / deleted / removed by the owner: nothing to show here any more.
    LaunchedEffect(viewModel.gone) { if (viewModel.gone) onBack() }
    // Back from the viewer (a photo may have been removed there): reload.
    OnReturn { viewModel.refresh() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(album?.name ?: "Shared album", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (album != null) {
                            Text(
                                (if (album.isOwner) "Yours" else "by ${album.ownerUsername}") +
                                    " · ${viewModel.photos.size} item${if (viewModel.photos.size == 1) "" else "s"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                actions = {
                    if (album != null) {
                        AlbumOverflowMenu(
                            albumMenuItems(
                                sharedMenuKind(album),
                                slides = viewModel.photos.count { SlideshowPlan.isSlide(it.mediaType) },
                                items = viewModel.photos.size,
                            )
                        ) { item ->
                            when (item) {
                                AlbumMenuItem.SLIDESHOW ->
                                    viewModel.photos.firstOrNull { SlideshowPlan.isSlide(it.mediaType) }
                                        ?.let { onOpenPhoto(it.photoRef, true) }
                                AlbumMenuItem.DELETE, AlbumMenuItem.LEAVE -> confirm = item
                                AlbumMenuItem.RENAME, AlbumMenuItem.SET_COVER ->
                                    android.util.Log.e("SharedAlbumDetail", "$item offered on a shared album")
                            }
                        }
                    }
                },
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            viewModel.error?.let { msg ->
                Text(
                    msg,
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth().clickable { viewModel.error = null }.padding(12.dp),
                )
            }
            MembersBar(viewModel, expanded = membersOpen, onToggle = { membersOpen = !membersOpen })

            when {
                viewModel.loading && viewModel.photos.isEmpty() ->
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                viewModel.photos.isEmpty() ->
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text(
                            "No photos in this shared album yet.\nSelect photos in your library, then " +
                                "Add to album → Shared albums.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                else -> JustifiedGrid(
                    items = viewModel.photos,
                    getAspectRatio = { secureEffectiveAspect(it.width, it.height, it.cropMetadata) },
                    getKey = { it.id },
                ) { photo, w, h ->
                    SharedTile(
                        photo = photo,
                        thumbUrl = viewModel.mediaUrl(photo.photoRef, "thumb"),
                        width = w,
                        height = h,
                        onOpen = { onOpenPhoto(photo.photoRef, false) },
                    )
                }
            }
        }
    }

    confirm?.let { item ->
        val name = album?.name ?: "this album"
        val leaving = item == AlbumMenuItem.LEAVE
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (leaving) "Leave $name?" else "Delete $name?") },
            text = {
                Text(
                    if (leaving) "You'll stop seeing this album, and the photos you added leave it with you. " +
                        "Nothing is deleted from anyone's library."
                    else "The album is deleted for everyone it's shared with. The photos stay in each " +
                        "person's library."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    if (leaving) viewModel.leave() else viewModel.deleteAlbum()
                }) { Text(if (leaving) "Leave" else "Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }

    if (viewModel.showAddMember) {
        AlertDialog(
            onDismissRequest = { viewModel.showAddMember = false },
            title = { Text("Add member") },
            text = {
                if (viewModel.candidates.isEmpty()) {
                    Text("No users available to add.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    LazyColumn(Modifier.heightIn(max = 300.dp)) {
                        items(viewModel.candidates, key = { it.id }) { user ->
                            Text(
                                user.username,
                                modifier = Modifier.fillMaxWidth().clickable { viewModel.addMember(user.id) }
                                    .padding(vertical = 12.dp, horizontal = 4.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { viewModel.showAddMember = false }) { Text("Cancel") } },
        )
    }
}

/** "N members" row; expands into the list (owner: add / remove). */
@Composable
private fun MembersBar(viewModel: SharedAlbumViewModel, expanded: Boolean, onToggle: () -> Unit) {
    val isOwner = viewModel.album?.isOwner == true
    val members = viewModel.members
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "${members.size} member${if (members.size == 1) "" else "s"}",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f),
            )
            if (isOwner) {
                IconButton(onClick = { viewModel.openAddMember() }) {
                    Icon(Icons.Default.PersonAdd, contentDescription = "Add member")
                }
            }
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null)
        }
        if (expanded) {
            if (members.isEmpty()) {
                Text(
                    "No members yet.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            for (m in members) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (m.username == viewModel.username) "${m.username} (you)" else m.username,
                        modifier = Modifier.weight(1f),
                    )
                    if (isOwner) {
                        TextButton(onClick = { viewModel.removeMember(m.userId) }) {
                            Text("Remove", color = MaterialTheme.colorScheme.error)
                        }
                    } else {
                        Spacer(Modifier.size(48.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun SharedTile(photo: SharedAlbumPhoto, thumbUrl: String, width: Dp, height: Dp, onOpen: () -> Unit) {
    val crop = rememberSecureTileCrop(photo.cropMetadata)
    Box(
        Modifier.size(width, height).clipToBounds()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onOpen)
    ) {
        AsyncImage(
            model = rememberThumbnailRequest(thumbUrl, size = 512),
            contentDescription = photo.filename,
            modifier = Modifier.fillMaxSize().then(crop.modifier),
            contentScale = crop.scale,
            colorFilter = crop.colorFilter,
            onError = { state ->
                android.util.Log.w("SharedTile", "thumb failed for ${photo.photoRef}", state.result.throwable)
            },
        )
        val badge = when {
            photo.mediaType == "video" -> photo.durationSecs?.let { "▶ ${formatSharedDuration(it)}" } ?: "▶"
            photo.mediaType == "gif" -> "GIF"
            photo.mediaType == "audio" -> "♫"
            else -> null
        }
        if (badge != null) {
            Surface(
                modifier = Modifier.align(Alignment.BottomStart).padding(4.dp),
                shape = MaterialTheme.shapes.extraSmall,
                color = Color.Black.copy(alpha = 0.6f),
            ) {
                Text(badge, color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp))
            }
        }
    }
}
