/**
 * Hook that encapsulates viewer action handlers: delete, download,
 * save edits, save copy, remove from album, and toggle favorite.
 *
 * Keeps the Viewer component focused on rendering and state management.
 */
import { useState, useCallback, useRef } from "react";
import { useAppNavigate } from "./useAppNavigate";
import { api } from "../api/client";
import { db, type MediaType } from "../db";
import { copyThumb, deleteThumbs, resolveThumb } from "../db/thumbs";
import { useAuthStore } from "../store/auth";
import { useBackupStore } from "../store/backup";
import { useProcessingStore } from "../store/processing";
import { applyEditsToImageDownload } from "../utils/media";
import { editMediaType, supportsInPlaceEditSave } from "../gallery/utils/gifDetection";
import type { CropMetadata, PreloadEntry } from "./useViewerMedia";
import { withoutPhotos } from "../gallery/albumMembership";
import { addCopyToOriginalsAlbums } from "../gallery/copyAlbums";
import { updateFullPhotoCrop } from "../gallery/cache/fullPhotoStore";

interface ViewerLocationState {
  photoIds?: string[];
  currentIndex?: number;
  albumId?: string;
}

interface UseViewerActionsParams {
  id: string | undefined;
  mediaUrl: string | null;
  filename: string;
  mediaType: MediaType;
  albumId: string | undefined;
  /** Where back/leave/delete should land — origin-aware (album, secure, gallery). */
  backTo: string;
  photoIds: string[] | undefined;
  currentIndex: number;
  cropCorners: { x: number; y: number; w: number; h: number };
  brightness: number;
  rotateValue: number;
  trimStart: number;
  trimEnd: number;
  mediaDuration: number;
  cropData: CropMetadata | null;
  mimeType: string;
  setCropData: (data: CropMetadata | null) => void;
  setCropCorners: (data: { x: number; y: number; w: number; h: number }) => void;
  setBrightness: (v: number) => void;
  setRotateValue: (v: number) => void;
  setTrimStart: (v: number) => void;
  setTrimEnd: (v: number) => void;
  setEditMode: (v: boolean) => void;
  setError: (msg: string) => void;
  preloadCache: React.MutableRefObject<Map<string, PreloadEntry>>;
  /**
   * Secure-album edit context (#31). When set, the current photo is an encrypted
   * secure item: Save / Reset persist the crop to the secure item row via the
   * secure crop endpoint (NOT the photos table / IDB cache, which secure items
   * are deliberately excluded from) and `onSaved` lets the viewer keep an
   * in-session override so swiping away and back shows the fresh crop.
   */
  secure?: {
    galleryId: string;
    itemId: string;
    onSaved: (metaJson: string | null) => void;
  };
}

