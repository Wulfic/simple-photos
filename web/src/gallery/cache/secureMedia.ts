/**
 * Network loading of encrypted thumbnails, and forgetting secure ones on lock (N3).
 *
 * Every encrypted-thumbnail download goes through one {@link FetchQueue}: at most
 * {@link THUMB_CONCURRENCY} in flight, one download per blob however many tiles
 * show it, and a finished download stored in {@link thumbnailCache} even when its
 * tile already scrolled away — the job stores, not the tile.
 *
 * Decrypted secure thumbnails live only in memory, and only while unlocked:
 * every id loaded for a secure tile is remembered, and dropping the unlock
 * token revokes them together with every cached full GIF.
 */
import { FetchQueue, type QueueTicket } from "./fetchQueue";
import { thumbnailCache, type CachedThumb } from "./thumbnailCache";
import { fullGifCache } from "./fullGifCache";
import { blobsApi } from "../../api/blobs";
import { decryptPhotoBlob } from "../../crypto/blobEnvelope";
import { isAnimatedGif } from "../../utils/gifSniff";
import { onGalleryTokenCleared } from "../../utils/galleryToken";

/** Simultaneous encrypted-thumbnail downloads (the browser allows ~6 per host). */
export const THUMB_CONCURRENCY = 6;

const thumbQueue = new FetchQueue<CachedThumb>(THUMB_CONCURRENCY);

/** Thumbnail cache keys that hold decrypted SECURE content. */
const secureThumbIds = new Set<string>();

/**
 * Bumped on every lock. A secure download that was already in flight when the
 * user locked must not put its decrypted bytes back into memory afterwards.
 */
let lockGeneration = 0;

/** The current lock generation — capture it before a secure download starts. */
export function currentLockGeneration(): number {
  return lockGeneration;
}

/** Thrown by a secure job that finished after a lock; its result is discarded. */
export class LockedError extends Error {
  constructor() {
    super("secure album locked while this download was in flight");
    this.name = "LockedError";
  }
}

/**
 * Download + decrypt the thumbnail `encryptedThumbBlobId` into the cache under
 * `blobId`. The caller must `release()` the ticket when its tile stops caring.
 */
export function requestEncryptedThumb(
  blobId: string,
  encryptedThumbBlobId: string,
  secure: boolean,
): QueueTicket<CachedThumb> {
  return thumbQueue.request(blobId, async () => {
    const generation = lockGeneration;
    const encData = await blobsApi.download(encryptedThumbBlobId);
    const { payload, bytes } = await decryptPhotoBlob(encData);
    if (!bytes.byteLength) throw new Error("No data in encrypted thumbnail payload");
    if (secure) {
      if (generation !== lockGeneration) throw new LockedError();
      secureThumbIds.add(blobId);
    }
    const animated = isAnimatedGif(bytes);
    const mime = animated ? "image/gif" : payload.mime_type || "image/jpeg";
    return thumbnailCache.getOrCreate(blobId, bytes.buffer as ArrayBuffer, mime, animated);
  });
}

/** Forget every decrypted secure thumbnail and every full GIF. */
export function forgetSecureMedia(): void {
  lockGeneration++;
  for (const id of secureThumbIds) thumbnailCache.revoke(id);
  const thumbs = secureThumbIds.size;
  secureThumbIds.clear();
  const gifs = fullGifCache.size;
  fullGifCache.clear();
  if (thumbs || gifs) {
    console.info(`[secureMedia] locked: forgot ${thumbs} secure thumbnails and ${gifs} full GIFs`);
  }
}

onGalleryTokenCleared(forgetSecureMedia);
