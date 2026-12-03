import { describe, it, expect } from "vitest";
import {
  clusterFaceBox,
  computeFaceCropStyle,
  faceCropRect,
  faceFramedImgStyle,
  FACE_MAX_ZOOM,
  FACE_TARGET_FRACTION,
  type FaceBox,
  type FaceCropRect,
} from "./thumbnailCss";

/**
 * These tests assert *properties* of what the tile shows, never the formula's
 * own output. Twice now the suite agreed with the bug:
 *  - #48: "centres the crop on the face centre" asserted `objectPosition: 75%`
 *    — the face stayed where it was.
 *  - O4: "a pixel-square face stays square" asserted `zx / zy == w / h` — a
 *    window square only when the face box is square in pixels. Live face boxes
 *    average 0.77 w/h, so every People tile drew stretched ~1.3× wide.
 *
 * The two properties a square tile needs: the window is square IN PIXELS (no
 * stretch), and the face centre lands in the middle (unless an edge forbids).
 */

const pct = (v: string | number | undefined) => parseFloat(String(v));

/** Invert the produced CSS: where in the container (0–1) does image-point `c`
 *  land? Container is 1 unit; `left`/`width` are percentages of it. */
function landsAt(style: Record<string, unknown>, axis: "x" | "y", c: number) {
  const offset = pct(style[axis === "x" ? "left" : "top"] as string) / 100;
  const size = pct(style[axis === "x" ? "width" : "height"] as string) / 100;
  return offset + c * size;
}

const centreOf = (b: FaceBox) => ({ cx: b.x + b.w / 2, cy: b.y + b.h / 2 });

/** Window width / height in PIXELS for an image of aspect `a` (W/H). A square
 *  tile draws it undistorted only when this is 1. */
const windowPixelAspect = (r: FaceCropRect, a: number) => (r.zx * a) / r.zy;

/** A face box whose PIXEL shape is `faceAspect` (w/h) on an `a`-aspect image —
 *  SCRFD's typical 0.77 by default. `h` is the fraction of image height. */
function faceBox(a: number, cx: number, cy: number, h: number, faceAspect = 0.77): FaceBox {
  const w = (h * faceAspect) / a;
  return { x: cx - w / 2, y: cy - h / 2, w, h };
}

const ASPECTS: [string, number][] = [
  ["4:3 landscape", 4 / 3],
  ["3:4 portrait", 3 / 4],
  ["square", 1],
  ["16:9 landscape", 16 / 9],
  ["9:16 portrait", 9 / 16],
];

describe("faceCropRect", () => {
  it("returns null for missing/degenerate boxes or aspects", () => {
    expect(faceCropRect(null, 1)).toBeNull();
    expect(faceCropRect(undefined, 1)).toBeNull();
    expect(faceCropRect({ x: 0, y: 0, w: 0, h: 0.2 }, 1)).toBeNull();
    expect(faceCropRect({ x: 0, y: 0, w: 0.2, h: -1 }, 1)).toBeNull();
    expect(faceCropRect({ x: NaN, y: 0, w: 0.2, h: 0.2 }, 1)).toBeNull();
    expect(faceCropRect({ x: 0.4, y: 0.4, w: 0.2, h: 0.2 }, 0)).toBeNull();
    expect(faceCropRect({ x: 0.4, y: 0.4, w: 0.2, h: 0.2 }, NaN)).toBeNull();
  });

  it.each(ASPECTS)("draws a narrow (0.77) face box unstretched — %s", (_l, a) => {
    for (const h of [0.05, 0.15, 0.3, 0.6, 0.95]) {
      for (const opts of [undefined, { targetFraction: 1, minVisibleFraction: 0 }]) {
        const r = faceCropRect(faceBox(a, 0.5, 0.5, h), a, opts)!;
        expect(windowPixelAspect(r, a)).toBeCloseTo(1, 6);
      }
    }
  });

  it.each(ASPECTS)("draws a wide box (a pet) unstretched — %s", (_l, a) => {
    const r = faceCropRect(faceBox(a, 0.5, 0.5, 0.2, 2.2), a)!;
    expect(windowPixelAspect(r, a)).toBeCloseTo(1, 6);
  });

  it.each(ASPECTS)("shows the face's longer side at the target fraction — %s", (_l, a) => {
    const box = faceBox(a, 0.5, 0.5, 0.2);
    const r = faceCropRect(box, a)!;
    // 0.77 ⇒ height is the longer pixel side; it fills box.h / zy of the tile.
    expect(box.h / r.zy).toBeCloseTo(FACE_TARGET_FRACTION, 6);
  });

  it.each(ASPECTS)("never magnifies a tiny face past FACE_MAX_ZOOM — %s", (_l, a) => {
    const r = faceCropRect(faceBox(a, 0.5, 0.5, 0.01), a)!;
    // The plain cover crop shows the short side; the window is >= 1/3 of it.
    const shortSide = Math.min(a, 1);
    expect(r.zy).toBeCloseTo(shortSide / FACE_MAX_ZOOM, 6);
  });

  it.each(ASPECTS)("never opens a window larger than the photo — %s", (_l, a) => {
    const r = faceCropRect(faceBox(a, 0.5, 0.5, 0.95, 1.5), a)!;
    expect(r.zx).toBeLessThanOrEqual(1 + 1e-9);
    expect(r.zy).toBeLessThanOrEqual(1 + 1e-9);
    // The short side binds and is fully used — the widest square that fits.
    expect(Math.max(r.zx, r.zy)).toBeCloseTo(1, 6);
  });

  it("fills a chip with the face itself at targetFraction 1", () => {
    const a = 4 / 3;
    const box = faceBox(a, 0.4, 0.4, 0.3);
    const r = faceCropRect(box, a, { targetFraction: 1, minVisibleFraction: 0 })!;
    // The longer (vertical) pixel side exactly fills the chip.
    expect(r.zy).toBeCloseTo(box.h, 6);
  });
});

