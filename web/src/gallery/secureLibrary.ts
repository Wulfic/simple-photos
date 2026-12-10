/**
 * The Secure Gallery (L1, TODO.md §4f; server migration 048).
 *
 * Every secured photo lives in the user's one gallery of kind `library`; custom
 * secure albums are subsets of it. The page needs three decisions from that,
 * kept here so they are unit-tested without a DOM:
 *
 *  - which listed gallery is the Secure Gallery (and which are albums);
 *  - what kind of view is open (it decides which actions exist);
 *  - which Secure Gallery photos an album can still take.
 */
import { isSecureSmartAlbum } from "./secureSmartAlbums";

export interface ListedSecureGallery {
  id: string;
  /** `library` | `album`; absent on a server older than migration 048. */
  kind?: string | null;
}

export function splitSecureGalleries<G extends ListedSecureGallery>(
  galleries: ReadonlyArray<G>,
): { library: G | undefined; albums: G[] } {
  return {
    library: galleries.find((g) => g.kind === "library"),
    albums: galleries.filter((g) => g.kind !== "library"),
  };
}

/**
 * - `library`: the Secure Gallery — Import from the regular gallery; selection
 *   can be added to albums or moved out of Secure.
 * - `smart`: a filter over the Secure Gallery (Photos/GIFs/…) — same actions,
 *   minus Import.
 * - `album`: a custom album — add photos FROM the Secure Gallery; selection can
 *   be added to other albums or removed from this one; the album can be deleted.
 */
export type SecureViewKind = "library" | "smart" | "album";

export function secureViewKind(openId: string, libraryId: string | undefined): SecureViewKind {
  if (libraryId && openId === libraryId) return "library";
  if (isSecureSmartAlbum(openId)) return "smart";
  return "album";
}

/**
 * Secure Gallery photos not yet in the open album — what its "Add from Secure
 * Gallery" picker offers. Matched on `blob_id`: both feeds publish the same id
 * for one photo (the server's `SECURE_ITEM_PUBLISHED_BLOB_ID`).
 */
export function addableToAlbum<T extends { blob_id: string }>(
  libraryItems: ReadonlyArray<T>,
  albumItems: ReadonlyArray<{ blob_id: string }>,
): T[] {
  const inAlbum = new Set(albumItems.map((i) => i.blob_id));
  return libraryItems.filter((i) => !inAlbum.has(i.blob_id));
}
