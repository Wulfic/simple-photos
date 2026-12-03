package com.simplephotos.ui.screens.securegallery

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.simplephotos.data.remote.dto.SecureGallery

/**
 * "Add N to" — pick a secure album to ADD items to (#43; an add, not a move,
 * since Z1). The one picker behind both the grid selection bar and the secure
 * viewer's ⋮ "Add to album" (V2).
 *
 * [targets] are secure albums only (`SecureGalleryViewModel.addTargets`). A
 * secured photo is never offered a regular album: filing it there would put it
 * back in the regular library, which is the opposite of what Secure is for.
 */
@Composable
internal fun SecureAddToAlbumDialog(
    count: Int,
    sourceTitle: String,
    targets: List<SecureGallery>,
    onPick: (galleryId: String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add $count to") },
        text = {
            if (targets.isEmpty()) {
                Text("No other secure albums to add to.")
            } else {
                Column(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    // Z1: this ADDS. Said plainly, because the same control
                    // used to move, and a user who learned the old behaviour
                    // will otherwise assume it empties the current album.
                    Text(
                        "${if (count != 1) "They stay" else "It stays"} in “$sourceTitle” as well.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    targets.forEach { g ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onPick(g.id) }
                                .padding(vertical = 12.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                Icons.Default.Folder,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(g.name, maxLines = 1)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
