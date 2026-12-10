// Real IndexedDB (in-memory): the point of Q13 is what lands on disk, so the
// assertions read the actual `fullPhotos` table, not a mock of it.
import "fake-indexeddb/auto";
import { describe, it, expect, beforeEach, vi } from "vitest";

const logs = vi.hoisted(() => ({ info: [] as string[], warn: [] as string[] }));
vi.mock("../../utils/diagnosticLogger", () => ({
  diagnosticLogger: {
    debug: () => {},
    info: (_tag: string, msg: string) => logs.info.push(msg),
    warn: (_tag: string, msg: string) => logs.warn.push(msg),
    error: (_tag: string, msg: string) => logs.warn.push(msg),
  },
}));

import { db, type CachedPhoto } from "../../db";
import {
  FULL_PHOTO_MAX_BYTES,
  forgetFullPhotos,
  mayPersistFullPhoto,
  persistFullPhoto,
  purgeUnownedFullPhotos,
  readFullPhoto,
} from "./fullPhotoStore";

const LIBRARY = { secure: false, libraryRow: true };
const SECURE = { secure: true, libraryRow: false };

function bytes(n = 4): ArrayBuffer {
  return new Uint8Array(n).fill(7).buffer;
}

function photo(blobId: string): CachedPhoto {
  return {
    blobId,
    filename: `${blobId}.jpg`,
    takenAt: 0,
    mimeType: "image/jpeg",
    mediaType: "photo",
    width: 10,
    height: 10,
    albumIds: [],
  };
}

function entry(photoId: string, data: ArrayBuffer | Blob = bytes()) {
  return {
    photoId,
    filename: `${photoId}.jpg`,
    mimeType: "image/jpeg",
    mediaType: "photo" as const,
    isFavorite: false,
    data,
  };
}

/** Write straight to the table — what an old build left behind. */
async function legacyCached(photoId: string) {
  await db.fullPhotos.put({ ...entry(photoId), data: bytes(), cachedAt: 1 });
}

beforeEach(async () => {
  await db.photos.clear();
  await db.fullPhotos.clear();
  logs.info.length = 0;
  logs.warn.length = 0;
});

describe("mayPersistFullPhoto (Q13)", () => {
  it("allows only a main-library photo outside the Secure Gallery", () => {
    expect(mayPersistFullPhoto(LIBRARY)).toBe(true);
    expect(mayPersistFullPhoto(SECURE)).toBe(false);
    // Fail closed on either signal alone.
    expect(mayPersistFullPhoto({ secure: true, libraryRow: true })).toBe(false);
    expect(mayPersistFullPhoto({ secure: false, libraryRow: false })).toBe(false);
  });
});

describe("persistFullPhoto (Q13)", () => {
  it("writes a main-library photo", async () => {
    expect(await persistFullPhoto(entry("lib"), LIBRARY)).toBe(true);
    const row = await db.fullPhotos.get("lib");
    expect(row?.data.byteLength).toBe(4);
    expect(row?.cachedAt).toBeGreaterThan(0);
  });

  it("writes NOTHING for a secure photo", async () => {
    expect(await persistFullPhoto(entry("sec"), SECURE)).toBe(false);
    expect(await db.fullPhotos.count()).toBe(0);
  });

  it("writes nothing when the blob is not a library row (unknown source fails closed)", async () => {
    expect(await persistFullPhoto(entry("x"), { secure: false, libraryRow: false })).toBe(false);
    expect(await db.fullPhotos.count()).toBe(0);
  });

  it("accepts a Blob and skips one at the size cap without reading it", async () => {
    expect(await persistFullPhoto(entry("small", new Blob([bytes(8)])), LIBRARY)).toBe(true);
    expect((await db.fullPhotos.get("small"))?.data.byteLength).toBe(8);

    const huge = { size: FULL_PHOTO_MAX_BYTES, arrayBuffer: vi.fn() } as unknown as Blob;
    expect(await persistFullPhoto(entry("huge", huge), LIBRARY)).toBe(false);
    expect(huge.arrayBuffer).not.toHaveBeenCalled();
    expect(await db.fullPhotos.get("huge")).toBeUndefined();
  });
});

describe("readFullPhoto (Q13)", () => {
  it("serves a library entry", async () => {
    await legacyCached("lib");
    expect((await readFullPhoto("lib", { secure: false }))?.photoId).toBe("lib");
  });

  it("never serves a cached entry inside the Secure Gallery", async () => {
    await legacyCached("sec");
    expect(await readFullPhoto("sec", { secure: true })).toBeUndefined();
  });
});

describe("forgetFullPhotos (Q13)", () => {
  it("drops the named entries only", async () => {
    await legacyCached("a");
    await legacyCached("b");
    await legacyCached("c");
    await forgetFullPhotos(["a", "c", "not-cached"]);
    expect(await db.fullPhotos.toCollection().primaryKeys()).toEqual(["b"]);
  });

  it("is a no-op on an empty list", async () => {
    await legacyCached("a");
    await forgetFullPhotos([]);
    expect(await db.fullPhotos.count()).toBe(1);
  });
});

describe("purgeUnownedFullPhotos (Q13)", () => {
  it("drops entries that are not main-library rows and keeps the rest", async () => {
    await db.photos.bulkPut([photo("lib1"), photo("lib2")]);
    await legacyCached("lib1");
    await legacyCached("secure-blob");
    await legacyCached("secured-since");

    const result = await purgeUnownedFullPhotos();

    expect(result).toEqual({ scanned: 3, purged: 2, refused: null });
    expect(await db.fullPhotos.toCollection().primaryKeys()).toEqual(["lib1"]);
    expect(logs.info.some((m) => m.includes("purged 2 of 3"))).toBe(true);
  });

  it("REFUSES on an empty library mirror — nothing is deleted", async () => {
    await legacyCached("lib1");
    await legacyCached("secure-blob");

    const result = await purgeUnownedFullPhotos();

    expect(result).toEqual({ scanned: 0, purged: 0, refused: "empty-mirror" });
    expect(await db.fullPhotos.count()).toBe(2);
    expect(logs.warn.some((m) => m.includes("empty"))).toBe(true);
  });

  it("does nothing when the cache is empty", async () => {
    await db.photos.put(photo("lib1"));
    expect(await purgeUnownedFullPhotos()).toEqual({ scanned: 0, purged: 0, refused: null });
  });
});
