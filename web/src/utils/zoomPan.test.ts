/**
 * Q7 zoom model. Vectors are shared with Android's ZoomMathTest — change both.
 * Container 400×800 (a phone in portrait); landscape photo 4000×3000 ⇒ 1× box 400×300.
 */
import { describe, expect, it } from "vitest";
import {
  ZOOM_IDENTITY, ZOOM_MAX,
  clampZoom, doubleTapStep, fitBox, panBy, pinchStep, snapToFit, visibleContentSize,
  wheelStep, zoomAbout, zoomTransform,
  type ZoomBounds,
} from "./zoomPan";

const container = { w: 400, h: 800 };
const landscape: ZoomBounds = { box: fitBox({ w: 4000, h: 3000 }, container), container };
const portrait: ZoomBounds = { box: fitBox({ w: 3000, h: 4000 }, container), container };

describe("zoomPan (Q7)", () => {
  it("fits the photo's box into the container", () => {
    expect(landscape.box).toEqual({ w: 400, h: 300 });
    expect(portrait.box.w).toBeCloseTo(400);
    expect(portrait.box.h).toBeCloseTo(533.333, 2);
    expect(fitBox(null, container)).toEqual(container);
  });

  it("a pan cannot push the photo past its edges", () => {
    const z = panBy({ scale: 2, x: 0, y: 0 }, 500, 300, landscape);
    // 2× box = 800×600: 200 px of slack each side horizontally, none vertically
    // (600 < 800 ⇒ stays centred).
    expect(z).toEqual({ scale: 2, x: 200, y: 0 });
    expect(panBy(z, -5000, -5000, landscape)).toEqual({ scale: 2, x: -200, y: 0 });
  });

  it("zooming in keeps the point under the fingers fixed", () => {
    expect(zoomAbout(ZOOM_IDENTITY, 2, { x: 100, y: 0 }, landscape)).toEqual({ scale: 2, x: -100, y: 0 });
  });

  it("zooming OUT pulls a far-panned photo back on screen — the drift", () => {
    // 4×, panned to the right edge (max (1600 − 400)/2 = 600), zoom out to 2× about the centre:
    // unbounded it would sit at 300; the 2× bound is 200.
    const z = zoomAbout({ scale: 4, x: 600, y: 0 }, 2, { x: 0, y: 0 }, landscape);
    expect(z).toEqual({ scale: 2, x: 200, y: 0 });
  });

  it("back at fit the photo is exactly centred", () => {
    expect(zoomAbout({ scale: 3, x: 400, y: 0 }, 1, { x: 150, y: -90 }, landscape)).toEqual(ZOOM_IDENTITY);
  });

  it("a portrait photo pans both ways once it outgrows the screen", () => {
    expect(clampZoom({ scale: 3, x: 9999, y: -9999 }, portrait)).toEqual({ scale: 3, x: 400, y: -400 });
  });

  it("scale stays within fit … max", () => {
    expect(clampZoom({ scale: 9, x: 0, y: 0 }, landscape).scale).toBe(ZOOM_MAX);
    expect(clampZoom({ scale: 0.2, x: 50, y: 50 }, landscape)).toEqual(ZOOM_IDENTITY);
  });

  it("a pinch scales about its start midpoint and follows the midpoint", () => {
    expect(pinchStep(ZOOM_IDENTITY, { x: 0, y: 0 }, { x: 50, y: 0 }, 2, landscape))
      .toEqual({ scale: 2, x: 50, y: 0 });
    // Pinching back in from a panned 4× never leaves the 2× bound.
    expect(pinchStep({ scale: 4, x: 600, y: 0 }, { x: -150, y: 0 }, { x: 150, y: 0 }, 0.5, landscape))
      .toEqual({ scale: 2, x: 200, y: 0 });
  });

  it("wheel zoom is cursor-anchored and resets exactly at fit", () => {
    const zin = wheelStep(ZOOM_IDENTITY, -500, { x: 100, y: 0 }, landscape); // 1 → 2
    expect(zin).toEqual({ scale: 2, x: -100, y: 0 });
    // Moving the cursor between ticks no longer moves the photo by itself.
    const zout = wheelStep(zin, 250, { x: -180, y: 0 }, landscape); // 2 → 1.5
    expect(zout.scale).toBeCloseTo(1.5);
    expect(Math.abs(zout.x)).toBeLessThanOrEqual(100); // (1.5·400 − 400)/2
    expect(wheelStep(zout, 5000, { x: 0, y: 0 }, landscape)).toEqual(ZOOM_IDENTITY);
  });

  it("double tap toggles fit ↔ 2× about the tap point", () => {
    const z = doubleTapStep(ZOOM_IDENTITY, { x: 100, y: 0 }, landscape);
    expect(z).toEqual({ scale: 2, x: -100, y: 0 });
    expect(doubleTapStep(z, { x: 0, y: 0 }, landscape)).toEqual(ZOOM_IDENTITY);
  });

  it("a gesture ending near fit snaps to fit", () => {
    expect(snapToFit({ scale: 1.04, x: 7, y: 3 })).toEqual(ZOOM_IDENTITY);
    expect(snapToFit({ scale: 1.2, x: 7, y: 0 })).toEqual({ scale: 1.2, x: 7, y: 0 });
  });

  it("the visible box is the saved crop, swapped on a quarter turn", () => {
    expect(visibleContentSize(4000, 3000, null, 0)).toEqual({ w: 4000, h: 3000 });
    expect(visibleContentSize(4000, 3000, { x: 0, y: 0, w: 0.5, h: 1 }, 90)).toEqual({ w: 3000, h: 2000 });
    expect(visibleContentSize(4000, 3000, null, -90)).toEqual({ w: 3000, h: 4000 });
    expect(visibleContentSize(0, 0, null, 0)).toBeNull();
  });

  it("emits a centre-origin translate-then-scale transform", () => {
    expect(zoomTransform({ scale: 2, x: -100, y: 5 })).toBe("translate(-100px, 5px) scale(2)");
  });
});