export default function useViewerActions({
  id,
  mediaUrl,
  filename,
  mediaType,
  albumId,
  backTo,
  photoIds,
  currentIndex,
  cropCorners,
  brightness,
  rotateValue,
  trimStart,
  trimEnd,
  mediaDuration,
  cropData,
  mimeType,
  setCropData,
  setCropCorners,
  setBrightness,
  setRotateValue,
  setTrimStart,
  setTrimEnd,
  setEditMode,
  setError,
  preloadCache,
  secure,
}: UseViewerActionsParams) {
  const navigate = useAppNavigate();

  const [showLeavePrompt, setShowLeavePrompt] = useState(false);
  const [saveCopySuccess, setSaveCopySuccess] = useState(false);
  const [isRenderingVideo, setIsRenderingVideo] = useState(false);
  /** When true, show a download-choice dialog (converted vs original source) */
  const [showDownloadChoice, setShowDownloadChoice] = useState(false);
  // Holds the in-flight render promise so a second download click during
  // conversion waits for the same job rather than starting a duplicate.
  const renderInflightRef = useRef<Promise<Blob> | null>(null);

  /** Build the edit metadata object from current edit state */
  const buildEditMetadata = useCallback((): CropMetadata | null => {
    const c = cropCorners;
    const isDefaultCrop = c.x <= 0.01 && c.y <= 0.01 && c.w >= 0.99 && c.h >= 0.99;
    const isDefaultBrightness = Math.abs(brightness) < 1;
    const isDefaultRotate = rotateValue === 0;
    const isDefaultTrim = trimStart <= 0.01 && (mediaDuration <= 0 || Math.abs(trimEnd - mediaDuration) < 0.5);
    const allDefault = isDefaultCrop && isDefaultBrightness && isDefaultRotate && isDefaultTrim;

    console.log("[EDIT:buildMeta]", {
      cropCorners: c,
      isDefaultCrop,
      brightness,
      isDefaultBrightness,
      rotateValue,
      isDefaultRotate,
      trimStart,
      trimEnd,
      mediaDuration,
      isDefaultTrim,
      allDefault,
    });

    if (allDefault) return null;
    const meta = {
      x: Math.max(0, Math.min(1, c.x)),
      y: Math.max(0, Math.min(1, c.y)),
      width: Math.max(0.05, Math.min(1, c.w)),
      height: Math.max(0.05, Math.min(1, c.h)),
      rotate: rotateValue,
      brightness,
      ...((!isDefaultTrim) ? { trimStart, trimEnd } : {}),
    };
    console.log("[EDIT:buildMeta] Result:", JSON.stringify(meta));
    return meta;
  }, [cropCorners, brightness, rotateValue, trimStart, trimEnd, mediaDuration]);

  const handleSaveEdit = useCallback(async () => {
    if (!id) return;
    const meta = buildEditMetadata();
    const metaJson = meta ? JSON.stringify(meta) : null;
    console.log("[EDIT:saveEdit] Saving edit for", id, {
      hasMeta: !!meta,
      metaJson,
      mediaType,
      secure: !!secure,
    });
    // ── Secure item: persist to the secure item row, not the photos table ──
    // Secure clones are excluded from db.photos / server photos, so the regular
    // save path below (which needs a serverPhotoId) silently no-ops for them.
    if (secure) {
      try {
        await api.secureGalleries.setItemCrop(secure.galleryId, secure.itemId, metaJson);
        setCropData(meta);
        secure.onSaved(metaJson);
      } catch (err) {
        console.error("[EDIT:saveEdit] Secure crop save failed:", err);
        setError(err instanceof Error ? err.message : "Save failed");
      }
      setEditMode(false);
      return;
    }
    if (!meta) {
      // All defaults — clear metadata
      try {
        await db.photos.update(id, { cropData: undefined });
        setCropData(null);
      } catch { /* ignore */ }
    } else {
      try {
        await db.photos.update(id, { cropData: JSON.stringify(meta) });
        setCropData(meta);
      } catch { /* ignore */ }
    }
    // Keep fullPhotos cache in sync so the Viewer doesn't show stale edits
    // when re-opening the same photo (fullPhotos is the fast-path cache).
    try {
      await updateFullPhotoCrop(id, metaJson ?? undefined);
    } catch (err: unknown) {
      // Non-fatal: the next open re-reads the crop from the photo row.
      console.warn(`[VIEWER] updating the cached crop of ${id} failed`, err); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
    }
    // Update preload cache so swiping back shows the edit immediately
    const cached = preloadCache.current.get(id);
    if (cached) {
      preloadCache.current.set(id, { ...cached, cropData: meta });
    }
    // Sync to server so Android and other clients see the edit
    try {
      const dbEntry = await db.photos.get(id);
      if (dbEntry?.serverPhotoId) {
        await api.photos.setCrop(dbEntry.serverPhotoId, metaJson);
      }
    } catch { /* non-fatal */ }
    setEditMode(false);
  }, [id, secure, buildEditMetadata, setCropData, setEditMode, setError, preloadCache]);

  const handleSaveCopy = useCallback(async () => {
    if (!id) return;
    const meta = buildEditMetadata();
    const metaJson = meta ? JSON.stringify(meta) : null;
    console.log("[EDIT:saveCopy] Starting save copy for", id, {
      hasMeta: !!meta,
      metaJson,
      mediaType,
      mimeType,
      secure: !!secure,
    });
    // ── Secure item (V5): the server files the copy in the Secure Gallery +
    // the original's secure albums. No local fallback on failure — the regular
    // path's fallback writes a regular IDB row, which for a secure item would
    // be a copy of hidden content in the main library.
    if (secure) {
      setEditMode(false);
      const { startTask, endTask } = useProcessingStore.getState();
      startTask("saveCopy");
      try {
        const res = await api.secureGalleries.duplicateItem(secure.galleryId, secure.itemId, metaJson);
        console.log("[EDIT:saveCopy] Secure copy stored:", {
          photoId: res.photo_id,
          blobId: res.blob_id,
          galleries: res.galleries.map((g) => g.gallery_id),
        });
        setSaveCopySuccess(true);
        setTimeout(() => setSaveCopySuccess(false), 2000);
      } catch (err) {
        console.error("[EDIT:saveCopy] Secure Save Copy failed:", err);
        setError(err instanceof Error ? `Save Copy failed — ${err.message}` : "Save Copy failed — please try again.");
      } finally {
        endTask("saveCopy");
      }
      return;
    }
    try {
      // Read original data before leaving edit mode
      const original = await db.photos.get(id);
      if (!original) {
        setError("Could not find photo data — try refreshing the page.");
        return;
      }

      console.log("[EDIT:saveCopy] Original photo data:", {
        blobId: id,
        serverPhotoId: original.serverPhotoId,
        width: original.width,
        height: original.height,
        filename: original.filename,
        mediaType: original.mediaType,
        mimeType: original.mimeType,
        storageBlobId: original.storageBlobId,
        cropData: original.cropData,
        serverSide: original.serverSide,
      });

      const copyFilename = original.filename.startsWith("Copy of ")
        ? original.filename
        : `Copy of ${original.filename}`;

      const copyId = typeof crypto.randomUUID === "function"
        ? crypto.randomUUID()
        : (() => { const a = new Uint8Array(16); crypto.getRandomValues(a); return Array.from(a, b => b.toString(16).padStart(2, '0')).join(''); })();

      // ── Exit edit mode immediately — don't block the UI ──────────
      setEditMode(false);
      setSaveCopySuccess(true);
      setTimeout(() => setSaveCopySuccess(false), 2000);

      // ── Server sync runs in the background ───────────────────────
      // Show a "Saving copy" spinner in the nav bar while the server
      // renders the duplicate (ffmpeg for video can take 30+ seconds).
      if (original.serverPhotoId) {
        const { startTask, endTask } = useProcessingStore.getState();
        startTask("saveCopy");

        api.photos.duplicate(original.serverPhotoId, metaJson)
          .then(async (res) => {
            console.log("[EDIT:saveCopy] Server duplicate response:", {
              id: res.id,
              width: res.width,
              height: res.height,
              size_bytes: res.size_bytes,
              encrypted_blob_id: res.encrypted_blob_id,
              encrypted_thumb_blob_id: res.encrypted_thumb_blob_id,
              mime_type: res.mime_type,
              media_type: res.media_type,
              crop_metadata: res.crop_metadata,
            });
            const serverCopyId = res.id;
            const copyShouldBeServerSide = !!(original.serverSide && serverCopyId);
            // Use the copy's own encrypted blob so the viewer fetches the
            // rendered file (with edits baked in) instead of the original.
            const copyBlobId = res.encrypted_blob_id ?? undefined;
            const copyThumbBlobId = res.encrypted_thumb_blob_id ?? undefined;

            // Key the row by the server's id for the copy — the key the sync
            // would give it, and the id the album manifests below carry (O9).
            const copyKey = serverCopyId ?? copyId;
            await db.photos.put({
              ...original,
              blobId: copyKey,
              serverSide: copyShouldBeServerSide || undefined,
              contentHash: undefined,
              storageBlobId: copyBlobId ?? (original.storageBlobId || original.blobId),
              thumbnailBlobId: copyThumbBlobId ?? original.thumbnailBlobId,
              filename: copyFilename,
              cropData: serverCopyId ? undefined : (metaJson ?? undefined),
              takenAt: original.takenAt,
              thumbnailData: undefined,
              serverPhotoId: serverCopyId,
              width: res.width ?? original.width,
              height: res.height ?? original.height,
            });
            console.log("[Viewer:saveCopy] Copy saved to IDB:", {
              copyKey, serverCopyId, copyShouldBeServerSide, filename: copyFilename,
              originalBlobId: id, originalServerSide: original.serverSide,
              width: res.width, height: res.height,
            });

            // File the copy into every album holding the original (O9).
            const filed = await addCopyToOriginalsAlbums(original, copyKey);
            if (filed.failed.length > 0) {
              setError(
                `Copy saved, but it could not be added to: ${filed.failed.join(", ")}. ` +
                  "Add it from the album's menu.",
              );
            }

            // Trigger backup sync for the new copy
            const servers = useBackupStore.getState().backupServers;
            for (const srv of servers) {
              api.backup.triggerSync(srv.id).catch(() => { /* non-fatal */ });
            }
          })
          .catch((err) => {
            console.error("[Viewer] Save Copy server sync failed:", err);
            // Create a local-only copy as fallback so the user doesn't lose work
            db.photos.put({
              ...original,
              blobId: copyId,
              serverSide: undefined,
              contentHash: undefined,
              storageBlobId: original.storageBlobId || original.blobId,
              filename: copyFilename,
              cropData: metaJson ?? undefined,
              takenAt: original.takenAt,
              thumbnailData: undefined,
              serverPhotoId: undefined,
            })
              .then(() => copyThumb(original, copyId))
              .catch(() => { /* last resort */ });
          })
          .finally(() => {
            endTask("saveCopy");
          });
      } else {
        // No server photo — create local-only copy immediately
        await db.photos.put({
          ...original,
          blobId: copyId,
          serverSide: undefined,
          contentHash: undefined,
          storageBlobId: original.storageBlobId || original.blobId,
          filename: copyFilename,
          cropData: metaJson ?? undefined,
          takenAt: original.takenAt,
          thumbnailData: undefined,
          serverPhotoId: undefined,
        });
        await copyThumb(original, copyId);
        console.log("[Viewer:saveCopy] Local-only copy saved to IDB:", {
          copyId, filename: copyFilename, originalBlobId: id,
        });
      }
    } catch (err) {
      console.error("[Viewer] Save Copy failed:", err);
      setError("Save Copy failed — please try again.");
    }
  }, [id, secure, buildEditMetadata, setEditMode, setError]);

  const handleClearCrop = useCallback(async () => {
    if (!id) return;
    try {
      // Secure item: clear the crop on the secure item row too, so Reset sticks.
      if (secure) {
        await api.secureGalleries.setItemCrop(secure.galleryId, secure.itemId, null);
        secure.onSaved(null);
      } else {
        await db.photos.update(id, { cropData: undefined });
      }
      setCropData(null);
      setCropCorners({ x: 0, y: 0, w: 1, h: 1 });
      setBrightness(0);
      setRotateValue(0);
      setTrimStart(0);
      setTrimEnd(mediaDuration);
    } catch { /* ignore */ }
  }, [id, secure, setCropData, setCropCorners, setBrightness, setRotateValue, setTrimStart, setTrimEnd, mediaDuration]);

  const handleLeaveAndSave = useCallback(async () => {
    // GIFs have no in-place metadata Save (issue #18): a metadata-only save
    // can't re-bake the animated-GIF thumbnail, so the tile keeps the unedited
    // frame. Persist real GIF edits as a rendered Save Copy instead, which
    // re-encodes the GIF via ffmpeg AND regenerates a correctly cropped
    // thumbnail. All-default (a reset) still falls through to the metadata clear.
    //
    // Secure items are the exception: a secure GIF's in-place save works (the
    // secure tile applies the crop via CSS — animation is preserved), so
    // leave-and-save keeps the edit on the item rather than minting a copy.
    if (!secure && !supportsInPlaceEditSave(editMediaType(mediaType, mimeType)) && buildEditMetadata()) {
      await handleSaveCopy();
    } else {
      await handleSaveEdit();
    }
    setShowLeavePrompt(false);
    navigate(backTo);
  }, [secure, mediaType, mimeType, buildEditMetadata, handleSaveCopy, handleSaveEdit, navigate, backTo]);

  const handleLeaveAndDiscard = useCallback(() => {
    setEditMode(false);
    setShowLeavePrompt(false);
    navigate(backTo);
  }, [setEditMode, navigate, backTo]);

  const handleDelete = useCallback(async () => {
    const msg = "Move this item to trash? You can restore it within 30 days.";
    if (!id || !confirm(msg)) return;
    try {
      const cached = await db.photos.get(id);

      // Always use encrypted blob soft-delete (encrypted-only mode).
      // Use storageBlobId for copies that reference the original's blob.
      const blobId = cached?.storageBlobId || id;
      let trashResult: { trash_id: string; expires_at: string } | null = null;
      try {
        trashResult = await api.blobs.softDelete(blobId, {
          thumbnail_blob_id: cached?.thumbnailBlobId,
          filename: cached?.filename ?? "unknown",
          mime_type: cached?.mimeType ?? "application/octet-stream",
          media_type: cached?.mediaType,
          size_bytes: 0,
          width: cached?.width,
          height: cached?.height,
          duration_secs: cached?.duration,
          taken_at: cached?.takenAt
            ? new Date(cached.takenAt).toISOString()
            : undefined,
        });
      } catch (deleteErr) {
        // Blob may already be trashed or missing (e.g. local-only copy).
        // Clean up IndexedDB regardless so the item disappears from the UI.
        const isNotFound =
          deleteErr instanceof Error && deleteErr.message === "Not found";
        if (!isNotFound) throw deleteErr;
      }
      // Move to local trash table so we can show thumbnails in Trash view
      if (cached && trashResult) {
        await db.trash.put({
          trashId: trashResult.trash_id,
          blobId: id,
          thumbnailBlobId: cached.thumbnailBlobId,
          filename: cached.filename,
          mimeType: cached.mimeType,
          mediaType: cached.mediaType,
          width: cached.width,
          height: cached.height,
          takenAt: cached.takenAt,
          deletedAt: Date.now(),
          expiresAt: trashResult.expires_at,
          // The trash row keeps its own bytes — the photo row and its thumbs
          // entry are about to go.
          thumbnailData: (await resolveThumb(cached))?.data,
          duration: cached.duration,
          albumIds: cached.albumIds ?? [],
        });
      }
      await db.photos.delete(id);
      await deleteThumbs([id]);
      navigate(backTo);
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : "Delete failed");
    }
  }, [id, navigate, backTo, setError]);

  const handleRemoveFromAlbum = useCallback(async () => {
    if (!id || !albumId) return;
    try {
      const album = await db.albums.get(albumId);
      if (!album) return;
      // Drop it under every id it may be listed by (O9).
      const photo = (await db.photos.get(id)) ?? { blobId: id };
      const updated = withoutPhotos(album.photoBlobIds, [photo]);

      const { saveAlbumManifest } = await import("../utils/albumManifest");
      await saveAlbumManifest({ ...album, photoBlobIds: updated });

      // Navigate to next photo or back to album
      if (photoIds && photoIds.length > 1) {
        const remaining = photoIds.filter((pid) => pid !== id);
        const nextIdx = Math.min(currentIndex, remaining.length - 1);
        const nextId = remaining[nextIdx];
        navigate("/photo/" + nextId, { replace: true, state: { photoIds: remaining, currentIndex: nextIdx, albumId } });
      } else {
        // Route is /albums/:albumId — the singular "/album/" was a dead route.
        navigate(`/albums/${albumId}`);
      }
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : "Remove failed");
    }
  }, [id, albumId, photoIds, currentIndex, navigate, setError]);

  const handleDownload = useCallback(async () => {
    if (!mediaUrl) return;

    // Static images bake edits client-side via Canvas. GIFs must NOT — canvas
    // would flatten the animation to a single frame — so they route through the
    // server ffmpeg render path alongside video/audio.
    const editType = editMediaType(mediaType, mimeType);
    const isImage = editType === "photo";
    const isServerRendered =
      editType === "video" || editType === "audio" || editType === "gif";

    // ── Converted file without edits: ask user which version to download ─
    if (!cropData) {
      const cached = id ? await db.photos.get(id) : undefined;
      if (cached?.sourcePath) {
        setShowDownloadChoice(true);
        return;
      }
    }

    // ── Images: bake edits via Canvas 2D (no server round-trip needed) ─────
    if (cropData && isImage) {
      try {
        const editedBlob = await applyEditsToImageDownload(mediaUrl, cropData, mimeType);
        const url = URL.createObjectURL(editedBlob);
        const a = document.createElement("a");
        a.href = url;
        const ext = mimeType.startsWith("image/png") ? ".png" : ".jpg";
        const base = (filename || "photo").replace(/\.[^.]+$/, "");
        a.download = base + ext;
        a.click();
        URL.revokeObjectURL(url);
        return;
      } catch (err) {
        setError(err instanceof Error ? err.message : "Download failed");
        return;
      }
    }

    // ── Video / Audio / GIF: send to server ffmpeg render endpoint ─────────
    if (cropData && isServerRendered) {
      // Look up the serverPhotoId — render endpoint is keyed by photos table ID
      const cached = id ? await db.photos.get(id) : undefined;
      const serverPhotoId = cached?.serverPhotoId ?? (cached?.serverSide ? id : undefined);
      if (serverPhotoId) {
        // If a render is already in flight reuse the same promise — when it
        // resolves it will auto-download.  Just return so we don't queue another.
        if (renderInflightRef.current) return;

        const cropJson = JSON.stringify(cropData);
        const renderPromise = api.photos.renderFile(serverPhotoId, cropJson);
        renderInflightRef.current = renderPromise;
        setIsRenderingVideo(true);
        try {
          const blob = await renderPromise;
          const url = URL.createObjectURL(blob);
          const a = document.createElement("a");
          a.href = url;
          a.download = `Edited ${filename || "media"}`;
          a.click();
          URL.revokeObjectURL(url);
        } catch (err) {
          setError(err instanceof Error ? err.message : "Server render failed");
        } finally {
          renderInflightRef.current = null;
          setIsRenderingVideo(false);
        }
        return;
      }
      // No serverPhotoId (encrypted-mode video) — fall through to raw download
      // since we can't run ffmpeg client-side without WASM
    }

    // ── No edits, or encrypted video without serverPhotoId: raw file ───────
    const a = document.createElement("a");
    a.href = mediaUrl;
    a.download = filename || "media";
    a.click();
  }, [mediaUrl, cropData, mimeType, mediaType, filename, id, setError]);

  const handleDownloadOriginal = useCallback(async () => {
    if (!id) return;
    try {
      const { accessToken } = useAuthStore.getState();
      const headers: Record<string, string> = { "X-Requested-With": "SimplePhotos" };
      if (accessToken) headers["Authorization"] = `Bearer ${accessToken}`;
      const res = await fetch(api.photos.fileUrl(id), { headers });
      if (!res.ok) throw new Error(`Download failed: ${res.status}`);
      const blob = await res.blob();
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = filename || "media";
      a.click();
      URL.revokeObjectURL(url);
    } catch (err) {
      console.error("[Viewer] Download original failed:", err);
    }
  }, [id, filename]);

  /** Download the converted (browser-native) version — dismiss the choice dialog */
  const handleDownloadConverted = useCallback(() => {
    setShowDownloadChoice(false);
    if (!mediaUrl) return;
    const a = document.createElement("a");
    a.href = mediaUrl;
    a.download = filename || "media";
    a.click();
  }, [mediaUrl, filename]);

  /** Download the original unconverted source file from the server */
  const handleDownloadSource = useCallback(async () => {
    setShowDownloadChoice(false);
    if (!id) return;
    try {
      const cached = await db.photos.get(id);
      const serverPhotoId = cached?.serverPhotoId;
      if (!serverPhotoId) {
        setError("Server photo ID not available");
        return;
      }
      const { accessToken } = useAuthStore.getState();
      const headers: Record<string, string> = { "X-Requested-With": "SimplePhotos" };
      if (accessToken) headers["Authorization"] = `Bearer ${accessToken}`;
      const res = await fetch(api.photos.sourceFileUrl(serverPhotoId), { headers });
      if (!res.ok) throw new Error(`Download failed: ${res.status}`);
      const blob = await res.blob();
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      // Extract original filename from sourcePath
      const sourceName = cached?.sourcePath?.split("/").pop() || filename || "original";
      a.download = sourceName;
      a.click();
      URL.revokeObjectURL(url);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Download source failed");
    }
  }, [id, filename, setError]);


  const handleToggleFavorite = useCallback(async () => {
    if (!id) return;
    try {
      // The viewer id is the blobId — look up the server photo ID
      // from the IndexedDB cache (populated by encrypted-sync).
      const cached = await db.photos.get(id);
      if (!cached?.serverPhotoId) return; // No server mapping yet — can't toggle
      const photoId = cached.serverPhotoId;
      const res = await api.photos.toggleFavorite(photoId);
      // Persist the new favorite state in IndexedDB so it survives page reloads
      await db.photos.update(id, { isFavorite: res.is_favorite });
      return res.is_favorite;
    } catch {
      return undefined;
    }
  }, [id]);

  return {
    showLeavePrompt,
    setShowLeavePrompt,
    saveCopySuccess,
    isRenderingVideo,
    setIsRenderingVideo,
    showDownloadChoice,
    setShowDownloadChoice,
    buildEditMetadata,
    handleSaveEdit,
    handleSaveCopy,
    handleClearCrop,
    handleLeaveAndSave,
    handleLeaveAndDiscard,
    handleDelete,
    handleRemoveFromAlbum,
    handleDownload,
    handleDownloadOriginal,
    handleDownloadConverted,
    handleDownloadSource,
    handleToggleFavorite,
  };
}
