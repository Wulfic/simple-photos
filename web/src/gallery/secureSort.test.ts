import { describe, it, expect } from "vitest";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { sortSecureItems } from "./secureSort";
import type { SecureGalleryItem } from "../api/galleries";

function item(id: string, filename: string | null, taken_at: string | null): SecureGalleryItem {
  return { id, blob_id: `b-${id}`, added_at: "2026-01-01T00:00:00Z", gallery_id: "g", filename, taken_at };
}

// Server order is date desc (the feed's ORDER BY).
const feed = [
  item("a", "IMG_10.jpg", "2025-08-05T00:00:00.000Z"),
  item("b", "img_2.jpg", "2024-01-01T00:00:00.000Z"),
  item("c", "Beach.png", "2019-05-01T00:00:00.000Z"),
];
const ids = (xs: SecureGalleryItem[]) => xs.map((x) => x.id);

describe("sortSecureItems (N9)", () => {
  it("keeps the server's order when the user has not chosen a sort", () => {
    expect(ids(sortSecureItems(feed, null))).toEqual(["a", "b", "c"]);
  });

  it("sorts by date both ways", () => {
    expect(ids(sortSecureItems(feed, { field: "date", dir: "asc" }))).toEqual(["c", "b", "a"]);
    expect(ids(sortSecureItems(feed, { field: "date", dir: "desc" }))).toEqual(["a", "b", "c"]);
  });

  it("sorts names naturally and case-insensitively, like regular albums", () => {
    expect(ids(sortSecureItems(feed, { field: "name", dir: "asc" }))).toEqual(["c", "b", "a"]);
    expect(ids(sortSecureItems(feed, { field: "name", dir: "desc" }))).toEqual(["a", "b", "c"]);
  });

  it("puts an undated or unnamed item at the 'oldest' / 'empty' end instead of throwing", () => {
    const xs = [...feed, item("d", null, null)];
    const byDate = ids(sortSecureItems(xs, { field: "date", dir: "desc" }));
    expect(byDate[byDate.length - 1]).toBe("d");
    expect(ids(sortSecureItems(xs, { field: "name", dir: "asc" }))[0]).toBe("d");
  });

  it("never mutates the feed", () => {
    const copy = [...feed];
    sortSecureItems(feed, { field: "name", dir: "asc" });
    expect(feed).toEqual(copy);
  });
});

describe("secure album page wiring (N9)", () => {
  const page = readFileSync(resolve(__dirname, "../pages/SecureGallery.tsx"), "utf8");

  it("uses the shared album sort control and hook, keyed per secure album", () => {
    expect(page).toContain("<AlbumSortControl");
    expect(page).toMatch(/useAlbumSort\(\s*selectedGallery \? `secure:\$\{selectedGallery\.id\}`/);
  });

  it("sorts the collapsed tiles, and the viewer gets the same order", () => {
    expect(page).toContain("sortSecureItems(");
    expect(page).toContain("photoIds: displayItems.map(");
  });
});
