/**
 * Full-screen photo/video viewer page.
 *
 * Orchestrates encrypted media loading, swipe/zoom gestures,
 * photo preloading, crop/brightness/rotation editing, favorites,
 * and prev/next navigation via photoIds passed through location.state.
 */
import { useEffect, useLayoutEffect, useRef, useState, useCallback, useMemo } from "react";
import type { TouchEvent as ReactTouchEvent } from "react";
import { useParams, useLocation } from "react-router-dom";
import { useAppNavigate } from "../hooks/useAppNavigate";
import { db } from "../db";
import { resolveThumb } from "../db/thumbs";
import { useLiveQuery } from "dexie-react-hooks";
import PhotoInfoPanel from "../components/viewer/PhotoInfoPanel";
import TagPanel from "../components/viewer/TagPanel";
import ViewerEditPanel from "../components/viewer/ViewerEditPanel";
import LeavePrompt from "../components/viewer/LeavePrompt";
import CropOverlay from "../components/viewer/CropOverlay";
import VideoControls from "../components/viewer/VideoControls";
import useVideoRendition from "../hooks/useVideoRendition";
import ViewerTopBar from "../components/viewer/ViewerTopBar";
import DownloadChoiceModal from "../components/viewer/DownloadChoiceModal";
import BurstStrip from "../components/viewer/BurstStrip";
import MotionVideoOverlay from "../components/viewer/MotionVideoOverlay";
import PanoramaViewer from "../components/viewer/PanoramaViewer";
import useZoomPan from "../hooks/useZoomPan";
import { visibleContentSize, zoomTransform } from "../utils/zoomPan";
import usePhotoPreload from "../hooks/usePhotoPreload";
import { resolveViewerHint, streamBlobIdOf } from "../api/mediaStream";
import useViewerMedia from "../hooks/useViewerMedia";
import useViewerActions from "../hooks/useViewerActions";
import { editMediaType } from "../gallery/utils/gifDetection";
import useViewerEdit, { EDIT_CROP_PADDING_SCALE, cropFitStyle } from "../hooks/useViewerEdit";
import useSwipeNavigation from "../hooks/useSwipeNavigation";
import { useIsBackupServer } from "../hooks/useIsBackupServer";
import useSlideshow from "../hooks/useSlideshow";
import SlideshowHost from "../components/viewer/SlideshowHost";
import { diagnosticLogger } from "../utils/diagnosticLogger";
import { castMedia, getCastState, subscribeCastState } from "../utils/cast";
import { useAuthStore } from "../store/auth";
import { appendGalleryTokenParam } from "../utils/galleryToken";
import { useGalleryTokenRenewal } from "../hooks/useGalleryTokenRenewal";
import type { PhotoInfoData } from "../hooks/useViewerMedia";
import type { Rendition } from "../gallery/renditionChoice";
import { api } from "../api/client";
import { ConfirmDialog } from "../components/ui";
import AddToAlbumModal from "../components/AddToAlbumModal";
import SecureAddToAlbumDialog, { type SecureAddTarget } from "../components/SecureAddToAlbumDialog";
import { addSecureItemsTo, secureAddSummary, viewerAddPicker } from "../gallery/secureAddToAlbum";
import { secureMoveTargets } from "../gallery/secureMovePicker";
import { splitSecureGalleries } from "../gallery/secureLibrary";
import { toast } from "../store/toast";
import {
  openSecureViewerInNewWindow,
  openViewerInNewWindow,
  takeViewerHandoff,
} from "../utils/viewerWindow";
import {
  planSecureRemoval,
  executeSecureRemoval,
  secureRemovalOutcome,
  type SecureRemovalPlan,
} from "../gallery/secureRemoval";
import { isAlbumMember } from "../gallery/albumMembership";

// ── Navigation context passed via location.state ─────────────────────────────
interface ViewerLocationState {
  /** Array of photo IDs in display order (for prev/next navigation) */
  photoIds?: string[];
  /** Current index within the photoIds array */
  currentIndex?: number;
  /** When viewing from an album, the album ID (enables "Remove" instead of "Delete") */
  albumId?: string;
  /** When true, the photo was opened from a secure gallery — hide all mutating UI */
  secureGallery?: boolean;
  /** When opened from inside a secure gallery, the gallery id so back returns to it */
  secureAlbumId?: string;
  /** The user's Secure Gallery id (L1): removal from it = move out of Secure. */
  secureLibraryId?: string;
  /**
   * Burst group of the photo being opened, carried across burst-frame
   * navigation so the filmstrip survives a hop to a frame the IDB cache
   * doesn't hold (e.g. browser-imported bursts cache only the cover).
   */
  burstId?: string;
  /**
   * Every item in the secure gallery the photo was opened from (un-collapsed —
   * includes every frame of every burst). Secured photos never sync into the
   * local IDB photo cache (they're excluded from main-gallery sync), so this
   * is the only source of subtype/burst metadata for them — `db.photos.get()`
   * always misses.
   */
  secureItems?: SecureGalleryItemMeta[];
}

interface SecureGalleryItemMeta {
  id: string;
  blob_id: string;
  /** Owning secure album — the target for the secure crop endpoint (#31). */
  gallery_id?: string | null;
  /** Owning album's name; set only by the aggregate feed. */
  gallery_name?: string | null;
  /**
   * Every secure album holding the photo (Z1). The removal prompt (F4) counts
   * the OTHER ones to say whether the photo returns to the regular gallery.
   * Absent/empty = UNKNOWN, which makes the prompt refuse rather than guess.
   */
  galleries?: Array<{ id: string; name: string }> | null;
  encrypted_thumb_blob_id?: string | null;
  width?: number | null;
  height?: number | null;
  media_type?: string | null;
  /** Clone row's name, else the original's — the stream path's download name (O11). */
  filename?: string | null;
  photo_subtype?: string | null;
  burst_id?: string | null;
  duration_secs?: number | null;
  motion_video_blob_id?: string | null;
  /** Non-destructive crop/edit JSON stored on the secure item (#31). */
  crop_metadata?: string | null;
  /**
   * The #49 resolution ladder of the video this item hides, or absent/empty when
   * it has none. Carried here for the same reason `photo_subtype` is: secured
   * photos never enter `db.photos`, so the IDB row the main viewer reads its
   * ladder from always misses for them.
   *
   * Only videos secured *after* their rungs were generated have one — rung
   * generation is gated on gallery eligibility, so securing first means no
   * picker, ever. That asymmetry is the server's, and it is deliberate.
   */
  renditions?: Rendition[] | null;
}

// ── Viewer ────────────────────────────────────────────────────────────────────

