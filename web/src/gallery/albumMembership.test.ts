import { describe, it, expect } from "vitest";
import { photoAlbumKeys, isAlbumMember, withoutPhotos } from "./albumMembership";

const synced = { blobId: "photo-id-1", serverPhotoId: "photo-id-1", storageBlobId: "enc-blob-1" };

describe("album membership across clients (O9)", () => {
  it("a photo answers to its IDB key, its server photo id and its blob id", () => {
    expect(photoAlbumKeys(synced).sort()).toEqual(["enc-blob-1", "photo-id-1"]);
    expect(photoAlbumKeys({ blobId: "local-only" })).toEqual(["local-only"]);
  });

  it("isAlbumMember matches any of them", () => {
    expect(isAlbumMember(new Set(["enc-blob-1"]), synced)).toBe(true);
    expect(isAlbumMember(new Set(["photo-id-1"]), synced)).toBe(true);
    expect(isAlbumMember(new Set(["someone-else"]), synced)).toBe(false);
  });

  it("removing a photo drops it under every id, and nothing else", () => {
    expect(withoutPhotos(["photo-id-1", "keep", "enc-blob-1"], [synced])).toEqual(["keep"]);
  });

  it("removing nothing changes nothing", () => {
    const ids = ["a", "b"];
    expect(withoutPhotos(ids, [])).toEqual(ids);
  });
});
