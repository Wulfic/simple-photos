/**
 * The viewer's zoom model (Q7) — pure, so the gesture hooks only feed it input.
 *
 * State is a scale `s` ∈ [ZOOM_MIN, ZOOM_MAX] and a translation (x, y) in screen
 * px, applied as `translate(x, y) scale(s)` with the transform origin fixed at
 * the element's (= container's) centre. Every step is clamped so the photo's
 * visible box can never leave the screen: per axis |t| ≤ max(0, (s·box − c)/2).
 * Zooming out shrinks that bound, which pulls the photo back in; at 1× it is
 * exactly centred.
 *
 * Before Q7 the pan was unbounded and every wheel tick / new pinch moved the
 * CSS transform-origin while already scaled, which shifts the photo by
 * (1 − s)·Δorigin — the "drift off screen forever" report.
 *
 * The Android twin is `viewer/ZoomMath.kt`; both test files share vectors.
 */

export const ZOOM_MIN = 1;
export const ZOOM_MAX = 5;
export const ZOOM_DOUBLE_TAP = 2;
/** A gesture that ends below this scale snaps back to fit. */
export const ZOOM_SNAP = 1.05;
/** Wheel zoom rate per deltaY unit. */
export const ZOOM_WHEEL_RATE = 0.002;

export interface ZoomState { scale: number; x: number; y: number }
export interface Size { w: number; h: number }
/** `box` = the photo's visible box at 1×; `container` = the viewer's box. */
export interface ZoomBounds { box: Size; container: Size }
/** A point relative to the container's centre, in px. */
export interface Point { x: number; y: number }

export const ZOOM_IDENTITY: ZoomState = { scale: 1, x: 0, y: 0 };

/** Contain-fit of a `content`-sized box into `container`. Unknown content ⇒ the container. */
export function fitBox(content: Size | null, container: Size): Size {
  if (!content || content.w <= 0 || content.h <= 0 || container.w <= 0 || container.h <= 0) {
    return { w: container.w, h: container.h };
  }
  const k = Math.min(container.w / content.w, container.h / content.h);
  return { w: content.w * k, h: content.h * k };
}

/**
 * The size (in source px) of what the viewer shows at 1×: the saved crop rect,
 * swapped on a quarter turn, or the whole image. Only its aspect matters.
 */
export function visibleContentSize(
  natW: number,
  natH: number,
  crop: { x: number; y: number; w: number; h: number } | null,
  rotate: number,
): Size | null {
  if (!(natW > 0) || !(natH > 0)) return null;
  const w = crop && crop.w > 0 ? crop.w * natW : natW;
  const h = crop && crop.h > 0 ? crop.h * natH : natH;
  const rot = ((rotate % 360) + 360) % 360;
  return rot === 90 || rot === 270 ? { w: h, h: w } : { w, h };
}

function maxPan(scale: number, b: ZoomBounds): Point {
  return {
    x: Math.max(0, (scale * b.box.w - b.container.w) / 2),
    y: Math.max(0, (scale * b.box.h - b.container.h) / 2),
  };
}

function clampAbs(v: number, max: number): number {
  const c = Math.min(max, Math.max(-max, v));
  return c === 0 ? 0 : c; // never -0
}

/** Scale into [ZOOM_MIN, ZOOM_MAX], translation into the visible-box bound. */
export function clampZoom(z: ZoomState, b: ZoomBounds): ZoomState {
  const scale = Math.min(ZOOM_MAX, Math.max(ZOOM_MIN, z.scale));
  const m = maxPan(scale, b);
  return { scale, x: clampAbs(z.x, m.x), y: clampAbs(z.y, m.y) };
}

/** Zoom to `scale` keeping the content under `focal` (centre-relative) fixed. */
export function zoomAbout(z: ZoomState, scale: number, focal: Point, b: ZoomBounds): ZoomState {
  const s = Math.min(ZOOM_MAX, Math.max(ZOOM_MIN, scale));
  const k = s / z.scale;
  return clampZoom(
    { scale: s, x: focal.x - (focal.x - z.x) * k, y: focal.y - (focal.y - z.y) * k },
    b,
  );
}

/** Move a zoomed photo by (dx, dy). At 1× nothing moves (the bound is 0). */
export function panBy(z: ZoomState, dx: number, dy: number, b: ZoomBounds): ZoomState {
  return clampZoom({ scale: z.scale, x: z.x + dx, y: z.y + dy }, b);
}

/**
 * One pinch frame, computed from the pinch's START (no per-frame accumulation):
 * scale by `ratio` about the start midpoint, then follow the midpoint's travel.
 */
export function pinchStep(
  start: ZoomState,
  startMid: Point,
  mid: Point,
  ratio: number,
  b: ZoomBounds,
): ZoomState {
  const scaled = zoomAbout(start, start.scale * ratio, startMid, b);
  return panBy(scaled, mid.x - startMid.x, mid.y - startMid.y, b);
}

/** One wheel tick about the cursor. Reaching 1× resets exactly. */
export function wheelStep(z: ZoomState, deltaY: number, focal: Point, b: ZoomBounds): ZoomState {
  const next = z.scale - deltaY * ZOOM_WHEEL_RATE;
  if (next <= ZOOM_MIN) return ZOOM_IDENTITY;
  return zoomAbout(z, next, focal, b);
}

/** Double-tap / double-click: zoomed ⇒ fit; at fit ⇒ 2× about the tap point. */
export function doubleTapStep(z: ZoomState, focal: Point, b: ZoomBounds): ZoomState {
  if (z.scale > ZOOM_MIN) return ZOOM_IDENTITY;
  return zoomAbout(ZOOM_IDENTITY, ZOOM_DOUBLE_TAP, focal, b);
}

/** End of a gesture: a near-fit scale snaps to exactly fit, centred. */
export function snapToFit(z: ZoomState): ZoomState {
  return z.scale <= ZOOM_SNAP ? ZOOM_IDENTITY : z;
}

/** The CSS transform for `z` (origin must be the element centre). */
export function zoomTransform(z: ZoomState): string {
  return `translate(${z.x}px, ${z.y}px) scale(${z.scale})`;
}
