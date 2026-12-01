package com.simplephotos.data.local

import android.app.Application
import androidx.room.Room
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
 * N4 (TODO §4g): the count behind the shared "Encrypting photos… n/N" banner.
 * After a re-login it counted all 9,312 PENDING rows while the pass uploaded
 * ONE; it must count only what will really be encrypted.
 *
 * The first test in this suite on a real Room database (Robolectric).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PendingUploadCountTest {

    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
    private val dao = db.photoDao()

    @After
    fun close() = db.close()

    private var n = 0
    private fun row(
        status: SyncStatus,
        hash: String?,
        blob: String? = null,
    ) = PhotoEntity(
        localId = "row${n++}",
        filename = "f$n.jpg",
        mimeType = "image/jpeg",
        width = 1,
        height = 1,
        takenAt = 0L,
        syncStatus = status,
        photoHash = hash,
        serverBlobId = blob,
    )

    @Test
    fun `only verified, genuinely new rows count as encryption work`() = runBlocking {
        dao.insertAll(listOf(
            row(SyncStatus.SYNCED, "held", blob = "b1"),       // on the server
            row(SyncStatus.PENDING, null),                     // not hashed yet: unverified
            row(SyncStatus.PENDING, "held"),                   // a twin of a synced row: registration
            row(SyncStatus.PENDING, "new1"),                   // genuinely new
            row(SyncStatus.FAILED, "new2"),                    // new, last attempt failed
            row(SyncStatus.PENDING, "new3", blob = "b9"),      // already uploaded
        ))
        assertEquals(2, dao.countPendingUploads())
    }

    @Test
    fun `the triage's synced-hash set and fresh-hash write behave as the triage assumes`() = runBlocking {
        dao.insertAll(listOf(
            row(SyncStatus.SYNCED, "a", blob = "b1"),
            row(SyncStatus.SYNCED, "a", blob = "b2"),
            row(SyncStatus.SYNCED, null, blob = "b3"),
            row(SyncStatus.PENDING, "stale"),
            row(SyncStatus.PENDING, "x", blob = "uploaded"),
        ))
        assertEquals(listOf("a"), dao.getSyncedHashes())

        dao.setPendingPhotoHash("row3", "fresh")
        dao.setPendingPhotoHash("row4", "fresh")
        assertEquals("a not-yet-uploaded row takes the fresh hash", "fresh", dao.getById("row3")?.photoHash)
        assertEquals("an uploaded row keeps the hash the server holds", "x", dao.getById("row4")?.photoHash)
    }
}