describe("computeFaceCropStyle", () => {
  it("returns {} for missing/degenerate boxes so callers fall back to cover", () => {
    expect(computeFaceCropStyle(null, 1)).toEqual({});
    expect(computeFaceCropStyle({ x: 0, y: 0, w: 0, h: 0.2 }, 1)).toEqual({});
  });

  it.each<[string, number, number, number]>([
    ["dead centre, 4:3", 4 / 3, 0.5, 0.5],
    ["up and to the left (#48's report), 4:3", 4 / 3, 0.3, 0.25],
    ["down and to the right, 3:4", 3 / 4, 0.65, 0.7],
    ["off-centre, square", 1, 0.35, 0.4],
  ])("puts the face centre in the middle of the tile — %s", (_label, a, fx, fy) => {
    const box = faceBox(a, fx, fy, 0.12);
    const style = computeFaceCropStyle(box, a) as Record<string, unknown>;
    const { cx, cy } = centreOf(box);
    expect(landsAt(style, "x", cx)).toBeCloseTo(0.5, 3);
    expect(landsAt(style, "y", cy)).toBeCloseTo(0.5, 3);
  });

  it.each(ASPECTS)("never leaves the tile showing background — %s", (_l, a) => {
    // A face in the corner cannot be centred without panning off the photo, so
    // the window clamps — but the image must still cover the tile completely.
    for (const [fx, fy] of [[0.05, 0.05], [0.95, 0.95], [0.92, 0.08]]) {
      const s = computeFaceCropStyle(faceBox(a, fx, fy, 0.1), a) as Record<string, unknown>;
      for (const axis of ["x", "y"] as const) {
        expect(landsAt(s, axis, 0)).toBeLessThanOrEqual(0.0001);
        expect(landsAt(s, axis, 1)).toBeGreaterThanOrEqual(0.9999);
      }
    }
  });

  it("keeps a corner face fully inside the tile", () => {
    const a = 4 / 3;
    const box = faceBox(a, 0.95, 0.94, 0.1);
    const s = computeFaceCropStyle(box, a) as Record<string, unknown>;
    // Both edges of the face must be visible, even though it cannot be centred.
    expect(landsAt(s, "x", box.x)).toBeGreaterThanOrEqual(0);
    expect(landsAt(s, "x", box.x + box.w)).toBeLessThanOrEqual(1);
    expect(landsAt(s, "y", box.y)).toBeGreaterThanOrEqual(0);
    expect(landsAt(s, "y", box.y + box.h)).toBeLessThanOrEqual(1);
  });

  it("overrides the container's object-cover sizing", () => {
    const s = computeFaceCropStyle({ x: 0.4, y: 0.4, w: 0.2, h: 0.2 }, 1);
    expect(s.position).toBe("absolute");
    expect(s.objectFit).toBe("fill");
    expect(s.maxWidth).toBe("none");
  });
});

describe("faceFramedImgStyle (FaceFramedImg's states)", () => {
  const box = { x: 0.4, y: 0.4, w: 0.1, h: 0.15 };

  it("leaves an unframed image alone", () => {
    expect(faceFramedImgStyle(null, null)).toBeUndefined();
    expect(faceFramedImgStyle(null, 4 / 3)).toBeUndefined();
  });

  it("hides a framed image until its natural size is known — no cover-then-jump", () => {
    expect(faceFramedImgStyle(box, null)).toEqual({ visibility: "hidden" });
  });

  it("frames once the aspect is known", () => {
    expect(faceFramedImgStyle(box, 4 / 3)).toEqual(computeFaceCropStyle(box, 4 / 3));
  });
});

describe("clusterFaceBox", () => {
  it("needs width and height; a missing origin is zero", () => {
    expect(clusterFaceBox({ rep_bbox_w: null, rep_bbox_h: 0.2 })).toBeNull();
    expect(clusterFaceBox({ rep_bbox_w: 0.2 })).toBeNull();
    expect(clusterFaceBox({ rep_bbox_w: 0.2, rep_bbox_h: 0.3 })).toEqual({ x: 0, y: 0, w: 0.2, h: 0.3 });
    expect(
      clusterFaceBox({ rep_bbox_x: 0.1, rep_bbox_y: 0.2, rep_bbox_w: 0.3, rep_bbox_h: 0.4 }),
    ).toEqual({ x: 0.1, y: 0.2, w: 0.3, h: 0.4 });
  });
});
