import { useState, useEffect, useRef, useCallback } from "react";
import {
  ZOOM_IDENTITY, doubleTapStep, fitBox, wheelStep,
  type Point, type Size, type ZoomBounds, type ZoomState,
} from "../utils/zoomPan";

/** A pinch in progress: where it started, in screen terms. */
export interface PinchStart { dist: number; mid: Point; zoom: ZoomState }
/** A one-finger pan in progress. */
export interface PanStart { x: number; y: number; zoom: ZoomState }

/**
 * Hook managing zoom and pan state for the photo Viewer.
 *
 * All the arithmetic lives in `utils/zoomPan.ts` (Q7): the photo is bounded to
 * its visible box, so it can never be zoomed or panned off screen. This hook
 * only owns the state, measures the bounds, and wires double-click + wheel;
 * pinch and pan are driven by useSwipeNavigation through the same model.
 * Resets zoom when the photo changes or edit mode is entered.
 *
 * `getContentSize` returns the source size of what is visible at 1× (the saved
 * crop, rotated) — see `visibleContentSize`. Null ⇒ bounded by the container.
 */
export default function useZoomPan(
  id: string | undefined,
  editMode: boolean,
  viewerContainerRef: React.RefObject<HTMLDivElement | null>,
  getContentSize: () => Size | null,
) {
  const [zoom, setZoom] = useState<ZoomState>(ZOOM_IDENTITY);
  const lastTapTime = useRef(0);
  const pinchStart = useRef<PinchStart | null>(null);
  const panStart = useRef<PanStart | null>(null);

  // Reset zoom when photo changes or entering edit mode
  useEffect(() => {
    setZoom(ZOOM_IDENTITY);
  }, [id, editMode]);

  const getContentSizeRef = useRef(getContentSize);
  getContentSizeRef.current = getContentSize;

  /** The current bounds, measured now (null ⇒ no container yet). */
  const getBounds = useCallback((): ZoomBounds | null => {
    const el = viewerContainerRef.current;
    if (!el) return null;
    const container = { w: el.clientWidth, h: el.clientHeight };
    if (container.w <= 0 || container.h <= 0) return null;
    return { box: fitBox(getContentSizeRef.current(), container), container };
  }, [viewerContainerRef]);

  /** A client-space point as an offset from the container's centre. */
  const focalFromClient = useCallback((clientX: number, clientY: number): Point | null => {
    const rect = viewerContainerRef.current?.getBoundingClientRect();
    if (!rect) return null;
    return { x: clientX - (rect.left + rect.width / 2), y: clientY - (rect.top + rect.height / 2) };
  }, [viewerContainerRef]);

  function handleDoubleClickZoom(e: React.MouseEvent) {
    if (editMode) return;
    const b = getBounds();
    const f = focalFromClient(e.clientX, e.clientY);
    if (!b || !f) return;
    setZoom((z) => doubleTapStep(z, f, b));
  }

  function handleWheel(e: React.WheelEvent) {
    if (editMode) return;
    e.preventDefault();
    const b = getBounds();
    const f = focalFromClient(e.clientX, e.clientY);
    if (!b || !f) return;
    setZoom((z) => wheelStep(z, e.deltaY, f, b));
  }

  return {
    zoom, setZoom,
    zoomScale: zoom.scale,
    getBounds,
    focalFromClient,
    lastTapTime,
    pinchStart,
    panStart,
    handleDoubleClickZoom,
    handleWheel,
  };
}
