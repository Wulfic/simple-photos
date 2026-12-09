package com.simplephotos.ui.components

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.simplephotos.data.local.entities.AlbumEntity
import com.simplephotos.data.remote.dto.SharedAlbumInfo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Q12c: the one "Add to album" picker lists shared albums under the user's own
 * (owner shown for joined ones) and hands the picked one back; a caller that
 * offers no shared add (Secure Gallery-style) shows no section at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AlbumPickerSharedTest {

    @get:Rule
    val compose = createComposeRule()

    private val local = listOf(AlbumEntity(localId = "l1", name = "Holiday"))
    private val shared = listOf(
        SharedAlbumInfo("s1", "Family", "kim", isOwner = false, photoCount = 3, memberCount = 2,
            coverPhotoRef = null, createdAt = ""),
        SharedAlbumInfo("s2", "Mine", "me", isOwner = true, photoCount = 0, memberCount = 1,
            coverPhotoRef = null, createdAt = ""),
    )

    @Test
    fun `shared albums are listed and the picked one is handed back`() {
        var picked: SharedAlbumInfo? = null
        compose.setContent {
            AlbumPickerDialog(
                albums = local, onDismiss = {}, onAlbumSelected = {}, onCreateAlbum = {},
                sharedAlbums = shared, onSharedAlbumSelected = { picked = it },
            )
        }
        compose.onNodeWithText("Shared albums").assertExists()
        compose.onNodeWithText("Holiday").assertExists()
        compose.onNodeWithText("by kim").assertExists()
        compose.onAllNodesWithText("by me").assertCountEquals(0)
        compose.onNodeWithText("Family").performClick()
        assertEquals("s1", picked?.id)
    }

    @Test
    fun `no shared section without a shared callback`() {
        compose.setContent {
            AlbumPickerDialog(
                albums = local, onDismiss = {}, onAlbumSelected = {}, onCreateAlbum = {},
                sharedAlbums = shared,
            )
        }
        compose.onAllNodesWithText("Shared albums").assertCountEquals(0)
        compose.onAllNodesWithText("Family").assertCountEquals(0)
    }
}
