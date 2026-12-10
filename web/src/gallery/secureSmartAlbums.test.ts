import { describe, it, expect } from "vitest";
import type { SecureGalleryItem } from "../api/galleries";
import {
  SECURE_SMART_ALBUM_DEFS,
  isSecureSmartAlbum,
  secureSmartAlbumDef,
  computeSecureSmartAlbums,
  filterSecureSmartAlbum,
} from "./secureSmartAlbums";

/** Build a minimal item; `added_at` order is caller-controlled (DESC). */
function item(
  id: string,
  media_type: string | null,
  extra: Partial<SecureGalleryItem> = {}
): SecureGalleryItem {
  return {
    id,
    blob_id: `blob-${id}`,
    added_at: extra.added_at ?? `2026-07-16T00:00:00Z`,
    gallery_id: extra.gallery_id ?? "g1",
    media_type,
    ...extra,
  };
}

describe("secureSmartAlbums", () => {
  it("isSecureSmartAlbum only matches the secure-smart namespace", () => {
    expect(isSecureSmartAlbum("secure-smart-photos")).toBe(true);
    // L1: the Secure Gallery is a real gallery now, not a smart album.
    expect(isSecureSmartAlbum("secure-smart-all")).toBe(false);
    expect(isSecureSmartAlbum("secure-smart-videos")).toBe(true);
    expect(isSecureSmartAlbum("smart-photos")).toBe(false); // main-gallery ns
    expect(isSecureSmartAlbum("some-real-uuid")).toBe(false);
    expect(isSecureSmartAlbum(undefined)).toBe(false);
    expect(isSecureSmartAlbum(null)).toBe(false);
    expect(isSecureSmartAlbum("")).toBe(false);
  });

  it("secureSmartAlbumDef resolves ids", () => {
    expect(secureSmartAlbumDef("secure-smart-gifs")?.label).toBe("GIFs");
    expect(secureSmartAlbumDef("nope")).toBeUndefined();
  });

  it("photos filter includes photo, gif, and NULL media_type", () => {
    const def = secureSmartAlbumDef("secure-smart-photos")!;
    expect(def.filter(item("a", "photo"))).toBe(true);
    expect(def.filter(item("b", "gif"))).toBe(true);
    expect(def.filter(item("c", null))).toBe(true);
    expect(def.filter(item("d", "video"))).toBe(false);
    expect(def.filter(item("e", "audio"))).toBe(false);
  });

  it("gifs/videos/audio filters are exact media_type matches", () => {
    const gifs = secureSmartAlbumDef("secure-smart-gifs")!;
    const videos = secureSmartAlbumDef("secure-smart-videos")!;
    const audio = secureSmartAlbumDef("secure-smart-audio")!;
    expect(gifs.filter(item("a", "gif"))).toBe(true);
    expect(gifs.filter(item("b", "photo"))).toBe(false);
    expect(gifs.filter(item("c", null))).toBe(false);
    expect(videos.filter(item("d", "video"))).toBe(true);
    expect(videos.filter(item("e", null))).toBe(false);
    expect(audio.filter(item("f", "audio"))).toBe(true);
    expect(audio.filter(item("g", null))).toBe(false);
  });

  it("computeSecureSmartAlbums only returns non-empty albums with correct counts", () => {
    const items = [
      item("v1", "video"),
      item("p1", "photo"),
      item("g1", "gif"),
      item("p2", "photo"),
    ];
    const albums = computeSecureSmartAlbums(items);
    const byId = new Map(albums.map((a) => [a.id, a]));

    // No audio in the set → no Audio tile.
    expect(byId.has("secure-smart-audio")).toBe(false);

    // Photos = photo + gif = 3 (2 photos + 1 gif)
    expect(byId.get("secure-smart-photos")!.count).toBe(3);
    expect(byId.get("secure-smart-gifs")!.count).toBe(1);
    expect(byId.get("secure-smart-videos")!.count).toBe(1);
  });

  it("NULL media_type lands in Photos only", () => {
    const items = [item("x", null)];
    const albums = computeSecureSmartAlbums(items);
    const ids = albums.map((a) => a.id);
    expect(ids).toContain("secure-smart-photos");
    expect(ids).not.toContain("secure-smart-gifs");
    expect(ids).not.toContain("secure-smart-videos");
    expect(ids).not.toContain("secure-smart-audio");
  });

  it("cover = newest matching item (first in added_at DESC input)", () => {
    // Input is DESC: newest first.
    const items = [
      item("newest-video", "video", { added_at: "2026-07-16T10:00:00Z" }),
      item("old-photo", "photo", { added_at: "2026-07-15T10:00:00Z" }),
      item("newer-photo", "photo", { added_at: "2026-07-16T09:00:00Z" }),
    ];
    const albums = computeSecureSmartAlbums(items);
    const byId = new Map(albums.map((a) => [a.id, a]));
    // First photo encountered in DESC order is old-photo (index 1), because
    // input order is the contract — not re-sorted here.
    expect(byId.get("secure-smart-photos")!.coverItem.id).toBe("old-photo");
    expect(byId.get("secure-smart-videos")!.coverItem.id).toBe("newest-video");
  });

  it("empty input yields no albums", () => {
    expect(computeSecureSmartAlbums([])).toEqual([]);
  });

  it("filterSecureSmartAlbum returns members; unknown id → empty", () => {
    const items = [item("v", "video"), item("p", "photo")];
    expect(filterSecureSmartAlbum(items, "secure-smart-videos").map((i) => i.id)).toEqual([
      "v",
    ]);
    expect(filterSecureSmartAlbum(items, "secure-smart-all")).toEqual([]);
    expect(filterSecureSmartAlbum(items, "not-a-smart-id")).toEqual([]);
  });

  it("defs are ordered recently added → photos → gifs → videos → audio", () => {
    expect(SECURE_SMART_ALBUM_DEFS.map((d) => d.id)).toEqual([
      "secure-smart-recent",
      "secure-smart-photos",
      "secure-smart-gifs",
      "secure-smart-videos",
      "secure-smart-audio",
    ]);
  });

  // ── Q8: "Recently Added" — the main library's rule over the Secure Gallery ──
  // Shared vectors with SecureSmartAlbumsTest.kt (Android). The feed arrives in
  // the photo's DATE order; "added" = when the photo entered Secure.
  describe("Recently Added (Q8)", () => {
    const RECENT = "secure-smart-recent";
    // Feed order (date DESC) deliberately differs from the add order.
    const feed = [
      item("old-shot-added-last", "photo", { taken_at: "2026-12-01T00:00:00Z", added_at: "2026-12-08T17:31:23.569512841+00:00" }),
      item("new-shot-added-first", "photo", { taken_at: "2026-12-05T00:00:00Z", added_at: "2026-08-07T10:00:00.000000+00:00" }),
      item("mid-video", "video", { taken_at: "2026-11-01T00:00:00Z", added_at: "2026-11-26T10:00:58.926158870+00:00" }),
    ].sort((a, b) => (b.taken_at! < a.taken_at! ? -1 : 1));

    it("is a secure smart album labelled Recently Added", () => {
      expect(isSecureSmartAlbum(RECENT)).toBe(true);
      expect(secureSmartAlbumDef(RECENT)?.label).toBe("Recently Added");
    });

    it("orders by when the photo entered Secure, newest first — not by its date", () => {
      expect(filterSecureSmartAlbum(feed, RECENT).map((i) => i.id)).toEqual([
        "old-shot-added-last",
        "mid-video",
        "new-shot-added-first",
      ]);
    });

    it("ties keep the feed's order (stable)", () => {
      const t = "2026-12-01T00:00:00Z";
      const tied = [item("a", "photo", { added_at: t }), item("b", "photo", { added_at: t })];
      expect(filterSecureSmartAlbum(tied, RECENT).map((i) => i.id)).toEqual(["a", "b"]);
    });

    it("caps at the 100 most recently added", () => {
      const many = Array.from({ length: 105 }, (_, i) =>
        item(`i${i}`, "photo", { added_at: `2026-12-01T00:00:${String(i % 60).padStart(2, "0")}.${String(i).padStart(3, "0")}Z` }),
      );
      const got = filterSecureSmartAlbum(many, RECENT);
      expect(got).toHaveLength(100);
      const sortedAdds = many.map((i) => i.added_at).sort().reverse().slice(0, 100);
      expect(got.map((i) => i.added_at)).toEqual(sortedAdds);
    });

    it("a burst is one tile toward the cap and keeps every frame", () => {
      const burst = ["f1", "f2", "f3"].map((id, k) =>
        item(id, "photo", { burst_id: "B", added_at: `2026-12-09T00:00:0${k}Z` }),
      );
      const singles = Array.from({ length: 99 }, (_, i) =>
        item(`s${i}`, "photo", { added_at: `2026-12-0${1 + (i % 7)}T00:${String(i % 60).padStart(2, "0")}:00Z` }),
      );
      const extra = item("too-old", "photo", { added_at: "2025-01-01T00:00:00Z" });
      const got = filterSecureSmartAlbum([...singles, extra, ...burst], RECENT);
      expect(got).toHaveLength(102); // 99 singles + the 3 burst frames = 100 tiles
      expect(got.filter((i) => i.burst_id === "B").map((i) => i.id).sort()).toEqual(["f1", "f2", "f3"]);
      expect(got.map((i) => i.id)).not.toContain("too-old");
    });

    it("a burst first reached past the cap is dropped whole", () => {
      const singles = Array.from({ length: 100 }, (_, i) =>
        item(`s${i}`, "photo", { added_at: `2026-12-08T00:${String(i % 60).padStart(2, "0")}:${String(Math.floor(i / 60)).padStart(2, "0")}Z` }),
      );
      const oldBurst = ["o1", "o2"].map((id) => item(id, "photo", { burst_id: "OLD", added_at: "2026-01-01T00:00:00Z" }));
      const got = filterSecureSmartAlbum([...oldBurst, ...singles], RECENT);
      expect(got).toHaveLength(100);
      expect(got.some((i) => i.burst_id === "OLD")).toBe(false);
    });

    it("tile count is tiles (burst once, capped at 100); cover = newest added", () => {
      const burst = ["f1", "f2"].map((id) => item(id, "photo", { burst_id: "B", added_at: "2026-12-02T00:00:00Z" }));
      const albums = computeSecureSmartAlbums([...feed, ...burst]);
      const recent = albums.find((a) => a.id === RECENT)!;
      expect(recent.count).toBe(4); // 3 singles + 1 burst
      expect(recent.coverItem.id).toBe("old-shot-added-last");
      expect(albums[0].id).toBe(RECENT); // pinned first, like the main library

      const many = Array.from({ length: 150 }, (_, i) => item(`m${i}`, "photo"));
      expect(computeSecureSmartAlbums(many).find((a) => a.id === RECENT)!.count).toBe(100);
    });

    it("the other smart albums keep the feed's (date) order and raw counts", () => {
      expect(filterSecureSmartAlbum(feed, "secure-smart-photos").map((i) => i.id)).toEqual([
        "new-shot-added-first",
        "old-shot-added-last",
      ]);
    });
  });
});
