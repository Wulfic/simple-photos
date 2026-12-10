package com.simplephotos.data.repository

import android.app.Application
import androidx.room.Room
import com.simplephotos.data.local.AppDatabase
import com.simplephotos.data.local.entities.PhotoEntity
import com.simplephotos.data.remote.ApiService
import com.simplephotos.data.remote.dto.AddSharedPhotosBatchRequest
import com.simplephotos.data.remote.dto.SharedBatchRefusal
import com.simplephotos.data.remote.dto.SharedBatchResult
import com.simplephotos.data.sharing.SharedAddException
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.Response
import java.lang.reflect.Proxy

/**
 * Q12c: adding a selection to a shared album sends the rows' SERVER photo ids
 * in batches the server accepts, counts what can't be sent, and a refused
 * removal / leave / delete is an error — Retrofit returns a `Response` for those
 * DELETE routes and never throws, so they used to report "done" on a 403.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SharingRepositoryTest {

    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()

    @After
    fun close() = db.close()

    private val batches = ArrayList<Pair<String, List<String>>>()
    private var batchAnswer: (List<String>) -> SharedBatchResult = { SharedBatchResult(it.size, 0) }
    private var deleteAnswer: Response<Unit> = Response.success(Unit)
    private val deletes = ArrayList<String>()

    /** Only the routes under test; anything else fails the test loudly. */
    private val api = Proxy.newProxyInstance(
        ApiService::class.java.classLoader, arrayOf(ApiService::class.java),
    ) { _, method, args ->
        when (method.name) {
            "addSharedAlbumPhotosBatch" -> {
                val req = args[1] as AddSharedPhotosBatchRequest
                batches.add(args[0] as String to req.photoRefs)
                batchAnswer(req.photoRefs)
            }
            "removeSharedAlbumPhoto", "removeSharedAlbumMember", "deleteSharedAlbum" -> {
                deletes.add(method.name)
                deleteAnswer
            }
            else -> throw AssertionError("unexpected API call ${method.name}")
        }
    } as ApiService

    private val repo = SharingRepository(api, db)

    private fun row(id: String, server: String?) = PhotoEntity(
        localId = id, serverPhotoId = server, filename = "$id.jpg", takenAt = 0L,
        mimeType = "image/jpeg", width = 4, height = 3,
    )

    @Test
    fun `addLocalPhotos sends server photo ids, deduped, and counts rows without one`() = runBlocking {
        db.photoDao().insertAll(listOf(row("a", "p1"), row("b", "p2"), row("c", null), row("d", "p1")))
        batchAnswer = { SharedBatchResult(1, 0, listOf(SharedBatchRefusal("p2", "secure"))) }

        val t = repo.addLocalPhotos("alb", listOf("a", "b", "c", "d", "missing", "a"))

        assertEquals(listOf("alb" to listOf("p1", "p2")), batches)
        assertEquals(1, t.added)
        assertEquals(1, t.secure)
        assertEquals("c (no server id) + missing (no row)", 2, t.unshareable)
    }

    @Test
    fun `addLocalPhotos splits a large selection into server-sized batches`() = runBlocking {
        db.photoDao().insertAll((0 until 1001).map { row("l$it", "p$it") })

        val t = repo.addLocalPhotos("alb", (0 until 1001).map { "l$it" })

        assertEquals(listOf(500, 500, 1), batches.map { it.second.size })
        assertEquals(1001, t.added)
    }

    @Test
    fun `a failed batch reports what landed before it`() = runBlocking {
        db.photoDao().insertAll((0 until 600).map { row("l$it", "p$it") })
        var n = 0
        batchAnswer = { refs -> if (++n == 2) throw java.io.IOException("HTTP 500") else SharedBatchResult(refs.size, 0) }
        try {
            repo.addLocalPhotos("alb", (0 until 600).map { "l$it" })
            fail("the second batch failed — the add must fail")
        } catch (e: SharedAddException) {
            assertEquals(500, e.partial.added)
        }
    }

    @Test
    fun `nothing is sent when no row has a server id`() = runBlocking {
        db.photoDao().insertAll(listOf(row("a", null)))
        val t = repo.addLocalPhotos("alb", listOf("a"))
        assertTrue(batches.isEmpty())
        assertEquals(1, t.unshareable)
    }

    @Test
    fun `a refused remove, leave or delete throws instead of reporting done`() = runBlocking {
        deleteAnswer = Response.error(403, """{"error":"forbidden"}""".toResponseBody(null))
        for ((name, call) in listOf<Pair<String, suspend () -> Unit>>(
            "remove photo" to { repo.removePhoto("alb", "entry") },
            "leave" to { repo.removeMember("alb", "me") },
            "delete album" to { repo.deleteAlbum("alb") },
        )) {
            try {
                call()
                fail("$name: a 403 must throw")
            } catch (e: java.io.IOException) {
                assertTrue(e.message!!, e.message!!.contains("HTTP 403"))
            }
        }
        assertEquals(3, deletes.size)
    }

    @Test
    fun `a successful remove returns normally`() = runBlocking {
        deleteAnswer = Response.success(204, Unit)
        repo.removePhoto("alb", "entry")
        repo.removeMember("alb", "me")
        assertEquals(listOf("removeSharedAlbumPhoto", "removeSharedAlbumMember"), deletes)
    }
}
