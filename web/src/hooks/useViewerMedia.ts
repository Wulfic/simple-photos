/**
 * Hook that encapsulates media loading logic for the Viewer page.
 *
 * Handles encrypted-mode (download + decrypt) media loading, with IndexedDB
 * caching for instant display on return visits and cross-session persistence —
 * main-library photos only: a secure photo is never read from or written to
 * disk (Q13, `gallery/cache/fullPhotoStore.ts`).
 * Video and audio the caller can name in advance are STREAMED instead
 * (`/api/blobs/{id}/stream`, O11): the first frame no longer waits for the
 * whole file — see `api/mediaStream.ts`.
 */
import { useState, useCallback, useRef } from "react";
import { api } from "../api/client";
import { decryptPhotoBlobToBlob } from "../crypto/blobEnvelope";
import { db, type MediaType } from "../db";
import { persistFullPhoto, readFullPhoto } from "../gallery/cache/fullPhotoStore";
import { diagnosticLogger } from "../utils/diagnosticLogger";
import {
  currentStreamTokens,
  planViewerLoad,
  refreshedStreamUrl,
  shouldRetryStream,
  streamBlobIdOf,
  type MediaHint,
} from "../api/mediaStream";
import type { MediaPayload, PreloadEntry, CropMetadata, PhotoInfoData } from "../types/media";
export type { MediaPayload, PreloadEntry, CropMetadata, PhotoInfoData };

interface UseViewerMediaResult {
  mediaUrl: string | null;
  setMediaUrl: React.Dispatch<React.SetStateAction<string | null>>;
  previewUrl: string | null;
  setPreviewUrl: React.Dispatch<React.SetStateAction<string | null>>;
  filename: string;
  setFilename: React.Dispatch<React.SetStateAction<string>>;
  mimeType: string;
  setMimeType: React.Dispatch<React.SetStateAction<string>>;
  mediaType: MediaType;
  setMediaType: React.Dispatch<React.SetStateAction<MediaType>>;
  loading: boolean;
  setLoading: React.Dispatch<React.SetStateAction<boolean>>;
  error: string;
  setError: React.Dispatch<React.SetStateAction<string>>;
  videoError: boolean;
  setVideoError: React.Dispatch<React.SetStateAction<boolean>>;
  /**
   * Open a blob. `hint` is what the caller already knows (the `db.photos` row,
   * or the secure item); a video/audio hint streams instead of downloading.
   */
  loadEncryptedMedia: (blobId: string, hint?: MediaHint) => Promise<void>;
  /**
   * A media element playing a stream URL failed. Refreshes the token once and
   * returns the replacement URL (already applied to `mediaUrl` when `src` is
   * the viewer's own), or null when the error should be shown.
   */
  retryStream: (src: string, errorCode: number | null | undefined) => Promise<string | null>;
  /** The player has metadata: logs time-to-ready and re-arms the retry. */
  noteMediaReady: (src: string) => void;
  preloadCacheRef: React.MutableRefObject<Map<string, PreloadEntry>>;
}

