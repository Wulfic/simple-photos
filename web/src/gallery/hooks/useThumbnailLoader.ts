/**
 * Unified thumbnail loading hook — replaces the independent loading logic
 * in MediaTile, SecureGalleryTile.ItemTile, and PhotoThumbnail.
 *
 * Fallback chain (single implementation):
 *  1. Unified cache (hit → return immediately)
 *  2. IDB `thumbs` table → create blob URL → cache (skipped for secure items)
 *  3. Encrypted thumb blob download → decrypt → blob URL → cache, through the
 *     shared limited queue in `cache/secureMedia.ts` (N3)
 *  4. Server API fallback `/api/photos/{id}/thumbnail` (never for secure items:
 *     their id is a blob id that endpoint cannot serve — it always 404'd)
 *
 * Step 2 reads the cache itself rather than taking bytes through
 * `ThumbnailSource`. Callers used to pass `photo.thumbnailData` straight from a
 * mirror row, which is exactly what forced every list rendering tiles to hydrate
 * every thumbnail in the library up-front. Now they pass ids, and each tile
 * fetches only its own bytes, only once it's on screen.
 *
 * Blob URLs are created by `thumbnailCache` and by nothing else (#51). This hook
 * previously minted them through `blobUrlManager` while the cache revoked them
 * directly — two owners, and the one revoking was not the one counting refs, so
 * an evicted thumbnail's URL stayed in the manager and was handed back dead on
 * every subsequent load. While a tile is mounted it holds a *pin*, which makes
 * it ineligible for eviction; the pin is released on unmount or when the tile
 * switches to a different blob.
 *
 * Returns `{ url, mimeType, state, retry }`.
 */
import { useState, useEffect, useRef, useCallback } from "react";
import { thumbnailCache } from "../cache/thumbnailCache";
import { requestEncryptedThumb } from "../cache/secureMedia";
import { getThumb } from "../../db/thumbs";
import { isAnimatedGif } from "../../utils/gifSniff";
import { useAuthStore } from "../../store/auth";
import { appendGalleryTokenParam } from "../../utils/galleryToken";
import type { ThumbnailSource, ThumbnailState, ThumbnailResult } from "../types";

