package com.simplephotos.data.local

import android.app.Application
import androidx.room.Room
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.local.entities.SyncStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * O10 (TODO §1): after a re-login the MediaStore scan inserts every device file
 * as a PENDING row with no server ids and no hash. The library grid drew them
 * all at once — 5,179 of them were Secure Gallery photos (`excludeSecure` can
 * only match server ids), and thousands more were duplicates of server rows —
 * until the backup triage reached each one, minutes later.
 *
 * A device row is library-visible only once the triage has cleared it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LibraryVisibilityTest {

    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    private val dao = db.photoDao()

    @After
    fun close() = db.close()

    private fun row(
        id: String,
        status: SyncStatus,
        hash: String? = null,
        localPath: String? = "content://media/external/images/media/$id",
        serverPhotoId: String? = null,
        blob: String? = null,
        takenAt: Long = 0L,
    ) = PhotoEntity(
        localId = id,
        filename = "$id.jpg",
        mimeType = "image/jpeg",
        width = 1,
        height = 1,
        takenAt = takenAt,
        syncStatus = status,
        photoHash = hash,
        localPath = localPath,
        serverPhotoId = serverPhotoId,
        serverBlobId = blob,
    )

    private suspend fun visibleIds() = dao.getLibraryPhotos().first().map { it.localId }.toSet()

    @Test
    fun `an untriaged device row is not drawn - it may be a secured photo`() = runBlocking {
        dao.insertAll(listOf(
            row("server", SyncStatus.SYNCED, hash = "s", localPath = null, serverPhotoId = "p1", blob = "b1"),
            row("untriaged", SyncStatus.PENDING),
        ))
        assertEquals(setOf("server"), visibleIds())
    }

    @Test
    fun `a device row whose content a synced row holds is a twin, not a second tile`() = runBlocking {
        dao.insertAll(listOf(
            row("server", SyncStatus.SYNCED, hash = "same", localPath = null, serverPhotoId = "p1", blob = "b1"),
            row("twin", SyncStatus.PENDING, hash = "same"),
        ))
        assertEquals(setOf("server"), visibleIds())
    }

    @Test
    fun `a device row the triage cleared as new is drawn, pending or failed`() = runBlocking {
        dao.insertAll(listOf(
            row("new", SyncStatus.PENDING, hash = "n1"),
            row("retry", SyncStatus.FAILED, hash = "n2"),
        ))
        assertEquals(setOf("new", "retry"), visibleIds())
    }

    @Test
    fun `rows with any server identity are drawn - excludeSecure decides those`() = runBlocking {
        dao.insertAll(listOf(
            row("adopted", SyncStatus.SYNCED, hash = "h", serverPhotoId = "secured-photo", blob = "b2"),
            row("uploading", SyncStatus.UPLOADING, blob = "b3"),
            row("freed", SyncStatus.SYNCED, localPath = null, serverPhotoId = "p4", blob = "b4"),
        ))
        assertEquals(setOf("adopted", "uploading", "freed"), visibleIds())
    }

    @Test
    fun `adoption makes the device row visible again and order is unchanged`() = runBlocking {
        dao.insertAll(listOf(
            row("older", SyncStatus.SYNCED, hash = "o", localPath = null, serverPhotoId = "p1", blob = "b1", takenAt = 1),
            row("device", SyncStatus.PENDING, takenAt = 2),
        ))
        assertEquals(listOf("older"), dao.getLibraryPhotos().first().map { it.localId })

        dao.markSynced("device", "p2", "b2", null, "d")
        assertEquals(listOf("device", "older"), dao.getLibraryPhotos().first().map { it.localId })
    }
}
