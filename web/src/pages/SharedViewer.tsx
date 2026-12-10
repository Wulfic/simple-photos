/**
 * SharedViewer — full-screen viewer for a shared album's photos (Q12b).
 *
 * Deliberately NOT the main Viewer (decisions.md 2026-12-09): a shared photo
 * may be another user's, so it has no IDB row and every owner action (edit,
 * favorite, tags, delete) would 404 for a member. This page only views,
 * downloads, and removes from the album where the server says `can_remove`.
 * Media streams from `/api/photos/{ref}/file?token=` (Range-capable, served
 * to owner and members alike).
 */
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { useLocation, useParams } from "react-router-dom";
import { useAppNavigate } from "../hooks/useAppNavigate";
import useZoomPan from "../hooks/useZoomPan";
import useSwipeNavigation from "../hooks/useSwipeNavigation";
import { api } from "../api/client";
import { ConfirmDialog } from "../components/ui";
import {
  addedByLabel,
  neighbourRef,
  sharedContentSize,
  sharedMediaUrl,
  viewKind,
} from "../gallery/sharedViewer";
import { getCropFillStyle, getThumbnailStyle } from "../utils/thumbnailCss";
import { fitBox, zoomTransform, type Size } from "../utils/zoomPan";
import { getErrorMessage } from "../utils/formatters";
import { toast } from "../store/toast";
import { useAuthStore } from "../store/auth";
import type { SharedAlbumPhoto } from "../types/sharing";

interface SharedViewerState {
  /** The album's list as the grid had it — saves a refetch per photo. */
  items?: SharedAlbumPhoto[];
}

