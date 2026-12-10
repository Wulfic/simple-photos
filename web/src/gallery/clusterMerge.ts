/**
 * People / Pets merge logic (TODO.md §1 O2) — pure, so it is testable in the
 * node-only vitest setup. The views only render what this decides.
 *
 * The server merges `cluster_ids[1..]` into `cluster_ids[0]` and keeps an
 * explicit `label`, else the target's name, else the first named source's
 * (`server/src/ai/merge.rs`). The target rule here is the same one the
 * suggestions endpoint uses (`choose_target`): named first, then more photos,
 * then the older (lower) id — so a person's page and URL survive the merge
 * whenever possible.
 */

export interface MergeCandidate {
  id: number;
  label: string | null;
  photoCount: number;
}

export interface MergePlan {
  /** The cluster that remains. */
  targetId: number;
  /** Target first — the order the server expects. */
  clusterIds: number[];
  /** Distinct names among the selection, in selection order. */
  names: string[];
  /** True when the selection carries two or more different names: the user
   *  must pick which one the merged cluster keeps. */
  needsNamePick: boolean;
  /** The name kept when no pick is needed (null = stays unnamed). */
  keptName: string | null;
  /** Photos across the selection (an upper bound — a shared photo counts twice). */
  photoCount: number;
}

const cleanName = (label: string | null): string | null => {
  const t = (label ?? "").trim();
  return t ? t : null;
};

/** Which of two clusters should remain. */
export function preferAsTarget(a: MergeCandidate, b: MergeCandidate): MergeCandidate {
  const named = (c: MergeCandidate) => (cleanName(c.label) ? 1 : 0);
  if (named(a) !== named(b)) return named(a) > named(b) ? a : b;
  if (a.photoCount !== b.photoCount) return a.photoCount > b.photoCount ? a : b;
  return a.id <= b.id ? a : b;
}

/** Plan a merge of the selected clusters. Throws on fewer than two distinct. */
export function planMerge(selected: MergeCandidate[]): MergePlan {
  const seen = new Set<number>();
  const unique = selected.filter((c) => (seen.has(c.id) ? false : (seen.add(c.id), true)));
  if (unique.length < 2) throw new Error("planMerge needs at least two clusters");
  const target = unique.reduce(preferAsTarget);
  const names: string[] = [];
  for (const c of unique) {
    const n = cleanName(c.label);
    if (n && !names.includes(n)) names.push(n);
  }
  return {
    targetId: target.id,
    clusterIds: [target.id, ...unique.filter((c) => c.id !== target.id).map((c) => c.id)],
    names,
    needsNamePick: names.length > 1,
    keptName: names.length === 1 ? names[0] : null,
    photoCount: unique.reduce((n, c) => n + c.photoCount, 0),
  };
}

/** The `label` to send: only when the user had to pick (otherwise the server's
 *  rule — target's name, else the first named source's — gives `keptName`). */
export function mergeLabel(plan: MergePlan, picked: string | null): string | undefined {
  if (!plan.needsNamePick) return undefined;
  if (!picked || !plan.names.includes(picked)) {
    throw new Error("A name must be picked from the selection");
  }
  return picked;
}

export interface MergeNoun {
  one: string;
  many: string;
}

export const PEOPLE_NOUN: MergeNoun = { one: "person", many: "people" };
export const PETS_NOUN: MergeNoun = { one: "pet", many: "pets" };

/** Dialog title: "Merge 3 people?" */
export function mergeTitle(plan: MergePlan, noun: MergeNoun): string {
  return `Merge ${plan.clusterIds.length} ${noun.many}?`;
}

/** Dialog body: says what changes, how many, and that it can be undone. */
export function mergeBody(plan: MergePlan, noun: MergeNoun, picked: string | null): string {
  const name = plan.needsNamePick ? picked : plan.keptName;
  const as = name ? `“${name}”` : `one unnamed ${noun.one}`;
  return (
    `Their photos (up to ${plan.photoCount}) will be listed under ${as}. ` +
    `No photos are deleted, and you can undo this from the message that follows.`
  );
}

