/**
 * The Albums tab's last People / Pets / Memories / Trips lists, kept on disk so
 * the tab paints them immediately on the next open (D2, TODO.md §4f) while the
 * network refresh runs. Owner report: those rows took 5–10 s to appear; D1 made
 * the server answer in under half a second, and this removes the wait entirely
 * for every open after the first.
 *
 * Stale-while-revalidate only: the network result always replaces what is
 * shown, and a section that fails to load keeps its cached list (N7's rule).
 * The file is this account's data — `AuthRepository.wipeLocalAccount` deletes it.
 */
package com.simplephotos.data.repository

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.simplephotos.data.remote.dto.FaceCluster
import com.simplephotos.data.remote.dto.GeoMemory
import com.simplephotos.data.remote.dto.GeoTrip
import com.simplephotos.data.remote.dto.PetCluster
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Null list = that section was never cached (distinct from "cached, empty"). */
data class DiscoverSnapshot(
    val people: List<FaceCluster>? = null,
    val pets: List<PetCluster>? = null,
    val memories: List<GeoMemory>? = null,
    val trips: List<GeoTrip>? = null,
)

/** The file format, free of Android so it is JVM-testable. */
class DiscoverCacheFile(
    private val file: File,
    private val gson: Gson = Gson(),
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
) {
    @Synchronized
    fun read(): DiscoverSnapshot? {
        if (!file.isFile) return null
        return try {
            gson.fromJson(file.readText(), DiscoverSnapshot::class.java)
        } catch (e: JsonParseException) {
            log("discover cache unreadable; ignoring it", e)
            null
        } catch (e: IOException) {
            log("discover cache could not be read; ignoring it", e)
            null
        }
    }

    /** Replace one section, keeping the others. Written atomically (tmp + rename). */
    @Synchronized
    fun update(change: (DiscoverSnapshot) -> DiscoverSnapshot) {
        val next = change(read() ?: DiscoverSnapshot())
        val tmp = File(file.parentFile, "${file.name}.tmp")
        try {
            tmp.writeText(gson.toJson(next))
            if (!tmp.renameTo(file)) {
                // Windows-style rename onto an existing file can fail; replace.
                file.delete()
                if (!tmp.renameTo(file)) log("discover cache rename failed; next open loads from network", null)
            }
        } catch (e: IOException) {
            log("discover cache write failed; next open loads from network", e)
            tmp.delete()
        }
    }

    fun delete(): Boolean = !file.exists() || file.delete()
}

@Singleton
class DiscoverCache @Inject constructor(@ApplicationContext context: Context) {
    val file = DiscoverCacheFile(
        File(context.filesDir, FILE_NAME),
        log = { msg, e -> Log.w("DiscoverCache", msg, e) },
    )

    companion object {
        const val FILE_NAME = "discover_cache.json"
    }
}
