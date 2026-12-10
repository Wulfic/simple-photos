/**
 * Load the full animated GIF for a grid tile whose thumbnail is a still.
 *
 * When the thumbnail itself animates (see `utils/gifSniff.ts`) the tile plays
 * that and this is never called. Otherwise the whole GIF has to come down, and
 * on the live secure album that is up to 24 MB per tile, so (N3):
 *  - at most {@link GIF_CONCURRENCY} full GIFs download at once — they used to
 *    compete with every thumbnail on screen;
 *  - a tile that scrolls away before its turn costs nothing (the queued job
 *    is dropped), one that scrolls away mid-download still caches the result;
 *  - the decoded GIF lives in {@link fullGifCache}, not in the tile, so
 *    scrolling back does not download it again.
 *
 * Checks the IndexedDB full-photo cache first, then downloads (+ decrypts).
 * Resolves to the cached object URL, or `null` if the load failed (the caller
 * keeps showing the thumbnail).
 */
import { db } from "../db";
import { api } from "../api/client";
import { decryptPhotoBlobToBlob } from "../crypto/blobEnvelope";
import { useAuthStore } from "../store/auth";
import { FetchQueue, type QueueTicket } from "../gallery/cache/fetchQueue";
import { fullGifCache } from "../gallery/cache/fullGifCache";
import { currentLockGeneration } from "../gallery/cache/secureMedia";

/** Simultaneous full-GIF downloads. */
export const GIF_CONCURRENCY = 2;

const gifQueue = new FetchQueue<string | null>(GIF_CONCURRENCY);

/** Maximum time (ms) to wait for a full GIF download before giving up. */
const GIF_LOAD_TIMEOUT_MS = 30_000;

/**
 * Ask for the full GIF `blobId`. The caller must `release()` the ticket when
 * the tile no longer needs it, and pin the URL in {@link fullGifCache} while it
 * displays it.
 */
export function requestFullGif(blobId: string, serverPhotoId?: string): QueueTicket<string | null> {
  const cached = fullGifCache.get(blobId);
  if (cached) return { promise: Promise.resolve(cached), release: () => {} };
  return gifQueue.request(blobId, async () => {
    const generation = currentLockGeneration();
    const blob = await loadGifBlob(blobId, serverPhotoId);
    if (!blob) return null;
    // Locking clears every full GIF; one that was in flight must not come back.
    if (generation !== currentLockGeneration()) {
      console.info(`[GIF_LOADER] discarded full GIF ${blobId}: locked during download`); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
      return null;
    }
    return fullGifCache.put(blobId, blob);
  });
}

async function loadGifBlob(blobId: string, serverPhotoId?: string): Promise<Blob | null> {
  try {
    // 1. IndexedDB full-photo cache
    const cached = await db.fullPhotos?.get(blobId);
    if (cached?.data) return new Blob([cached.data], { type: cached.mimeType });

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), GIF_LOAD_TIMEOUT_MS);
    try {
      // 2. Server-side (unencrypted) photo — load via photos API
      if (serverPhotoId) {
        const token = useAuthStore.getState().accessToken;
        const res = await fetch(`/api/photos/${serverPhotoId}/file`, {
          headers: {
            Authorization: `Bearer ${token}`,
            "X-Requested-With": "SimplePhotos",
          },
          signal: controller.signal,
        });
        if (!res.ok) {
          console.warn(`[GIF_LOADER] /photos/${serverPhotoId}/file returned ${res.status}`); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
          return null;
        }
        return await res.blob();
      }

      // 3. Encrypted blob — download + decrypt (handles v1 + v2 chunked; the
      // Blob is built from per-chunk parts, no giant contiguous array).
      const encrypted = await api.blobs.download(blobId, controller.signal);
      const { blob } = await decryptPhotoBlobToBlob(encrypted, "image/gif");
      return blob;
    } finally {
      clearTimeout(timer);
    }
  } catch (err) {
    console.warn(`[GIF_LOADER] Failed to load full GIF ${blobId}:`, err); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
    return null;
  }
}
