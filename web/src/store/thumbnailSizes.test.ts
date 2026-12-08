import { describe, expect, it } from "vitest";
import {
  DEFAULT_THUMBNAIL_SIZE,
  parseThumbnailSize,
  THUMBNAIL_SIZES,
  thumbnailSizeSpec,
  THUMBNAIL_SIZE_STORAGE_KEY,
} from "./thumbnailSizes";

describe("thumbnail sizes (O6)", () => {
  it("offers Small, Normal, Large, Huge in that order", () => {
    expect(THUMBNAIL_SIZES.map((s) => s.label)).toEqual([
      "Small",
      "Normal",
      "Large",
      "Huge",
    ]);
  });

  it("defaults to Normal", () => {
    expect(DEFAULT_THUMBNAIL_SIZE).toBe("normal");
  });

  it("row heights grow with the size", () => {
    const heights = THUMBNAIL_SIZES.map((s) => s.rowHeight);
    for (let i = 1; i < heights.length; i++) {
      expect(heights[i]).toBeGreaterThan(heights[i - 1]);
    }
  });

  it("keeps the old toggle's storage key and row heights", () => {
    // A choice saved by the Normal/Large toggle must still be found and
    // must still look the same after the switch to the dropdown.
    expect(THUMBNAIL_SIZE_STORAGE_KEY).toBe("thumbnailSize");
    expect(thumbnailSizeSpec(parseThumbnailSize("normal")).rowHeight).toBe(180);
    expect(thumbnailSizeSpec(parseThumbnailSize("large")).rowHeight).toBe(280);
  });

  it("reads every size it can write", () => {
    for (const s of THUMBNAIL_SIZES) {
      expect(parseThumbnailSize(s.id)).toBe(s.id);
    }
    expect(thumbnailSizeSpec(parseThumbnailSize("small")).rowHeight).toBe(120);
    expect(thumbnailSizeSpec(parseThumbnailSize("huge")).rowHeight).toBe(400);
  });

  it("falls back to Normal for a missing or unknown value", () => {
    expect(parseThumbnailSize(null)).toBe("normal");
    expect(parseThumbnailSize(undefined)).toBe("normal");
    expect(parseThumbnailSize("")).toBe("normal");
    expect(parseThumbnailSize("LARGE")).toBe("normal");
    expect(parseThumbnailSize("gigantic")).toBe("normal");
  });

  it("gives every size its own fallback column layout", () => {
    const classes = THUMBNAIL_SIZES.map((s) => s.gridClasses);
    expect(new Set(classes).size).toBe(classes.length);
  });
});
