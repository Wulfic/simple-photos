import { describe, expect, it } from "vitest";
import { albumMenuItems, isSlide } from "./albumMenu";
import { albumCoverCandidates, coverKeyFor } from "./albumCover";

const full = { slides: 3, items: 4, readOnly: false };

describe("albumMenuItems (Q4)", () => {
  it("offers Slideshow on every kind of album that has photos", () => {
    for (const kind of [
      "user", "smart", "secure-album", "secure-library", "secure-smart", "shared-owner", "shared-member",
    ] as const) {
      expect(albumMenuItems(kind, full)[0], kind).toBe("slideshow");
    }
  });

  it("offers Rename / Set cover / Delete only on albums the user made", () => {
    expect(albumMenuItems("user", full)).toEqual(["slideshow", "rename", "setCover", "cast", "delete"]);
    expect(albumMenuItems("secure-album", full)).toEqual(["slideshow", "rename", "setCover", "delete"]);
    expect(albumMenuItems("smart", full)).toEqual(["slideshow"]);
    expect(albumMenuItems("secure-library", full)).toEqual(["slideshow"]);
    expect(albumMenuItems("secure-smart", full)).toEqual(["slideshow"]);
  });

  it("drops Slideshow with no photos and Set cover with no items", () => {
    expect(albumMenuItems("user", { slides: 0, items: 0, readOnly: false })).toEqual([
      "rename", "cast", "delete",
    ]);
    // Videos only: a cover is possible, a slideshow is not.
    expect(albumMenuItems("secure-album", { slides: 0, items: 2, readOnly: false })).toEqual([
      "rename", "setCover", "delete",
    ]);
  });

  it("never offers Share on a user album (owner, Q12b: it made an empty shared album)", () => {
    expect(albumMenuItems("user", full)).not.toContain("share");
  });

  it("offers Delete to a shared album's owner and Leave to its members (Q12b)", () => {
    expect(albumMenuItems("shared-owner", full)).toEqual(["slideshow", "delete"]);
    expect(albumMenuItems("shared-member", full)).toEqual(["slideshow", "leave"]);
    expect(albumMenuItems("shared-member", { slides: 0, items: 0, readOnly: false })).toEqual(["leave"]);
    expect(albumMenuItems("shared-owner", { ...full, readOnly: true })).toEqual(["slideshow"]);
    expect(albumMenuItems("shared-member", { ...full, readOnly: true })).toEqual(["slideshow"]);
  });

  it("keeps only viewing entries on a read-only backup server", () => {
    expect(albumMenuItems("user", { ...full, readOnly: true })).toEqual(["slideshow"]);
    expect(albumMenuItems("secure-album", { ...full, readOnly: true })).toEqual(["slideshow"]);
  });

  it("counts photos and GIFs as slides, not videos or audio", () => {
    expect([isSlide("photo"), isSlide("gif"), isSlide(undefined)]).toEqual([true, true, true]);
    expect([isSlide("video"), isSlide("audio")]).toEqual([false, false]);
  });
});

describe("album cover (Q4)", () => {
  it("shows the chosen cover first, then the first member", () => {
    expect(albumCoverCandidates({ photoBlobIds: ["a", "b", "c"], coverPhotoBlobId: "c" })).toEqual(["c", "a"]);
  });

  it("falls back to the first member when the cover left the album or was never set", () => {
    expect(albumCoverCandidates({ photoBlobIds: ["a", "b"], coverPhotoBlobId: "gone" })).toEqual(["a"]);
    expect(albumCoverCandidates({ photoBlobIds: ["a", "b"] })).toEqual(["a"]);
    expect(albumCoverCandidates({ photoBlobIds: ["a"], coverPhotoBlobId: "a" })).toEqual(["a"]);
    expect(albumCoverCandidates({ photoBlobIds: [] })).toEqual([]);
  });

  it("stores the cover under the id the manifest lists the photo by (O9)", () => {
    const photo = { blobId: "idb-1", serverPhotoId: "srv-1", storageBlobId: "enc-1" };
    // An Android-written manifest names members by encrypted blob id.
    expect(coverKeyFor(["enc-0", "enc-1"], photo)).toBe("enc-1");
    expect(coverKeyFor(["srv-1"], photo)).toBe("srv-1");
    expect(coverKeyFor(["other"], photo)).toBeUndefined();
  });
});
