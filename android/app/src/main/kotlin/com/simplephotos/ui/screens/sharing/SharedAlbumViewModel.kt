/**
 * One shared album (TODO.md §2b Q12c): its photos, members and actions. Backs
 * both [SharedAlbumDetailScreen] (`shared_album/{albumId}`) and
 * [SharedViewerScreen] (`shared_album/{albumId}/photo/{ref}`); each nav entry
 * gets its own instance and loads from the server — shared albums are never
 * cached locally, because their photos may belong to other users.
 *
 * Server rules (Q12a/b): owner + members view and download; anyone adds their
 * OWN photos (from the gallery's picker, [com.simplephotos.ui.components.SharedAddState]);
 * only the album owner or whoever added a photo removes it (`canRemove`); a
 * member may Leave (their photos are hidden, not deleted); only the owner
 * deletes the album or manages members.
 */
package com.simplephotos.ui.screens.sharing

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.simplephotos.data.remote.ApiService
import com.simplephotos.data.remote.dto.ShareableUser
import com.simplephotos.data.remote.dto.SharedAlbumInfo
import com.simplephotos.data.remote.dto.SharedAlbumMember
import com.simplephotos.data.remote.dto.SharedAlbumPhoto
import com.simplephotos.data.repository.SharingRepository
import com.simplephotos.data.sharing.myMemberUserId
import com.simplephotos.data.sharing.sharedMediaPath
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_SERVER_URL
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_USERNAME
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import javax.inject.Inject

@HiltViewModel
class SharedAlbumViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val sharing: SharingRepository,
    private val api: ApiService,
    /** The app's client: its interceptor adds the server host + bearer (video playback). */
    val okHttpClient: OkHttpClient,
    private val dataStore: DataStore<Preferences>,
) : ViewModel() {

    private companion object {
        const val TAG = "SharedAlbumVM"
    }

    val albumId: String = savedStateHandle["albumId"] ?: ""

    var album by mutableStateOf<SharedAlbumInfo?>(null)
        private set
    var photos by mutableStateOf<List<SharedAlbumPhoto>>(emptyList())
        private set
    var members by mutableStateOf<List<SharedAlbumMember>>(emptyList())
        private set
    var loading by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
    /** The album is gone for this user (deleted, left, removed) — the screen closes. */
    var gone by mutableStateOf(false)
        private set
    var username by mutableStateOf("")
        private set
    var serverBaseUrl by mutableStateOf("")
        private set

    // Member picker (owner)
    var showAddMember by mutableStateOf(false)
    var candidates by mutableStateOf<List<ShareableUser>>(emptyList())
        private set

    init {
        if (albumId.isEmpty()) {
            Log.e(TAG, "opened without an albumId")
            error = "No album"
            loading = false
        } else {
            viewModelScope.launch {
                val prefs = dataStore.data.first()
                username = prefs[KEY_USERNAME] ?: ""
                serverBaseUrl = (prefs[KEY_SERVER_URL] ?: "").trimEnd('/')
                load()
            }
        }
    }

    /** Absolute URL of a photo's thumb or file (Coil's loader adds the auth header). */
    fun mediaUrl(photoRef: String, kind: String): String = serverBaseUrl + sharedMediaPath(photoRef, kind)

    fun refresh() {
        viewModelScope.launch { load() }
    }

    private suspend fun load() {
        loading = true
        try {
            val (albums, p, m) = withContext(Dispatchers.IO) {
                coroutineScope {
                    val a = async { sharing.listAlbums() }
                    val ph = async { sharing.listPhotos(albumId) }
                    val me = async { sharing.listMembers(albumId) }
                    Triple(a.await(), ph.await(), me.await())
                }
            }
            val info = albums.firstOrNull { it.id == albumId }
            if (info == null) {
                Log.w(TAG, "album $albumId is not in this user's shared list — closing")
                gone = true
                return
            }
            album = info
            photos = p
            members = m
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: retrofit2.HttpException) {
            Log.e(TAG, "load $albumId failed: HTTP ${e.code()}", e)
            if (e.code() == 403 || e.code() == 404) gone = true else error = "Couldn't load the album (HTTP ${e.code()})"
        } catch (e: Exception) {
            Log.e(TAG, "load $albumId failed", e)
            error = "Couldn't load the album: ${e.message}"
        } finally {
            loading = false
        }
    }

    /** Run [block] on IO; on failure log + surface [what]; on success reload. */
    private fun act(what: String, onOk: () -> Unit = {}, block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                Log.i(TAG, "$what: done (album $albumId)")
                onOk()
                // Left / deleted: the album is gone for us — reloading would only 404.
                if (!gone) load()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "$what failed (album $albumId)", e)
                error = "$what failed: ${e.message}"
            }
        }
    }

    /** Remove one photo from the album (never deletes the photo itself). */
    fun removePhoto(photo: SharedAlbumPhoto, onOk: () -> Unit = {}) {
        if (!photo.canRemove) {
            Log.w(TAG, "remove ${photo.id}: not removable by this user — refused locally")
            return
        }
        act("Remove from album", onOk) { sharing.removePhoto(albumId, photo.id) }
    }

    /** Leave (member). The user's photos leave with them — hidden, not deleted. */
    fun leave() {
        val me = myMemberUserId(members, username)
        if (me == null) {
            Log.e(TAG, "leave: '$username' is not in the member list of $albumId")
            error = "Couldn't find you in this album's members"
            return
        }
        act("Leave album", onOk = { gone = true }) { sharing.removeMember(albumId, me) }
    }

    /** Delete the album (owner). Photos stay in everyone's libraries. */
    fun deleteAlbum() {
        if (album?.isOwner != true) {
            Log.w(TAG, "delete $albumId: not the owner — refused locally")
            return
        }
        act("Delete album", onOk = { gone = true }) { sharing.deleteAlbum(albumId) }
    }

    fun openAddMember() {
        viewModelScope.launch {
            try {
                val users = withContext(Dispatchers.IO) { sharing.listUsersForSharing() }
                val taken = members.map { it.userId }.toSet()
                candidates = users.filter { it.id !in taken && it.username != username }
                showAddMember = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "listing users for $albumId failed", e)
                error = "Couldn't list users: ${e.message}"
            }
        }
    }

    fun addMember(userId: String) {
        showAddMember = false
        act("Add member") { sharing.addMember(albumId, userId) }
    }

    fun removeMember(userId: String) = act("Remove member") { sharing.removeMember(albumId, userId) }

    /**
     * Stream a photo's original into [out] (the viewer's Download). Returns the
     * byte count; throws on failure — the caller owns the destination and its cleanup.
     */
    suspend fun download(photo: SharedAlbumPhoto, out: java.io.OutputStream): Long =
        withContext(Dispatchers.IO) {
            api.photoFile(photo.photoRef).byteStream().use { it.copyTo(out) }
        }
}
