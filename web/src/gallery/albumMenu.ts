/**
 * Which entries an opened album's ⋮ menu offers (Q4). One rule for every album
 * screen so the menus cannot drift: Slideshow on every album that has photos
 * (smart and secure too); Rename / Set cover / Delete only on albums the user
 * made. A shared album (Q12b) offers its owner Delete and its members Leave;
 * a user album no longer offers Share (owner, session 39). Android mirrors
 * this in `AlbumMenu.kt`.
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
  | "secure-smart"
  /** A shared album the user owns. */
  | "shared-owner"
  /** A shared album the user is a member of. */
  | "shared-member";

export type AlbumMenuItem = "slideshow" | "rename" | "setCover" | "cast" | "leave" | "delete";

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
  if (kind === "user") out.push("cast");
  if (kind === "shared-member") out.push("leave");
  if (kind === "user" || kind === "secure-album" || kind === "shared-owner") out.push("delete");
  return out;
}

/** What a media type contributes to a slideshow — the slideshow's own filter. */
export function isSlide(mediaType: string | undefined | null): boolean {
  return !mediaType || mediaType === "photo" || mediaType === "gif";
}
