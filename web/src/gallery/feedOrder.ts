/**
 * Date-tie order shared by every web photo sorter (O9).
 *
 * A Save Copy keeps its original's capture date, so the two tie. A third photo
 * taken in the same second used to land between them: Dexie breaks a
 * `takenAt` tie on the (random) IDB key, the album comparators on `blobId`.
 * 34% of the live library sits in such tie groups. Breaking every date tie on
 * the **base name** — the filename minus one leading `Copy of ` — then the
 * filename, then the id, makes a copy and its original neighbours.
 *
 * Same rule as the server (`photos::utils::copy_base_name`, the `/api/photos`
 * and secure feed orders) and Android (`copyBaseName`). Code-unit comparison,
 * like SQLite's BINARY collation, so all three agree on the order.
 */
import type { CachedPhoto } from "../db";

/** The prefix the server's Save Copy gives a copy's filename. */
export const COPY_PREFIX = "Copy of ";

/** `filename` minus ONE leading {@link COPY_PREFIX}; case-sensitive. */
export function copyBaseName(filename: string): string {
  return filename.startsWith(COPY_PREFIX) ? filename.slice(COPY_PREFIX.length) : filename;
}

/** What the tie-break reads. */
export interface TieKey {
  filename?: string | null;
  blobId: string;
}

function codeUnitCompare(a: string, b: string): number {
  return a < b ? -1 : a > b ? 1 : 0;
}

/** Order inside a date tie: base name, then filename, then id (all ascending). */
export function compareDateTie(a: TieKey, b: TieKey): number {
  const fa = a.filename ?? "";
  const fb = b.filename ?? "";
  return (
    codeUnitCompare(copyBaseName(fa), copyBaseName(fb)) ||
    codeUnitCompare(fa, fb) ||
    codeUnitCompare(a.blobId, b.blobId)
  );
}

/** The main feed's order: newest capture first (missing = oldest), then {@link compareDateTie}. */
export function compareFeedNewestFirst(
  a: TieKey & { takenAt?: number | null },
  b: TieKey & { takenAt?: number | null },
): number {
  return (b.takenAt ?? 0) - (a.takenAt ?? 0) || compareDateTie(a, b);
}

/**
 * A new array in feed order. Dexie's `orderBy("takenAt").reverse()` is already
 * date-ordered, so this is a near-linear pass that only settles the ties.
 */
export function sortFeedNewestFirst<T extends TieKey & { takenAt?: number | null }>(photos: T[]): T[] {
  return [...photos].sort(compareFeedNewestFirst);
}

/**
 * The main grid's burst collapse: one tile per burst (its first frame in feed
 * order, with `_burstCount`), then feed order. Copies frames instead of
 * mutating them — the objects are shared with the live query cache, and a
 * stale `_burstCount` stamped onto a cached object kept showing a burst badge
 * after the group shrank.
 */
export function collapseFeedBursts(photos: CachedPhoto[]): (CachedPhoto & { _burstCount?: number })[] {
  const burstGroups = new Map<string, CachedPhoto[]>();
  const result: (CachedPhoto & { _burstCount?: number })[] = [];
  for (const photo of photos) {
    if (photo.burstId) {
      const group = burstGroups.get(photo.burstId);
      if (group) group.push(photo);
      else burstGroups.set(photo.burstId, [photo]);
    } else {
      result.push(photo);
    }
  }
  for (const [, frames] of burstGroups) {
    result.push({ ...frames[0], _burstCount: frames.length });
  }
  result.sort(compareFeedNewestFirst);
  return result;
}
