package com.simplephotos.data.sync

/**
 * Before a backup pass says how much it will encrypt, find out (N4, TODO §4g).
 *
 * After a re-login the phone's mirror is rebuilt and every local file is
 * PENDING again — 9,312 rows on 2026-12-01. Nothing was re-encrypted (5,181
 * were adopted from the server, 4,130 registered against a local twin, ONE
 * uploaded), but the pass announced all 9,312 as encryption work: the shared
 * banner read "Encrypting photos… n/9312" for half an hour. That is what the
 * owner reported as "re-encrypts everything".
 *
 * The triage hashes the candidates and asks the server about them in batches,
 * adopting what it already holds, BEFORE anything is reported. It works in
 * chunks so every chunk's adoptions are durable: a background run cut off at
 * Android's ~10 minute cap resumes where it stopped instead of re-hashing from
 * zero forever.
 *
 * Plain JVM class — file access, the database and the network are injected.
 */
class BackupTriage(
    /** sha256(file)[..6] as hex for this row, or null when it can't be read. */
    private val hashOf: suspend (Row) -> String?,
    /** Hashes a SYNCED row on this device already holds (loaded once per pass). */
    syncedHashes: Set<String>,
    private val lookup: ServerHashLookup,
    /** Adopt the server's copy: mark the row synced with these ids, collapse twins. */
    private val adopt: suspend (Row, String, HashLookup.Held) -> Unit,
    /**
     * Store the fresh hash on a not-yet-uploaded row the triage has DECIDED is not
     * on the server (a local twin, or a definitive "absent"). Never for an adopted
     * row or an unanswered one — the hash is what clears a device row for the
     * library grid (O10), so it must mean "verified".
     */
    private val remember: suspend (Row, String) -> Unit,
    private val chunkSize: Int = DEFAULT_CHUNK,
) {
    /** A candidate row. [askServer] mirrors the upload loop: rows with a server photo id never ask. */
    data class Row(val localId: String, val askServer: Boolean)

    data class Result(
        /** localId → content hash, valid for THIS pass only (a file can be edited in place). */
        val hashes: Map<String, String>,
        val adopted: Int,
        /** Content a synced row already holds: a registration, not an encryption. */
        val localTwins: Int,
        /** What the pass will really encrypt and upload. */
        val toUpload: Int,
        /** Could not be read; the upload loop decides (purge / fail) as before. */
        val unreadable: Int,
        val lookupRequests: Int,
    )

    private val synced = syncedHashes.toMutableSet()

    suspend fun run(rows: List<Row>): Result {
        val hashes = HashMap<String, String>()
        var adopted = 0
        var twins = 0
        var upload = 0
        var unreadable = 0
        for (chunk in rows.chunked(chunkSize)) {
            val hashed = chunk.mapNotNull { row ->
                val h = hashOf(row)
                if (h == null) unreadable++
                h?.let { row to it }
            }
            for ((row, h) in hashed) hashes[row.localId] = h
            lookup.prefetch(hashed.filter { (row, h) -> row.askServer && h !in synced }.map { it.second })
            // Decide FIRST, then remember (O10). The stored hash is a verdict, not a
            // cache: the library grid draws a device row only once it carries one,
            // and the banner counts it as encryption work. Writing it for the whole
            // chunk before the lookup made every chunk read as ~200 uploads until
            // adopted (the banner flickered once per chunk) and would clear a row the
            // server never answered for — possibly a Secure Gallery photo.
            for ((row, h) in hashed) {
                when {
                    h in synced -> {
                        twins++
                        remember(row, h)
                    }
                    !row.askServer -> {
                        upload++
                        remember(row, h)
                    }
                    else -> when (val answer = lookup.find(h)) {
                        is HashLookup.Held -> {
                            adopt(row, h, answer) // markSynced stores the hash
                            synced += h // a second local copy of it is now a twin
                            adopted++
                        }
                        HashLookup.Absent -> {
                            upload++
                            remember(row, h)
                        }
                        // No answer: the upload loop still tries (with [hashes]), but
                        // the row stays unverified — hidden — until the server names it.
                        HashLookup.Unknown -> upload++
                    }
                }
            }
        }
        return Result(hashes, adopted, twins, upload, unreadable, lookup.requests)
    }

    companion object {
        /** Big enough to batch the lookup, small enough to commit progress often. */
        const val DEFAULT_CHUNK = 200
    }
}