// ── "Same person?" review queue ─────────────────────────────────────────

export interface SuggestionSide {
  id: number;
}

export interface SuggestionPair<S extends SuggestionSide = SuggestionSide> {
  target: S;
  other: S;
  similarity: number;
}

export const pairKey = (p: SuggestionPair): string => {
  const [a, b] = [p.target.id, p.other.id].sort((x, y) => x - y);
  return `${a}-${b}`;
};

export interface ReviewQueue<P extends SuggestionPair> {
  pending: P[];
  /** Pairs skipped this visit — offered again after the rest. */
  skipped: P[];
}

export function newQueue<P extends SuggestionPair>(pairs: P[]): ReviewQueue<P> {
  return { pending: [...pairs], skipped: [] };
}

/** The pair to show, or null when the queue is done. */
export function current<P extends SuggestionPair>(q: ReviewQueue<P>): P | null {
  return q.pending[0] ?? q.skipped[0] ?? null;
}

export function remaining<P extends SuggestionPair>(q: ReviewQueue<P>): number {
  return q.pending.length + q.skipped.length;
}

/** "Skip": move the current pair behind everything not yet seen. */
export function skip<P extends SuggestionPair>(q: ReviewQueue<P>): ReviewQueue<P> {
  if (q.pending.length > 0) {
    const [head, ...rest] = q.pending;
    return { pending: rest, skipped: [...q.skipped, head] };
  }
  if (q.skipped.length > 1) {
    const [head, ...rest] = q.skipped;
    return { pending: [], skipped: [...rest, head] };
  }
  return q;
}

/** "Not the same": the pair is answered. */
export function dismissed<P extends SuggestionPair>(q: ReviewQueue<P>, pair: P): ReviewQueue<P> {
  const k = pairKey(pair);
  return {
    pending: q.pending.filter((p) => pairKey(p) !== k),
    skipped: q.skipped.filter((p) => pairKey(p) !== k),
  };
}

/** After a merge: the merged-away clusters no longer exist. Every pair that
 *  mentions one is stale (its similarity was computed for a person that is
 *  gone) and is dropped; asking the server again recomputes them. */
export function withoutClusters<P extends SuggestionPair>(
  q: ReviewQueue<P>,
  gone: number[],
): ReviewQueue<P> {
  const g = new Set(gone);
  const keep = (p: P) => !g.has(p.target.id) && !g.has(p.other.id);
  return { pending: q.pending.filter(keep), skipped: q.skipped.filter(keep) };
}

// ── Review screen copy, People vs Pets (O3) ─────────────────────────────

export type ReviewKind = "face" | "pet";

export interface ReviewCopy {
  /** Screen title, e.g. "Same person?". */
  title: string;
  question: string;
  sameLabel: string;
  listPath: string;
  listName: string;
  suggestionsPath: string;
}

export function reviewCopy(kind: ReviewKind): ReviewCopy {
  return kind === "face"
    ? {
        title: "Same person?",
        question: "Are these the same person? Saying yes puts all their photos under one person.",
        sameLabel: "Same person",
        listPath: "/albums/smart-people",
        listName: "People",
        suggestionsPath: "/albums/smart-people/suggestions",
      }
    : {
        title: "Same pet?",
        question: "Are these the same pet? Saying yes puts all their photos under one pet.",
        sameLabel: "Same pet",
        listPath: "/albums/smart-pets",
        listName: "Pets",
        suggestionsPath: "/albums/smart-pets/suggestions",
      };
}

/** Name on a suggestion card: the label, else "Unknown Person" / "Unknown dog". */
export function cardName(kind: ReviewKind, c: { label: string | null; species?: string }): string {
  if (c.label && c.label.trim()) return c.label;
  return kind === "face" ? "Unknown Person" : `Unknown ${c.species ?? "pet"}`;
}

/** The list-screen banner, e.g. "3 possible matches — the same pet may be listed more than once." */
export function bannerText(kind: ReviewKind, n: number): string {
  const who = kind === "face" ? "person" : "pet";
  return `${n} possible ${n === 1 ? "match" : "matches"} — the same ${who} may be listed more than once.`;
}
