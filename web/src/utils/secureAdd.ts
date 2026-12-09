/**
 * Shared logic for moving photos into a secure (encrypted) album.
 *
 * Extracted from SecureGallery so the new cross-page "Add Photos" flow (browse
 * your regular/smart albums, multi-select, then add) can reuse the exact same
 * server add + IndexedDB bookkeeping that the old inline picker used. Since
 * server migration 044 the album holds the photo itself rather than a clone.
 */
import { api } from "../api/client";
import { db } from "../db";
import type { CachedPhoto } from "../db";
import { saveAlbumManifest } from "./albumManifest";
import { expandBurstSelection } from "./burstExpand";
import { photoAlbumKeys } from "../gallery/albumMembership";
import { forgetFullPhotos } from "../gallery/cache/fullPhotoStore";

/** Outcome of a secure-add batch. `failed` photos stayed in the regular gallery. */
export interface SecureAddResult {
  /** Photos successfully moved into the secure gallery. */
  added: number;
  /** Photos that could not be secured — they remain visible in the gallery. */
  failed: number;
}

/**
 * Resilient batch runner. Applies `addOne` to every id, isolating each so one
 * failure never aborts the batch — that was the #16 leak: a single throw (or a
 * response with no clone id) stopped the loop, leaving every *later* photo
 * un-secured yet still shown in the regular gallery ("most items removed but not
 * all"). Now every id is attempted; failures are logged and partitioned out.
 *
 * `addOne` resolves the new secure blob id on success, or `null` when the server
 * accepted the request but produced no clone (the photo was not actually moved).
 * Kept dependency-injected + pure of `api`/`db` so the resilience is unit-tested.
 */
export async function runSecureAddBatch(
  ids: string[],
  addOne: (blobId: string) => Promise<string | null>,
): Promise<{ added: string[]; failed: string[] }> {
  const added: string[] = [];
  const failed: string[] = [];

  for (const blobId of ids) {
    try {
      const newBlobId = await addOne(blobId);
      if (newBlobId) {
        added.push(blobId);
      } else {
        // Server returned no clone id — treat as not-moved so it isn't stripped
        // from the gallery while lacking a secure copy.
        console.warn(`[SECURE_ADD] No secure clone returned for ${blobId}; it stays in the regular gallery`); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
        failed.push(blobId);
      }
    } catch (err) {
      console.warn(`[SECURE_ADD] Failed to secure ${blobId}:`, err); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
      failed.push(blobId);
    }
  }

  return { added, failed };
}

/**
 * Human-readable toasts for a secure-add outcome. Split success/error so a
 * partial batch reports both "added N" and "M couldn't be secured" — the user
 * must be told when some photos remain (#16), never left thinking all moved.
 */
export function secureAddResultMessage(
  result: SecureAddResult,
  galleryName: string,
): { success?: string; error?: string } {
  const out: { success?: string; error?: string } = {};
  if (result.added > 0) {
    out.success = `Added ${result.added} photo${result.added !== 1 ? "s" : ""} to ${galleryName}`;
  }
  if (result.failed > 0) {
    out.error = `${result.failed} photo${result.failed !== 1 ? "s" : ""} couldn't be secured and remain in your gallery`;
  }
  return out;
}

/** The server's answer to one secure add (only the fields the cache reads). */
export interface SecureAddResponse {
  new_blob_id: string;
  moved?: boolean;
  adopted?: boolean;
}

/**
 * The IndexedDB entry the secure tile should find under the published id, or
 * `null` when nothing needs writing.
 *
 * A **moved** (or adopted) item is the user's own photo, so its cache entry is
 * the original's entry unchanged: same server photo id, same storage blob. The
 * legacy rewrite below assumed a clone with a `photos` row keyed by the new id;
 * applied to a moved server-side photo it would point the tile's thumbnail at
 * `/api/photos/<blob id>`, which does not exist. When the published id equals
 * the id the client sent there is nothing to write — the caller then drops the
 * original's entry so it leaves the main grid at once, and the tile falls back
 * to the server's encrypted thumbnail.
 *
 * Pure so the branch is unit-tested without IndexedDB.
 */
