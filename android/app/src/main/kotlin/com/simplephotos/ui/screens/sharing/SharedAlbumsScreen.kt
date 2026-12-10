/**
 * The Shared Albums list — albums the user owns or belongs to. Tapping one
 * opens [SharedAlbumDetailScreen] (grid, members, ⋮); creating one opens it too,
 * since an empty album's next step is adding members there.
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.People
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.simplephotos.data.remote.dto.SharedAlbumInfo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SharedAlbumsScreen(
    onBack: () -> Unit,
    onOpenAlbum: (albumId: String) -> Unit,
    viewModel: SharedAlbumsViewModel = hiltViewModel(),
) {
    // Back from an album (left, deleted, photos added or removed): reload.
    OnReturn { viewModel.loadAlbums() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Shared Albums") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                actions = {
                    IconButton(onClick = { viewModel.showCreateDialog = true }) {
                        Icon(Icons.Default.Add, "Create album")
                    }
                }
            )
        }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            viewModel.error?.let { msg ->
                Text(msg, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp), fontSize = 13.sp)
            }
            when {
                viewModel.loading && viewModel.albums.isEmpty() ->
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                viewModel.albums.isEmpty() ->
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No shared albums yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    items(viewModel.albums, key = { it.id }) { album ->
                        SharedAlbumRow(
                            album = album,
                            onClick = { onOpenAlbum(album.id) },
                            onDelete = if (album.isOwner) ({ viewModel.albumToDelete = album }) else null,
                        )
                    }
                }
            }
        }
    }

    if (viewModel.showCreateDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.showCreateDialog = false },
            title = { Text("New Shared Album") },
            text = {
                OutlinedTextField(
                    value = viewModel.newAlbumName,
                    onValueChange = { if (it.length <= 200) viewModel.newAlbumName = it },
                    label = { Text("Album name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.createAlbum(onCreated = onOpenAlbum) },
                    enabled = viewModel.newAlbumName.isNotBlank(),
                ) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { viewModel.showCreateDialog = false }) { Text("Cancel") } }
        )
    }

    viewModel.albumToDelete?.let { album ->
        AlertDialog(
            onDismissRequest = { viewModel.albumToDelete = null },
            title = { Text("Delete ${album.name}?") },
            text = {
                Text(
                    "The album is deleted for everyone it's shared with (${album.memberCount} " +
                        "member${if (album.memberCount == 1L) "" else "s"}). The photos stay in each person's library."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.confirmDeleteAlbum() },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { viewModel.albumToDelete = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun SharedAlbumRow(album: SharedAlbumInfo, onClick: () -> Unit, onDelete: (() -> Unit)?) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Default.People, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(album.name, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${if (album.isOwner) "Yours" else "by ${album.ownerUsername}"} · ${album.photoCount} photos · " +
                    "${album.memberCount} members",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (onDelete != null) {
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "Delete", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
}
