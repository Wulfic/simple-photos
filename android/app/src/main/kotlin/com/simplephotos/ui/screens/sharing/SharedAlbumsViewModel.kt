package com.simplephotos.ui.screens.sharing

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.simplephotos.data.remote.dto.SharedAlbumInfo
import com.simplephotos.data.repository.SharingRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * The Shared Albums list: albums the user owns or belongs to, create, delete
 * (owner). One album's photos, members and ⋮ live in [SharedAlbumViewModel]
 * (Q12c — this screen used to show them inline as a text list of ids).
 */
@HiltViewModel
class SharedAlbumsViewModel @Inject constructor(
    private val sharingRepository: SharingRepository,
) : ViewModel() {

    private companion object {
        const val TAG = "SharedAlbumsVM"
    }

    var albums by mutableStateOf<List<SharedAlbumInfo>>(emptyList())
        private set
    var loading by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    var showCreateDialog by mutableStateOf(false)
    var newAlbumName by mutableStateOf("")

    var albumToDelete by mutableStateOf<SharedAlbumInfo?>(null)

    init {
        loadAlbums()
    }

    fun loadAlbums() {
        viewModelScope.launch {
            loading = true
            try {
                albums = withContext(Dispatchers.IO) { sharingRepository.listAlbums() }
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "listing shared albums failed", e)
                error = "Couldn't load shared albums: ${e.message}"
            } finally {
                loading = false
            }
        }
    }

    fun createAlbum(onCreated: (String) -> Unit = {}) {
        val name = newAlbumName.trim()
        if (name.isBlank()) return
        viewModelScope.launch {
            try {
                val created = withContext(Dispatchers.IO) { sharingRepository.createAlbum(name) }
                Log.i(TAG, "created shared album ${created.id}")
                newAlbumName = ""
                showCreateDialog = false
                loadAlbums()
                onCreated(created.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "create shared album failed", e)
                error = "Create failed: ${e.message}"
            }
        }
    }

    fun confirmDeleteAlbum() {
        val album = albumToDelete ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { sharingRepository.deleteAlbum(album.id) }
                Log.i(TAG, "deleted shared album ${album.id}")
                albumToDelete = null
                loadAlbums()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "delete shared album ${album.id} failed", e)
                albumToDelete = null
                error = "Delete failed: ${e.message}"
            }
        }
    }
}
