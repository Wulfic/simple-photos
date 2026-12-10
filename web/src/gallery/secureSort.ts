/**
 * Secure album sort (N9) — the regular albums' Date/Name sort (#52) applied to
 * secure feed items. Same comparator (`compareAlbumPhotos`), so the two can
 * never disagree on what "Name ↑" means.
 *
 * `null` (the user has not chosen) keeps the feed's own order, which the server
 * already makes date-desc — the control's default.
 */
import type { SecureGalleryItem } from "../api/galleries";
import { compareAlbumPhotos, type AlbumSort, type AlbumSortKey } from "./albumSort";

function keyOf(it: SecureGalleryItem): AlbumSortKey {
  const ms = it.taken_at ? Date.parse(it.taken_at) : NaN;
  return {
    takenAt: Number.isFinite(ms) ? ms : 0,
    filename: it.filename ?? "",
    blobId: it.id,
  };
}

/** A new, sorted array — never mutates the feed. */
export function sortSecureItems<T extends SecureGalleryItem>(items: T[], sort: AlbumSort | null): T[] {
  if (!sort) return items;
  return items
    .map((it) => ({ it, key: keyOf(it) }))
    .sort((a, b) => compareAlbumPhotos(a.key, b.key, sort))
    .map(({ it }) => it);
}
