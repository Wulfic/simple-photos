package com.simplephotos.ui.screens.securegallery

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Decrypted secure thumbnails, in memory only, for one unlocked session (N3).
 *
 * Measured on the live secure album: every secure tile downloaded and decrypted
 * its thumbnail each time it was composed — no cache at all, so every
 * scroll-back repeated the work — and two tiles showing one item did it twice.
 * This cache gives the secure grid what the regular grid gets from its on-disk
 * thumbnails, without putting decrypted secure bytes on disk:
 *
 *  - byte-budgeted LRU of the decrypted thumbnail bytes (bytes, not bitmaps —
 *    a 512 px JPEG is ~45 KB, its bitmap 1 MB);
 *  - one load per key however many tiles ask;
 *  - at most [concurrency] loads at once, leaving OkHttp (5 per host) a slot
 *    for the viewer and every other call;
 *  - a load that has NOT started is cancelled once every caller gave up (the
 *    tile scrolled away before its turn); one that HAS started runs to the end
 *    and is cached, so scrolling back finds it;
 *  - [clear] (screen left = locked) forgets everything, and a load still in
 *    flight at that moment does not put its bytes back.
 *
 * Plain Kotlin + coroutines — no `android.*` — so it runs in JVM unit tests.
 */
class SecureThumbCache(
    private val budgetBytes: Long,
    concurrency: Int = DEFAULT_CONCURRENCY,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    /** Guarded by [lock]. */
    private class Load(val deferred: Deferred<ByteArray>) {
        var waiters = 0
        var started = false
    }

    private val lock = Any()
    /** Access-ordered: iteration starts at the least recently used entry. */
    private val entries = LinkedHashMap<String, ByteArray>(64, 0.75f, true)
    private val loads = HashMap<String, Load>()
    private val permits = Semaphore(concurrency)
    private var total = 0L
    private var generation = 0

    init {
        require(budgetBytes > 0) { "budgetBytes must be positive, was $budgetBytes" }
        require(concurrency > 0) { "concurrency must be positive, was $concurrency" }
    }

    /** The cached bytes for [key], if any. */
    fun peek(key: String): ByteArray? = synchronized(lock) { entries[key] }

    /**
     * The bytes for [key], loading them with [loader] on a miss. Throws what
     * [loader] throws; a failure is not cached.
     */
    suspend fun getOrLoad(key: String, loader: suspend () -> ByteArray): ByteArray {
        val load = synchronized(lock) {
            entries[key]?.let { return it }
            val gen = generation
            loads.getOrPut(key) {
                lateinit var self: Load
                self = Load(scope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    permits.withPermit {
                        // Under the lock, so an abandon check can't race past it.
                        synchronized(lock) { self.started = true }
                        val bytes = loader()
                        synchronized(lock) {
                            if (loads[key] === self) loads.remove(key)
                            if (gen == generation) put(key, bytes)
                        }
                        bytes
                    }
                })
                self.also { it.deferred.start() }
            }.also { it.waiters++ }
        }
        try {
            return load.deferred.await()
        } catch (e: Throwable) {
            synchronized(lock) { if (loads[key] === load && load.deferred.isCompleted) loads.remove(key) }
            throw e
        } finally {
            val abandon = synchronized(lock) {
                load.waiters--
                if (load.waiters <= 0 && !load.started && loads[key] === load) {
                    loads.remove(key)
                    true
                } else {
                    false
                }
            }
            if (abandon) load.deferred.cancel(CancellationException("every caller left before the load started"))
        }
    }

    /** Forget every entry; loads in flight finish but are not stored. */
    fun clear() {
        synchronized(lock) {
            generation++
            entries.clear()
            total = 0
        }
    }

    /** Clear and stop the loader scope — the owner is going away. */
    fun close() {
        clear()
        scope.cancel()
    }

    val size: Int get() = synchronized(lock) { entries.size }
    val bytes: Long get() = synchronized(lock) { total }

    /** Caller holds [lock]. The newest entry is never evicted, even if it alone exceeds the budget. */
    private fun put(key: String, value: ByteArray) {
        entries.remove(key)?.let { total -= it.size }
        entries[key] = value
        total += value.size
        val it = entries.entries.iterator()
        while (total > budgetBytes && it.hasNext()) {
            val e = it.next()
            if (e.key == key) continue
            total -= e.value.size
            it.remove()
        }
    }

    companion object {
        const val DEFAULT_CONCURRENCY = 4
    }
}