export default function SharedViewer() {
  const { albumId, ref } = useParams<{ albumId: string; ref: string }>();
  const location = useLocation();
  const navigate = useAppNavigate();
  const accessToken = useAuthStore((s) => s.accessToken);
  const username = useAuthStore((s) => s.username);

  const navItems = (location.state as SharedViewerState | null)?.items;
  const [items, setItems] = useState<SharedAlbumPhoto[] | null>(navItems ?? null);
  const [confirmRemove, setConfirmRemove] = useState(false);
  const [busy, setBusy] = useState(false);
  const [mediaError, setMediaError] = useState(false);

  // A reload (or a pasted link) has no nav state: fetch the list.
  useEffect(() => {
    if (items || !albumId) return;
    api.sharing.listPhotos(albumId).then(setItems, (err: unknown) => {
      console.error(`[SharedViewer] listing album ${albumId} failed`, err);
      toast.error(getErrorMessage(err));
      setItems([]);
    });
  }, [albumId, items]);

  const item = useMemo(() => items?.find((p) => p.photo_ref === ref) ?? null, [items, ref]);
  useEffect(() => setMediaError(false), [ref]);

  const backToAlbum = useCallback(() => navigate(`/shared/${albumId}`), [navigate, albumId]);
  const goTo = useCallback(
    (next: string | null) => {
      if (!next) return;
      navigate(`/shared/${albumId}/photo/${next}`, { replace: true, state: { items } });
    },
    [navigate, albumId, items],
  );
  const goPrev = useCallback(() => goTo(items && ref ? neighbourRef(items, ref, -1) : null), [goTo, items, ref]);
  const goNext = useCallback(() => goTo(items && ref ? neighbourRef(items, ref, 1) : null), [goTo, items, ref]);

  // ── Frame: the crop-effective box, contain-fitted to the screen ──────────
  const containerRef = useRef<HTMLDivElement>(null);
  const [container, setContainer] = useState<Size>({ w: 0, h: 0 });
  useLayoutEffect(() => {
    const el = containerRef.current;
    if (!el) return;
    const measure = () => setContainer({ w: el.clientWidth, h: el.clientHeight });
    measure();
    const ro = new ResizeObserver(measure);
    ro.observe(el);
    return () => ro.disconnect();
  }, []);
  const content = item ? sharedContentSize(item) : null;
  const box = fitBox(content, container);
  const getContentSize = useCallback(() => content, [content]);

  const {
    zoom, setZoom, zoomScale,
    getBounds, focalFromClient,
    lastTapTime, pinchStart, panStart,
    handleDoubleClickZoom, handleWheel,
  } = useZoomPan(ref, false, containerRef, getContentSize);

  const { handleTouchStart, handleTouchMove, handleTouchEnd } = useSwipeNavigation({
    editMode: false,
    zoom, setZoom, getBounds, focalFromClient,
    pinchStart, panStart, lastTapTime,
    goPrev, goNext,
    showInfoPanel: false,
    setShowInfoPanel: () => {},
    navigateBack: backToAlbum,
  });

  useEffect(() => {
    function onKey(e: KeyboardEvent) {
      if (confirmRemove) return;
      if (e.key === "ArrowLeft") goPrev();
      else if (e.key === "ArrowRight") goNext();
      else if (e.key === "Escape") backToAlbum();
    }
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [goPrev, goNext, backToAlbum, confirmRemove]);

  async function download() {
    if (!item) return;
    try {
      const res = await fetch(sharedMediaUrl(item.photo_ref, "file", useAuthStore.getState().accessToken));
      if (!res.ok) throw new Error(`Download failed (HTTP ${res.status})`);
      const url = URL.createObjectURL(await res.blob());
      const a = document.createElement("a");
      a.href = url;
      a.download = item.filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
      URL.revokeObjectURL(url);
    } catch (err: unknown) {
      console.error(`[SharedViewer] download ${item.photo_ref} failed`, err);
      toast.error(getErrorMessage(err));
    }
  }

  async function removeFromAlbum() {
    if (!item || !items || !albumId) return;
    setBusy(true);
    try {
      await api.sharing.removePhoto(albumId, item.id);
      const next = neighbourRef(items, item.photo_ref, 1) ?? neighbourRef(items, item.photo_ref, -1);
      const rest = items.filter((p) => p.id !== item.id);
      setItems(rest);
      toast.success("Removed from album");
      if (next) navigate(`/shared/${albumId}/photo/${next}`, { replace: true, state: { items: rest } });
      else backToAlbum();
    } catch (err: unknown) {
      console.error(`[SharedViewer] remove ${item.id} from ${albumId} failed`, err);
      toast.error(getErrorMessage(err));
    } finally {
      setBusy(false);
      setConfirmRemove(false);
    }
  }

  const kind = item ? viewKind(item) : "image";
  const src = item ? sharedMediaUrl(item.photo_ref, "file", accessToken) : "";
  const imgStyle = item
    ? getCropFillStyle(item.crop_metadata) ?? getThumbnailStyle(item.crop_metadata, item.width, item.height)
    : {};
  const hasPrev = !!(items && ref && neighbourRef(items, ref, -1));
  const hasNext = !!(items && ref && neighbourRef(items, ref, 1));
  const caption = item ? addedByLabel(item, username) : null;

  return (
    <div
      className="fixed inset-0 bg-black select-none flex flex-col"
      onTouchStart={handleTouchStart}
      onTouchMove={handleTouchMove}
      onTouchEnd={handleTouchEnd}
    >
      <div className="flex items-center gap-3 px-3 py-2 text-white bg-black/60 z-10">
        <button onClick={backToAlbum} className="p-2 hover:bg-white/10 rounded" aria-label="Back to album">
          <svg className="w-5 h-5" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
            <path strokeLinecap="round" strokeLinejoin="round" d="M15 19l-7-7 7-7" />
          </svg>
        </button>
        <div className="min-w-0 flex-1">
          <p className="text-sm font-medium truncate">{item?.filename ?? ""}</p>
          {caption && <p className="text-xs text-white/70 truncate">{caption}</p>}
        </div>
        {item && (
          <button onClick={() => void download()} className="p-2 hover:bg-white/10 rounded" title="Download" aria-label="Download">
            <svg className="w-5 h-5" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
              <path strokeLinecap="round" strokeLinejoin="round" d="M4 16v2a2 2 0 002 2h12a2 2 0 002-2v-2M7 10l5 5m0 0l5-5m-5 5V4" />
            </svg>
          </button>
        )}
        {item?.can_remove && (
          <button
            onClick={() => setConfirmRemove(true)}
            className="p-2 hover:bg-white/10 rounded"
            title="Remove from album"
            aria-label="Remove from album"
          >
            <svg className="w-5 h-5" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
              <path strokeLinecap="round" strokeLinejoin="round" d="M19 7l-.867 12.142A2 2 0 0116.138 21H7.862a2 2 0 01-1.995-1.858L5 7m5 4v6m4-6v6m1-10V4a1 1 0 00-1-1h-4a1 1 0 00-1 1v3M4 7h16" />
            </svg>
          </button>
        )}
      </div>

      <div
        ref={containerRef}
        className="relative flex-1 min-h-0 flex items-center justify-center overflow-hidden"
        onDoubleClick={kind === "image" ? handleDoubleClickZoom : undefined}
        onWheel={kind === "image" ? handleWheel : undefined}
      >
        {items === null ? (
          <p className="text-white/70 text-sm">Loading…</p>
        ) : !item ? (
          <p className="text-white/70 text-sm">This photo is no longer in the album.</p>
        ) : mediaError ? (
          <p className="text-white/70 text-sm">This photo couldn't be loaded.</p>
        ) : kind === "video" ? (
          <video
            key={item.photo_ref}
            src={src}
            controls
            autoPlay
            playsInline
            className="max-w-full max-h-full"
            onError={() => {
              console.warn(`[SharedViewer] video ${item.photo_ref} failed to load`);
              setMediaError(true);
            }}
          />
        ) : kind === "audio" ? (
          <audio key={item.photo_ref} src={src} controls autoPlay />
        ) : (
          <div
            className="relative overflow-hidden"
            style={{
              width: box.w,
              height: box.h,
              ...(zoomScale > 1 ? { transform: zoomTransform(zoom), transformOrigin: "50% 50%", cursor: "grab" } : {}),
            }}
          >
            <img
              key={item.photo_ref}
              src={src}
              alt={item.filename}
              draggable={false}
              className={imgStyle.position === "absolute" ? "" : "w-full h-full object-cover"}
              style={imgStyle}
              onError={() => {
                console.warn(`[SharedViewer] photo ${item.photo_ref} failed to load`);
                setMediaError(true);
              }}
            />
          </div>
        )}

        {hasPrev && (
          <button
            onClick={goPrev}
            className="hidden sm:flex absolute left-2 top-1/2 -translate-y-1/2 p-2 rounded-full bg-black/50 text-white hover:bg-black/70"
            aria-label="Previous"
          >
            <svg className="w-6 h-6" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
              <path strokeLinecap="round" strokeLinejoin="round" d="M15 19l-7-7 7-7" />
            </svg>
          </button>
        )}
        {hasNext && (
          <button
            onClick={goNext}
            className="hidden sm:flex absolute right-2 top-1/2 -translate-y-1/2 p-2 rounded-full bg-black/50 text-white hover:bg-black/70"
            aria-label="Next"
          >
            <svg className="w-6 h-6" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
              <path strokeLinecap="round" strokeLinejoin="round" d="M9 5l7 7-7 7" />
            </svg>
          </button>
        )}
      </div>

      {confirmRemove && item && (
        <ConfirmDialog
          title="Remove from album?"
          body={`"${item.filename}" leaves this shared album. The photo itself is not deleted.`}
          confirmLabel="Remove"
          cancelLabel="Cancel"
          busy={busy}
          busyLabel="Removing…"
          onCancel={() => setConfirmRemove(false)}
          onConfirm={() => void removeFromAlbum()}
        />
      )}
    </div>
  );
}
