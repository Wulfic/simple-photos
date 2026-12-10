/**
 * GIF autoplay hook — extracted from MediaTile + SecureGalleryTile.
 *
 * For GIFs whose thumbnail is a still: when the tile scrolls into view the
 * full animated GIF is requested via `requestFullGif()`; when it scrolls out,
 * the display swaps back to the thumbnail.
 *
 * The URL belongs to `fullGifCache`, not to this hook (N3): the hook pins it
 * while mounted and unpins on unmount, so scrolling back to a GIF reuses the
 * download instead of repeating it. A tile that leaves the viewport before its
 * download started releases its place in the queue.
 *
 * State machine: idle → loading → playing → paused → error
 */
import { useState, useEffect, useRef, type RefObject } from "react";
import { requestFullGif } from "../../utils/gifLoader";
import { fullGifCache } from "../cache/fullGifCache";

export type GifAutoplayState = "idle" | "loading" | "playing" | "paused" | "error";

export interface GifAutoplayResult {
  /** Full animated GIF blob URL (null when not loaded or paused) */
  fullGifUrl: string | null;
  /** Current autoplay state */
  state: GifAutoplayState;
  /** Whether the tile is currently in the viewport */
  inView: boolean;
}

/**
 * @param tileRef   - Ref to the tile's root DOM element (for IntersectionObserver)
 * @param blobId    - The storage blob ID to load the full GIF from
 * @param serverPhotoId - Server photo ID (for server-side GIFs)
 * @param enabled   - Set to false for GIFs that already have animated thumbnails
 * @param rootMargin - IntersectionObserver root margin (default "200px")
 */
export function useGifAutoplay(
  tileRef: RefObject<HTMLDivElement | null>,
  blobId: string | undefined,
  serverPhotoId: string | undefined,
  enabled: boolean,
  rootMargin = `${Math.max(200, Math.round(typeof window !== "undefined" ? window.innerHeight * 0.5 : 200))}px`,
): GifAutoplayResult {
  const [state, setState] = useState<GifAutoplayState>("idle");
  const [inView, setInView] = useState(false);
  /** The URL this tile has pinned, and the blob it was pinned for. */
  const heldRef = useRef<{ blobId: string; url: string } | null>(null);
  const [fullGifUrl, setFullGifUrl] = useState<string | null>(null);

  // IntersectionObserver for viewport tracking
  useEffect(() => {
    if (!enabled) return;
    const el = tileRef.current;
    if (!el) return;

    const observer = new IntersectionObserver(
      ([entry]) => {
        setInView(entry.isIntersecting);
      },
      { rootMargin },
    );
    observer.observe(el);
    return () => observer.disconnect();
  }, [enabled, rootMargin, tileRef]);

  // Load the full GIF when it scrolls into view. Leaving the viewport before
  // the download starts drops it from the queue.
  useEffect(() => {
    if (!enabled || !inView || !blobId) return;
    if (heldRef.current?.blobId === blobId) return;

    let cancelled = false;
    setState("loading");
    setFullGifUrl(null); // never show the previous blob's GIF for this one
    const ticket = requestFullGif(blobId, serverPhotoId);
    ticket.promise.then(
      (url) => {
        if (cancelled) return;
        if (!url) {
          setState("error");
          return;
        }
        fullGifCache.pin(blobId);
        heldRef.current = { blobId, url };
        setFullGifUrl(url);
        setState("playing");
      },
      (err: unknown) => {
        console.warn(`[GIF_AUTOPLAY] full GIF ${blobId} failed:`, err); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
        if (!cancelled) setState("error");
      },
    );

    return () => {
      cancelled = true;
      ticket.release();
    };
  }, [enabled, inView, blobId, serverPhotoId]);

  // Swap between full GIF (in view) and null (out of view → caller shows thumbnail)
  useEffect(() => {
    const held = heldRef.current;
    if (!enabled || !held) return;
    if (inView) {
      setFullGifUrl(held.url);
      setState("playing");
    } else {
      setFullGifUrl(null);
      setState("paused");
    }
  }, [enabled, inView]);

  // Release the pin on unmount or when the tile switches to another blob.
  useEffect(() => {
    return () => {
      const held = heldRef.current;
      if (held) {
        fullGifCache.unpin(held.blobId);
        heldRef.current = null;
      }
    };
  }, [blobId]);

  if (!enabled) {
    return { fullGifUrl: null, state: "idle", inView: false };
  }

  return { fullGifUrl, state, inView };
}