export default function Viewer() {
  const { id } = useParams<{ id: string }>();
  const location = useLocation();
  const navigate = useAppNavigate();
  const isBackupServer = useIsBackupServer();

  // Destructure navigation context from location.state (passed by Gallery)
  const navState = (location.state ?? {}) as ViewerLocationState;
  const photoIds = navState.photoIds;
  const currentIndex = navState.currentIndex ?? 0;
  const albumId = navState.albumId;
  const secureGallery = navState.secureGallery ?? false;
  const secureAlbumId = navState.secureAlbumId;
  const secureLibraryId = navState.secureLibraryId;
  const secureItems = navState.secureItems;
  // O7: a secure photo open in the viewer counts as using the Secure Gallery.
  useGalleryTokenRenewal(secureGallery);
  // Burst context passed when hopping between frames via the filmstrip.
  const navBurstId = navState.burstId;
  const hasPrev = !!photoIds && currentIndex > 0;
  const hasNext = !!photoIds && currentIndex < photoIds.length - 1;
  // Only real user-created albums support "remove from album". Smart/special
  // albums (Photos, Videos, GIFs, Audio, People, Pets, Memories, Trips) all use
  // a `smart-` id prefix — there the action makes no sense, so show Delete (#1).
  const canRemoveFromAlbum = !!albumId && !albumId.startsWith("smart-");

  // Origin-aware back target so leaving the viewer returns to where the photo
  // was opened from — the album, the specific secure gallery, or the main
  // gallery — instead of always dumping the user on /gallery (#7).
  const backTo = secureGallery
    ? secureAlbumId
      ? `/secure-gallery?album=${secureAlbumId}`
      : "/secure-gallery"
    : albumId
      ? `/albums/${albumId}`
      : "/gallery";

  // ── V1: a viewer opened by "Open in new window" ───────────────────────────
  // The new tab has no router state; the opener left it in sessionStorage
  // under the `?handoff=` nonce (utils/viewerWindow.ts). Adopt it into this
  // history entry and drop the param. No handoff (storage failed, stale link)
  // still strips the param and shows the one photo.
  const handoffNonce = new URLSearchParams(location.search).get("handoff");
  useEffect(() => {
    if (!handoffNonce || location.state) return;
    const adopted = takeViewerHandoff(handoffNonce);
    navigate(`/photo/${id}`, { replace: true, state: adopted ?? undefined });
  }, [handoffNonce, location.state, id, navigate]);

  // ── V1 + V2: ⋮ "Open in new window" / "Add to album" ─────────────────────
  // A secure photo goes through the Secure Gallery page (its own gate) and is
  // only ever offered SECURE albums; a regular one gets the grids' album picker.
  const secureWindowAlbumId = secureAlbumId ?? secureLibraryId;
  const handleOpenInNewWindow = useCallback(() => {
    if (!id) return;
    const ok = secureGallery
      ? !!secureWindowAlbumId && openSecureViewerInNewWindow(secureWindowAlbumId, id)
      : openViewerInNewWindow(id, navState);
    if (!ok) toast.error("Couldn't open a new window — allow pop-ups for this site");
  }, [id, secureGallery, secureWindowAlbumId, navState]);
  const canOpenInNewWindow = !secureGallery || !!secureWindowAlbumId;

  const [showAddToAlbum, setShowAddToAlbum] = useState(false);
  const [secureAddTargets, setSecureAddTargets] = useState<SecureAddTarget[] | null>(null);
  const [secureAddBusy, setSecureAddBusy] = useState(false);
  useEffect(() => {
    if (!showAddToAlbum || !secureGallery) return;
    let cancelled = false;
    setSecureAddTargets(null);
    api.secureGalleries.list()
      .then((res) => {
        if (cancelled) return;
        const { albums } = splitSecureGalleries(res.galleries);
        setSecureAddTargets(secureMoveTargets(albums, secureAlbumId ?? ""));
      })
      .catch((err: unknown) => {
        console.error("[Viewer] could not list secure albums for Add to album", err);
        if (!cancelled) {
          setShowAddToAlbum(false);
          toast.error("Couldn't load your secure albums");
        }
      });
    return () => { cancelled = true; };
  }, [showAddToAlbum, secureGallery, secureAlbumId]);

  // ── Favorite state ────────────────────────────────────────────────────────
  const [isFavorite, setIsFavorite] = useState(false);

  // ── Info panel state ───────────────────────────────────────────────────────
  const [showInfoPanel, setShowInfoPanel] = useState(false);
  const [showTagPanel, setShowTagPanel] = useState(false);
  const [photoInfo, setPhotoInfo] = useState<PhotoInfoData | null>(null);

  // ── Slide animation direction ─────────────────────────────────────────────
  const [slideDirection, setSlideDirection] = useState<"left" | "right" | null>(null);
  const [slideKey, setSlideKey] = useState(0);

  // ── Full-screen overlay state ──────────────────────────────────────────
  const [showOverlay, setShowOverlay] = useState(true);
  const viewerContainerRef = useRef<HTMLDivElement>(null);
  // Height of the bottom edit panel, measured live so the media/crop area can
  // be inset above it in edit mode — otherwise the panel overlaps the lower
  // part of the photo and the crop region drifts under the bar (#13).
  const editPanelRef = useRef<HTMLDivElement>(null);
  const [editPanelHeight, setEditPanelHeight] = useState(0);
  // Coordinate frame for the crop overlay (border lines + corner handles),
  // measured AFTER layout settles. Reading getBoundingClientRect()/getMediaRect()
  // during render returned the pre-commit box — one step behind the
  // editPanelHeight inset (which lands asynchronously via ResizeObserver after
  // each tab switch) — so the overlay was permanently offset from where the
  // photo actually rendered. Measuring in a layout effect keeps the handles
  // locked to the real photo edges. Bump editLayoutTick to force a re-measure
  // (e.g. when the full-res image finishes decoding in edit mode).
  const [cropOverlayRects, setCropOverlayRects] = useState<{ media: DOMRect; container: DOMRect } | null>(null);
  const [editLayoutTick, setEditLayoutTick] = useState(0);

  // ── Photo subtype state (burst, motion, panorama) ─────────────────────
  const [photoSubtype, setPhotoSubtype] = useState<string | undefined>();
  const [burstId, setBurstId] = useState<string | undefined>();
  const [motionServerPhotoId, setMotionServerPhotoId] = useState<string | undefined>();
  const [panoImageDims, setPanoImageDims] = useState<{ width: number; height: number }>({ width: 0, height: 0 });

  // Secure-gallery items sharing the current photo's burst_id — passed to
  // BurstStrip so it can resolve frames without the regular (wrong-table)
  // burst-frames API, which only knows about un-secured photos.
  const secureBurstFrames = useMemo(
    () => (secureGallery ? secureItems?.filter((i) => i.burst_id === burstId) : undefined),
    [secureGallery, secureItems, burstId],
  );

  // The secure item currently open (matched by blob id). Its `id` + `gallery_id`
  // are the target for the secure crop endpoint (#31).
  const currentSecureItem = useMemo(
    () => (secureGallery ? secureItems?.find((i) => i.blob_id === id) : undefined),
    [secureGallery, secureItems, id],
  );
  // V2: which picker ⋮ "Add to album" opens — never a regular one for a secured photo.
  const addPicker = viewerAddPicker({
    secureGallery: !!secureGallery,
    hasSecureItem: !!currentSecureItem && !!secureItems,
    isBackupServer,
  });

  // ── Remove from secure album (F4, Android `SecurePhotoViewer` parity) ──────
  // The same plan → ask → execute pipeline as the secure grid, so the viewer
  // asks the same three-way question about the same burst-expanded set. Offered
  // only when the open album and the open item are both known: without them
  // there is nothing to route the removal to.
  const [pendingSecureRemoval, setPendingSecureRemoval] =
    useState<SecureRemovalPlan<SecureGalleryItemMeta> | null>(null);
  const [removingSecure, setRemovingSecure] = useState(false);
  const stopTouch = useCallback((e: ReactTouchEvent) => e.stopPropagation(), []);
  const canRemoveFromSecureAlbum =
    secureGallery && !isBackupServer && !!secureAlbumId && !!currentSecureItem && !!secureItems;

  const requestSecureRemoval = useCallback(() => {
    if (!secureAlbumId || !currentSecureItem || !secureItems) return;
    // `secureItems` is the un-collapsed pool, so a burst — opened on ANY frame
    // via the strip — expands to its whole stack, like the grid's tile does.
    setPendingSecureRemoval(
      planSecureRemoval(secureItems, [currentSecureItem], {
        id: secureAlbumId,
        libraryId: secureLibraryId,
      }),
    );
  }, [secureAlbumId, secureLibraryId, currentSecureItem, secureItems]);

  const confirmSecureRemoval = useCallback(async () => {
    if (!pendingSecureRemoval || removingSecure) return;
    setRemovingSecure(true);
    const result = await executeSecureRemoval(pendingSecureRemoval, {
      removeItem: (galleryId, itemId) => api.secureGalleries.removeItem(galleryId, itemId),
      dropCacheRow: (blobId) => db.photos.delete(blobId),
    });
    // Close the viewer, like Android: the nav-state item list is now stale, and
    // the grid re-fetches on mount. `replace` so Back cannot reopen a photo
    // that is no longer in this album. The toast rides along as route state.
    navigate(backTo, { replace: true, state: { secureFlash: secureRemovalOutcome(result) } });
  }, [pendingSecureRemoval, removingSecure, navigate, backTo]);

  // In-session crop overrides for secure items, keyed by blob id. A secure save
  // records the fresh crop here so swiping to another frame and back re-applies
  // it — the nav-state `secureItems` array is a stale snapshot from open time.
  const secureCropOverrides = useRef<Map<string, string | null>>(new Map());

  // ── Edit state (from hook) ─────────────────────────────────────────────
  const {
    editMode, setEditMode,
    editTab, setEditTab,
    cropData, setCropData,
    cropCorners, setCropCorners,
    brightness, setBrightness,
    rotateValue, setRotateValue,
    trimStart, setTrimStart,
    trimEnd, setTrimEnd,
    mediaDuration, setMediaDuration,
    cropZoomStyle,
    cropImageRef, cropContainerRef, audioRef, videoRef, viewImgRef,
    resetEditState,
    rotateBy,
    computeRotationScale,
    computeCropZoom,
    enterEditMode,
    getMediaRect,
    handleCornerPointerDown, handleCornerPointerMove, handleCornerPointerUp,
  } = useViewerEdit(viewerContainerRef);

  // ── Zoom state (from hook) ─────────────────────────────────────────────
  // Zoom is bounded to what is visible at 1× — the saved crop, rotated (Q7).
  const getZoomContentSize = useCallback(() => {
    const img = viewImgRef.current;
    if (!img) return null;
    const crop = cropData ? { x: cropData.x, y: cropData.y, w: cropData.width, h: cropData.height } : null;
    return visibleContentSize(img.naturalWidth, img.naturalHeight, crop, cropData?.rotate ?? 0);
  }, [cropData, viewImgRef]);
  const {
    zoom, setZoom, zoomScale,
    getBounds, focalFromClient,
    lastTapTime, pinchStart, panStart,
    handleDoubleClickZoom,
    handleWheel,
  } = useZoomPan(id, editMode, viewerContainerRef, getZoomContentSize);

  // ── Preload cache for adjacent photos ──────────────────────────────────
  // Secure items never enter `db.photos`, so the preloader can only learn that
  // a neighbour is a video from the item list (O11).
  const secureMediaTypeOf = useCallback(
    (blobId: string) => secureItems?.find((i) => i.blob_id === blobId)?.media_type,
    [secureItems],
  );
  const { preloadCache, preloadAdjacentPhotos } = usePhotoPreload(
    photoIds, currentIndex, secureMediaTypeOf, secureGallery,
  );

  // ── Slideshow ─────────────────────────────────────────────────────────
  const allPhotos = useLiveQuery(() => db.photos.toArray(), []);
  const viewerMediaTypeMap = useMemo(() => {
    const m = new Map<string, string>();
    if (allPhotos) for (const p of allPhotos) m.set(p.blobId, p.mediaType);
    return m;
  }, [allPhotos]);
  const slideshow = useSlideshow(photoIds, viewerMediaTypeMap);
  // Only show slideshow when opened from an album context
  const hasSlideshow = !!albumId && photoIds ? photoIds.some((id) => {
    const mt = viewerMediaTypeMap.get(id);
    return !mt || mt === "photo" || mt === "gif";
  }) : false;

  // ── Media loading (from hook) ──────────────────────────────────────────
  const {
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
  } = useViewerMedia(preloadCache, secureGallery);

  // ── Video resolution ladder (#49) ─────────────────────────────────────
  // Live-queried rather than read once: a rung finishing its encode while the
  // video is open should make the gear icon appear, and the sync feed writes
  // the ladder into this row when the server's change log nominates the photo.
  const cachedPhotoRow = useLiveQuery(() => (id ? db.photos.get(id) : undefined), [id]);
  // Secured photos are excluded from main-gallery sync, so `db.photos` NEVER
  // holds them — the live query above is a guaranteed miss here and the ladder
  // has to come off the secure item, exactly like `photo_subtype` and
  // `crop_metadata` already do below. Reading the item list rather than IDB is
  // the whole reason securing a video used to remove its quality picker.
  const ladder = useMemo(
    () =>
      secureGallery
        ? (currentSecureItem?.renditions ?? undefined)
        : cachedPhotoRow?.renditions,
    [secureGallery, currentSecureItem, cachedPhotoRow],
  );
  // `enabled: !editMode` is a correctness gate, not a UI one — a crop or trim
  // saved while a 1080p rung is on screen would re-encode the downscale over
  // the user's original. It reverts the selection, not just the control.
  const rendition = useVideoRendition({
    renditions: ladder,
    photoId: id,
    videoRef,
    enabled: !editMode,
  });

  // ── Player errors (O11) ────────────────────────────────────────────────
  // A stream URL freezes the access token into the src; when it expires the
  // next Range request 401s and the element errors. Refresh once and resume
  // at the same playhead. A rung that still fails falls back to the original;
  // only the original failing shows the "not supported" screen.
  const handlePlayerError = useCallback(async (el: HTMLMediaElement) => {
    const src = el.currentSrc || el.src;
    const code = el.error?.code;
    const onRung =
      !!rendition.renditionUrl && streamBlobIdOf(src) === streamBlobIdOf(rendition.renditionUrl);
    if (!onRung) rendition.holdPlayhead();
    const fresh = await retryStream(src, code);
    if (fresh) {
      if (onRung) rendition.swapUrl(fresh);
      return;
    }
    if (onRung) {
      rendition.fail(`media error ${code ?? "unknown"}`);
      return;
    }
    rendition.releasePlayhead();
    setVideoError(true);
  }, [rendition, retryStream, setVideoError]);

  // Audio streams too; it has no rendition hook, so it carries its own
  // playhead across a token refresh. A failure was silent before and is now
  // logged by `retryStream`.
  const audioResumeRef = useRef<number | null>(null);
  const handleAudioError = useCallback(async (el: HTMLAudioElement) => {
    const at = el.currentTime;
    const fresh = await retryStream(el.currentSrc || el.src, el.error?.code);
    audioResumeRef.current = fresh ? at : null;
  }, [retryStream]);

  // Track cast connectivity so the effect below re-sends the current photo the
  // moment a session connects — previously it only ran on photo change, so
  // starting a cast while already viewing a photo (or switching album/gallery
  // context then connecting) showed nothing until the next navigation (#2b).
  const [castConnected, setCastConnected] = useState(
    () => getCastState().state === "connected",
  );
  useEffect(
    () => subscribeCastState((s) => setCastConnected(s === "connected")),
    [],
  );

  // ── Cast: push current photo to Chromecast whenever the viewed photo changes
  //    OR a cast session (re)connects.
  useEffect(() => {
    if (!id) return;
    if (!castConnected) return;
    let cancelled = false;
    (async () => {
      // The route param `id` is the IndexedDB blobId for encrypted galleries
      // (random UUID, not the server's photo id). The server's serve route
      // `/api/photos/:id/file` is keyed by the server photo id, so casting
      // the blobId straight through 404s on the receiver. Resolve to the
      // real serverPhotoId via the local cache; fall back to the route id
      // for non-encrypted galleries where the two are the same.
      const cached = await db.photos.get(id);
      if (cancelled) return;
      const serverId = cached?.serverPhotoId ?? id;
      const { accessToken } = useAuthStore.getState();
      const castUrl = appendGalleryTokenParam(
        `${window.location.origin}/api/photos/${serverId}/file${accessToken ? `?token=${encodeURIComponent(accessToken)}` : ""}`,
      );
      const kind: "photo" | "video" =
        cached?.mediaType === "video" || (mimeType ?? "").startsWith("video/")
          ? "video"
          : "photo";
      castMedia(castUrl, mimeType || "image/jpeg", kind);
    })();
    return () => { cancelled = true; };
  }, [id, mediaUrl, mimeType, castConnected]);

  // ── Actions (from hook) ────────────────────────────────────────────────
  const {
    showLeavePrompt, setShowLeavePrompt,
    saveCopySuccess,
    handleSaveEdit, handleSaveCopy, handleClearCrop,
    handleLeaveAndSave, handleLeaveAndDiscard,
    handleDelete, handleRemoveFromAlbum,
    handleDownload, handleDownloadOriginal,
    handleDownloadConverted, handleDownloadSource,
    handleToggleFavorite,
    isRenderingVideo, setIsRenderingVideo,
    showDownloadChoice, setShowDownloadChoice,
  } = useViewerActions({
    id, mediaUrl, filename, mediaType, mimeType,
    albumId, backTo, photoIds, currentIndex,
    cropCorners, brightness, rotateValue, trimStart, trimEnd, mediaDuration,
    cropData, setCropData, setCropCorners, setBrightness, setRotateValue, setTrimStart, setTrimEnd,
    setEditMode, setError,
    preloadCache,
    // Secure edit (#31): persist crop to the secure item row, not the photos
    // table. Only when the item carries its owning gallery id.
    secure: currentSecureItem?.gallery_id
      ? {
          galleryId: currentSecureItem.gallery_id,
          itemId: currentSecureItem.id,
          onSaved: (metaJson: string | null) => {
            if (id) secureCropOverrides.current.set(id, metaJson);
          },
        }
      : undefined,
  });

  // ── Mutually-exclusive top-bar panels (#15) ────────────────────────────────
  // Info, Tags, and Edit were independent booleans, so opening one stacked it
  // over the others. Each opener now closes the rest; entering edit closes both
  // panels. (Toggling a panel off just closes it.)
  const openInfoPanel = useCallback((next: boolean) => {
    setShowInfoPanel(next);
    if (next) { setShowTagPanel(false); setEditMode(false); }
  }, [setEditMode]);
  const openTagPanel = useCallback((next: boolean) => {
    setShowTagPanel(next);
    if (next) { setShowInfoPanel(false); setEditMode(false); }
  }, [setEditMode]);
  const handleToggleEdit = useCallback(() => {
    if (editMode) { setEditMode(false); return; }
    setShowInfoPanel(false);
    setShowTagPanel(false);
    enterEditMode(mediaType);
  }, [editMode, setEditMode, enterEditMode, mediaType]);

  // ── Load favorite state + info for current photo ──────────────────────────
  useEffect(() => {
    if (!id) return;
    setIsFavorite(false);
    setPhotoSubtype(undefined);
    setBurstId(undefined);
    setMotionServerPhotoId(undefined);
    setPanoImageDims({ width: 0, height: 0 });
    db.photos.get(id).then(async (cached) => {
      if (cached) {
        setIsFavorite(cached.isFavorite ?? false);
        // Set subtype state
        setPhotoSubtype(cached.photoSubtype);
        setBurstId(cached.burstId);
        if (cached.photoSubtype === "motion" && cached.serverPhotoId) {
          setMotionServerPhotoId(cached.serverPhotoId);
        }
        if ((cached.photoSubtype === "panorama" || cached.photoSubtype === "equirectangular") && cached.width && cached.height) {
          setPanoImageDims({ width: cached.width, height: cached.height });
        }
        const allAlbums = await db.albums.toArray();
        const albumNames = allAlbums
          .filter((a) => isAlbumMember(new Set(a.photoBlobIds), cached))
          .map((a) => a.name);
        setPhotoInfo({
          filename: cached.filename, mimeType: cached.mimeType,
          width: cached.width, height: cached.height,
          takenAt: cached.takenAt ? new Date(cached.takenAt).toISOString() : null,
          latitude: cached.latitude, longitude: cached.longitude,
          albumNames,
        });
        if (cached.cropData) {
          try { setCropData(JSON.parse(cached.cropData)); } catch { setCropData(null); }
        } else { setCropData(null); }
      } else {
        setCropData(null);
        // Secured photos are excluded from main-gallery sync, so the IDB cache
        // always misses for them — fall back to the secure gallery's own item
        // list (passed via location.state) for subtype/burst metadata.
        if (secureGallery && secureItems) {
          const secureItem = secureItems.find((i) => i.blob_id === id);
          if (secureItem) {
            setPhotoSubtype(secureItem.photo_subtype ?? undefined);
            setBurstId(secureItem.burst_id ?? undefined);
            if (
              (secureItem.photo_subtype === "panorama" || secureItem.photo_subtype === "equirectangular") &&
              secureItem.width && secureItem.height
            ) {
              setPanoImageDims({ width: secureItem.width, height: secureItem.height });
            }
            // Non-destructive crop lives on the secure item row (#31). Prefer an
            // in-session override (a save made without leaving the viewer) over
            // the stale nav-state snapshot.
            const cropJson = secureCropOverrides.current.has(id!)
              ? secureCropOverrides.current.get(id!)
              : secureItem.crop_metadata;
            if (cropJson) {
              try { setCropData(JSON.parse(cropJson)); } catch { setCropData(null); }
            } else {
              setCropData(null);
            }
          }
        } else if (navBurstId) {
          // Regular burst frame the IDB cache doesn't hold (browser-imported
          // bursts cache only the cover). Restore the burst context the
          // filmstrip passed so the strip stays up and keeps switching frames.
          setBurstId(navBurstId);
        }
      }
    }).catch(() => { setCropData(null); });
  }, [id, secureGallery, secureItems, navBurstId]);

  async function onToggleFavorite() {
    const result = await handleToggleFavorite();
    if (result !== undefined) setIsFavorite(result);
  }

  // ── Navigation ─────────────────────────────────────────────────────────
  const navigateToPhoto = useCallback((index: number) => {
    if (!photoIds || index < 0 || index >= photoIds.length) return;
    const nextId = photoIds[index];
    setSlideDirection(index > currentIndex ? "right" : "left");
    setSlideKey((k) => k + 1);
    // Intra-viewer photo switch: keep the bespoke slide-in animation and opt
    // OUT of the route crossfade so the two don't fight each other. (Entering
    // and leaving the viewer still crossfades via the page view-transition.)
    navigate(`/photo/${nextId}`, {
      replace: true,
      viewTransition: false,
      state: { photoIds, currentIndex: index, albumId, secureGallery, secureAlbumId, secureItems } satisfies ViewerLocationState,
    });
  }, [photoIds, navigate, currentIndex, albumId, secureGallery, secureAlbumId, secureItems]);

  const goPrev = useCallback(() => { if (hasPrev) navigateToPhoto(currentIndex - 1); }, [hasPrev, currentIndex, navigateToPhoto]);
  const goNext = useCallback(() => { if (hasNext) navigateToPhoto(currentIndex + 1); }, [hasNext, currentIndex, navigateToPhoto]);

  // ── Swipe / pinch / double-tap (from hook) ─────────────────────────────
  const { swiped, handleTouchStart, handleTouchMove, handleTouchEnd } = useSwipeNavigation({
    editMode, zoom, setZoom, getBounds, focalFromClient,
    pinchStart, panStart, lastTapTime,
    goPrev, goNext,
    showInfoPanel, setShowInfoPanel,
    navigateBack: () => navigate(-1),
  });

  // ── Load media on id change (with preload cache) ───────────────────────
  useEffect(() => {
    if (!id) return;

    // Reset all edit / playback state so nothing leaks across photos
    resetEditState();

    const cached = preloadCache.current.get(id);
    if (cached) {
      setMediaUrl((prev) => {
        if (prev && !Array.from(preloadCache.current.values()).some(e => e.url === prev)) URL.revokeObjectURL(prev);
        return cached.url;
      });
      setPreviewUrl((prev) => { if (prev) URL.revokeObjectURL(prev); return null; });
      setFilename(cached.filename);
      setMimeType(cached.mimeType);
      setMediaType(cached.mediaType);
      setCropData(cached.cropData ?? null);
      setIsFavorite(cached.isFavorite);
      setLoading(false);
      setError("");
      setVideoError(false);
    } else {
      setMediaUrl((prev) => {
        if (prev && !Array.from(preloadCache.current.values()).some(e => e.url === prev)) URL.revokeObjectURL(prev);
        return null;
      });
      setPreviewUrl((prev) => { if (prev) URL.revokeObjectURL(prev); return null; });
      setCropData(null);
      setFilename("");
      setLoading(true);
      setError("");
      setVideoError(false);
      db.photos.get(id).then(async (dbCached) => {
        const thumb = await resolveThumb(dbCached);
        if (thumb) {
          const url = URL.createObjectURL(new Blob([thumb.data], { type: thumb.mime }));
          setPreviewUrl(url);
        }
        // Use storageBlobId for copies that reference the original's server blob
        const fetchId = dbCached?.storageBlobId || id;
        diagnosticLogger.debug("VIEWER", `Resolved fetchId=${fetchId}`, { storageBlobId: dbCached?.storageBlobId });
        // The row's type, else what a secure item says about itself —
        // `db.photos` never holds one, and untyped media cannot stream (O11).
        loadEncryptedMedia(fetchId, resolveViewerHint(dbCached, currentSecureItem));
      }).catch((err: unknown) => {
        diagnosticLogger.warn("VIEWER", `db.photos lookup failed for ${id}; loading without the row`, {
          error: err instanceof Error ? err.message : String(err),
        });
        loadEncryptedMedia(id, resolveViewerHint(undefined, currentSecureItem));
      });
    }
    const preloadTimer = setTimeout(() => preloadAdjacentPhotos(id), 50);
    return () => clearTimeout(preloadTimer);
  }, [id]);

  // ── Keyboard navigation ────────────────────────────────────────────────
  useEffect(() => {
    function handleKey(e: KeyboardEvent) {
      // The removal dialog owns the keyboard. An arrow here would move the
      // photo UNDER a dialog that still removes the one it was opened for.
      // Escape is NOT protected by this guard alone — closing the dialog flushes
      // before this listener runs — which is why Modal consumes the Escape it
      // acts on (`modalEscapeHandler`).
      if (pendingSecureRemoval) return;
      if (e.key === "Escape") {
        if (showLeavePrompt) setShowLeavePrompt(false);
        else if (editMode) setShowLeavePrompt(true);
        else navigate(backTo);
        return;
      }
      if (editMode) return;
      if (e.key === "ArrowLeft") goPrev();
      if (e.key === "ArrowRight") goNext();
    }
    window.addEventListener("keydown", handleKey);
    return () => window.removeEventListener("keydown", handleKey);
  }, [goPrev, goNext, navigate, backTo, editMode, showLeavePrompt, pendingSecureRemoval]);

  // ── Measure the edit panel so the media area can sit above it (#13) ─────
  // The panel height changes with the active tab (crop is short, trim is
  // tall), so a ResizeObserver keeps the inset accurate without a magic
  // constant. Reset to 0 when leaving edit mode so normal viewing is full-bleed.
  useEffect(() => {
    if (!editMode) { setEditPanelHeight(0); return; }
    const el = editPanelRef.current;
    if (!el) return;
    const update = () => setEditPanelHeight(el.offsetHeight);
    update();
    const ro = new ResizeObserver(update);
    ro.observe(el);
    return () => ro.disconnect();
  }, [editMode, editTab]);

  // ── Measure the crop overlay's coordinate frame AFTER layout settles ───────
  // Runs in a layout effect (post-commit, pre-paint) so the photo box reflects
  // the just-applied editPanelHeight inset and EDIT_CROP_PADDING_SCALE rather
  // than the stale pre-commit layout a render-time getBoundingClientRect would
  // see. Re-measures whenever anything that moves the photo changes: the inset
  // height, the active tab (padding kicks in for crop), rotation, the source,
  // or a fresh decode (editLayoutTick). A window resize listener keeps it
  // pinned during viewport changes. Without this the corner handles drifted off
  // the photo edges and stayed there (#4/#13 follow-up).
  useLayoutEffect(() => {
    if (!editMode || editTab !== "crop") {
      setCropOverlayRects(null);
      return;
    }
    const measure = () => {
      const container = cropContainerRef.current;
      if (!container) return;
      const media = getMediaRect(mediaType);
      if (!media) return;
      setCropOverlayRects({ media, container: container.getBoundingClientRect() });
    };
    measure();
    window.addEventListener("resize", measure);
    return () => window.removeEventListener("resize", measure);
  }, [editMode, editTab, editPanelHeight, rotateValue, mediaType, mediaUrl, slideKey, editLayoutTick, getMediaRect, cropContainerRef]);

  // ── Render ────────────────────────────────────────────────────────────────
  return (
    <div
      className="fixed inset-0 bg-black select-none"
      onTouchStart={handleTouchStart}
      onTouchMove={handleTouchMove}
      onTouchEnd={handleTouchEnd}
    >
      {/* Top bar (overlay) */}
      <ViewerTopBar
        editMode={editMode}
        showOverlay={showOverlay}
        showInfoPanel={showInfoPanel}
        setShowInfoPanel={openInfoPanel}
        showTagPanel={showTagPanel}
        setShowTagPanel={openTagPanel}
        mediaType={mediaType}
        mediaUrl={mediaUrl}
        isFavorite={isFavorite}
        isBackupServer={isBackupServer || secureGallery}
        allowEdit={secureGallery && !isBackupServer}
        isRenderingVideo={isRenderingVideo}
        canRemoveFromAlbum={canRemoveFromAlbum}
        onBack={() => { if (editMode) setShowLeavePrompt(true); else navigate(backTo); }}
        onToggleEdit={handleToggleEdit}
        onToggleFavorite={onToggleFavorite}
        onDownload={handleDownload}
        onDelete={handleDelete}
        onRemoveFromAlbum={handleRemoveFromAlbum}
        onRemoveFromSecureAlbum={canRemoveFromSecureAlbum ? requestSecureRemoval : undefined}
        onStartSlideshow={() => slideshow.start(currentIndex)}
        hasSlideshow={hasSlideshow}
        onOpenInNewWindow={canOpenInNewWindow ? handleOpenInNewWindow : undefined}
        onAddToAlbum={addPicker ? () => setShowAddToAlbum(true) : undefined}
      />

      {/* V2: ⋮ Add to album — regular albums for a regular photo, secure albums
          ONLY for a secured one (a regular album would un-hide it). */}
      {showAddToAlbum && addPicker === "regular" && id && (
        <AddToAlbumModal
          blobIds={[id]}
          onClose={() => setShowAddToAlbum(false)}
          onAdded={(album, count) => {
            setShowAddToAlbum(false);
            toast.success(count > 0 ? `Added to "${album.name}"` : `Already in "${album.name}"`);
          }}
        />
      )}
      {showAddToAlbum && addPicker === "secure" && currentSecureItem && secureItems && (
        <SecureAddToAlbumDialog
          count={1}
          sourceName="this album"
          targets={secureAddTargets}
          busy={secureAddBusy}
          onClose={() => setShowAddToAlbum(false)}
          onPick={async (targetId) => {
            setSecureAddBusy(true);
            const name = secureAddTargets?.find((t) => t.id === targetId)?.name ?? "the album";
            try {
              const summary = secureAddSummary(
                await addSecureItemsTo(targetId, secureItems, [currentSecureItem.id]),
                name,
              );
              if (summary.success) toast.success(summary.success);
              if (summary.error) toast.error(summary.error);
            } catch (err) {
              console.error("[Viewer] secure add to album failed", targetId, err);
              toast.error("Couldn't add to the album");
            } finally {
              setSecureAddBusy(false);
              setShowAddToAlbum(false);
            }
          }}
        />
      )}

      {/* Converting banner — shown while ffmpeg renders a video/audio file */}
      {isRenderingVideo && (
        <div className="absolute top-14 left-1/2 -translate-x-1/2 z-40 flex items-center gap-2 px-4 py-2 rounded-full bg-black/80 text-white text-sm shadow-lg">
          <div className="w-3.5 h-3.5 border-2 border-white/40 border-t-white rounded-full animate-spin flex-shrink-0" />
          Converting… download will begin automatically
          <button
            onClick={() => setIsRenderingVideo(false)}
            className="ml-1 text-white/60 hover:text-white text-base leading-none"
            aria-label="Dismiss"
          >✕</button>
        </div>
      )}

      {/* Content area — fills the viewport for true full-screen viewing. In
          edit mode it is inset below the top bar and above the edit panel so
          the whole photo (and its crop handles) stays visible and unobstructed
          (#13); the crop math reads this element's box, so it adapts for free. */}
      <div
        ref={viewerContainerRef}
        className="absolute left-0 right-0 flex items-center justify-center overflow-hidden"
        style={editMode ? { top: 56, bottom: editPanelHeight } : { top: 0, bottom: 0 }}
        onClick={(e) => {
          if (swiped.current) return;
          if ((e.target as HTMLElement).closest("button")) return;
          if (!editMode) setShowOverlay(prev => !prev);
        }}
        onDoubleClick={handleDoubleClickZoom}
        onWheel={handleWheel}
      >
        {/* Live preview: blurred thumbnail shown while full media loads */}
        {previewUrl && loading && (
          <img src={previewUrl} alt="preview" className="absolute inset-0 w-full h-full object-contain blur-sm opacity-60 pointer-events-none" />
        )}
        {loading && (
          <div className="absolute inset-0 flex items-center justify-center">
            <div className="w-8 h-8 border-2 border-white/30 border-t-white rounded-full animate-spin" />
          </div>
        )}
        {error && <p className="text-red-400 text-sm z-10">{error}</p>}

        {/* Previous / Next arrows */}
        {hasPrev && !editMode && (
          <button onClick={goPrev} className="absolute left-2 top-1/2 -translate-y-1/2 z-20 w-10 h-10 md:w-12 md:h-12 flex items-center justify-center rounded-full bg-black/50 hover:bg-black/80 text-white transition-colors" aria-label="Previous photo">
            <svg className="w-6 h-6" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}><path strokeLinecap="round" strokeLinejoin="round" d="M15.75 19.5L8.25 12l7.5-7.5" /></svg>
          </button>
        )}
        {hasNext && !editMode && (
          <button onClick={goNext} className="absolute right-2 top-1/2 -translate-y-1/2 z-20 w-10 h-10 md:w-12 md:h-12 flex items-center justify-center rounded-full bg-black/50 hover:bg-black/80 text-white transition-colors" aria-label="Next photo">
            <svg className="w-6 h-6" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}><path strokeLinecap="round" strokeLinejoin="round" d="M8.25 4.5l7.5 7.5-7.5 7.5" /></svg>
          </button>
        )}

        {/* Slide animation wrapper */}
        <div
          key={slideKey}
          className={`w-full h-full flex items-center justify-center ${
            slideDirection === "right" ? "slide-in-right" : slideDirection === "left" ? "slide-in-left" : ""
          }`}
        >
        {/* Photo / GIF viewer — wrapper div always mounted so <img> stays in the
             same React tree position across normal ↔ edit transitions, preventing
             blob-URL reload failures (which caused BMP blanking & alt-text filenames) */}
        {mediaUrl && (mediaType === "photo" || mediaType === "gif") && (() => {
          // GIFs are editable too — the live preview applies crop/rotate/
          // brightness via CSS, which animates fine on an <img> GIF; the bake
          // is done server-side via ffmpeg so the animation is preserved.
          const inEdit = editMode && (mediaType === "photo" || mediaType === "gif");
          const rot = inEdit ? ((rotateValue % 360) + 360) % 360 : 0;
          const isSwapped = rot === 90 || rot === 270;

          // Panorama/360° photos use a dedicated viewer (non-edit mode only)
          const isPano = !inEdit && (photoSubtype === "panorama" || photoSubtype === "equirectangular");
          if (isPano) {
            return (
              <PanoramaViewer
                mediaUrl={mediaUrl}
                subtype={photoSubtype as "panorama" | "equirectangular"}
                imageWidth={panoImageDims.width}
                imageHeight={panoImageDims.height}
              />
            );
          }

          return (
            <div
              ref={cropContainerRef}
              className={inEdit
                ? "relative w-full h-full flex items-center justify-center overflow-hidden"
                : "relative w-full h-full flex items-center justify-center"
              }
              onPointerMove={inEdit && editTab === "crop" ? (e: React.PointerEvent) => handleCornerPointerMove(e, mediaType) : undefined}
              onPointerUp={inEdit && editTab === "crop" ? handleCornerPointerUp : undefined}
            >
              <img
                ref={(el) => {
                  (viewImgRef as React.MutableRefObject<HTMLImageElement | null>).current = el;
                  (cropImageRef as React.MutableRefObject<HTMLImageElement | null>).current = el;
                }}
                src={mediaUrl}
                alt={filename}
                className={inEdit
                  ? "w-full h-full object-contain pointer-events-none"
                  : "w-full h-full object-contain transition-transform duration-150"
                }
                draggable={inEdit ? false : undefined}
                onLoad={inEdit ? () => setEditLayoutTick((t) => t + 1) : computeCropZoom}
                onError={() => {
                  // Surface a decode/render failure instead of silently showing
                  // a broken image (or appearing stuck on the thumbnail) — #7.
                  diagnosticLogger.error("VIEWER", `Full image failed to render: ${filename} (mime=${mimeType})`);
                  setError(`This image could not be displayed (${mimeType || "unknown format"}).`);
                }}
                style={{
                  imageRendering: mediaType === "gif" ? "auto" : undefined,
                  ...(inEdit ? (() => {
                    // On every tab EXCEPT crop, a cropped photo previews the
                    // *cropped result* (with the live rotation + brightness
                    // applied), not the whole image — you only see the full
                    // frame when you switch to the Crop tab to re-adjust.
                    const isCropped = cropCorners.x > 0.001 || cropCorners.y > 0.001 ||
                                      cropCorners.w < 0.999 || cropCorners.h < 0.999;
                    const img = cropImageRef.current;
                    const container = cropContainerRef.current;
                    if (editTab !== "crop" && isCropped && img && container && img.naturalWidth > 0) {
                      const cW = container.clientWidth, cH = container.clientHeight;
                      const aspect = img.naturalWidth / img.naturalHeight;
                      let elW: number, elH: number;
                      if (aspect > cW / cH) { elW = cW; elH = cW / aspect; }
                      else { elH = cH; elW = cH * aspect; }
                      if (elW > 0 && elH > 0 && cW > 0 && cH > 0) {
                        return cropFitStyle(
                          { x: cropCorners.x, y: cropCorners.y, w: cropCorners.w, h: cropCorners.h },
                          rot, brightness || undefined, elW, elH, cW, cH,
                        );
                      }
                    }

                    // Crop tab (or no crop): show the full image. The padding
                    // scale shrinks the photo away from the viewport edges so
                    // the corner grab-handles aren't crushed against the border.
                    const editScale = editTab === "crop" ? EDIT_CROP_PADDING_SCALE : 1;
                    const rotScale = isSwapped
                      ? computeRotationScale(cropImageRef.current, cropContainerRef.current)
                      : 1;
                    const totalScale = editScale * rotScale;
                    const transformParts: string[] = [];
                    if (rot !== 0) transformParts.push(`rotate(${rot}deg)`);
                    if (totalScale !== 1) transformParts.push(`scale(${totalScale})`);
                    return {
                      filter: brightness !== 0 ? `brightness(${1 + brightness / 100})` : undefined,
                      ...(transformParts.length > 0 ? { transform: transformParts.join(" ") } : {}),
                    };
                  })() : {
                    // The saved crop stays on while zoomed (it used to drop, showing
                    // the cropped-away area); the zoom is the OUTER transform, about
                    // the centre, in screen px (Q7).
                    ...(cropData ? cropZoomStyle : {}),
                    ...(zoomScale > 1 ? {
                      transform: `${zoomTransform(zoom)}${cropData && cropZoomStyle.transform ? ` ${cropZoomStyle.transform}` : ""}`,
                      transformOrigin: "50% 50%",
                      cursor: "grab",
                    } : {}),
                  }),
                }}
              />
              {/* Motion photo video overlay — auto-plays embedded video */}
              {!inEdit && photoSubtype === "motion" && motionServerPhotoId && (
                <MotionVideoOverlay
                  serverPhotoId={motionServerPhotoId}
                  visible={!editMode}
                />
              )}
              {inEdit && editTab === "crop" && cropOverlayRects && (
                // Coordinate frame is measured in a layout effect (see
                // cropOverlayRects) so the border + handles stay locked to the
                // photo's settled box instead of the stale pre-commit layout a
                // render-time getBoundingClientRect would read.
                <CropOverlay
                  mediaRect={cropOverlayRects.media}
                  containerRect={cropOverlayRects.container}
                  cropCorners={cropCorners}
                  onCornerPointerDown={handleCornerPointerDown}
                />
              )}
            </div>
          );
        })()}

        {/* Video player (normal mode) — rotation applied to inner wrapper,
            custom controls sit outside so they stay upright */}
        {mediaUrl && mediaType === "video" && !videoError && !editMode && (() => {
          const rot = (((cropData?.rotate ?? 0) % 360) + 360) % 360;
          const isSwapped = rot === 90 || rot === 270;
          const rotStyle: React.CSSProperties = rot !== 0
            ? { transform: `rotate(${rot}deg)${isSwapped ? ` scale(${computeRotationScale(videoRef.current, viewerContainerRef.current)})` : ""}` }
            : {};
          // When crop data is present, use the full crop zoom style (includes
          // translate + scale + rotate + brightness), matching the photo behavior.
          // Otherwise fall back to simple rotation styling.
          const hasCropZoom = cropData && Object.keys(cropZoomStyle).length > 0;
          const wrapperStyle: React.CSSProperties = hasCropZoom ? cropZoomStyle : rotStyle;
          return (
          <div className="relative max-w-full max-h-full w-full h-full flex items-center justify-center">
            {/* Rotation/crop wrapper — only the video is transformed */}
            <div
              className="max-w-full max-h-full w-full h-full flex items-center justify-center"
              style={wrapperStyle}
            >
              <video
                ref={videoRef}
                // A selected rung replaces the source; null means the photo's
                // own blob, which is also what the "Original" entry selects —
                // the source rung IS this blob, so it is never re-downloaded.
                src={rendition.renditionUrl ?? mediaUrl}
                playsInline autoPlay loop
                className="w-full h-full"
                style={{
                  objectFit: 'contain' as const,
                  background: "black",
                  // Apply brightness only when NOT using cropZoomStyle (which includes its own filter)
                  ...(!hasCropZoom && cropData?.brightness ? { filter: `brightness(${1 + (cropData.brightness ?? 0) / 100})` } : {}),
                }}
                onLoadedMetadata={(e) => {
                  const v = e.currentTarget;
                  setMediaDuration(v.duration || 0);
                  if (cropData?.trimStart && cropData.trimStart > 0) v.currentTime = cropData.trimStart;
                  // Recompute crop zoom now that video dimensions are known
                  computeCropZoom();
                  // Restore the playhead after a quality switch or a token
                  // refresh, so neither restarts the video. No-op otherwise.
                  rendition.handleLoadedMetadata();
                  noteMediaReady(v.currentSrc || v.src);
                }}
                onTimeUpdate={(e) => {
                  // Loop back to the trim start (not natural end) when a trim is
                  // set, so trimmed videos loop within their range. The native
                  // `loop` attribute handles untrimmed videos.
                  if (cropData?.trimEnd && e.currentTarget.currentTime >= cropData.trimEnd) {
                    e.currentTarget.currentTime = cropData?.trimStart ?? 0;
                  }
                }}
                onError={(e) => { void handlePlayerError(e.currentTarget); }}
              />
            </div>
            {/* Custom controls — NOT rotated */}
            <VideoControls
              videoRef={videoRef}
              visible={showOverlay}
              renditions={rendition.available}
              selectedRendition={rendition.selected}
              switchingRendition={rendition.switching}
              onSelectRendition={rendition.select}
            />
          </div>
          );
        })()}

        {/* Video edit mode — rotation applied to wrapper div, custom controls outside
            so they stay upright (same pattern as normal mode) */}
        {editMode && mediaUrl && mediaType === "video" && !videoError && (() => {
          const rot = ((rotateValue % 360) + 360) % 360;
          const isSwapped = rot === 90 || rot === 270;
          // Compose rotation + edit-mode padding inset (crop tab only),
          // mirroring the photo branch above so video crop handles are
          // equally grabbable near the screen edge.
          const editScale = editTab === "crop" ? EDIT_CROP_PADDING_SCALE : 1;
          const rotScale = isSwapped
            ? computeRotationScale(videoRef.current, cropContainerRef.current)
            : 1;
          const totalScale = editScale * rotScale;
          const transformParts: string[] = [];
          if (rot !== 0) transformParts.push(`rotate(${rot}deg)`);
          if (totalScale !== 1) transformParts.push(`scale(${totalScale})`);
          const rotStyle: React.CSSProperties = transformParts.length > 0
            ? { transform: transformParts.join(" ") }
            : {};
          return (
          <div
            ref={cropContainerRef}
            className="relative w-full h-full flex items-center justify-center overflow-hidden"
            onPointerMove={editTab === "crop" ? (e: React.PointerEvent) => handleCornerPointerMove(e, mediaType) : undefined}
            onPointerUp={editTab === "crop" ? handleCornerPointerUp : undefined}
          >
            {/* Rotation wrapper — only the video is rotated */}
            <div
              className="max-w-full max-h-full w-full h-full flex items-center justify-center"
              style={rotStyle}
            >
              <video
                ref={videoRef}
                src={mediaUrl}
                playsInline autoPlay={false}
                className="max-w-full max-h-full pointer-events-auto"
                style={{
                  background: "black",
                  filter: brightness !== 0 ? `brightness(${1 + brightness / 100})` : undefined,
                }}
                onLoadedMetadata={(e) => {
                  const v = e.currentTarget;
                  const dur = v.duration || 0;
                  setMediaDuration(dur);
                  if (trimEnd <= 0 || trimEnd > dur) setTrimEnd(dur);
                  if (trimStart > 0) v.currentTime = trimStart;
                  // Video dimensions are now known — re-measure the crop frame.
                  setEditLayoutTick((t) => t + 1);
                }}
                onTimeUpdate={(e) => {
                  if (editTab === "trim" && trimEnd > 0 && e.currentTarget.currentTime >= trimEnd) {
                    e.currentTarget.pause();
                    e.currentTarget.currentTime = trimEnd;
                  }
                }}
              />
            </div>
            {/* Custom controls — NOT rotated (sits outside rotation wrapper) */}
            <VideoControls videoRef={videoRef} visible={true} />
            {editTab === "crop" && cropOverlayRects && (
              <CropOverlay
                mediaRect={cropOverlayRects.media}
                containerRect={cropOverlayRects.container}
                cropCorners={cropCorners}
                onCornerPointerDown={handleCornerPointerDown}
              />
            )}
          </div>
          );
        })()}

        {/* Video format not supported fallback */}
        {mediaUrl && mediaType === "video" && videoError && (
          <div className="w-full h-full flex flex-col items-center justify-center" style={{ background: "black" }}>
            <svg className="w-16 h-16 text-gray-500 mb-4" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={1.5}>
              <path strokeLinecap="round" strokeLinejoin="round" d="m15.75 10.5 4.72-4.72a.75.75 0 0 1 1.28.53v11.38a.75.75 0 0 1-1.28.53l-4.72-4.72M4.5 18.75h9a2.25 2.25 0 0 0 2.25-2.25v-9a2.25 2.25 0 0 0-2.25-2.25h-9A2.25 2.25 0 0 0 2.25 7.5v9a2.25 2.25 0 0 0 2.25 2.25Z" />
            </svg>
            <p className="text-gray-300 text-sm mb-1">This video format is not supported by your browser.</p>
            <p className="text-gray-500 text-xs mb-4 px-4 text-center truncate max-w-[80%]">{filename}</p>
            <button onClick={handleDownload} className="btn btn-primary btn-md">Download</button>
          </div>
        )}

        {/* Audio player (normal mode) */}
        {mediaUrl && mediaType === "audio" && !editMode && (
          <div className="w-full h-full flex flex-col items-center justify-center" style={{ background: "black" }}>
            <div className="text-gray-400 text-6xl mb-6">♫</div>
            <p className="text-gray-300 text-sm mb-6 px-4 text-center truncate max-w-[80%]">{filename}</p>
            <audio
              ref={audioRef}
              src={mediaUrl}
              controls autoPlay
              className="w-full max-w-md"
              style={{ filter: "invert(1) hue-rotate(180deg)", opacity: 0.85 }}
              onLoadedMetadata={(e) => {
                const a = e.currentTarget;
                const dur = a.duration;
                if (dur && isFinite(dur) && dur > 0) setMediaDuration(dur);
                if (audioResumeRef.current !== null) {
                  a.currentTime = audioResumeRef.current;
                  audioResumeRef.current = null;
                } else if (cropData?.trimStart && cropData.trimStart > 0) a.currentTime = cropData.trimStart;
                noteMediaReady(a.currentSrc || a.src);
              }}
              onDurationChange={(e) => {
                const dur = e.currentTarget.duration;
                if (dur && isFinite(dur) && dur > 0) setMediaDuration(dur);
              }}
              onTimeUpdate={(e) => {
                if (cropData?.trimEnd && e.currentTarget.currentTime >= cropData.trimEnd) {
                  e.currentTarget.pause();
                  e.currentTarget.currentTime = cropData.trimEnd;
                }
              }}
              onError={(e) => { void handleAudioError(e.currentTarget); }}
            />
          </div>
        )}

        {/* Audio edit mode */}
        {editMode && mediaUrl && mediaType === "audio" && (
          <div className="w-full h-full flex flex-col items-center justify-center" style={{ background: "black" }}>
            <div className="text-gray-400 text-6xl mb-6">♫</div>
            <p className="text-gray-300 text-sm mb-4 px-4 text-center truncate max-w-[80%]">{filename}</p>
            <p className="text-gray-500 text-xs mb-6">Adjust trim points below, then preview with the player</p>
            <audio
              ref={audioRef}
              src={mediaUrl}
              controls autoPlay={false}
              className="w-full max-w-md"
              style={{ filter: "invert(1) hue-rotate(180deg)", opacity: 0.85 }}
              onLoadedMetadata={(e) => {
                const a = e.currentTarget;
                const dur = a.duration;
                if (dur && isFinite(dur) && dur > 0) {
                  setMediaDuration(dur);
                  if (trimEnd <= 0 || trimEnd > dur) setTrimEnd(dur);
                }
                if (trimStart > 0) a.currentTime = trimStart;
              }}
              onDurationChange={(e) => {
                const dur = e.currentTarget.duration;
                if (dur && isFinite(dur) && dur > 0) {
                  setMediaDuration(dur);
                  if (trimEnd <= 0 || trimEnd > dur) setTrimEnd(dur);
                }
              }}
              onTimeUpdate={(e) => {
                if (trimEnd > 0 && e.currentTarget.currentTime >= trimEnd) {
                  e.currentTarget.pause();
                  e.currentTarget.currentTime = trimEnd;
                }
              }}
            />
          </div>
        )}
        </div>{/* end slide animation wrapper */}

        {/* Burst photo filmstrip — scroll through burst frames */}
        {burstId && !editMode && (
          <BurstStrip
            burstId={burstId}
            currentPhotoId={id!}
            visible={showOverlay}
            secureFrames={secureBurstFrames}
            onSelectFrame={(frameId) => {
              // Navigate to the selected burst frame
              if (frameId === id) return;
              // Burst-frame switch is intra-viewer too — skip the crossfade.
              // Pass burstId so the filmstrip survives hops to frames the IDB
              // cache doesn't hold.
              navigate(`/photo/${frameId}`, {
                replace: true,
                viewTransition: false,
                state: { photoIds, currentIndex, albumId, secureGallery, secureAlbumId, secureItems, burstId } satisfies ViewerLocationState,
              });
            }}
          />
        )}
      </div>

      {/* Edit panel */}
      {editMode && mediaUrl && (mediaType === "photo" || mediaType === "gif" || mediaType === "video" || mediaType === "audio") && (
        <ViewerEditPanel
          editTab={editTab} setEditTab={setEditTab}
          mediaType={editMediaType(mediaType, mimeType)} brightness={brightness} setBrightness={setBrightness}
          rotateValue={rotateValue} onRotate={rotateBy}
          cropData={cropData} trimStart={trimStart} trimEnd={trimEnd}
          setTrimStart={setTrimStart} setTrimEnd={setTrimEnd} duration={mediaDuration}
          onSave={handleSaveEdit} onSaveCopy={handleSaveCopy}
          onClear={handleClearCrop} onCancel={() => setEditMode(false)}
          secureEdit={secureGallery}
          rootRef={editPanelRef}
        />
      )}

      {/* Photo info panel */}
      <PhotoInfoPanel
        show={showInfoPanel}
        onClose={() => setShowInfoPanel(false)}
        photoId={id}
        photoInfo={photoInfo}
        onSubtypeChange={(subtype) => {
          setPhotoSubtype(subtype === "none" ? undefined : subtype);
          if (
            (subtype === "panorama" || subtype === "equirectangular") &&
            photoInfo?.width &&
            photoInfo?.height
          ) {
            setPanoImageDims({ width: photoInfo.width, height: photoInfo.height });
          }
        }}
      />

      {/* Tag panel */}
      <TagPanel show={showTagPanel} onClose={() => setShowTagPanel(false)} photoId={id} />
      <LeavePrompt show={showLeavePrompt} onCancel={() => setShowLeavePrompt(false)} onDiscard={handleLeaveAndDiscard} onSave={handleLeaveAndSave} />

      {/* Download choice dialog for converted files */}
      {showDownloadChoice && (
        <DownloadChoiceModal
          onConvertedDownload={handleDownloadConverted}
          onSourceDownload={handleDownloadSource}
          onCancel={() => setShowDownloadChoice(false)}
        />
      )}

      {/* Remove from secure album (F4) — the grid's dialog, over the viewer, so
          Cancel keeps you here. `blocked` = membership unknown; the only thing
          that can resolve it is a fresh feed, which the grid fetches on mount.
          The wrapper stops touches reaching the root's swipe handlers: Modal is
          not a portal (and React events bubble through portals anyway), so a
          swipe on the dialog would move the photo under it — the touch twin of
          the keyboard guard in `handleKey`. */}
      {pendingSecureRemoval && (
      <div
        onTouchStart={stopTouch}
        onTouchMove={stopTouch}
        onTouchEnd={stopTouch}
      >
      {pendingSecureRemoval.verdict.kind === "confirm" && (
        <ConfirmDialog
          title={pendingSecureRemoval.verdict.title}
          body={pendingSecureRemoval.verdict.body}
          confirmLabel={pendingSecureRemoval.mode === "library" ? "Move out of Secure" : "Remove"}
          cancelLabel="Cancel"
          busy={removingSecure}
          busyLabel={pendingSecureRemoval.mode === "library" ? "Moving…" : "Removing…"}
          onConfirm={confirmSecureRemoval}
          onCancel={() => setPendingSecureRemoval(null)}
        />
      )}
      {pendingSecureRemoval.verdict.kind === "blocked" && (
        <ConfirmDialog
          title={pendingSecureRemoval.verdict.title}
          body={pendingSecureRemoval.verdict.body}
          confirmLabel="Refresh"
          cancelLabel="Cancel"
          onConfirm={() => navigate(backTo, { replace: true })}
          onCancel={() => setPendingSecureRemoval(null)}
        />
      )}
      </div>
      )}

      {/* Save Copy success toast */}
      {saveCopySuccess && (
        <div className="fixed top-16 left-1/2 -translate-x-1/2 z-50 bg-green-600 text-white px-4 py-2 rounded-lg shadow-lg text-sm font-medium animate-fade-in">
          Copy saved ✓
        </div>
      )}

      {/* Slideshow overlay */}
      <SlideshowHost slideshow={slideshow} persist={!secureGallery} />

    </div>
  );
}
