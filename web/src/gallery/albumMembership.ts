/**
 * Regular-album membership across clients (O9).
 *
 * A manifest names its members by id, and the two clients disagree on which
 * id: web writes the IDB key (`photos.id` for a server-synced row, the blob id
 * for a photo this browser uploaded), Android writes the photo's
 * `encrypted_blob_id`. On the live server the two never coincide, so a photo
 * added to an album on one client was invisible in it on the other.
 *
 * Readers therefore accept **any** of a photo's ids, and removal drops all of
 * them. Writers are unchanged — old manifests from either client keep working,
 * and no manifest has to be rewritten. Android mirrors this rule in
 * `AlbumRepository`.
 */
import type { CachedPhoto } from "../db";

export type AlbumKeySource = Pick<CachedPhoto, "blobId"> &
  Partial<Pick<CachedPhoto, "serverPhotoId" | "storageBlobId">>;

/** Every id a manifest may use for `p`: IDB key, server photo id, encrypted blob id. */
export function photoAlbumKeys(p: AlbumKeySource): string[] {
  const keys = new Set<string>([p.blobId]);
  if (p.serverPhotoId) keys.add(p.serverPhotoId);
  if (p.storageBlobId) keys.add(p.storageBlobId);
  return [...keys];
}

/** Whether a manifest's `members` name `p` under any of its ids. */
export function isAlbumMember(members: ReadonlySet<string>, p: AlbumKeySource): boolean {
  return photoAlbumKeys(p).some((k) => members.has(k));
}

/** `ids` without any id of `photos` — what "remove from album" must write. */
export function withoutPhotos(ids: string[], photos: AlbumKeySource[]): string[] {
  if (photos.length === 0) return ids;
  const drop = new Set(photos.flatMap(photoAlbumKeys));
  return ids.filter((id) => !drop.has(id));
}