export default function useViewerMedia(
  preloadCache: React.MutableRefObject<Map<string, PreloadEntry>>,
  /** Opened from the Secure Gallery: decrypted bytes stay in memory (Q13). */
  secure: boolean,
): UseViewerMediaResult {
  const [mediaUrl, setMediaUrl] = useState<string | null>(null);
  const [previewUrl, setPreviewUrl] = useState<string | null>(null);
  const [filename, setFilename] = useState("");
  const [mimeType, setMimeType] = useState("image/jpeg");
  const [mediaType, setMediaType] = useState<MediaType>("photo");
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [videoError, setVideoError] = useState(false);
  const abortRef = useRef<AbortController | null>(null);
  // When the current stream was opened, for the time-to-ready log (O11(5):
  // no client logged a video load at all, so there was nothing to measure).
  const streamOpenedRef = useRef<{ blobId: string; at: number } | null>(null);
  // Blob id already retried since its last successful load — one retry each.
  const retriedRef = useRef<string | null>(null);

  /** Load media — check IndexedDB cache first, then download + decrypt. */
  const loadEncryptedMedia = useCallback(async (blobId: string, hint?: MediaHint) => {
    // Abort any in-flight download before starting a new one
    if (abortRef.current) {
      abortRef.current.abort();
    }
    const controller = new AbortController();
    abortRef.current = controller;

    // Watchdog: a stalled download/decrypt would otherwise leave the viewer
    // spinning on the blurred thumbnail forever (issue #7 — "full-res never
    // loads"). Abort after a generous timeout and surface a real error so the
    // user gets feedback instead of an eternal spinner.
    let timedOut = false;
    const watchdog = window.setTimeout(() => {
      timedOut = true;
      controller.abort();
    }, 45000);

    setLoading(true);
    setError("");
    try {
      // Check IndexedDB full-photo cache for instant display (never for secure)
      const idbCached = await readFullPhoto(blobId, { secure });
      if (idbCached?.data) {
        const blob = new Blob([idbCached.data], { type: idbCached.mimeType });
        const url = URL.createObjectURL(blob);
        setMediaUrl(url);
        setFilename(idbCached.filename);
        setMimeType(idbCached.mimeType);
        const resolvedType: MediaType =
          idbCached.mediaType === "gif" ? "gif"
          : idbCached.mediaType === "video" ? "video"
          : idbCached.mediaType === "audio" ? "audio"
          : "photo";
        setMediaType(resolvedType);

        let photoCropData = null;
        if (idbCached.cropData) {
          try { photoCropData = JSON.parse(idbCached.cropData); } catch { /* ignore */ }
        }
        preloadCache.current.set(blobId, {
          url, filename: idbCached.filename, mimeType: idbCached.mimeType,
          mediaType: resolvedType, cropData: photoCropData,
          isFavorite: idbCached.isFavorite ?? false,
        });
        setPreviewUrl((prev) => { if (prev) URL.revokeObjectURL(prev); return null; });
        setLoading(false);
        return;
      }

      // Video/audio: let the element stream it. Only the bytes it plays are
      // fetched, and the server decrypts just those frames.
      const plan = planViewerLoad(blobId, hint, currentStreamTokens());
      if (plan.kind === "stream") {
        if (controller.signal.aborted) return;
        streamOpenedRef.current = { blobId, at: performance.now() };
        retriedRef.current = null;
        setFilename(plan.filename);
        setMimeType(plan.mimeType);
        setMediaType(plan.mediaType);
        setMediaUrl(plan.url);
        const cachedEntry = await db.photos.get(blobId);
        let streamCrop = null;
        if (cachedEntry?.cropData) {
          try { streamCrop = JSON.parse(cachedEntry.cropData); } catch { /* ignore */ }
        }
        preloadCache.current.set(blobId, {
          url: plan.url, filename: plan.filename, mimeType: plan.mimeType,
          mediaType: plan.mediaType, cropData: streamCrop,
          isFavorite: cachedEntry?.isFavorite ?? false,
        });
        diagnosticLogger.info("VIEWER", `Streaming ${plan.mediaType} ${blobId}`);
        setPreviewUrl((prev) => { if (prev) URL.revokeObjectURL(prev); return null; });
        return;
      }
      if (hint?.mediaType === "video" || hint?.mediaType === "audio") {
        diagnosticLogger.warn("VIEWER", `Cannot stream ${blobId} (${plan.reason}) — downloading whole`);
      }

      // Cache miss — download, decrypt, display
      diagnosticLogger.debug("VIEWER", `Downloading blob ${blobId}`);
      const encrypted = await api.blobs.download(blobId, controller.signal);
      // Check if aborted during download
      if (controller.signal.aborted) return;
      diagnosticLogger.debug("VIEWER", `Downloaded ${encrypted.byteLength} bytes, decrypting`);
      // Format-aware: handles both the v1 monolithic envelope and the v2 chunked
      // container (large videos). For v2 the Blob is built from per-chunk parts,
      // so a multi-gigabyte video is never one contiguous JS allocation — see
      // crypto/blobEnvelope.ts.
      const { payload, blob } = await decryptPhotoBlobToBlob(encrypted);
      if (controller.signal.aborted) return;
      diagnosticLogger.debug("VIEWER", `Decrypted ${blob.size} bytes`);
      diagnosticLogger.debug("VIEWER", `Payload: mime_type=${payload.mime_type}, media_type=${payload.media_type}, filename=${payload.filename}`, { data_length: blob.size });

      setFilename(payload.filename);
      setMimeType(payload.mime_type);

      // Derive media type from payload, then MIME, then default to photo
      const resolvedType: MediaType =
        payload.media_type ??
        (payload.mime_type === "image/gif"
          ? "gif"
          : payload.mime_type.startsWith("video/")
          ? "video"
          : payload.mime_type.startsWith("audio/")
          ? "audio"
          : "photo");
      setMediaType(resolvedType);
      diagnosticLogger.debug("VIEWER", `Resolved mediaType=${resolvedType}`);

      // Blob → Object URL
      const url = URL.createObjectURL(blob);
      diagnosticLogger.debug("VIEWER", `Created blob URL: type=${payload.mime_type}, size=${blob.size}`);
      setMediaUrl(url);

      // Load crop data from IndexedDB for cache entry
      let photoCropData = null;
      const cachedEntry = await db.photos.get(blobId);
      if (cachedEntry?.cropData) {
        try { photoCropData = JSON.parse(cachedEntry.cropData); } catch { /* ignore */ }
      }

      // Read favorite status from the CachedPhoto entry (synced from server)
      const photoIsFavorite = cachedEntry?.isFavorite ?? false;

      // Store in preload cache so swiping back is instant
      preloadCache.current.set(blobId, {
        url,
        filename: payload.filename,
        mimeType: payload.mime_type,
        mediaType: resolvedType,
        cropData: photoCropData,
        isFavorite: photoIsFavorite,
      });

      // Cache decrypted data in IndexedDB for cross-session persistence — a
      // main-library photo only (a secure item has no `db.photos` row), and
      // only under the size cap, so a giant video never lands on the JS heap.
      await persistFullPhoto(
        {
          photoId: blobId, filename: payload.filename, mimeType: payload.mime_type,
          mediaType: resolvedType, cropData: cachedEntry?.cropData ?? undefined,
          isFavorite: photoIsFavorite, data: blob,
        },
        { secure, libraryRow: cachedEntry !== undefined },
      );

      // Revoke the preview now that full media is ready
      setPreviewUrl((prev) => { if (prev) URL.revokeObjectURL(prev); return null; });
    } catch (err: unknown) {
      if (timedOut) {
        // Distinct from a navigation abort: the load genuinely stalled.
        diagnosticLogger.warn("VIEWER", `Full-res load timed out for blob ${blobId}`);
        setError("Loading the full-resolution image timed out. Check the connection to the server and try again.");
        return;
      }
      // Silently ignore aborted downloads (user navigated away)
      if (err instanceof DOMException && err.name === "AbortError") return;
      diagnosticLogger.error("VIEWER", `Full-res load failed for blob ${blobId}`, { error: err instanceof Error ? err.message : String(err) });
      setError(err instanceof Error ? err.message : "Failed to load media");
    } finally {
      window.clearTimeout(watchdog);
      // Clear the spinner whenever this load reached a terminal state — i.e.
      // it wasn't aborted by a *newer* load. A watchdog timeout also aborts the
      // controller, so treat that as terminal too (otherwise the spinner sticks).
      if (!controller.signal.aborted || timedOut) {
        setLoading(false);
      }
    }
  }, [preloadCache, secure]);

  const retryStream = useCallback(
    async (src: string, errorCode: number | null | undefined): Promise<string | null> => {
      const blobId = streamBlobIdOf(src);
      if (!shouldRetryStream(src, errorCode, retriedRef.current)) {
        diagnosticLogger.error("VIEWER", `Player failed on ${blobId ?? "non-stream source"}`, {
          media_error: errorCode ?? null,
          retried: retriedRef.current === blobId,
        });
        return null;
      }
      retriedRef.current = blobId;
      diagnosticLogger.info("VIEWER", `Stream ${blobId} failed (media error ${errorCode}) — refreshing token`);
      const fresh = await refreshedStreamUrl(src);
      if (!fresh || !blobId) return null;
      // Swap the viewer's own URL; a rung's URL is its caller's to apply.
      setMediaUrl((prev) => (streamBlobIdOf(prev) === blobId ? fresh : prev));
      const entry = preloadCache.current.get(blobId);
      if (entry && streamBlobIdOf(entry.url) === blobId) preloadCache.current.set(blobId, { ...entry, url: fresh });
      return fresh;
    },
    [preloadCache],
  );

  const noteMediaReady = useCallback((src: string) => {
    const blobId = streamBlobIdOf(src);
    if (!blobId) return;
    retriedRef.current = null;
    const opened = streamOpenedRef.current;
    if (opened?.blobId === blobId) {
      streamOpenedRef.current = null;
      diagnosticLogger.info("VIEWER", `Video ready ${blobId}`, {
        ms_to_metadata: Math.round(performance.now() - opened.at),
      });
    }
  }, []);

  return {
    mediaUrl, setMediaUrl,
    previewUrl, setPreviewUrl,
    filename, setFilename,
    mimeType, setMimeType,
    mediaType, setMediaType,
    loading, setLoading,
    error, setError,
    videoError, setVideoError,
    loadEncryptedMedia,
    retryStream,
    noteMediaReady,
    preloadCacheRef: preloadCache,
  };
}
