/**
 * Which entries an opened album's ⋮ menu offers (Q4). One rule for every album
 * screen so the menus cannot drift: Slideshow on every album that has photos
 * (smart and secure too); Rename / Set cover / Delete only on albums the user
 * made. Android mirrors this in `AlbumMenu.kt`.
 */

export type AlbumMenuKind =
  /** A user-created (manifest) album. */
  | "user"
  /** Built-in smart albums and People / Pets / Memories / Trips. */
  | "smart"
  /** A user-created secure album. */
  | "secure-album"
  /** The Secure Gallery itself (every secured photo). */
  | "secure-library"
  /** A built-in secure smart album (Photos / Videos / GIFs …). */
  | "secure-smart";

export type AlbumMenuItem = "slideshow" | "rename" | "setCover" | "share" | "cast" | "delete";

export interface AlbumMenuState {
  /** Photos + GIFs a slideshow would show (videos / audio are skipped). */
  slides: number;
  /** Items in the album (anything can be a cover). */
  items: number;
  /** A backup server is read-only: only viewing entries stay. */
  readOnly: boolean;
}

export function albumMenuItems(kind: AlbumMenuKind, s: AlbumMenuState): AlbumMenuItem[] {
  const out: AlbumMenuItem[] = [];
  if (s.slides > 0) out.push("slideshow");
  if (s.readOnly) return out;
  if (kind === "user" || kind === "secure-album") {
    out.push("rename");
    if (s.items > 0) out.push("setCover");
  }
  if (kind === "user") out.push("share", "cast");
  if (kind === "user" || kind === "secure-album") out.push("delete");
  return out;
}

/** What a media type contributes to a slideshow — the slideshow's own filter. */
export function isSlide(mediaType: string | undefined | null): boolean {
  return !mediaType || mediaType === "photo" || mediaType === "gif";
}
