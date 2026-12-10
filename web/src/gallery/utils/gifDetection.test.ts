import { describe, it, expect } from "vitest";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import {
  tileNeedsFullGif,
  searchGifSource,
  isGifMime,
  isAnimatedGifThumbnail,
  needsFullGifLoad,
  mediaTypeFromMime,
  supportsInPlaceEditSave,
  editMediaType,
  editPanelSaveActions,
} from "./gifDetection";

describe("gifDetection", () => {
  it("isGifMime detects the GIF mime", () => {
    expect(isGifMime("image/gif")).toBe(true);
    expect(isGifMime("image/jpeg")).toBe(false);
    expect(isGifMime("video/mp4")).toBe(false);
  });

  it("isAnimatedGifThumbnail is true only for GIF thumbnails", () => {
    expect(isAnimatedGifThumbnail("image/gif")).toBe(true);
    expect(isAnimatedGifThumbnail("image/jpeg")).toBe(false);
    expect(isAnimatedGifThumbnail(null)).toBe(false);
    expect(isAnimatedGifThumbnail(undefined)).toBe(false);
  });

  it("needsFullGifLoad only for GIFs whose thumbnail is a static JPEG", () => {
    expect(needsFullGifLoad("gif", "image/jpeg")).toBe(true);
    expect(needsFullGifLoad("gif", "image/gif")).toBe(false); // animated thumb
    expect(needsFullGifLoad("photo", "image/jpeg")).toBe(false);
  });

  it("mediaTypeFromMime classifies each family", () => {
    expect(mediaTypeFromMime("image/gif")).toBe("gif");
    expect(mediaTypeFromMime("video/webm")).toBe("video");
    expect(mediaTypeFromMime("audio/mpeg")).toBe("audio");
    expect(mediaTypeFromMime("image/png")).toBe("photo");
  });

  // Issue #18: GIFs must not use in-place metadata "Save" — the animated-GIF
  // thumbnail can't be re-baked that way, so edits must go through Save Copy.
  describe("tileNeedsFullGif (G)", () => {
    it("loads the full file only for a GIF whose thumbnail was sniffed as a still", () => {
      expect(tileNeedsFullGif("gif", false)).toBe(true);
      expect(tileNeedsFullGif("gif", true)).toBe(false);
      // Not sniffed yet: decide later, never guess.
      expect(tileNeedsFullGif("gif", undefined)).toBe(false);
      expect(tileNeedsFullGif("photo", false)).toBe(false);
      expect(tileNeedsFullGif(undefined, false)).toBe(false);
    });
  });

  describe("searchGifSource (W1)", () => {
    it("loads a server result from its encrypted blob — phone uploads have no server file", () => {
      expect(searchGifSource({ id: "p1", encrypted_blob_id: "b1" })).toEqual({ blobId: "b1" });
    });
    it("falls back to the server file by photo id when no blob is known", () => {
      expect(searchGifSource({ id: "p1", encrypted_blob_id: null })).toEqual({ blobId: "p1", serverPhotoId: "p1" });
      expect(searchGifSource({ id: "p1" })).toEqual({ blobId: "p1", serverPhotoId: "p1" });
    });
    it("a local result uses the blob its cached photo is stored under", () => {
      expect(searchGifSource({ id: "b0", _gifBlobId: "s0" })).toEqual({ blobId: "s0" });
    });
  });

  describe("Search tiles animate GIFs whose thumbnail is a still (W1 wiring)", () => {
    const search = readFileSync(join(dirname(fileURLToPath(import.meta.url)), "../../pages/Search.tsx"), "utf8");
    it("uses the shared autoplay hook, gated on the sniffed thumbnail", () => {
      expect(search).toContain("useGifAutoplay(");
      expect(search).toContain("tileNeedsFullGif(result.media_type, thumbAnimated)");
      expect(search).toContain("searchGifSource(result)");
    });
    it("sniffs both the fetched server thumb and the local cached thumb", () => {
      // Server thumb: the fetched bytes are sniffed and land in tile state.
      expect(search).toContain("isAnimatedGif(new Uint8Array(await blob.arrayBuffer()))");
      expect(search).toContain("setThumbAnimated(animated)");
      // Local thumb: sniffed at search time and carried on the result.
      expect(search).toContain("thumbAnimated = isAnimatedGif(thumb.data)");
      expect(search).toContain("_thumbAnimated: thumbAnimated");
    });
  });

  describe("supportsInPlaceEditSave", () => {
    it("is false for GIFs (Save Copy only)", () => {
      expect(supportsInPlaceEditSave("gif")).toBe(false);
    });

    it("is true for photos, videos, and audio", () => {
      expect(supportsInPlaceEditSave("photo")).toBe(true);
      expect(supportsInPlaceEditSave("video")).toBe(true);
      expect(supportsInPlaceEditSave("audio")).toBe(true);
    });
  });

  describe("editPanelSaveActions (V5)", () => {
    it("regular photo: Save primary, Save Copy secondary", () => {
      expect(editPanelSaveActions("photo", false)).toEqual({ showSave: true, saveCopyPrimary: false });
    });

    it("regular GIF: Save Copy only, as the primary", () => {
      expect(editPanelSaveActions("gif", false)).toEqual({ showSave: false, saveCopyPrimary: true });
    });

    it("secure photo and secure GIF: both Save and Save Copy", () => {
      for (const t of ["photo", "gif", "video"]) {
        expect(editPanelSaveActions(t, true)).toEqual({ showSave: true, saveCopyPrimary: false });
      }
    });
  });
});

describe("editMediaType (O1)", () => {
  it("edits an animated WebP like a still image", () => {
    expect(editMediaType("gif", "image/webp")).toBe("photo");
    expect(supportsInPlaceEditSave(editMediaType("gif", "image/webp"))).toBe(true);
  });

  it("keeps the GIF edit rules for GIF bytes and for an unknown mime", () => {
    expect(editMediaType("gif", "image/gif")).toBe("gif");
    expect(editMediaType("gif", "image/jpeg")).toBe("gif"); // a GIF registered under a .jpeg name
    expect(editMediaType("gif", undefined)).toBe("gif");
  });

  it("leaves every other media type alone", () => {
    expect(editMediaType("photo", "image/webp")).toBe("photo");
    expect(editMediaType("video", "video/mp4")).toBe("video");
  });
});
