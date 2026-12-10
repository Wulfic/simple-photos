/**
 * Secure smart album definitions — the built-in synthetic albums that appear in
 * the Secure Albums section (Recently Added / Photos / GIFs / Videos / Audio),
 * derived entirely from the Secure Gallery feed. Nothing is stored server-side;
 * membership is a pure function of each item's `media_type` — except Recently
 * Added (Q8), which is the main library's rule: the 100 most recently added tiles.
 *
 * Mirrors Android `SecureSmartAlbums.kt`; the two test files share vectors.
 *
 * These deliberately use a `secure-smart-*` namespace so they never collide with
 * the main gallery's `smart-*` ids (wired into `useAlbumPhotos`/`AlbumDetail`
 * routing and the secure-add picker).
 */
import type { SecureGalleryItem } from "../api/galleries";

export type SecureSmartAlbumDef = {
  id: string;
  label: string;
  filter: (item: SecureGalleryItem) => boolean;
  /**
   * Set: order by `added_at` DESC (when the photo entered Secure) instead of
   * the feed's date order, and keep only the first {@link RECENT_TILE_LIMIT}
   * tiles (Q8). Absent: the feed's order, every member.
   */
  recent?: true;
};

/** Tiles in Recently Added — the main library's `smart-recent` limit. */
export const RECENT_TILE_LIMIT = 100;

/**
 * Ordered so tiles render Recently Added → Photos → GIFs → Videos → Audio
 * (Recently Added is pinned first, like the main library's).
 *
 * `secure-smart-photos` mirrors the main gallery's `smart-photos`: it includes
 * GIFs, and a NULL `media_type` (backup servers where the clone `photos` row is
 * absent) falls back here so nothing silently vanishes from the union view.
 */
export const SECURE_SMART_ALBUM_DEFS: SecureSmartAlbumDef[] = [
  // No "Secure Gallery" smart album any more (L1): the Secure Gallery is a real
  // gallery the server always lists, and these are filters over its items.
  { id: "secure-smart-recent", label: "Recently Added", filter: () => true, recent: true },
  {
    id: "secure-smart-photos",
    label: "Photos",
    filter: (i) =>
      i.media_type === "photo" || i.media_type === "gif" || i.media_type == null,
  },
  { id: "secure-smart-gifs", label: "GIFs", filter: (i) => i.media_type === "gif" },
  {
    id: "secure-smart-videos",
    label: "Videos",
    filter: (i) => i.media_type === "video",
  },
  { id: "secure-smart-audio", label: "Audio", filter: (i) => i.media_type === "audio" },
];

const SECURE_SMART_IDS = new Set(SECURE_SMART_ALBUM_DEFS.map((d) => d.id));

/** True when `id` names one of the built-in secure smart albums. */
export function isSecureSmartAlbum(id: string | undefined | null): boolean {
  return !!id && SECURE_SMART_IDS.has(id);
}

/** Look up a smart-album definition by id (undefined for non-smart ids). */
export function secureSmartAlbumDef(id: string): SecureSmartAlbumDef | undefined {
  return SECURE_SMART_ALBUM_DEFS.find((d) => d.id === id);
}

export type SecureSmartAlbum = {
  id: string;
  label: string;
  count: number;
  /** Newest matching item — its thumbnail becomes the album cover. */
  coverItem: SecureGalleryItem;
};

/**
 * Recently Added's members (Q8): stable-sorted by `added_at` DESC, then the
 * first {@link RECENT_TILE_LIMIT} TILES — a burst is one tile, as on screen —
 * with every frame of a kept burst, so the page's burst collapse and its frame
 * badge still see the whole burst. A burst first reached past the limit is
 * dropped whole.
 *
 * `added_at` is compared as text: it is RFC 3339 UTC from the server, whose own
 * `ORDER BY gi.added_at` compares it the same way; ties keep the feed's order.
 */
function recentlyAdded(items: SecureGalleryItem[]): SecureGalleryItem[] {
  const byAdded = [...items].sort((a, b) =>
    a.added_at === b.added_at ? 0 : a.added_at < b.added_at ? 1 : -1,
  );
  const kept = new Set<string>();
  const out: SecureGalleryItem[] = [];
  for (const it of byAdded) {
    const tile = it.burst_id ? `burst:${it.burst_id}` : `item:${it.id}`;
    if (!kept.has(tile)) {
      if (kept.size >= RECENT_TILE_LIMIT) continue;
      kept.add(tile);
    }
    out.push(it);
  }
  return out;
}

/** Tiles in a member list: a burst counts once. */
function tileCount(items: SecureGalleryItem[]): number {
  const bursts = new Set<string>();
  let n = 0;
  for (const it of items) {
    if (!it.burst_id) n++;
    else if (!bursts.has(it.burst_id)) {
      bursts.add(it.burst_id);
      n++;
    }
  }
  return n;
}

/**
 * Compute the visible secure smart albums from the aggregate item feed.
 *
 * Only albums with at least one matching item are returned (empty types never
 * render a tile). `items` is assumed to already be in the server's feed order —
 * the photo's date, newest first (TODO §4c P2; it was `added_at DESC`) — so the
 * first match for each def is the newest photo and is used as the cover. `count` is the raw membership count (bursts NOT collapsed),
 * matching how real secure-album cards show `item_count`.
 *
 * Recently Added is the exception, like the main library's: its count is the
 * tiles it shows (≤ {@link RECENT_TILE_LIMIT}) and its cover the newest added.
 */
export function computeSecureSmartAlbums(
  items: SecureGalleryItem[]
): SecureSmartAlbum[] {
  const result: SecureSmartAlbum[] = [];
  for (const def of SECURE_SMART_ALBUM_DEFS) {
    if (def.recent) {
      const members = recentlyAdded(items);
      if (members.length > 0) {
        result.push({ id: def.id, label: def.label, count: tileCount(members), coverItem: members[0] });
      }
      continue;
    }
    let count = 0;
    let coverItem: SecureGalleryItem | undefined;
    for (const it of items) {
      if (!def.filter(it)) continue;
      count++;
      if (!coverItem) coverItem = it; // first match = newest (feed is date DESC)
    }
    if (count > 0 && coverItem) {
      result.push({ id: def.id, label: def.label, count, coverItem });
    }
  }
  return result;
}

/** Filter the aggregate feed down to a single smart album's members. */
export function filterSecureSmartAlbum(
  items: SecureGalleryItem[],
  id: string
): SecureGalleryItem[] {
  const def = secureSmartAlbumDef(id);
  if (!def) return [];
  return def.recent ? recentlyAdded(items) : items.filter(def.filter);
}
