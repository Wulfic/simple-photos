package com.simplephotos.data.album

import android.app.Application
import androidx.room.Room
import com.simplephotos.data.local.AppDatabase
import com.simplephotos.data.local.entities.AlbumEntity
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.local.entities.SyncStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * O9: the clients name an album member differently — Android writes the photo's
 * encrypted blob id, web its IDB key (the server photo id for a synced row). On
 * the live box the two never coincide (17,604 / 17,604), so a photo added on one
 * client was invisible on the other. Readers now accept either; removal drops
 * both; adding never lists one photo twice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AlbumMembershipTest {

    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()

    @After
    fun close() = db.close()

    private fun photo(id: String, blob: String?, photoId: String?) = PhotoEntity(
        localId = id,
        filename = "$id.jpg",
        mimeType = "image/jpeg",
        width = 1,
        height = 1,
        takenAt = 0L,
        syncStatus = SyncStatus.SYNCED,
        localPath = null,
        serverPhotoId = photoId,
        serverBlobId = blob,
    )

    private val a = photo("a", "blob-a", "pid-a")
    private val b = photo("b", "blob-b", "pid-b")
    private val local = photo("local", null, null)

    @Test
    fun `a photo answers to its blob id and its server photo id`() {
        assertEquals(listOf("blob-a", "pid-a"), a.albumKeys())
        assertEquals(emptyList<String>(), local.albumKeys())
    }

    @Test
    fun `the index resolves a web-written photo id and an Android-written blob id`() {
        val index = AlbumMemberIndex(listOf(a, b, local))
        assertEquals(listOf("a", "b"), index.members(listOf("pid-a", "blob-b", "gone")).map { it.localId })
        // Named under both ids: still one member.
        assertEquals(listOf("a"), index.members(listOf("pid-a", "blob-a")).map { it.localId })
    }

    @Test
    fun `the dao lookup finds members by either id`() = runBlocking {
        db.photoDao().insertAll(listOf(a, b, local))
        val got = db.photoDao().byManifestIds(listOf("pid-a", "blob-b", "gone")).map { it.localId }.toSet()
        assertEquals(setOf("a", "b"), got)
    }

    @Test
    fun `removal drops a photo under every id and nothing else`() {
        assertEquals(listOf("keep"), membershipAfterRemove(listOf("pid-a", "keep", "blob-a"), listOf(a)))
        assertEquals(listOf("x"), membershipAfterRemove(listOf("x"), emptyList()))
    }

    @Test
    fun `adding a photo already listed under its other id does not list it twice`() {
        assertEquals(listOf("pid-a", "blob-b"), membershipAfterAdd(listOf("pid-a"), listOf(a, b)))
        // A never-uploaded photo has no id a manifest can carry.
        assertEquals(listOf("pid-a"), membershipAfterAdd(listOf("pid-a"), listOf(local)))
    }

    @Test
    fun `a copy goes to every album naming the original by either id, and no other`() {
        fun album(id: String, vararg members: String) =
            AlbumEntity(localId = id, name = "Album $id", photoBlobIds = members.toList())
        val albums = listOf(album("web", "x", "pid-a"), album("android", "blob-a"), album("other", "blob-b"))
        assertEquals(listOf("android", "web"), albumsHolding(albums, a).map { it.localId })
        assertEquals(emptyList<String>(), albumsHolding(albums, local).map { it.localId })
    }
}
