import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";

/**
 * Q7: the viewer's zoom can't drift off screen. The hooks can't be rendered here
 * (node-only vitest), so this pins the wiring: every gesture goes through the
 * bounded model in `utils/zoomPan.ts` (tested in zoomPan.test.ts), and nothing
 * moves the CSS transform-origin while zoomed (moving it at scale s shifts the
 * photo by (1 − s)·Δ — the drift).
 */
const here = dirname(fileURLToPath(import.meta.url));
const read = (rel: string) => readFileSync(join(here, "..", rel), "utf8");

describe("viewer zoom wiring (Q7)", () => {
  const viewer = read("pages/Viewer.tsx");
  const zoomHook = read("hooks/useZoomPan.ts");
  const swipeHook = read("hooks/useSwipeNavigation.ts");

  it("no transform-origin follows the pointer", () => {
    for (const src of [viewer, zoomHook, swipeHook]) {
      expect(src).not.toMatch(/zoomOrigin|setZoomOrigin/);
    }
    expect(viewer).toMatch(/transform: `\$\{zoomTransform\(zoom\)\}/);
    expect(viewer).toMatch(/transformOrigin: "50% 50%",\s*cursor: "grab"/);
  });

  it("wheel and double-click go through the bounded steps", () => {
    expect(zoomHook).toMatch(/wheelStep\(z, e\.deltaY, f, b\)/);
    expect(zoomHook).toMatch(/doubleTapStep\(z, f, b\)/);
  });

  it("pinch, pan, double-tap and release go through the bounded steps", () => {
    expect(swipeHook).toMatch(/pinchStep\(pinch\.zoom, pinch\.mid, mid,/);
    expect(swipeHook).toMatch(/panBy\(pan\.zoom,/);
    expect(swipeHook).toMatch(/doubleTapStep\(zoom, f, b\)/);
    expect(swipeHook).toMatch(/setZoom\(snapToFit\)/);
    // No raw offset arithmetic left behind.
    expect(swipeHook).not.toMatch(/setPanOffset|ox \+ dx|Math\.min\(5,/);
  });

  it("the bounds are the saved crop's visible box, and the crop stays on while zoomed", () => {
    expect(viewer).toMatch(/visibleContentSize\(img\.naturalWidth, img\.naturalHeight, crop,/);
    expect(viewer).toMatch(/useZoomPan\(id, editMode, viewerContainerRef, getZoomContentSize\)/);
    expect(viewer).not.toMatch(/cropData && zoomScale <= 1 \? cropZoomStyle/);
  });
});
