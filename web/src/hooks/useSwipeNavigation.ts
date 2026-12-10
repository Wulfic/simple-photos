/**
 * Hook for touch/swipe navigation gestures in the Viewer.
 *
 * Handles:
 *  - Horizontal swipe: prev/next photo navigation
 *  - Vertical swipe: up → info panel, down → close viewer / dismiss panel
 *  - Pinch-to-zoom, double-tap-to-zoom and panning while zoomed — all through
 *    the bounded zoom model in `utils/zoomPan.ts` (Q7), state from useZoomPan
 */
import { useRef, useCallback } from "react";
import {
  doubleTapStep, panBy, pinchStep, snapToFit,
  type Point, type ZoomBounds, type ZoomState,
} from "../utils/zoomPan";
import type { PanStart, PinchStart } from "./useZoomPan";

interface UseSwipeNavigationParams {
  editMode: boolean;
  zoom: ZoomState;
  setZoom: (next: ZoomState | ((prev: ZoomState) => ZoomState)) => void;
  getBounds: () => ZoomBounds | null;
  focalFromClient: (clientX: number, clientY: number) => Point | null;
  pinchStart: React.MutableRefObject<PinchStart | null>;
  panStart: React.MutableRefObject<PanStart | null>;
  lastTapTime: React.MutableRefObject<number>;
  goPrev: () => void;
  goNext: () => void;
  showInfoPanel: boolean;
  setShowInfoPanel: (v: boolean) => void;
  navigateBack: () => void;
}

function touchMid(e: React.TouchEvent): { x: number; y: number; dist: number } {
  const a = e.touches[0];
  const b = e.touches[1];
  return {
    x: (a.clientX + b.clientX) / 2,
    y: (a.clientY + b.clientY) / 2,
    dist: Math.hypot(a.clientX - b.clientX, a.clientY - b.clientY),
  };
}

export default function useSwipeNavigation({
  editMode,
  zoom,
  setZoom,
  getBounds,
  focalFromClient,
  pinchStart,
  panStart,
  lastTapTime,
  goPrev,
  goNext,
  showInfoPanel,
  setShowInfoPanel,
  navigateBack,
}: UseSwipeNavigationParams) {
  const zoomScale = zoom.scale;
  const touchStartX = useRef<number | null>(null);
  const touchStartY = useRef<number | null>(null);
  const swiped = useRef(false);

  const handleTouchStart = useCallback((e: React.TouchEvent) => {
    if (e.touches.length === 2) {
      // Pinch start: remember where it began; every frame is computed from here
      // (no transform-origin moves — that was the Q7 drift).
      const m = touchMid(e);
      const mid = focalFromClient(m.x, m.y);
      pinchStart.current = mid && m.dist > 0 ? { dist: m.dist, mid, zoom } : null;
      panStart.current = null;
      swiped.current = true;
      return;
    }
    touchStartX.current = e.touches[0].clientX;
    touchStartY.current = e.touches[0].clientY;
    swiped.current = false;

    // Double-tap detection
    const now = Date.now();
    if (now - lastTapTime.current < 300 && !editMode) {
      const b = getBounds();
      const f = focalFromClient(e.touches[0].clientX, e.touches[0].clientY);
      if (b && f) setZoom(doubleTapStep(zoom, f, b));
      swiped.current = true;
      lastTapTime.current = 0;
      return;
    }
    lastTapTime.current = now;

    // Pan start when zoomed in
    if (zoomScale > 1) {
      panStart.current = { x: e.touches[0].clientX, y: e.touches[0].clientY, zoom };
    }
  }, [editMode, zoom, zoomScale, setZoom, getBounds, focalFromClient, pinchStart, panStart, lastTapTime]);

  const handleTouchMove = useCallback((e: React.TouchEvent) => {
    if (editMode) return;
    // Pinch-to-zoom: scale about the start midpoint, follow the midpoint, bounded.
    const pinch = pinchStart.current;
    if (e.touches.length === 2 && pinch) {
      const m = touchMid(e);
      const mid = focalFromClient(m.x, m.y);
      const b = getBounds();
      if (!mid || !b) return;
      setZoom(pinchStep(pinch.zoom, pinch.mid, mid, m.dist / pinch.dist, b));
      return;
    }
    // Pan when zoomed — bounded to the photo's edges.
    const pan = panStart.current;
    if (zoomScale > 1 && pan && e.touches.length === 1) {
      const b = getBounds();
      if (!b) return;
      setZoom(panBy(pan.zoom, e.touches[0].clientX - pan.x, e.touches[0].clientY - pan.y, b));
      swiped.current = true;
    }
  }, [editMode, zoomScale, setZoom, getBounds, focalFromClient, pinchStart, panStart]);

  const handleTouchEnd = useCallback((e: React.TouchEvent) => {
    if (editMode) return;
    const wasPinching = pinchStart.current !== null;
    pinchStart.current = null;
    panStart.current = null;

    // Snap back to fit when a gesture ends near 1× (after pinch-out)
    setZoom(snapToFit);

    // If we were pinching and ended up back at 1×, allow next swipe gesture
    if (wasPinching && zoomScale <= 1.05) {
      swiped.current = false;
      touchStartX.current = null;
      touchStartY.current = null;
      return;
    }

    if (touchStartX.current === null || touchStartY.current === null || swiped.current) return;
    // Only allow swipe navigation when not zoomed in
    if (zoomScale > 1) return;
    const dx = e.changedTouches[0].clientX - touchStartX.current;
    const dy = e.changedTouches[0].clientY - touchStartY.current;
    const absDx = Math.abs(dx);
    const absDy = Math.abs(dy);
    // Require a minimum 50px horizontal swipe that's more horizontal than vertical
    if (absDx > 50 && absDx > absDy * 1.5) {
      swiped.current = true;
      if (dx > 0) goPrev();
      else goNext();
    }
    // Vertical swipe: up → info panel, down → close viewer
    else if (absDy > 80 && absDy > absDx * 1.5) {
      swiped.current = true;
      if (dy < 0) {
        setShowInfoPanel(true);
      } else {
        if (showInfoPanel) {
          setShowInfoPanel(false);
        } else {
          navigateBack();
        }
      }
    }
    touchStartX.current = null;
    touchStartY.current = null;
  }, [editMode, zoomScale, setZoom, pinchStart, panStart, goPrev, goNext, showInfoPanel, setShowInfoPanel, navigateBack]);

  return {
    swiped,
    handleTouchStart,
    handleTouchMove,
    handleTouchEnd,
  };
}
