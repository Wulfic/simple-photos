package com.simplephotos.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.simplephotos.data.album.AlbumSort
import com.simplephotos.data.album.AlbumSortDir
import com.simplephotos.data.album.AlbumSortField

/**
 * The album Date / Name sort control (#52), shared by regular albums and secure
 * albums (N9) so there is one control, not two that drift.
 *
 * The menu stays open on tap so a second tap on the active field reverses its
 * direction (mirrors web's toggle); dismiss by tapping outside.
 */
@Composable
fun AlbumSortMenu(displaySort: AlbumSort, onSelectField: (AlbumSortField) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val arrow = if (displaySort.dir == AlbumSortDir.ASC) " ↑" else " ↓"
    Box {
        TextButton(onClick = { expanded = true }) {
            Text((if (displaySort.field == AlbumSortField.DATE) "Date" else "Name") + arrow)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            listOf(
                AlbumSortField.DATE to "Date",
                AlbumSortField.NAME to "Name",
            ).forEach { (field, label) ->
                val active = displaySort.field == field
                DropdownMenuItem(
                    text = { Text(label + if (active) arrow else "") },
                    onClick = { onSelectField(field) },
                    trailingIcon = if (active) {
                        { Icon(Icons.Default.Check, contentDescription = null) }
                    } else null,
                )
            }
        }
    }
}
