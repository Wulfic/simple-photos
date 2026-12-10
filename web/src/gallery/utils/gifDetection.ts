/**
 * GIF detection and classification helpers.
 *
 * Centralises the scattered `mediaType === "gif"` / `mime === "image/gif"`
 * checks used by ThumbnailTile, Search, usePhotoPreload, and useViewerMedia.
 */

import { GIF_THUMB_MAX_BYTES } from "./thumbnailGenerate";

export { GIF_THUMB_MAX_BYTES };

/** True when the MIME type indicates a GIF image. */
export function isGifMime(mimeType: string): boolean {
  return mimeType === "image/gif";
}

/**
 * True when the thumbnail itself was stored as an animated GIF
 * (i.e. the original was ≤ 5 MB and kept as-is).
 */
export function isAnimatedGifThumbnail(thumbnailMimeType?: string | null): boolean {
  return thumbnailMimeType === "image/gif";
}

/**
 * True when the GIF needs full-blob loading for autoplay because the
 * stored thumbnail is a static JPEG first-frame (original > 5 MB).
 */
export function needsFullGifLoad(
  mediaType: string,
  thumbnailMimeType?: string | null,
): boolean {
  return mediaType === "gif" && !isAnimatedGifThumbnail(thumbnailMimeType);
}

/**
 * True when a GIF tile must load its full file to animate (G, TODO §4f): its
 * thumbnail was sniffed and is NOT an animated GIF. `undefined` (not sniffed
 * yet) defers the decision rather than guessing — the same rule ThumbnailTile
 * applies to its loader's `animated`.
 */
export function tileNeedsFullGif(mediaType: string | undefined, thumbAnimated: boolean | undefined): boolean {
  return mediaType === "gif" && thumbAnimated === false;
}

/** The fields of a Search result that say where its full GIF can be loaded. */
export interface SearchGifFields {
  id: string;
  /** Server results: the photo's encrypted blob (`photos.encrypted_blob_id`). */
  encrypted_blob_id?: string | null;
  /** Local (IndexedDB) results: the blob the cached photo is stored under. */
  _gifBlobId?: string;
}

/**
 * Where a Search result's full GIF comes from (W1, TODO §4g). Its encrypted
 * blob when one is known — phone uploads have no server-side file
 * (`file_path = ''`, F9), so `/photos/:id/file` cannot serve them — else the
 * server file by photo id (keyed by that id in the GIF cache).
 */
export function searchGifSource(r: SearchGifFields): { blobId: string; serverPhotoId?: string } {
  const blobId = r._gifBlobId ?? r.encrypted_blob_id ?? undefined;
  return blobId ? { blobId } : { blobId: r.id, serverPhotoId: r.id };
}

/**
 * The media type the EDIT rules should use (O1). `gif` means "animated image",
 * and an animated WebP is one (`mimeType` stays `image/webp`) — but the GIF
 * edit rules (no in-place Save, server ffmpeg render) are about GIF *bytes*.
 * WebP edits take the still-image path, exactly as before it was tagged `gif`.
 */
export function editMediaType<T extends string>(mediaType: T, mimeType?: string | null): T | "photo" {
  return mediaType === "gif" && mimeType === "image/webp" ? "photo" : mediaType;
}

/**
 * True when a media type supports a non-destructive, in-place "Save" of edits
 * (crop/rotate/brightness stored as `crop_metadata`, rendered live by a client
 * transform). GIFs do NOT: a metadata-only save never re-bakes the animated-GIF
 * thumbnail, so the tile keeps the unedited frame (issue #18). GIF edits must
 * instead go through Save Copy, which re-encodes the GIF via ffmpeg and
 * regenerates a correctly cropped thumbnail. Videos/audio keep the transform on
 * the player, so in-place save is fine for them.
 */
export function supportsInPlaceEditSave(mediaType: string): boolean {
  return mediaType !== "gif";
}

/**
 * Which save actions the edit panel offers (V5).
 *
 * Save Copy is always offered — for a secure item too, where the server files
 * the copy in the Secure Gallery and the original's secure albums. Save is
 * offered wherever an in-place save works, plus every secure item: a secure GIF
 * keeps its metadata Save because the secure tile applies the crop at draw time
 * (no re-baked thumbnail to go stale). Save Copy is the primary button only
 * when Save is absent.
 */
export function editPanelSaveActions(
  mediaType: string,
  secureEdit: boolean,
): { showSave: boolean; saveCopyPrimary: boolean } {
  const showSave = supportsInPlaceEditSave(mediaType) || secureEdit;
  return { showSave, saveCopyPrimary: !showSave };
}

/**
 * Derive the gallery `mediaType` field from a raw MIME string.
 * Returns `"gif"` for GIFs, `"video"` for video/*, `"audio"` for audio/*,
 * and `"photo"` for everything else.
 */
export function mediaTypeFromMime(mimeType: string): "photo" | "gif" | "video" | "audio" {
  if (mimeType === "image/gif") return "gif";
  if (mimeType.startsWith("video/")) return "video";
  if (mimeType.startsWith("audio/")) return "audio";
  return "photo";
}
