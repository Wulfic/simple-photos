/**
 * People / Pets merge logic (TODO.md §1 O2) — pure, JVM-testable. Mirrors web
 * `gallery/clusterMerge.ts`; the screens only render what this decides.
 *
 * The server merges `cluster_ids[1..]` into `cluster_ids[0]` and keeps an
 * explicit `label`, else the target's name, else the first named source's
 * (`server/src/ai/merge.rs`). The target rule is the suggestions endpoint's
 * (`choose_target`): named first, then more photos, then the older (lower) id.
 */
package com.simplephotos.ui.screens.library

data class MergeCandidate(val id: Long, val label: String?, val photoCount: Int)

data class MergePlan(
    /** The cluster that remains. */
    val targetId: Long,
    /** Target first — the order the server expects. */
    val clusterIds: List<Long>,
    /** Distinct names among the selection, in selection order. */
    val names: List<String>,
    /** Photos across the selection (an upper bound — a shared photo counts twice). */
    val photoCount: Int,
) {
    /** Two or more different names: the user must pick which one is kept. */
    val needsNamePick: Boolean get() = names.size > 1
    /** The name kept when no pick is needed (null = stays unnamed). */
    val keptName: String? get() = names.singleOrNull()
}

private fun cleanName(label: String?): String? = label?.trim()?.takeIf { it.isNotEmpty() }

/** Which of two clusters should remain. */
fun preferAsTarget(a: MergeCandidate, b: MergeCandidate): MergeCandidate {
    val named = { c: MergeCandidate -> if (cleanName(c.label) != null) 1 else 0 }
    if (named(a) != named(b)) return if (named(a) > named(b)) a else b
    if (a.photoCount != b.photoCount) return if (a.photoCount > b.photoCount) a else b
    return if (a.id <= b.id) a else b
}

/** Plan a merge of the selection. Throws on fewer than two distinct clusters. */
fun planMerge(selected: List<MergeCandidate>): MergePlan {
    val unique = selected.distinctBy { it.id }
    require(unique.size >= 2) { "A merge needs at least two clusters" }
    val target = unique.reduce(::preferAsTarget)
    return MergePlan(
        targetId = target.id,
        clusterIds = listOf(target.id) + unique.filter { it.id != target.id }.map { it.id },
        names = unique.mapNotNull { cleanName(it.label) }.distinct(),
        photoCount = unique.sumOf { it.photoCount },
    )
}

/** The `label` to send: only when the user had to pick. */
fun mergeLabel(plan: MergePlan, picked: String?): String? {
    if (!plan.needsNamePick) return null
    require(picked != null && picked in plan.names) { "A name must be picked from the selection" }
    return picked
}

data class MergeNoun(val one: String, val many: String)

val PEOPLE_NOUN = MergeNoun("person", "people")
val PETS_NOUN = MergeNoun("pet", "pets")

fun mergeTitle(plan: MergePlan, noun: MergeNoun): String = "Merge ${plan.clusterIds.size} ${noun.many}?"

/** Says what changes, how many, and that it can be undone. */
fun mergeBody(plan: MergePlan, noun: MergeNoun, picked: String?): String {
    val name = if (plan.needsNamePick) picked else plan.keptName
    val under = if (name != null) "“$name”" else "one unnamed ${noun.one}"
    return "Their photos (up to ${plan.photoCount}) will be listed under $under. " +
        "No photos are deleted, and you can undo this from the message that follows."
}

// ── "Same person?" review queue ─────────────────────────────────────────────

/** The pair-level view of a suggestion: [targetId] remains on "Same person". */
interface SuggestionPair {
    val targetId: Long
    val otherId: Long
}

fun pairKey(p: SuggestionPair): Pair<Long, Long> = minOf(p.targetId, p.otherId) to maxOf(p.targetId, p.otherId)

/** Pairs not yet answered; [skipped] ones come back after the rest. */
data class ReviewQueue<P : SuggestionPair>(val pending: List<P>, val skipped: List<P> = emptyList()) {
    val current: P? get() = pending.firstOrNull() ?: skipped.firstOrNull()
    val remaining: Int get() = pending.size + skipped.size

    /** "Skip": move the current pair behind everything not yet seen. */
    fun skip(): ReviewQueue<P> = when {
        pending.isNotEmpty() -> ReviewQueue(pending.drop(1), skipped + pending.first())
        skipped.size > 1 -> ReviewQueue(emptyList(), skipped.drop(1) + skipped.first())
        else -> this
    }

    /** "Not the same": the pair is answered. */
    fun dismissed(pair: SuggestionPair): ReviewQueue<P> {
        val k = pairKey(pair)
        return ReviewQueue(pending.filter { pairKey(it) != k }, skipped.filter { pairKey(it) != k })
    }

    /** After a merge: pairs mentioning a merged-away cluster are stale. */
    fun withoutClusters(gone: Collection<Long>): ReviewQueue<P> {
        val keep = { p: P -> p.targetId !in gone && p.otherId !in gone }
        return ReviewQueue(pending.filter(keep), skipped.filter(keep))
    }
}

// ── Review screen copy, People vs Pets (O3) ──────────────────────────────────

enum class ReviewKind(
    val title: String,
    val question: String,
    val sameLabel: String,
    val listName: String,
    private val who: String,
) {
    FACE(
        "Same person?",
        "Are these the same person? Saying yes puts all their photos under one person.",
        "Same person",
        "People",
        "person",
    ),
    PET(
        "Same pet?",
        "Are these the same pet? Saying yes puts all their photos under one pet.",
        "Same pet",
        "Pets",
        "pet",
    ),
    ;

    /** The list-screen banner for [n] pending pairs. */
    fun bannerText(n: Int): String =
        "$n possible ${if (n == 1) "match" else "matches"} — the same $who may be listed more than once."

    /** A card's name: the label, else "Unknown person" / "Unknown dog". */
    fun cardName(label: String?, species: String?): String = when {
        !label.isNullOrBlank() -> label
        this == FACE -> "Unknown person"
        else -> "Unknown ${species?.ifBlank { null } ?: "pet"}"
    }
}
