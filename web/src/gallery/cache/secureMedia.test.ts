/**
 * secureMedia (N3): the encrypted-thumbnail path every grid tile shares.
 *
 * What the live secure album lacked: a download limit, one download per blob,
 * keeping a download whose tile scrolled away, knowing whether a thumbnail
 * animates, and forgetting decrypted secure thumbnails on lock.
 */
import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";

vi.mock("../../api/blobs", () => ({ blobsApi: { download: vi.fn() } }));
vi.mock("../../crypto/blobEnvelope", () => ({ decryptPhotoBlob: vi.fn() }));

import { blobsApi } from "../../api/blobs";
import { decryptPhotoBlob } from "../../crypto/blobEnvelope";
import { requestEncryptedThumb, THUMB_CONCURRENCY } from "./secureMedia";
import { thumbnailCache } from "./thumbnailCache";
import { fullGifCache } from "./fullGifCache";
import { clearGalleryToken } from "../../utils/galleryToken";

const download = vi.mocked(blobsApi.download);
const decrypt = vi.mocked(decryptPhotoBlob);

const ascii = (s: string) => Array.from(s, (c) => c.charCodeAt(0));
const JPEG = new Uint8Array([0xff, 0xd8, 0xff, 0xe0, 1, 2, 3]);
const ANIMATED_GIF = new Uint8Array([
  ...ascii("GIF89a"), 1, 0, 1, 0, 0, 0, 0,
  0x21, 0xff, 0x0b, ...ascii("NETSCAPE2.0"), 3, 1, 0, 0, 0,
]);

let counter = 0;
const flush = () => new Promise((r) => setTimeout(r, 0));

beforeEach(() => {
  counter = 0;
  vi.stubGlobal("URL", {
    createObjectURL: () => `blob:t/${++counter}`,
    revokeObjectURL: () => {},
  });
  thumbnailCache.clear();
  fullGifCache.clear();
  download.mockReset();
  decrypt.mockReset();
  decrypt.mockImplementation(async (buf: ArrayBuffer) => ({
    payload: { mime_type: "image/jpeg" },
    bytes: new Uint8Array(buf),
  }) as unknown as Awaited<ReturnType<typeof decryptPhotoBlob>>);
});

afterEach(() => vi.unstubAllGlobals());

describe("requestEncryptedThumb", () => {
  it(`never runs more than ${THUMB_CONCURRENCY} downloads at once`, async () => {
    const gates: Array<(b: ArrayBuffer) => void> = [];
    download.mockImplementation(() => new Promise((res) => gates.push(res)));
    const tickets = Array.from({ length: 10 }, (_, i) =>
      requestEncryptedThumb(`b${i}`, `t${i}`, true),
    );
    await flush();
    expect(download).toHaveBeenCalledTimes(THUMB_CONCURRENCY);
    gates.forEach((g) => g(JPEG.slice().buffer));
    await flush();
    gates.slice(THUMB_CONCURRENCY).forEach((g) => g(JPEG.slice().buffer));
    await Promise.all(tickets.map((t) => t.promise));
    expect(download).toHaveBeenCalledTimes(10);
  });

  it("two tiles showing one blob download it once", async () => {
    download.mockResolvedValue(JPEG.slice().buffer);
    const a = requestEncryptedThumb("same", "t", true);
    const b = requestEncryptedThumb("same", "t", true);
    expect((await a.promise)?.url).toBe((await b.promise)?.url);
    expect(download).toHaveBeenCalledTimes(1);
  });

  it("a download whose tile scrolled away mid-flight is still cached for scroll-back", async () => {
    let finish!: (b: ArrayBuffer) => void;
    download.mockImplementation(() => new Promise((res) => (finish = res)));
    const t = requestEncryptedThumb("b", "t", true);
    await flush();
    t.release(); // tile unmounted
    finish(JPEG.slice().buffer);
    await t.promise;
    expect(thumbnailCache.get("b")).not.toBeNull();
  });

  it("knows whether the thumbnail animates, from its bytes", async () => {
    download.mockResolvedValueOnce(ANIMATED_GIF.slice().buffer);
    download.mockResolvedValueOnce(JPEG.slice().buffer);
    const gif = await requestEncryptedThumb("g", "tg", true).promise;
    const still = await requestEncryptedThumb("j", "tj", true).promise;
    expect(gif).toMatchObject({ animated: true, mimeType: "image/gif" });
    expect(still).toMatchObject({ animated: false, mimeType: "image/jpeg" });
    expect(thumbnailCache.get("g")?.animated).toBe(true);
  });

  it("locking forgets decrypted SECURE thumbnails and full GIFs, not regular ones", async () => {
    download.mockResolvedValue(JPEG.slice().buffer);
    await requestEncryptedThumb("secret", "t1", true).promise;
    await requestEncryptedThumb("regular", "t2", false).promise;
    fullGifCache.put("secret-gif", new Blob([new Uint8Array(4)]));

    clearGalleryToken();

    expect(thumbnailCache.get("secret")).toBeNull();
    expect(thumbnailCache.get("regular")).not.toBeNull();
    expect(fullGifCache.size).toBe(0);
  });

  it("a secure download in flight when the user locks does not come back into memory", async () => {
    let finish!: (b: ArrayBuffer) => void;
    download.mockImplementation(() => new Promise((res) => (finish = res)));
    const t = requestEncryptedThumb("late", "t", true);
    await flush();
    clearGalleryToken(); // lock while downloading
    finish(JPEG.slice().buffer);
    await expect(t.promise).rejects.toThrow("locked");
    expect(thumbnailCache.get("late")).toBeNull();
  });

  it("a regular download in flight across a lock is still cached", async () => {
    let finish!: (b: ArrayBuffer) => void;
    download.mockImplementation(() => new Promise((res) => (finish = res)));
    const t = requestEncryptedThumb("reg", "t", false);
    await flush();
    clearGalleryToken();
    finish(JPEG.slice().buffer);
    await t.promise;
    expect(thumbnailCache.get("reg")).not.toBeNull();
  });

  it("a failed download rejects so the tile can show its error state", async () => {
    download.mockRejectedValue(new Error("401 gallery token"));
    await expect(requestEncryptedThumb("b", "t", true).promise).rejects.toThrow("401");
    expect(thumbnailCache.get("b")).toBeNull();
  });
});
