/**
 * Justified row packing (Q3): a row of several photos is never squeezed below
 * MIN_ROW_FRACTION × target — the photo that would squeeze it starts the next
 * row instead. The same vectors run against the Android `computeRows`
 * (JustifiedGridLayoutTest.kt), so the two clients can't drift.
 */
import { describe, it, expect } from "vitest";
import { computeRows, MIN_ROW_FRACTION, MAX_ROW_FRACTION, type JustifiedRow } from "./justifiedLayout";

const PHONE_W = 411;
const GAP = 4;
const P = 0.75; // 3:4 portrait
const L = 1.33; // 4:3 landscape

/** Every invariant the layout promises, for any input. */
function assertInvariants(rows: JustifiedRow[], aspects: number[], width: number, target: number) {
  let next = 0;
  for (const row of rows) {
    expect(row.startIdx).toBe(next); // contiguous, in order
    expect(row.count).toBeGreaterThan(0);
    next += row.count;
    const ars = aspects.slice(row.startIdx, row.startIdx + row.count);
    if (row.count > 1) {
      expect(row.height, `row @${row.startIdx} (${ars.join(",")}) squeezed`).toBeGreaterThanOrEqual(
        target * MIN_ROW_FRACTION - 1e-9,
      );
    }
    if (row.isFull) {
      const used = ars.reduce((s, a) => s + a * row.height, 0) + (row.count - 1) * GAP;
      expect(used).toBeCloseTo(width, 6);
      expect(row.height).toBeLessThanOrEqual(target * MAX_ROW_FRACTION + 1e-9);
    } else {
      // Natural widths, never wider than the container (a panorama last row
      // used to render 720 px wide in a 411 px phone).
      const used = ars.reduce((s, a) => s + a * row.height, 0) + (row.count - 1) * GAP;
      expect(used).toBeLessThanOrEqual(width + 1e-6);
      expect(row.height).toBeLessThanOrEqual(target * MAX_ROW_FRACTION + 1e-9);
    }
  }
  expect(next).toBe(aspects.length);
}

/** Deterministic library-like sequence (LCG) — mostly portraits and 4:3/16:9. */
function library(n: number, seed: number): number[] {
  const pool = [0.45, 0.56, P, P, P, 1, L, L, 1.78, 3];
  let s = seed;
  return Array.from({ length: n }, () => {
    s = (s * 1103515245 + 12345) % 2147483648;
    return pool[s % pool.length];
  });
}

describe("computeRows (Q3 minimum row height)", () => {
  it("portrait + two landscapes on a phone: the second landscape moves down", () => {
    const rows = computeRows([P, L, L], PHONE_W, 180, GAP);
    expect(rows[0]).toMatchObject({ startIdx: 0, count: 2, isFull: true });
    expect(rows[0].height).toBeCloseTo(407 / (P + L), 6);
    expect(rows[1]).toMatchObject({ startIdx: 2, count: 1, isFull: false });
  });

  it("two portraits + a panorama: the panorama gets its own row", () => {
    const rows = computeRows([P, P, 4], PHONE_W, 180, GAP);
    expect(rows.map((r) => r.count)).toEqual([2, 1]);
    expect(rows[0].height).toBeCloseTo(407 / (2 * P), 6);
    // The last row, but a panorama: as tall as fits the width, not the target.
    expect(rows[1]).toMatchObject({ startIdx: 2, count: 1, isFull: false });
    expect(rows[1].height).toBeCloseTo(PHONE_W / 4, 6);
  });

  it("a lone portrait before a wide photo keeps its size instead of filling the width", () => {
    // With the wide photo the row would be 114 px tall (< 126); alone, full
    // width would make the portrait 734 px tall — so it renders like a last row.
    const rows = computeRows([0.56, 3], PHONE_W, 180, GAP);
    expect(rows[0]).toMatchObject({ startIdx: 0, count: 1, isFull: false });
    expect(rows[0].height).toBeCloseTo((PHONE_W * 0.35) / 0.56, 6);
    expect(rows[1]).toMatchObject({ startIdx: 1, count: 1, isFull: false }); // last row
    expect(rows[1].height).toBeCloseTo(PHONE_W / 3, 6);
  });

  it("never squeezes a multi-photo row on any width or thumbnail size", () => {
    for (const width of [360, 411, 800, 1400]) {
      for (const target of [120, 180, 240, 280, 320, 400]) {
        for (const seed of [1, 7, 42]) {
          const aspects = library(400, seed);
          assertInvariants(computeRows(aspects, width, target, GAP), aspects, width, target);
        }
      }
    }
  });

  it("keeps the panorama look-back: a wide desktop row is unchanged", () => {
    // With the panorama: 1380 / 11.5 = 120 px; without: 1384 / 7.5 = 184.5 px.
    const rows = computeRows([1.5, 1.5, 1.5, 1.5, 1.5, 4], 1400, 180, GAP);
    expect(rows[0]).toMatchObject({ startIdx: 0, count: 5, isFull: true });
    expect(rows[0].height).toBeCloseTo(1384 / 7.5, 6);
    expect(rows[1]).toMatchObject({ startIdx: 5, count: 1 });
  });

  it("handles empty input and a zero-width container", () => {
    expect(computeRows([], PHONE_W, 180, GAP)).toEqual([]);
    expect(computeRows([1, 1], 0, 180, GAP)).toEqual([]);
  });
});
