package com.simplephotos.ui.screens.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** O2: the merge plan and review queue (mirrors web clusterMerge.test.ts). */
class ClusterMergeTest {
    private fun c(id: Long, label: String?, photos: Int) = MergeCandidate(id, label, photos)

    @Test
    fun `the named cluster remains even when smaller`() {
        val p = planMerge(listOf(c(1, null, 90), c(2, "Ann", 3), c(3, null, 10)))
        assertEquals(2L, p.targetId)
        assertEquals(listOf(2L, 1L, 3L), p.clusterIds)
        assertFalse(p.needsNamePick)
        assertEquals("Ann", p.keptName)
        assertNull(mergeLabel(p, null))
    }

    @Test
    fun `unnamed clusters keep the biggest then the oldest`() {
        assertEquals(9L, planMerge(listOf(c(5, null, 3), c(9, " ", 8))).targetId)
        assertEquals(5L, planMerge(listOf(c(9, null, 4), c(5, null, 4))).targetId)
    }

    @Test
    fun `two different names need a pick`() {
        val p = planMerge(listOf(c(1, "Ann", 5), c(2, "Anna", 9), c(3, "Ann", 1)))
        assertTrue(p.needsNamePick)
        assertEquals(listOf("Ann", "Anna"), p.names)
        assertNull(p.keptName)
        assertEquals("Ann", mergeLabel(p, "Ann"))
        assertThrows(IllegalArgumentException::class.java) { mergeLabel(p, null) }
        assertThrows(IllegalArgumentException::class.java) { mergeLabel(p, "Bob") }
    }

    @Test
    fun `a repeated id never reaches the server`() {
        // [5, 5] used to make the server delete person 5 (O2).
        assertThrows(IllegalArgumentException::class.java) { planMerge(listOf(c(5, null, 2), c(5, null, 2))) }
        assertEquals(listOf(5L, 6L), planMerge(listOf(c(5, null, 2), c(5, null, 2), c(6, null, 1))).clusterIds)
    }

    @Test
    fun `the dialog says how many, which name, and undo`() {
        val p = planMerge(listOf(c(1, null, 4), c(2, "Ann", 3), c(3, null, 2)))
        assertEquals("Merge 3 people?", mergeTitle(p, PEOPLE_NOUN))
        val body = mergeBody(p, PEOPLE_NOUN, null)
        assertTrue(body, "up to 9" in body && "“Ann”" in body && "undo" in body)
        assertTrue("one unnamed pet" in mergeBody(planMerge(listOf(c(1, null, 1), c(2, null, 1))), PETS_NOUN, null))
    }

    private data class P(override val targetId: Long, override val otherId: Long) : SuggestionPair

    @Test
    fun `queue walks, skips to the back, and drops answered pairs`() {
        var q = ReviewQueue(listOf(P(1, 2), P(1, 3), P(4, 5)))
        assertEquals(P(1, 2), q.current)
        q = q.skip()
        assertEquals(P(1, 3), q.current)
        q = q.dismissed(q.current!!).dismissed(P(5, 4))
        assertEquals(P(1, 2), q.current)
        assertEquals(1, q.remaining)
        assertSame(q, q.skip())
        assertNull(q.dismissed(P(2, 1)).current)
    }

    @Test
    fun `a merge drops every pair mentioning a merged-away cluster`() {
        val q = ReviewQueue(listOf(P(1, 2), P(2, 3), P(4, 2), P(1, 5), P(6, 7))).skip().withoutClusters(listOf(2L, 7L))
        assertEquals(listOf(P(1, 5)), q.pending + q.skipped)
    }

    @Test
    fun `pets screens speak of pets, people screens of people`() {
        assertEquals("Same pet?", ReviewKind.PET.title)
        assertEquals("Same pet", ReviewKind.PET.sameLabel)
        assertTrue("person" !in ReviewKind.PET.question)
        assertEquals("1 possible match — the same pet may be listed more than once.", ReviewKind.PET.bannerText(1))
        assertTrue(ReviewKind.FACE.bannerText(3).startsWith("3 possible matches — the same person"))
    }

    @Test
    fun `an unnamed pet is named by its species`() {
        assertEquals("Unknown dog", ReviewKind.PET.cardName(null, "dog"))
        assertEquals("Unknown cat", ReviewKind.PET.cardName(" ", "cat"))
        assertEquals("Unknown pet", ReviewKind.PET.cardName(null, ""))
        assertEquals("Henry", ReviewKind.PET.cardName("Henry", "dog"))
        assertEquals("Unknown person", ReviewKind.FACE.cardName(null, null))
    }
}
