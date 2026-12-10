package com.simplephotos.ui.components

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Gallery thumbnail sizes (O6) — the single table every grid and the Settings
 * menu read. Adding a size is one entry here.
 *
 * [stored] is what goes into the `thumbnail_size` DataStore key. "normal" and
 * "large" are the values the old Normal/Large switch wrote, kept verbatim so a
 * saved choice survives the switch to the menu without a migration.
 *
 * Every thumbnail is at most 512 px on its long edge, so Large and Huge
 * upscale on dense screens — accepted by the owner 12-08.
 */
enum class ThumbnailSize(
    val stored: String,
    val label: String,
    val description: String,
    val rowHeight: Dp,
) {
    SMALL("small", "Small", "Short rows — the most thumbnails per screen", 120.dp),
    NORMAL("normal", "Normal", "More thumbnails per row (default)", 180.dp),
    LARGE("large", "Large", "Fewer, bigger thumbnails", 240.dp),
    HUGE("huge", "Huge", "The biggest thumbnails — a few per row", 320.dp);

    companion object {
        private const val TAG = "ThumbnailSize"
        val DEFAULT = NORMAL

        /** Map a stored value (from any build, or junk) onto a size. */
        fun fromStored(raw: String?): ThumbnailSize {
            val hit = entries.firstOrNull { it.stored == raw }
            if (hit == null && raw != null) {
                Log.w(TAG, "Unknown stored thumbnail size \"$raw\", using ${DEFAULT.stored}")
            }
            return hit ?: DEFAULT
        }
    }
}

/**
 * The Settings → Thumbnail Size menu: the current size on a button, every size
 * in the menu with a check on the active one (the [AlbumSortMenu] pattern).
 */
@Composable
fun ThumbnailSizeMenu(
    selected: ThumbnailSize,
    onSelect: (ThumbnailSize) -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        TextButton(
            onClick = { expanded = true },
            modifier = Modifier.testTag("thumbnailSizeButton"),
        ) {
            Text(selected.label)
            Icon(Icons.Default.ArrowDropDown, contentDescription = null)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            ThumbnailSize.entries.forEach { size ->
                DropdownMenuItem(
                    text = { Text(size.label) },
                    onClick = {
                        expanded = false
                        onSelect(size)
                    },
                    trailingIcon = if (size == selected) {
                        { Icon(Icons.Default.Check, contentDescription = "Selected") }
                    } else null,
                )
            }
        }
    }
}
