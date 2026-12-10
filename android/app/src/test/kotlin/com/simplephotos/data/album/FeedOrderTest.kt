package com.simplephotos.data.album

import android.app.Application
import androidx.room.Room
import com.simplephotos.data.local.AppDatabase
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.local.entities.SyncStatus
import com.simplephotos.ui.screens.gallery.groupPhotosByDay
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
 * O9: a Save Copy keeps its original's date, so the two tie. Every date sorter
 * breaks the tie on the base name (filename minus one leading "Copy of "), then
 * filename, then id — the server's rule — so a third photo taken in the same
 * second can no longer sit between them. 34% of the live library is in a tie
 * group. Ids are chosen so the OLD tie-breaks (filename / id) split the pair.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FeedOrderTest {

    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()

    @After
    fun close() = db.close()

    private val t = 1_549_324_686_000L

    private fun photo(id: String, filename: String, takenAt: Long = t) = PhotoEntity(
        localId = id,
        filename = filename,
        mimeType = "image/jpeg",
        width = 1,
        height = 1,
        takenAt = takenAt,
        syncStatus = SyncStatus.SYNCED,
        localPath = null,
        serverPhotoId = "p-$id",
        serverBlobId = "b-$id",
    )

    private fun tieGroup() = listOf(
        photo("aa-copy", "Copy of m_shot.jpg"),
        photo("mm-between", "f_other.jpg"),
        photo("zz-orig", "m_shot.jpg"),
    )

    private val want = listOf("newer", "mm-between", "aa-copy", "zz-orig")

    @Test
    fun `copyBaseName strips exactly one case-sensitive prefix, like the server`() {
        assertEquals("IMG_1.jpg", copyBaseName("Copy of IMG_1.jpg"))
        assertEquals("IMG_1.jpg", copyBaseName("IMG_1.jpg"))
        assertEquals("copy of IMG_1.jpg", copyBaseName("copy of IMG_1.jpg"))
        assertEquals("Copy of x", copyBaseName("Copy of Copy of x"))
        assertEquals("", copyBaseName(""))
    }

    @Test
    fun `library query puts a copy next to its original inside a date tie`() = runBlocking {
        db.photoDao().insertAll(tieGroup() + photo("newer", "a.jpg", t + 1000))
        assertEquals(want, db.photoDao().getLibraryPhotos().first().map { it.localId })
    }

    @Test
    fun `gallery comparator and day grouping agree with the query`() {
        val input = tieGroup() + photo("newer", "a.jpg", t + 1000)
        assertEquals(want, input.shuffled(java.util.Random(7)).sortedWith(PHOTO_FEED_ORDER).map { it.localId })
        assertEquals(want, groupPhotosByDay(input).flatMap { it.second }.map { it.localId })
    }

    @Test
    fun `album date sort keeps the pair adjacent in both directions`() {
        for (dir in AlbumSortDir.values()) {
            val got = sortAlbumPhotos(tieGroup(), AlbumSort(AlbumSortField.DATE, dir)).map { it.localId }
            assertEquals("dir $dir: $got", 1, kotlin.math.abs(got.indexOf("aa-copy") - got.indexOf("zz-orig")))
        }
    }
}
