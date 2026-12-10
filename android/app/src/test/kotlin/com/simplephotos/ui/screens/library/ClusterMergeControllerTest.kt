package com.simplephotos.ui.screens.library

import com.simplephotos.data.remote.dto.ClusterMergeResult
import com.simplephotos.data.remote.dto.ClusterMergeUndoResult
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** O2: the merge flow the People/Pets/Suggestions screens drive. `runBlocking`
 *  as in ClusterRenameTest — nothing here delays. */
class ClusterMergeControllerTest {

    private class Fake(var mergeFails: Exception? = null, var undoFails: Exception? = null) {
        val merges = mutableListOf<Pair<List<Long>, String?>>()
        val undos = mutableListOf<String>()
        val reports = mutableListOf<String>()
        fun controller() = ClusterMergeController(
            PEOPLE_NOUN,
            merge = { ids, label ->
                merges += ids to label
                mergeFails?.let { throw it }
                ClusterMergeResult(mergedInto = ids.first(), photoCount = 4, mergeId = "m1", label = "Ann")
            },
            undoMerge = { id ->
                undos += id
                undoFails?.let { throw it }
                ClusterMergeUndoResult(id, 1, 2, 0, true)
            },
            report = { event, _ -> reports += event },
        )
    }

    private fun c(id: Long, label: String?, photos: Int) = MergeCandidate(id, label, photos)

    @Test
    fun `confirm sends the target first and offers Undo`() = runBlocking {
        val f = Fake()
        val ctl = f.controller()
        ctl.start(listOf(c(1, null, 9), c(2, "Ann", 2)))
        val gone = ctl.confirm()
        assertEquals(listOf(listOf(2L, 1L) to null), f.merges)
        assertEquals(listOf(1L), gone)
        assertNull(ctl.plan)
        assertEquals(MergeMessage("Merged 2 people into “Ann”", "m1"), ctl.message)
    }

    @Test
    fun `a failed merge keeps the dialog open with the reason and logs it`() = runBlocking {
        val f = Fake(mergeFails = IOException("Each cluster may appear only once in a merge"))
        val ctl = f.controller()
        ctl.start(listOf(c(1, null, 9), c(2, null, 2)))
        assertNull(ctl.confirm())
        assertNotNull(ctl.plan)
        assertEquals("Each cluster may appear only once in a merge", ctl.error)
        assertEquals(listOf("merge failed"), f.reports)
        assertNull(ctl.message)
    }

    @Test
    fun `a name clash sends the picked name`() = runBlocking {
        val f = Fake()
        val ctl = f.controller()
        ctl.start(listOf(c(1, "Ann", 3), c(2, "Bob", 3)))
        assertEquals("Ann", ctl.picked)
        ctl.picked = "Bob"
        ctl.confirm()
        assertEquals("Bob", f.merges.single().second)
    }

    @Test
    fun `mergeNow merges at once but asks on a name clash`() = runBlocking {
        val f = Fake()
        val ctl = f.controller()
        assertEquals(listOf(5L), ctl.mergeNow(listOf(c(4, "Ann", 3), c(5, null, 1))))
        assertEquals(1, f.merges.size)

        assertNull(ctl.mergeNow(listOf(c(4, "Ann", 3), c(6, "Bob", 1))))
        assertEquals(1, f.merges.size) // nothing sent — the dialog asks first
        assertEquals(listOf("Ann", "Bob"), ctl.plan?.names)
    }

    @Test
    fun `undo reports success, and a failure says why`() = runBlocking {
        val f = Fake()
        val ctl = f.controller()
        assertEquals(true, ctl.undo("m1"))
        assertEquals(MergeMessage("Merge undone"), ctl.message)
        ctl.consumeMessage()
        f.undoFails = IOException("Merge m1 was already undone")
        assertEquals(false, ctl.undo("m1"))
        assertEquals("Couldn't undo the merge: Merge m1 was already undone", ctl.message?.text)
        assertEquals(listOf("undo failed"), f.reports)
    }
}
