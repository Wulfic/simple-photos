/**
 * Adding a selection to a SHARED album (TODO.md §2b Q12b) — the pure half.
 *
 * A selection is local IDB blob ids; the server shares by `photos.id`
 * (`CachedPhoto.serverPhotoId`). Rows without one (local-only edit copies,
 * client-encrypted blobs) can't be shared and are counted, not dropped
 * silently. Secure items never reach `db.photos`, so they land in that count
 * too, and the server refuses them again (`secure`) if one slips through.
 */
import type { SharedBatchResult } from "../types/sharing";

/** The fields of a cached photo row this module reads. */
export interface ShareableRow {
  serverPhotoId?: string;
}

export interface ShareRefs {
  /** Unique server photo ids, in selection order. */
  refs: string[];
  /** Selected items with no server photo id (or no cached row at all). */
  unshareable: number;
}

/** Map a selection (and its `db.photos.bulkGet` rows, same order) to refs. */
export function resolveShareRefs(
  blobIds: readonly string[],
  rows: ReadonlyArray<ShareableRow | undefined>,
): ShareRefs {
  const refs: string[] = [];
  const seen = new Set<string>();
  let unshareable = 0;
  blobIds.forEach((_, i) => {
    const ref = rows[i]?.serverPhotoId;
    if (!ref) {
      unshareable += 1;
      return;
    }
    if (seen.has(ref)) return;
    seen.add(ref);
    refs.push(ref);
  });
  return { refs, unshareable };
}

/** Split into calls the server accepts (1..=max refs each). */
export function chunkRefs(refs: readonly string[], max: number): string[][] {
  if (max < 1) throw new Error(`chunkRefs: max must be >= 1 (got ${max})`);
  const out: string[][] = [];
  for (let i = 0; i < refs.length; i += max) out.push(refs.slice(i, i + max));
  return out;
}

export interface SharedAddTotals {
  added: number;
  already: number;
  /** Refused by the server as Secure Gallery items. */
  secure: number;
  /** Refused by the server as not the caller's. */
  notOwned: number;
  /** Never sent: no server photo id (see {@link resolveShareRefs}). */
  unshareable: number;
}

/** Fold one batch response into the running totals. */
export function addBatch(t: SharedAddTotals, r: SharedBatchResult): SharedAddTotals {
  return {
    ...t,
    added: t.added + r.added,
    already: t.already + r.already,
    secure: t.secure + r.refused.filter((x) => x.reason === "secure").length,
    notOwned: t.notOwned + r.refused.filter((x) => x.reason !== "secure").length,
  };
}

/**
 * Send every chunk in order. A failed chunk stops the run and rethrows with
 * what already landed, so the toast can say so instead of "failed" alone.
 */
export async function sendInChunks(
  refs: readonly string[],
  unshareable: number,
  max: number,
  send: (chunk: string[]) => Promise<SharedBatchResult>,
): Promise<SharedAddTotals> {
  let totals: SharedAddTotals = { added: 0, already: 0, secure: 0, notOwned: 0, unshareable };
  for (const chunk of chunkRefs(refs, max)) {
    try {
      totals = addBatch(totals, await send(chunk));
    } catch (err: unknown) {
      const why = err instanceof Error ? err.message : String(err);
      throw new SharedAddError(`${why} (${totals.added} added before it failed)`, totals);
    }
  }
  return totals;
}

export class SharedAddError extends Error {
  constructor(message: string, readonly partial: SharedAddTotals) {
    super(message);
    this.name = "SharedAddError";
  }
}

function items(n: number): string {
  return `${n} item${n === 1 ? "" : "s"}`;
}

/** One toast line for the whole add: what landed, then what didn't and why. */
export function sharedAddMessage(
  t: SharedAddTotals,
  albumName: string,
): { tone: "success" | "info" | "error"; text: string } {
  const notes: string[] = [];
  if (t.already > 0) notes.push(`${t.already} already there`);
  const cant = t.unshareable + t.notOwned;
  if (cant > 0) notes.push(`${cant} can't be shared`);
  if (t.secure > 0) notes.push(`${t.secure} in Secure Gallery`);
  const tail = notes.length > 0 ? ` (${notes.join(", ")})` : "";
  if (t.added > 0) return { tone: "success", text: `Added ${items(t.added)} to ${albumName}${tail}` };
  if (t.already > 0 && cant === 0 && t.secure === 0) {
    return { tone: "info", text: `Already in ${albumName}` };
  }
  return { tone: "error", text: `Nothing added to ${albumName}${tail}` };
}
