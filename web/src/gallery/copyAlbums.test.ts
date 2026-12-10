import "fake-indexeddb/auto";
import { describe, it, expect, beforeEach, vi } from "vitest";

vi.mock("../api/client", () => ({ api: {} }));
vi.mock("../crypto/crypto", () => ({}));

import { addCopyToOriginalsAlbums } from "./copyAlbums";
import { db, type CachedAlbum } from "../db";

function album(albumId: string, photoBlobIds: string[]): CachedAlbum {
  return { albumId, manifestBlobId: `m-${albumId}`, name: `Album ${albumId}`, createdAt: 0, photoBlobIds };
}

// The original as web caches a server-synced photo: IDB key = server photo id,
// storageBlobId = its encrypted blob id (the id Android writes into manifests).
const original = { blobId: "pid-orig", serverPhotoId: "pid-orig", storageBlobId: "blob-orig" };

beforeEach(async () => {
  await db.albums.clear();
});

describe("Save Copy joins every album holding the original (O9, owner 12-07)", () => {
  it("adds the copy to each album that names the original by either id, and no other", async () => {
    await db.albums.bulkPut([
      album("web", ["x", "pid-orig"]),
      album("android", ["blob-orig"]),
      album("other", ["x"]),
    ]);
    const save = vi.fn(async (a: CachedAlbum) => a);

    const out = await addCopyToOriginalsAlbums(original, "pid-copy", save);

    expect(out).toEqual({ added: ["Album android", "Album web"], failed: [] });
    const saved = Object.fromEntries(save.mock.calls.map(([a]) => [a.albumId, a.photoBlobIds]));
    expect(saved).toEqual({ web: ["x", "pid-orig", "pid-copy"], android: ["blob-orig", "pid-copy"] });
  });

  it("does nothing when the original is in no album", async () => {
    await db.albums.put(album("other", ["x"]));
    const save = vi.fn(async (a: CachedAlbum) => a);
    expect(await addCopyToOriginalsAlbums(original, "pid-copy", save)).toEqual({ added: [], failed: [] });
    expect(save).not.toHaveBeenCalled();
  });

  it("does not add the copy twice", async () => {
    await db.albums.put(album("web", ["pid-orig", "pid-copy"]));
    const save = vi.fn(async (a: CachedAlbum) => a);
    await addCopyToOriginalsAlbums(original, "pid-copy", save);
    expect(save).not.toHaveBeenCalled();
  });

  it("one album failing does not stop the others, and is reported", async () => {
    await db.albums.bulkPut([album("a", ["pid-orig"]), album("b", ["pid-orig"])]);
    const save = vi.fn(async (a: CachedAlbum) => {
      if (a.albumId === "a") throw new Error("offline");
      return a;
    });
    const out = await addCopyToOriginalsAlbums(original, "pid-copy", save);
    expect(out).toEqual({ added: ["Album b"], failed: ["Album a"] });
  });

  it("refuses an empty copy id rather than writing a blank member", async () => {
    await db.albums.put(album("web", ["pid-orig"]));
    const save = vi.fn(async (a: CachedAlbum) => a);
    await expect(addCopyToOriginalsAlbums(original, "", save)).rejects.toThrow();
    expect(save).not.toHaveBeenCalled();
  });
});