export function useThumbnailLoader(
  source: ThumbnailSource,
  enabled: boolean = true,
): ThumbnailResult {
  const [state, setState] = useState<ThumbnailState>("loading");
  const [url, setUrl] = useState<string | null>(null);
  const [mimeType, setMimeType] = useState("image/jpeg");
  const [animated, setAnimated] = useState<boolean | undefined>(undefined);
  const [retryCount, setRetryCount] = useState(0);
  const mountedRef = useRef(true);
  /** blobId this tile currently holds a cache pin on, if any. */
  const pinnedRef = useRef<string | null>(null);

  const resolve = useCallback((resolvedUrl: string, mime: string, isAnimated: boolean | undefined) => {
    if (!mountedRef.current) return;
    setUrl(resolvedUrl);
    setMimeType(mime);
    setAnimated(isAnimated);
    setState("cached");
  }, []);

  /** Release whatever this tile was pinning. Safe to call repeatedly. */
  const releasePin = useCallback(() => {
    if (pinnedRef.current === null) return;
    thumbnailCache.unpin(pinnedRef.current);
    pinnedRef.current = null;
  }, []);

  /**
   * Pin the blob this tile is about to display, so eviction cannot revoke the
   * URL out from under a mounted <img>. Re-pinning the same id is a no-op.
   */
  const holdPin = useCallback((blobId: string) => {
    if (pinnedRef.current === blobId) return;
    releasePin();
    thumbnailCache.pin(blobId);
    pinnedRef.current = blobId;
  }, [releasePin]);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      releasePin();
    };
  }, [releasePin]);

  useEffect(() => {
    if (!enabled) {
      releasePin();
      setState("placeholder");
      setUrl(null);
      setAnimated(undefined);
      return;
    }

    const { blobId } = source;

    // 1. Check unified cache
    const cached = thumbnailCache.get(blobId);
    if (cached) {
      holdPin(blobId);
      resolve(cached.url, cached.mimeType, cached.animated);
      return;
    }

    // 3. Server-side photo — use server thumbnail API directly.
    //    A plain HTTP URL, not a blob URL, so there is nothing to pin.
    if (source.serverSide && source.serverPhotoId) {
      releasePin();
      const token = useAuthStore.getState().accessToken;
      const serverUrl = appendGalleryTokenParam(
        `/api/photos/${source.serverPhotoId}/thumbnail?token=${encodeURIComponent(token || "")}`,
      );
      // The server thumbnail of a GIF is not sniffed; treat it as a still so
      // the tile fetches the full GIF, as it always has.
      resolve(serverUrl, "image/jpeg", false);
      return;
    }

    setState("loading");
    setAnimated(undefined);
    let cancelled = false;
    /** Releases this tile's place in the download queue (N3). */
    let releaseTicket: (() => void) | null = null;
    (async () => {
      // 2. Cached thumbnail bytes (thumbs table, or a not-yet-backfilled row).
      //    Secure items are never there — securing deletes the row — so skip
      //    two IndexedDB reads per tile.
      if (!source.secure) {
        try {
          const cachedThumb = await getThumb(blobId);
          if (cancelled) return;
          if (cachedThumb && cachedThumb.data.byteLength > 0) {
            const mime = source.thumbnailMimeType || cachedThumb.mime;
            const isAnimated = isAnimatedGif(cachedThumb.data);
            const { url: thumbUrl } = thumbnailCache.getOrCreate(blobId, cachedThumb.data, mime, isAnimated);
            holdPin(blobId);
            resolve(thumbUrl, mime, isAnimated);
            return;
          }
        } catch (err) {
          // Fall through to the network paths — a cache read failing is not fatal.
          console.warn(`[THUMB_LOADER] IDB thumb lookup failed for ${blobId}:`, err); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
          if (cancelled) return;
        }
      }

      // 4. Encrypted thumbnail blob — download + decrypt, through the shared
      //    queue: limited, de-duplicated, and kept even if this tile leaves.
      if (source.encryptedThumbBlobId) {
        const ticket = requestEncryptedThumb(blobId, source.encryptedThumbBlobId, !!source.secure);
        releaseTicket = ticket.release;
        try {
          const thumb = await ticket.promise;
          if (cancelled || !thumb) return;
          holdPin(blobId);
          resolve(thumb.url, thumb.mimeType, thumb.animated);
        } catch (err) {
          console.warn(`[THUMB_LOADER] Encrypted thumb download failed for ${blobId}:`, err); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
          if (!cancelled) _tryServerFallback();
        }
        return;
      }

      // 5. No thumbnail data available yet — show placeholder
      if (!cancelled) {
        setState("placeholder");
        setUrl(null);
        setAnimated(false);
      }
    })();
    return () => {
      cancelled = true;
      releaseTicket?.();
    };

    function _tryServerFallback() {
      // Last resort: try the server photos API directly. An HTTP URL, so any
      // pin this tile held no longer describes what it is displaying.
      releasePin();
      const token = useAuthStore.getState().accessToken;
      if (source.secure) {
        // `/photos/{id}/thumbnail` looks the id up as a PHOTO id; a secure
        // tile's id is a blob id, so this only ever produced a 404 (N3).
        setAnimated(false);
        setState("error");
      } else if (token && blobId) {
        const serverUrl = appendGalleryTokenParam(
          `/api/photos/${blobId}/thumbnail?token=${encodeURIComponent(token)}`,
        );
        resolve(serverUrl, "image/jpeg", false);
      } else {
        setAnimated(false);
        setState("error");
      }
    }
  }, [
    enabled,
    source.blobId,
    source.thumbnailMimeType,
    source.serverSide,
    source.serverPhotoId,
    source.encryptedThumbBlobId,
    source.secure,
    retryCount,
    resolve,
    holdPin,
    releasePin,
  ]);

  const retry = useCallback(() => {
    setRetryCount((c) => c + 1);
    setState("loading");
  }, []);

  return { url, mimeType, animated, state, retry };
}
