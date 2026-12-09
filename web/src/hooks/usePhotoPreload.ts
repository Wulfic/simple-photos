/**
 * Hook for preloading adjacent photos in the Viewer.
 *
 * Downloads and caches the next/previous photos in the gallery so swipe
 * navigation feels instant. Decrypts + caches to IndexedDB for encrypted mode —
 * main-library photos only; a secure neighbour stays in memory (Q13).
 */
import { useRef, useCallback, useEffect } from "react";
import { api } from "../api/client";
import { db, type MediaType } from "../db";
import { decryptPhotoBlob } from "../crypto/blobEnvelope";
import { mayPreloadWhole } from "../api/mediaStream";
import { persistFullPhoto, readFullPhoto } from "../gallery/cache/fullPhotoStore";
import { diagnosticLogger } from "../utils/diagnosticLogger";
import type { PreloadEntry } from "../types/media";
export type { PreloadEntry };

/**
 * Preloads adjacent photos into an in-memory cache for instant swiping.
 *
 * Features:
 * - ±5 preload window (up to 10 photos preloaded around the current)
 * - Direction-aware: biases preload toward swipe direction (+5 forward, -2 back)
 * - Caches decrypted full photos in IndexedDB for cross-session persistence
 *   (never a secure one: `secure` keeps them in this in-memory map only)
 * - Evicts ObjectURLs beyond ±7 to manage memory
 */
