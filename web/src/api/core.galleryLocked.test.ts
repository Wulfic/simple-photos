/**
 * O7 — a 401 the server marks `x-gallery-locked` is the secure-gallery gate,
 * not an expired account session. Before the marker, every expired-gallery 401
 * refreshed the access token (and on a failed refresh, logged the user out).
 */
import { describe, it, expect, vi, beforeEach } from "vitest";

const auth = vi.hoisted(() => ({
  state: {
    accessToken: "access-0",
    refreshToken: "refresh-0",
    setTokens: vi.fn(),
    logout: vi.fn(),
  },
}));
vi.mock("../store/auth", () => ({ useAuthStore: { getState: () => auth.state } }));
vi.mock("../db", () => ({ clearAllUserData: vi.fn(async () => {}) }));
vi.mock("../crypto/crypto", () => ({ clearKey: vi.fn() }));
vi.mock("../utils/gallery", () => ({ thumbMemoryCache: { clear: vi.fn() } }));

import { request, downloadRaw, ApiError } from "./core";
import {
  getGalleryToken,
  setGalleryToken,
  isGalleryTokenRejection,
  onGalleryTokenCleared,
} from "../utils/galleryToken";

const MSG = "Invalid or expired gallery token. Unlock the gallery again.";

function lockedResponse(): Response {
  return new Response(JSON.stringify({ error: MSG, error_code: "gallery_locked" }), {
    status: 401,
    headers: { "content-type": "application/json", "x-gallery-locked": "1" },
  });
}

function stubSessionStorage() {
  const m = new Map<string, string>();
  vi.stubGlobal("sessionStorage", {
    getItem: (k: string) => m.get(k) ?? null,
    setItem: (k: string, v: string) => void m.set(k, String(v)),
    removeItem: (k: string) => void m.delete(k),
  });
}

let fetchMock: ReturnType<typeof vi.fn>;

beforeEach(() => {
  stubSessionStorage();
  auth.state.logout.mockClear();
  auth.state.setTokens.mockClear();
  fetchMock = vi.fn();
  vi.stubGlobal("fetch", fetchMock);
  vi.spyOn(console, "warn").mockImplementation(() => {});
  vi.spyOn(console, "error").mockImplementation(() => {});
});

const refreshCalls = () =>
  fetchMock.mock.calls.filter(([url]) => String(url).includes("/auth/refresh")).length;

describe("request() on a gallery-locked 401", () => {
  it("does not refresh the session, does not log out, and drops the token", async () => {
    setGalleryToken("sec_1_current");
    const cleared = vi.fn();
    const off = onGalleryTokenCleared(cleared);
    fetchMock.mockResolvedValueOnce(lockedResponse());

    const err = await request("/galleries/secure/items").catch((e: unknown) => e);
    off();

    expect(err).toBeInstanceOf(ApiError);
    expect((err as ApiError).status).toBe(401);
    expect(isGalleryTokenRejection(err)).toBe(true);
    expect(refreshCalls()).toBe(0);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(auth.state.logout).not.toHaveBeenCalled();
    expect(getGalleryToken()).toBeNull();
    expect(cleared).toHaveBeenCalledTimes(1);
  });

  it("keeps a newer token when the refused request carried an older one", async () => {
    setGalleryToken("sec_2_renewed");
    fetchMock.mockResolvedValueOnce(lockedResponse());

    await request("/galleries/secure/items", {
      headers: { "X-Gallery-Token": "sec_1_old" },
    }).catch(() => undefined);

    expect(getGalleryToken()).toBe("sec_2_renewed");
    expect(refreshCalls()).toBe(0);
  });

  it("an unmarked 401 still refreshes and retries (unchanged)", async () => {
    fetchMock
      .mockResolvedValueOnce(new Response("{}", { status: 401 }))
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ access_token: "access-1", refresh_token: "refresh-1" }), {
          status: 200,
        }),
      )
      .mockResolvedValueOnce(new Response(JSON.stringify({ ok: true }), { status: 200 }));

    const res = await request<{ ok: boolean }>("/photos");

    expect(res.ok).toBe(true);
    expect(refreshCalls()).toBe(1);
    expect(auth.state.setTokens).toHaveBeenCalledWith("access-1", "refresh-1");
  });
});

describe("downloadRaw() on a gallery-locked 401", () => {
  it("does not refresh or log out — the secure-thumbnail path the owner hit", async () => {
    setGalleryToken("sec_1_current");
    fetchMock.mockResolvedValueOnce(lockedResponse());

    const err = await downloadRaw("/api/blobs/b1/thumb").catch((e: unknown) => e);

    expect(isGalleryTokenRejection(err)).toBe(true);
    expect(refreshCalls()).toBe(0);
    expect(auth.state.logout).not.toHaveBeenCalled();
    expect(getGalleryToken()).toBeNull();
  });
});
