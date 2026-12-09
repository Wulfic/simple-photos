/**
 * The ⋮ menu of an opened album (Q4) — one rule for every album screen so the
 * menus cannot drift: Slideshow on every album that has photos (smart, People /
 * Pets / Memories / Trips and Secure too); Rename / Set cover / Delete only on
 * albums the user made; a shared album (Q12c) offers Delete to its owner and
 * Leave to a member. Web mirrors this in `web/src/gallery/albumMenu.ts` (which
 * also offers Cast on a regular album — a web-only feature).
 */
package com.simplephotos.ui.screens.album

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Slideshow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector

internal enum class AlbumMenuKind {
    /** A user-created (manifest) album. */
    USER,
    /** Built-in smart albums and People / Pets / Memories / Trips. */
    SMART,
    /** A user-created secure album. */
    SECURE_ALBUM,
    /** The Secure Gallery itself. */
    SECURE_LIBRARY,
    /** A built-in secure smart album (Photos / Videos / GIFs …). */
    SECURE_SMART,
    /** A shared album the user owns (Q12c). */
    SHARED_OWNER,
    /** A shared album the user is a member of (Q12c). */
    SHARED_MEMBER,
}

internal enum class AlbumMenuItem(val label: String, val icon: ImageVector) {
    SLIDESHOW("Slideshow", Icons.Default.Slideshow),
    RENAME("Rename", Icons.Default.Edit),
    SET_COVER("Set cover", Icons.Default.Image),
    DELETE("Delete", Icons.Default.Delete),
    LEAVE("Leave", Icons.AutoMirrored.Filled.ExitToApp),
}

/**
 * [slides] = photos + GIFs (what a slideshow shows), [items] = everything in the
 * album (anything can be a cover).
 */
internal fun albumMenuItems(kind: AlbumMenuKind, slides: Int, items: Int): List<AlbumMenuItem> =
    buildList {
        if (slides > 0) add(AlbumMenuItem.SLIDESHOW)
        if (kind == AlbumMenuKind.USER || kind == AlbumMenuKind.SECURE_ALBUM) {
            add(AlbumMenuItem.RENAME)
            if (items > 0) add(AlbumMenuItem.SET_COVER)
            add(AlbumMenuItem.DELETE)
        }
        if (kind == AlbumMenuKind.SHARED_OWNER) add(AlbumMenuItem.DELETE)
        if (kind == AlbumMenuKind.SHARED_MEMBER) add(AlbumMenuItem.LEAVE)
    }

/** The ⋮ button and its dropdown; renders nothing when [items] is empty. */
@Composable
internal fun AlbumOverflowMenu(items: List<AlbumMenuItem>, onSelect: (AlbumMenuItem) -> Unit) {
    if (items.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = "More options")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (item in items) {
                val danger = item == AlbumMenuItem.DELETE || item == AlbumMenuItem.LEAVE
                val tint = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                DropdownMenuItem(
                    text = { Text(item.label, color = tint) },
                    onClick = {
                        expanded = false
                        onSelect(item)
                    },
                    leadingIcon = { Icon(item.icon, contentDescription = null, tint = tint) },
                )
            }
        }
    }
}
