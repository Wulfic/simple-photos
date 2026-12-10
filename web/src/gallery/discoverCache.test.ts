import { beforeEach, describe, expect, it, vi } from "vitest";
import { cachedDiscover, clearDiscoverCache, rememberDiscover } from "./discoverCache";

describe("discoverCache (D2)", () => {
  beforeEach(() => clearDiscoverCache());

  it("returns undefined until a section is remembered", () => {
    expect(cachedDiscover("people")).toBeUndefined();
    rememberDiscover("people", [{ id: 1 }]);
    expect(cachedDiscover("people")).toEqual([{ id: 1 }]);
    expect(cachedDiscover("pets")).toBeUndefined();
  });

  it("keeps a remembered empty list distinct from nothing", () => {
    rememberDiscover("trips", []);
    expect(cachedDiscover("trips")).toEqual([]);
  });

  it("logout clears every section, so the next account never sees them", async () => {
    const store = new Map<string, string>();
    vi.stubGlobal("localStorage", {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => void store.set(k, v),
      removeItem: (k: string) => void store.delete(k),
      clear: () => store.clear(),
    });
    vi.stubGlobal("sessionStorage", {
      getItem: () => null,
      setItem: () => {},
      removeItem: () => {},
      clear: () => {},
    });
    try {
      const { useAuthStore } = await import("../store/auth");
      rememberDiscover("people", [{ id: 1, label: "Ana" }]);
      rememberDiscover("memories", [{ id: "m1" }]);
      useAuthStore.getState().logout();
      expect(cachedDiscover("people")).toBeUndefined();
      expect(cachedDiscover("memories")).toBeUndefined();
    } finally {
      vi.unstubAllGlobals();
    }
  });
});
