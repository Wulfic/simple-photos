/**
 * Streaming playback for encrypted video/audio (O11).
 *
 * `/api/blobs/{id}` serves ciphertext, so the viewer used to download a whole
 * video, decrypt it in JS, and only then hand the `<video>` an object URL —
 * the first frame waited for the last byte (787 videos, average 108 MB, the
 * largest 4.6 GB). `/api/blobs/{id}/stream` serves the plaintext with HTTP
 * Range, so the browser fetches only what it plays and seeks.
 *
 * A media element cannot send headers, so the access token (and, for the
 * Secure Gallery, the unlock token) ride in the query string. That token is
 * frozen into the URL: once it expires, the browser's next Range request is a
 * 401 and the element errors. {@link shouldRetryStream} +
 * {@link refreshedStreamUrl} turn that into one token refresh and a resume.
 *
 * Everything here is pure or reads the stores through an injectable getter, so
 * the decisions are unit-tested without a `<video>`.
 */
import { BASE, tryRefresh } from "./core";
import { useAuthStore } from "../store/auth";
import { getGalleryToken } from "../utils/galleryToken";
import { diagnosticLogger } from "../utils/diagnosticLogger";
import type { MediaType } from "../db";

export type StreamableType = "video" | "audio";

/** What the caller already knows about an item before any byte is fetched. */
export interface MediaHint {
  mediaType?: string | null;
  mimeType?: string | null;
  filename?: string | null;
}

export interface StreamTokens {
  accessToken: string | null;
  galleryToken: string | null;
}

/** Only time-based media gains from Range streaming; images stay whole. */
export function isStreamableType(mediaType: string | null | undefined): mediaType is StreamableType {
  return mediaType === "video" || mediaType === "audio";
}

/**
 * The stream URL for one blob, or null without an access token — the route
 * requires auth, so a tokenless URL can only ever 401.
 */
export function blobStreamUrl(blobId: string, tokens: StreamTokens): string | null {
  if (!tokens.accessToken) return null;
  let url = `${BASE}/blobs/${encodeURIComponent(blobId)}/stream?token=${encodeURIComponent(tokens.accessToken)}`;
  if (tokens.galleryToken) url += `&gallery_token=${encodeURIComponent(tokens.galleryToken)}`;
  return url;
}

/** The tokens as they stand right now. */
export function currentStreamTokens(): StreamTokens {
  return { accessToken: useAuthStore.getState().accessToken, galleryToken: getGalleryToken() };
}

/** Blob id of a URL built by {@link blobStreamUrl}; null for anything else. */
export function streamBlobIdOf(url: string | null | undefined): string | null {
  if (!url) return null;
  const m = /\/api\/blobs\/([^/?#]+)\/stream(?:[?#]|$)/.exec(url);
  return m ? decodeURIComponent(m[1]) : null;
}

/**
 * The hint for an open: the `db.photos` row when there is one, else the
 * secure item. Secure items never enter `db.photos`, so without the second
 * source every Secure Gallery video fell back to a whole download.
 */
export function resolveViewerHint(
  row: MediaHint | null | undefined,
  secureItem: { media_type?: string | null; filename?: string | null } | null | undefined,
): MediaHint | undefined {
  if (row) return { mediaType: row.mediaType, mimeType: row.mimeType, filename: row.filename };
  if (secureItem) return { mediaType: secureItem.media_type, filename: secureItem.filename };
  return undefined;
}

export type ViewerLoadPlan =
  | { kind: "stream"; url: string; mediaType: StreamableType; mimeType: string; filename: string }
  | { kind: "download"; reason: "not-streamable" | "no-token" };

/**
 * How the viewer should open `blobId`: stream it, or download + decrypt it.
 *
 * Without a hint the type is unknown until the payload is decrypted, so the
 * old path is the only correct one. The MIME is nominal when the hint has none
 * (secure items carry no MIME): the server's `Content-Type` is what the
 * element actually plays by.
 */
export function planViewerLoad(
  blobId: string,
  hint: MediaHint | undefined,
  tokens: StreamTokens,
): ViewerLoadPlan {
  const mediaType = hint?.mediaType;
  if (!isStreamableType(mediaType)) return { kind: "download", reason: "not-streamable" };
  const url = blobStreamUrl(blobId, tokens);
  if (!url) return { kind: "download", reason: "no-token" };
  return {
    kind: "stream",
    url,
    mediaType,
    mimeType: hint?.mimeType || (mediaType === "audio" ? "audio/mpeg" : "video/mp4"),
    filename: hint?.filename || "media",
  };
}

/** `MediaError.code` values that a 401/403 on a media element surfaces as. */
const MEDIA_ERR_NETWORK = 2;
const MEDIA_ERR_SRC_NOT_SUPPORTED = 4;

/**
 * Whether a player error on `src` deserves one token refresh + reload.
 *
 * A mid-play 401 arrives as NETWORK; a 401 on the very first request as
 * SRC_NOT_SUPPORTED (the browser sees a JSON body, not media). A DECODE error
 * is a genuinely broken file and is never retried. `lastRetried` is the blob
 * id already retried since the last successful load — one retry per failure,
 * never a reload loop on a file that keeps failing.
 */
export function shouldRetryStream(
  src: string | null | undefined,
  errorCode: number | null | undefined,
  lastRetried: string | null,
): boolean {
  const blobId = streamBlobIdOf(src);
  if (!blobId) return false;
  if (errorCode !== MEDIA_ERR_NETWORK && errorCode !== MEDIA_ERR_SRC_NOT_SUPPORTED) return false;
  return lastRetried !== blobId;
}

/**
 * Refresh the access token and rebuild `src` with fresh tokens; null (logged)
 * when the refresh fails — the caller then shows the player's error state.
 */
export async function refreshedStreamUrl(
  src: string,
  refresh: () => Promise<boolean> = tryRefresh,
  tokens: () => StreamTokens = currentStreamTokens,
): Promise<string | null> {
  const blobId = streamBlobIdOf(src);
  if (!blobId) return null;
  const ok = await refresh();
  if (!ok) {
    diagnosticLogger.warn("VIEWER", `Stream ${blobId}: token refresh failed, cannot resume`);
    return null;
  }
  const url = blobStreamUrl(blobId, tokens());
  if (!url) diagnosticLogger.warn("VIEWER", `Stream ${blobId}: no access token after refresh`);
  return url;
}

/**
 * Whether the adjacent-photo preloader may fetch an item whole. A video is
 * never pre-fetched: it would compete for bandwidth with the one on screen.
 * `secureMediaType` covers Secure Gallery items, which never enter `db.photos`
 * — without it every neighbouring secure video was downloaded whole.
 */
export function mayPreloadWhole(
  dbMediaType: MediaType | string | null | undefined,
  secureMediaType: string | null | undefined,
): boolean {
  return !isStreamableType(dbMediaType) && !isStreamableType(secureMediaType);
}
