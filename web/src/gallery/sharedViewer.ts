/**
 * Shared album grid + viewer logic (TODO.md §2b Q12b) — the pure half.
 *
 * A shared album's photos may belong to other users, so nothing here touches
 * the local IDB photo cache: media comes from the server's
 * `/api/photos/{photo_ref}/file|thumb` routes (served to the owner and every
 * member, `server/src/sharing/access.rs`), authenticated with `?token=`
 * because `<img>` / `<video>` can't send a header.
 */
import type { SharedAlbumPhoto } from "../types/sharing";
import type { Size } from "../utils/zoomPan";
import { getEffectiveAspectRatio } from "../utils/thumbnailCss";

const API = "/api";

/** Authenticated media URL for a shared photo. */
export function sharedMediaUrl(
  photoRef: string,
  kind: "file" | "thumb",
  accessToken: string | null | undefined,
): string {
  const base = `${API}/photos/${encodeURIComponent(photoRef)}/${kind}`;
  return accessToken ? `${base}?token=${encodeURIComponent(accessToken)}` : base;
}

/** How the viewer shows an item. */
export function viewKind(item: Pick<SharedAlbumPhoto, "media_type" | "mime_type">): "video" | "audio" | "image" {
  if (item.media_type === "video" || item.mime_type.startsWith("video/")) return "video";
  if (item.media_type === "audio" || item.mime_type.startsWith("audio/")) return "audio";
  return "image";
}

/** The photo ref `delta` steps from `ref`, or null at either end / when absent. */
export function neighbourRef(
  items: ReadonlyArray<Pick<SharedAlbumPhoto, "photo_ref">>,
  ref: string,
  delta: -1 | 1,
): string | null {
  const i = items.findIndex((p) => p.photo_ref === ref);
  if (i < 0) return null;
  return items[i + delta]?.photo_ref ?? null;
}

/**
 * What the viewer shows at 1×, as a size whose aspect is the crop-effective
 * aspect (crop + quarter-turn applied) — the same number the grid sizes the
 * tile by, so a photo is framed identically in both.
 */
export function sharedContentSize(
  item: Pick<SharedAlbumPhoto, "width" | "height" | "crop_metadata">,
): Size | null {
  if (!(item.width > 0) || !(item.height > 0)) return null;
  return { w: getEffectiveAspectRatio(item.width, item.height, item.crop_metadata), h: 1 };
}

/** Slideshow input: photo refs as ids (the slideshow skips videos itself). */
export function sharedSlides(
  items: ReadonlyArray<Pick<SharedAlbumPhoto, "photo_ref" | "media_type">>,
): Array<{ blobId: string; mediaType: string }> {
  return items.map((p) => ({ blobId: p.photo_ref, mediaType: p.media_type }));
}

/** Who added it, for the viewer's caption ("you" for the caller). */
export function addedByLabel(
  item: Pick<SharedAlbumPhoto, "added_by_username">,
  myUsername: string | null | undefined,
): string | null {
  if (!item.added_by_username) return null;
  if (myUsername && item.added_by_username === myUsername) return "Added by you";
  return `Added by ${item.added_by_username}`;
}

/** The caller's own member row id for Leave (the auth store holds a username, not an id). */
export function myMemberUserId(
  members: ReadonlyArray<{ user_id: string; username: string }>,
  myUsername: string | null | undefined,
): string | null {
  if (!myUsername) return null;
  return members.find((m) => m.username === myUsername)?.user_id ?? null;
}
