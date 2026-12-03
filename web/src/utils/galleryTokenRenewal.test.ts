/** O7 — renew an in-use unlock token long before the server's 1-hour expiry. */
import { describe, it, expect, vi, beforeEach } from "vitest";
import {
  GALLERY_TOKEN_RENEW_AFTER_MS,
  getGalleryToken,
  isGalleryTokenRenewDue,
  renewGalleryTokenIfDue,
  setGalleryToken,
  clearGalleryToken,
} from "./galleryToken";

const store = new Map<string, string>();

beforeEach(() => {
  store.clear();
  vi.stubGlobal("sessionStorage", {
    getItem: (k: string) => store.get(k) ?? null,
    setItem: (k: string, v: string) => void store.set(k, String(v)),
    removeItem: (k: string) => void store.delete(k),
  });
  vi.spyOn(console, "warn").mockImplementation(() => {});
});

describe("isGalleryTokenRenewDue", () => {
  it("is never due without a token", () => {
    expect(isGalleryTokenRenewDue(Date.now() + 10 * GALLERY_TOKEN_RENEW_AFTER_MS)).toBe(false);
  });

  it("is due once the token has been held for the renew age", () => {
    setGalleryToken("sec_1_t", 1_000);
    expect(isGalleryTokenRenewDue(1_000 + GALLERY_TOKEN_RENEW_AFTER_MS - 1)).toBe(false);
    expect(isGalleryTokenRenewDue(1_000 + GALLERY_TOKEN_RENEW_AFTER_MS)).toBe(true);
  });

  it("is due at once for a token stored before receipt times existed", () => {
    store.set("sp_gallery_token", "sec_1_legacy");
    expect(isGalleryTokenRenewDue(5)).toBe(true);
  });

  it("forgets the receipt time with the token", () => {
    setGalleryToken("sec_1_t", 1_000);
    clearGalleryToken();
    expect(store.size).toBe(0);
  });
});

describe("renewGalleryTokenIfDue", () => {
  it("swaps in the renewed token when due", async () => {
    setGalleryToken("sec_1_old", 0);
    const renew = vi.fn(async () => ({ gallery_token: "sec_2_new" }));
    await renewGalleryTokenIfDue(renew, GALLERY_TOKEN_RENEW_AFTER_MS);
    expect(renew).toHaveBeenCalledWith("sec_1_old");
    expect(getGalleryToken()).toBe("sec_2_new");
  });

  it("does nothing while the token is fresh", async () => {
    setGalleryToken("sec_1_old", 1_000);
    const renew = vi.fn(async () => ({ gallery_token: "sec_2_new" }));
    await renewGalleryTokenIfDue(renew, 1_000 + 1);
    expect(renew).not.toHaveBeenCalled();
  });

  it("a lock during the call wins over its answer", async () => {
    setGalleryToken("sec_1_old", 0);
    const renew = vi.fn(async () => {
      clearGalleryToken();
      return { gallery_token: "sec_2_new" };
    });
    await renewGalleryTokenIfDue(renew, GALLERY_TOKEN_RENEW_AFTER_MS);
    expect(getGalleryToken()).toBeNull();
  });

  it("a failed renewal keeps the current token", async () => {
    setGalleryToken("sec_1_old", 0);
    await renewGalleryTokenIfDue(async () => {
      throw new Error("network down");
    }, GALLERY_TOKEN_RENEW_AFTER_MS);
    expect(getGalleryToken()).toBe("sec_1_old");
  });
});
