/**
 * The only door to the IndexedDB `fullPhotos` cache (Q13).
 *
 * `fullPhotos` keeps decrypted full-size photos on disk across sessions so the
 * viewer opens instantly. That is fine for the main library and wrong for the
 * Secure Gallery: a secure photo's decrypted bytes must never outlive the
 * unlock (owner decision 12-09 — memory only). The viewer, its preloader and
 * the slideshow each used to write here on their own, and the viewer and
 * preloader both READ here before any unlock check, so a secure photo cached
 * once was served from disk from then on.
 *
 * Every write now asks {@link mayPersistFullPhoto}, which fails closed: a photo
 * is persisted only when the caller is NOT in a secure context AND the blob is
 * a main-library `db.photos` row (secure items never are). Either signal alone
 * refuses. {@link purgeUnownedFullPhotos} removes what older builds left behind.
 */
import { db, type CachedFullPhoto } from "../../db";
import { diagnosticLogger } from "../../utils/diagnosticLogger";

/** Larger media is never cached: it would sit on the JS heap and fill the quota. */
export const FULL_PHOTO_MAX_BYTES = 50 * 1024 * 1024;

export interface FullPhotoContext {
  /** Loaded from the Secure Gallery viewer or slideshow. */
  secure: boolean;
  /** The blob is a main-library `db.photos` row. */
  libraryRow: boolean;
}

export type FullPhotoEntry = Omit<CachedFullPhoto, "data" | "cachedAt"> & {
  /** A Blob is only read once it is known to be under the size cap. */
  data: ArrayBuffer | Blob;
};

export interface PurgeResult {
  scanned: number;
  purged: number;
  /** Why nothing was examined, or null when the purge ran. */
  refused: "empty-mirror" | null;
}

/** May this photo's decrypted bytes be written to disk? */
export function mayPersistFullPhoto(ctx: FullPhotoContext): boolean {
  return !ctx.secure && ctx.libraryRow;
}

/**
 * Cache a decrypted photo for next time, if {@link mayPersistFullPhoto} allows
 * it and it is under the size cap. Returns whether it was written. A failed
 * write is logged and otherwise harmless: the photo is already on screen.
 */
export async function persistFullPhoto(entry: FullPhotoEntry, ctx: FullPhotoContext): Promise<boolean> {
  if (!mayPersistFullPhoto(ctx)) return false;
  const size = entry.data instanceof ArrayBuffer ? entry.data.byteLength : entry.data.size;
  if (size >= FULL_PHOTO_MAX_BYTES) return false;
  try {
    const data = entry.data instanceof ArrayBuffer ? entry.data : await entry.data.arrayBuffer();
    await db.fullPhotos.put({ ...entry, data, cachedAt: Date.now() });
    return true;
  } catch (err: unknown) {
    diagnosticLogger.warn("FULL_PHOTO_CACHE", `Caching ${entry.photoId} failed`, {
      error: err instanceof Error ? err.message : String(err),
    });
    return false;
  }
}

/**
 * The cached full photo for `key`, or undefined. Never read in a secure
 * context: a leftover entry would show a secure photo without the unlock.
 */
export async function readFullPhoto(
  key: string,
  ctx: Pick<FullPhotoContext, "secure">,
): Promise<CachedFullPhoto | undefined> {
  if (ctx.secure) return undefined;
  try {
    return await db.fullPhotos.get(key);
  } catch (err: unknown) {
    diagnosticLogger.warn("FULL_PHOTO_CACHE", `Reading ${key} failed; downloading instead`, {
      error: err instanceof Error ? err.message : String(err),
    });
    return undefined;
  }
}

/** Keep a cached photo's crop in step after an edit, if it is cached at all. */
export async function updateFullPhotoCrop(key: string, cropData: string | undefined): Promise<void> {
  // `update` no-ops when the entry is absent, which is the behaviour we want.
  await db.fullPhotos.update(key, { cropData });
}

/** Drop the cached full photos for `keys` (e.g. photos just secured). */
export async function forgetFullPhotos(keys: string[]): Promise<void> {
  if (keys.length === 0) return;
  await db.fullPhotos.bulkDelete(keys);
}

/**
 * Delete every cached full photo whose key is not a main-library `db.photos`
 * row: Secure Gallery items (cached by older builds) and photos deleted or
 * secured since. Each is re-downloadable, so the worst a wrong purge costs is a
 * slower open.
 *
 * Refuses on an empty `db.photos`: that is a cold start or an evicted mirror,
 * not a library with nothing in it, and "no rows" would match every entry.
 */
export async function purgeUnownedFullPhotos(): Promise<PurgeResult> {
  const cachedKeys = (await db.fullPhotos.toCollection().primaryKeys()) as string[];
  if (cachedKeys.length === 0) return { scanned: 0, purged: 0, refused: null };

  if ((await db.photos.count()) === 0) {
    diagnosticLogger.warn(
      "FULL_PHOTO_CACHE",
      `Purge refused: the library mirror is empty (${cachedKeys.length} cached full photos kept)`,
    );
    return { scanned: 0, purged: 0, refused: "empty-mirror" };
  }

  const rows = await db.photos.bulkGet(cachedKeys);
  const unowned = cachedKeys.filter((_, i) => rows[i] === undefined);
  if (unowned.length > 0) await db.fullPhotos.bulkDelete(unowned);
  diagnosticLogger.info(
    "FULL_PHOTO_CACHE",
    `Purge: purged ${unowned.length} of ${cachedKeys.length} cached full photos (not library photos; re-downloaded on open)`,
  );
  return { scanned: cachedKeys.length, purged: unowned.length, refused: null };
}
