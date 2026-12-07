import { describe, it, expect } from "vitest";
import {
  copyBaseName,
  compareDateTie,
  compareFeedNewestFirst,
  sortFeedNewestFirst,
  collapseFeedBursts,
} from "./feedOrder";
import { sortAlbumPhotos } from "./albumSort";
import { sortSecureItems } from "./secureSort";
import type { CachedPhoto } from "../db";
import type { SecureGalleryItem } from "../api/galleries";

function photo(blobId: string, filename: string, takenAt: number, over: Partial<CachedPhoto> = {}): CachedPhoto {
  return {
    blobId,
    filename,
    takenAt,
    mimeType: "image/jpeg",
    mediaType: "photo",
    width: 1,
    height: 1,
    albumIds: [],
    ...over,
  };
}

const ids = (list: { blobId: string }[]) => list.map((x) => x.blobId);

// O9: a copy keeps its original's date. The third photo taken in the same
// second is the one that used to land between them (Dexie breaks takenAt ties
// on the random IDB key; the comparators broke them on blobId).
const T = 1_549_324_686_000;
const tieGroup = () => [
  photo("aa-copy", "Copy of m_shot.jpg", T),
  photo("mm-between", "f_other.jpg", T),
  photo("zz-orig", "m_shot.jpg", T),
];

describe("copyBaseName", () => {
  it("strips exactly one leading 'Copy of ' (case-sensitive), like the server", () => {
    expect(copyBaseName("Copy of IMG_1.jpg")).toBe("IMG_1.jpg");
    expect(copyBaseName("IMG_1.jpg")).toBe("IMG_1.jpg");
    expect(copyBaseName("copy of IMG_1.jpg")).toBe("copy of IMG_1.jpg");
    expect(copyBaseName("Copy of Copy of x")).toBe("Copy of x");
    expect(copyBaseName("")).toBe("");
  });
});

describe("compareDateTie", () => {
  it("orders by base name, then filename, then id", () => {
    const sorted = [...tieGroup()].sort(compareDateTie);
    expect(ids(sorted)).toEqual(["mm-between", "aa-copy", "zz-orig"]);
  });

  it("is a code-unit order (SQLite BINARY), not locale order", () => {
    // 'Z' (0x5A) < 'a' (0x61) in code units; a locale collator says otherwise.
    const a = photo("1", "a.jpg", T);
    const z = photo("2", "Z.jpg", T);
    expect(compareDateTie(z, a)).toBeLessThan(0);
  });
});

describe("feed order (main grid + album default)", () => {
  it("puts a copy right next to its original inside a date tie, newest date first", () => {
    const newer = photo("n", "a.jpg", T + 1000);
    // Input in the order Dexie could hand back (random key order inside a tie).
    const sorted = sortFeedNewestFirst([...tieGroup(), newer]);
    expect(ids(sorted)).toEqual(["n", "mm-between", "aa-copy", "zz-orig"]);
  });

  it("does not mutate its input", () => {
    const input = tieGroup();
    const before = ids(input);
    sortFeedNewestFirst(input);
    expect(ids(input)).toEqual(before);
  });

  it("sorts a missing takenAt last", () => {
    const a = photo("a", "a.jpg", 0, { takenAt: undefined as unknown as number });
    const b = photo("b", "b.jpg", T);
    expect(compareFeedNewestFirst(a, b)).toBeGreaterThan(0);
  });

  it("the burst re-sort keeps the pair adjacent too", () => {
    const burst = [
      photo("b1", "burst_1.jpg", T + 5000, { burstId: "B" }),
      photo("b2", "burst_2.jpg", T + 5000, { burstId: "B" }),
    ];
    const out = collapseFeedBursts([...tieGroup(), ...burst]);
    expect(ids(out)).toEqual(["b1", "mm-between", "aa-copy", "zz-orig"]);
    expect(out[0]._burstCount).toBe(2);
  });
});

describe("album + secure comparators share the tie rule", () => {
  it("regular album date sort, both directions", () => {
    const desc = ids(sortAlbumPhotos(tieGroup(), { field: "date", dir: "desc" }));
    const asc = ids(sortAlbumPhotos(tieGroup(), { field: "date", dir: "asc" }));
    for (const order of [desc, asc]) {
      const c = order.indexOf("aa-copy");
      const o = order.indexOf("zz-orig");
      expect(Math.abs(c - o)).toBe(1);
    }
  });

  it("secure album date sort", () => {
    const at = new Date(T).toISOString();
    const item = (id: string, filename: string) =>
      ({ id, blob_id: id, filename, taken_at: at }) as unknown as SecureGalleryItem;
    const out = sortSecureItems(
      [item("aa-copy", "Copy of m_shot.jpg"), item("mm-between", "f_other.jpg"), item("zz-orig", "m_shot.jpg")],
      { field: "date", dir: "desc" },
    ).map((i) => i.id);
    expect(Math.abs(out.indexOf("aa-copy") - out.indexOf("zz-orig"))).toBe(1);
  });
});
