import { afterEach, describe, expect, it, vi } from "vitest";
import { ApiError } from "../api/core";
import type { SecureGalleryItem } from "../api/galleries";
import { addSecureItemsTo, secureAddSummary, viewerAddPicker } from "./secureAddToAlbum";

function item(id: string, burst_id?: string): SecureGalleryItem {
  return { id, blob_id: `blob-${id}`, added_at: "", gallery_id: "g1", burst_id } as SecureGalleryItem;
}

describe("addSecureItemsTo (V2 — shared by the page and the viewer)", () => {
  afterEach(() => vi.restoreAllMocks());

  it("adds one photo from the viewer by its item id", async () => {
    const calls: Array<[string, string]> = [];
    const r = await addSecureItemsTo("target", [item("a"), item("b")], ["b"], async (g, b) => {
      calls.push([g, b]);
    });
    expect(calls).toEqual([["target", "blob-b"]]);
    expect(r).toEqual({ added: 1, already: 0, failed: 0 });
  });

  it("a burst cover carries every frame", async () => {
    const pool = [item("c", "burst"), item("f2", "burst"), item("x")];
    const blobs: string[] = [];
    await addSecureItemsTo("t", pool, ["c"], async (_g, b) => { blobs.push(b); });
    expect(blobs.sort()).toEqual(["blob-c", "blob-f2"]);
  });

  it("409 counts as already-there, other errors as failures, and one failure doesn't stop the rest", async () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const pool = [item("a"), item("b"), item("c")];
    const r = await addSecureItemsTo("t", pool, ["a", "b", "c"], async (_g, b) => {
      if (b === "blob-a") throw new ApiError("exists", 409);
      if (b === "blob-b") throw new ApiError("boom", 500);
    });
    expect(r).toEqual({ added: 1, already: 1, failed: 1 });
    expect(console.error).toHaveBeenCalledTimes(1);
  });

  it("summary says what happened", () => {
    expect(secureAddSummary({ added: 1, already: 0, failed: 0 }, "Trip")).toEqual({ success: 'Added 1 item to "Trip".' });
    expect(secureAddSummary({ added: 0, already: 2, failed: 0 }, "Trip").success).toContain("already in");
    expect(secureAddSummary({ added: 0, already: 0, failed: 2 }, "Trip")).toEqual({ error: "2 items couldn't be added." });
  });
});

describe("viewerAddPicker (V2 — which picker the viewer's ⋮ opens)", () => {
  it("a secured photo only ever gets the secure picker", () => {
    expect(viewerAddPicker({ secureGallery: true, hasSecureItem: true, isBackupServer: false })).toBe("secure");
  });
  it("a secured photo whose item isn't resolved gets no picker — never the regular one", () => {
    expect(viewerAddPicker({ secureGallery: true, hasSecureItem: false, isBackupServer: false })).toBeNull();
  });
  it("a regular photo gets the regular picker", () => {
    expect(viewerAddPicker({ secureGallery: false, hasSecureItem: false, isBackupServer: false })).toBe("regular");
  });
  it("a backup server offers neither", () => {
    expect(viewerAddPicker({ secureGallery: false, hasSecureItem: false, isBackupServer: true })).toBeNull();
    expect(viewerAddPicker({ secureGallery: true, hasSecureItem: true, isBackupServer: true })).toBeNull();
  });
});
