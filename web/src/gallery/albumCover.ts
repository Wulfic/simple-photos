/**
 * A user album's cover (Q4). The manifest has always carried
 * `cover_photo_blob_id` (set to the first photo ever added) but every album
 * list showed `photoBlobIds[0]` instead, so a cover could not be chosen.
 *
 * The chosen cover is shown while it is still a member; otherwise the album
 * falls back to its first member, as before. Ids follow O9: a manifest may
 * name a photo by any of its ids, so the cover is written under the id the
 * manifest already lists the photo by. Android mirrors this in
 * `AlbumCover.kt`.
 */
import { photoAlbumKeys, type AlbumKeySource } from "./albumMembership";

export interface CoverSource {
  photoBlobIds: string[];
  coverPhotoBlobId?: string | null;
}

/** Ids to try, in order, for the album's cover thumbnail. */
export function albumCoverCandidates(album: CoverSource): string[] {
  const out: string[] = [];
  const cover = album.coverPhotoBlobId;
  if (cover && album.photoBlobIds.includes(cover)) out.push(cover);
  const first = album.photoBlobIds[0];
  if (first && first !== cover) out.push(first);
  return out;
}

/**
 * The id to store as the cover for `photo`: the one the manifest lists it by,
 * or `undefined` when it is not a member (refuse — a cover outside the album
 * would never be shown and would hide the fallback's reason).
 */
export function coverKeyFor(members: string[], photo: AlbumKeySource): string | undefined {
  const set = new Set(members);
  return photoAlbumKeys(photo).find((k) => set.has(k));
}