export default function usePhotoPreload(
  photoIds: string[] | undefined,
  currentIndex: number,
  /** Media type of a Secure Gallery item, which `db.photos` never holds. */
  secureMediaTypeOf: ((blobId: string) => string | null | undefined) | undefined,
  /** The viewer was opened from the Secure Gallery (Q13: memory only). */
  secure: boolean,
) {
  const preloadCache = useRef<Map<string, PreloadEntry>>(new Map());
  const lastDirection = useRef<"forward" | "backward">("forward");
  const prevIndex = useRef(currentIndex);

  // Track swipe direction
  useEffect(() => {
    if (currentIndex > prevIndex.current) {
      lastDirection.current = "forward";
    } else if (currentIndex < prevIndex.current) {
      lastDirection.current = "backward";
    }
    prevIndex.current = currentIndex;
  }, [currentIndex]);

  /** Preload an encrypted photo into the cache (background, no state updates) */
  async function preloadEncryptedPhoto(blobId: string) {
    try {
      // Resolve the actual server blob ID (copies reference the original via storageBlobId)
      const dbEntry = await db.photos.get(blobId);
      const fetchId = dbEntry?.storageBlobId || blobId;

      // Skip preloading video/audio — they're too large to fetch speculatively
      // and would monopolize bandwidth, blocking adjacent photo loads. Secure
      // items are typed by the caller: checking `db.photos` alone let every
      // neighbouring secure video download whole (O11).
      if (!mayPreloadWhole(dbEntry?.mediaType, secureMediaTypeOf?.(blobId))) return;

      // Check IndexedDB full-photo cache first (keyed by fetchId for dedup;
      // never for secure — a leftover entry would skip the unlock)
      const idbCached = await readFullPhoto(fetchId, { secure });
      if (idbCached?.data) {
        const blob = new Blob([idbCached.data], { type: idbCached.mimeType });
        const url = URL.createObjectURL(blob);
        preloadCache.current.set(blobId, {
          url,
          filename: dbEntry?.filename ?? idbCached.filename,
          mimeType: idbCached.mimeType,
          mediaType: idbCached.mediaType,
          cropData: dbEntry?.cropData ? JSON.parse(dbEntry.cropData) : null,
          isFavorite: idbCached.isFavorite,
        });
        return;
      }

      const encrypted = await api.blobs.download(fetchId);
      // Format-aware: handles both the v1 monolithic envelope and the v2 chunked
      // container — see crypto/blobEnvelope.ts.
      const { payload, bytes: mediaBytes } = await decryptPhotoBlob(encrypted);

      const resolvedType: MediaType =
        payload.media_type ??
        (payload.mime_type === "image/gif"
          ? "gif"
          : payload.mime_type.startsWith("video/")
          ? "video"
          : payload.mime_type.startsWith("audio/")
          ? "audio"
          : "photo");

      const bytes = mediaBytes.buffer as ArrayBuffer;
      const blob = new Blob([bytes], { type: payload.mime_type });
      const url = URL.createObjectURL(blob);

      // Load crop data from the already-fetched dbEntry
      let photoCropData = null;
      if (dbEntry?.cropData) {
        try { photoCropData = JSON.parse(dbEntry.cropData); } catch { /* ignore */ }
      }

      preloadCache.current.set(blobId, {
        url,
        filename: payload.filename,
        mimeType: payload.mime_type,
        mediaType: resolvedType,
        cropData: photoCropData,
        isFavorite: false,
      });

      // Cache in IndexedDB for cross-session persistence — main-library photos
      // under the size cap only. fetchId is the key so copies share the bytes.
      await persistFullPhoto(
        {
          photoId: fetchId,
          filename: payload.filename,
          mimeType: payload.mime_type,
          mediaType: resolvedType,
          cropData: dbEntry?.cropData,
          isFavorite: false,
          data: bytes,
        },
        { secure, libraryRow: dbEntry !== undefined },
      );
    } catch (err: unknown) {
      // Non-fatal: the photo downloads when the user actually swipes to it.
      diagnosticLogger.debug("PRELOAD", `Preloading ${blobId} failed`, {
        error: err instanceof Error ? err.message : String(err),
      });
    }
  }

  /**
   * Preloads photos around the current index for instant swiping.
   *
   * Direction-aware: when swiping forward, preload +5 ahead / -2 behind.
   * When swiping backward, preload -5 behind / +2 ahead.
   * This prioritizes what the user is most likely to view next.
   */
  const preloadAdjacentPhotos = useCallback(
    (currentId: string) => {
      if (!photoIds || currentIndex < 0) return;

      // Direction-aware window: bias toward swipe direction
      const isForward = lastDirection.current === "forward";
      const aheadCount = isForward ? 5 : 2;
      const behindCount = isForward ? 2 : 5;

      const idsToPreload: string[] = [];
      for (let offset = -behindCount; offset <= aheadCount; offset++) {
        if (offset === 0) continue; // skip current
        const idx = currentIndex + offset;
        if (idx >= 0 && idx < photoIds.length) {
          idsToPreload.push(photoIds[idx]);
        }
      }

      // Evict cache entries that are now too far away (beyond ±7)
      const evictThreshold = 7;
      const keepSet = new Set<string>([currentId, ...idsToPreload]);
      for (const [cachedId, entry] of preloadCache.current.entries()) {
        if (!keepSet.has(cachedId)) {
          const cachedIdx = photoIds.indexOf(cachedId);
          if (cachedIdx === -1 || Math.abs(cachedIdx - currentIndex) > evictThreshold) {
            URL.revokeObjectURL(entry.url);
            preloadCache.current.delete(cachedId);
          }
        }
      }

      // Kick off preloads — prioritize by distance from current index
      const sortedIds = idsToPreload
        .filter((id) => !preloadCache.current.has(id))
        .sort((a, b) => {
          const idxA = photoIds.indexOf(a);
          const idxB = photoIds.indexOf(b);
          return Math.abs(idxA - currentIndex) - Math.abs(idxB - currentIndex);
        });

      for (const preloadId of sortedIds) {
        preloadEncryptedPhoto(preloadId);
      }
    },
    [photoIds, currentIndex, secureMediaTypeOf, secure]
  );

  // Clean up all preload cache entries on unmount
  useEffect(() => {
    return () => {
      for (const entry of preloadCache.current.values()) {
        URL.revokeObjectURL(entry.url);
      }
      preloadCache.current.clear();
    };
  }, []);

  return {
    preloadCache,
    preloadAdjacentPhotos,
  };
}
