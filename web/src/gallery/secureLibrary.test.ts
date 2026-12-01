import { describe, it, expect } from "vitest";
import { addableToAlbum, secureViewKind, splitSecureGalleries } from "./secureLibrary";

describe("splitSecureGalleries", () => {
  it("separates the Secure Gallery from the albums", () => {
    const { library, albums } = splitSecureGalleries([
      { id: "lib-u1", kind: "library" },
      { id: "a1", kind: "album" },
      { id: "a2" }, // pre-048 server: no kind = album
    ]);
    expect(library?.id).toBe("lib-u1");
    expect(albums.map((a) => a.id)).toEqual(["a1", "a2"]);
  });

  it("an older server has no Secure Gallery", () => {
    expect(splitSecureGalleries([{ id: "a1" }]).library).toBeUndefined();
  });
});

describe("secureViewKind", () => {
  it("classifies the open view", () => {
    expect(secureViewKind("lib-u1", "lib-u1")).toBe("library");
    expect(secureViewKind("secure-smart-videos", "lib-u1")).toBe("smart");
    expect(secureViewKind("a1", "lib-u1")).toBe("album");
    expect(secureViewKind("a1", undefined)).toBe("album");
  });
});

describe("addableToAlbum", () => {
  it("offers only Secure Gallery photos the album does not hold", () => {
    const lib = [{ id: "l1", blob_id: "B1" }, { id: "l2", blob_id: "B2" }, { id: "l3", blob_id: "B3" }];
    const album = [{ blob_id: "B2" }];
    expect(addableToAlbum(lib, album).map((i) => i.id)).toEqual(["l1", "l3"]);
  });
});