export function secureCacheEntry(
  original: CachedPhoto | undefined,
  sentBlobId: string,
  response: SecureAddResponse,
): CachedPhoto | null {
  if (!original || response.new_blob_id === sentBlobId) return null;
  if (response.moved || response.adopted) {
    // Keyed by the published id, which IS the storage blob (storageBlobId
    // defaults to blobId); the server photo id stays the original's.
    return { ...original, blobId: response.new_blob_id, storageBlobId: undefined };
  }
  // Legacy server (pre-044): an independent clone under a new blob id.
  // Server-side photos got a photos row keyed by that id; the clone owns its
  // blob, so storageBlobId is cleared.
  return {
    ...original,
    blobId: response.new_blob_id,
    serverPhotoId: original.serverSide ? response.new_blob_id : original.serverPhotoId,
    storageBlobId: undefined,
  };
}

/**
 * Move one photo into a secure gallery and make the secure tile's cache entry
 * resolve (see {@link secureCacheEntry}). Returns the published blob id, or
 * `null` when the server reported none (the photo was not moved).
 */
async function addOneToSecureGallery(
  galleryId: string,
  blobId: string,
): Promise<string | null> {
  const response = await api.secureGalleries.addItem(galleryId, blobId);
  if (!response.new_blob_id) return null;

  const entry = secureCacheEntry(await db.photos.get(blobId), blobId, response);
  if (entry) await db.photos.put(entry);
  return response.new_blob_id;
}

/**
 * Add a set of photos (by blob ID) to a secure gallery.
 *
 * Each photo is secured independently (see {@link runSecureAddBatch}); the ones
 * that succeed then have their originals removed from the local cache and from
 * every regular album manifest. Cleanup runs on the succeeded set even when part
 * of the batch failed, so a partial move still tidies up what it did secure.
 *
 * Returns how many photos were added vs. left behind.
 */
export async function addPhotosToSecureGallery(
  galleryId: string,
  blobIds: string[],
): Promise<SecureAddResult> {
  // A selected burst representative stands in for its whole stack — pull in the
  // rest of the frames so the entire burst moves into the secure album, not
  // just the cover frame.
  const expanded = await expandBurstSelection(blobIds);

  const { added, failed } = await runSecureAddBatch(expanded, (blobId) =>
    addOneToSecureGallery(galleryId, blobId),
  );

  // Their decrypted full-size copies leave the on-disk cache with them: a
  // secure photo's bytes must not outlive the unlock (Q13). Copies are cached
  // under their storage blob id, so forget that key too — read before delete.
  const rows = await db.photos.bulkGet(added);
  const storageIds = rows.flatMap((r) => (r?.storageBlobId ? [r.storageBlobId] : []));
  // Remove the successfully-secured originals from the local cache so they
  // vanish from the main gallery immediately (the server's secureBlobIds
  // endpoint also hides them, but that depends on polling).
  for (const origId of added) {
    await db.photos.delete(origId);
  }
  await forgetFullPhotos([...added, ...storageIds]);

  // A photo moved to a secure album should no longer appear in any regular album.
  await removePhotosFromRegularAlbums(new Set(added));

  return { added: added.length, failed: failed.length };
}

/**
 * Remove a set of blob IDs from every regular album and update the
 * corresponding album manifests on the server + local IndexedDB. Also clears
 * the albumIds on the photo records themselves.
 */
export async function removePhotosFromRegularAlbums(blobIds: Set<string>): Promise<void> {
  const allAlbums = await db.albums.toArray();
  // A manifest may name a photo by any of its ids (O9) — drop them all.
  const rows = await db.photos.bulkGet([...blobIds]);
  const drop = new Set<string>(blobIds);
  for (const row of rows) if (row) for (const k of photoAlbumKeys(row)) drop.add(k);

  for (const album of allAlbums) {
    const before = album.photoBlobIds.length;
    const updated = album.photoBlobIds.filter((id) => !drop.has(id));
    if (updated.length === before) continue; // nothing to change

    // Determine cover: clear it if the cover photo was removed
    const cover =
      album.coverPhotoBlobId && drop.has(album.coverPhotoBlobId)
        ? updated[0] || undefined
        : album.coverPhotoBlobId;

    // Write the manifest with the blob IDs removed (upload-then-delete, so a
    // failure can never leave the album with no manifest at all).
    await saveAlbumManifest({
      ...album,
      photoBlobIds: updated,
      coverPhotoBlobId: cover,
    });
  }

  // Clear albumIds on each photo so the gallery / album views stay consistent
  for (const blobId of blobIds) {
    const photo = await db.photos.get(blobId);
    if (photo && photo.albumIds.length > 0) {
      await db.photos.update(blobId, { albumIds: [] });
    }
  }
}
