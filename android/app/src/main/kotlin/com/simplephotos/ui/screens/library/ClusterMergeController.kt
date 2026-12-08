/**
 * The People/Pets merge flow's state (TODO.md §1 O2): the pending plan behind
 * the confirm dialog, the picked name, busy/error, and the message the screen
 * shows as a snackbar (with Undo after a merge). Owned by a ViewModel; the
 * network calls are injected so the whole flow is JVM-testable.
 */
package com.simplephotos.ui.screens.library

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.simplephotos.data.remote.dto.ClusterMergeResult
import com.simplephotos.data.remote.dto.ClusterMergeUndoResult
import kotlinx.coroutines.CancellationException

/** A snackbar to show; [undoMergeId] non-null ⇒ offer "Undo". */
data class MergeMessage(val text: String, val undoMergeId: String? = null)

class ClusterMergeController(
    private val noun: MergeNoun,
    private val merge: suspend (ids: List<Long>, label: String?) -> ClusterMergeResult,
    private val undoMerge: suspend (mergeId: String) -> ClusterMergeUndoResult,
    /** Logcat + client_logs for a failure (the owner's phone logs are the evidence). */
    private val report: suspend (event: String, fields: Map<String, String>) -> Unit,
) {
    /** Non-null while the confirm dialog is open. */
    var plan by mutableStateOf<MergePlan?>(null); private set
    var picked by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false); private set
    /** Shown inside the dialog; cleared on the next attempt. */
    var error by mutableStateOf<String?>(null); private set
    var message by mutableStateOf<MergeMessage?>(null); private set

    /** Open the confirm dialog for [items] (≥ 2 distinct). */
    fun start(items: List<MergeCandidate>) {
        val p = planMerge(items)
        picked = if (p.needsNamePick) p.names.first() else null
        error = null
        plan = p
    }

    fun cancel() {
        if (busy) return
        plan = null
        error = null
    }

    /** Run the open plan. Returns the merged-away ids, or null when it failed
     *  (the dialog stays open with [error]). */
    suspend fun confirm(): List<Long>? {
        val p = plan ?: return null
        busy = true
        error = null
        return try {
            val r = merge(p.clusterIds, mergeLabel(p, picked))
            plan = null
            val into = r.label?.let { " into “$it”" } ?: ""
            message = MergeMessage("Merged ${p.clusterIds.size} ${noun.many}$into", r.mergeId)
            p.clusterIds.filter { it != r.mergedInto }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
            report("merge failed", mapOf("ids" to p.clusterIds.joinToString(","), "error" to (error ?: "")))
            null
        } finally {
            busy = false
        }
    }

    /** "Same person" on a suggestion: merge at once unless the two carry
     *  different names — then the dialog asks which one (returns null). */
    suspend fun mergeNow(items: List<MergeCandidate>): List<Long>? {
        val p = planMerge(items)
        if (p.needsNamePick) {
            start(items)
            return null
        }
        error = null
        plan = p
        return confirm()
    }

    /** Returns true when undone (the caller reloads). */
    suspend fun undo(mergeId: String): Boolean = try {
        val r = undoMerge(mergeId)
        message = MergeMessage(
            if (r.skippedFaces > 0) "Merge undone. ${r.skippedFaces} moved since then stayed where they are."
            else "Merge undone",
        )
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val why = e.message ?: e.javaClass.simpleName
        message = MergeMessage("Couldn't undo the merge: $why")
        report("undo failed", mapOf("mergeId" to mergeId, "error" to why))
        false
    }

    fun consumeMessage() {
        message = null
    }
}
