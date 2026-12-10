import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  openSecureViewerInNewWindow,
  openViewerInNewWindow,
  secureViewerWindowUrl,
  takeViewerHandoff,
  writeViewerHandoff,
} from "./viewerWindow";

/** A Map-backed sessionStorage — the test env is node (no DOM). */
function fakeStorage() {
  const m = new Map<string, string>();
  return {
    getItem: (k: string) => m.get(k) ?? null,
    setItem: (k: string, v: string) => void m.set(k, v),
    removeItem: (k: string) => void m.delete(k),
    get size() { return m.size; },
    raw: m,
  };
}

describe("viewer new-window handoff (V1)", () => {
  let storage: ReturnType<typeof fakeStorage>;
  const opened: string[] = [];

  beforeEach(() => {
    storage = fakeStorage();
    opened.length = 0;
    vi.stubGlobal("sessionStorage", storage);
    vi.stubGlobal("window", { open: (url: string) => { opened.push(url); return {}; } });
    vi.spyOn(console, "error").mockImplementation(() => {});
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it("the new tab adopts exactly the state the opener wrote, once", () => {
    const state = { photoIds: ["a", "b", "c"], currentIndex: 1, albumId: "alb" };
    expect(openViewerInNewWindow("b", state)).toBe(true);
    expect(opened).toHaveLength(1);
    const url = new URL(opened[0], "http://x");
    expect(url.pathname).toBe("/photo/b");
    const nonce = url.searchParams.get("handoff");
    expect(nonce).toBeTruthy();

    expect(takeViewerHandoff(nonce!)).toEqual(state);
    // Consumed: a reload of the same URL gets nothing.
    expect(takeViewerHandoff(nonce!)).toBeNull();
    expect(storage.size).toBe(0);
  });

  it("a tab whose nonce isn't the stored one adopts nothing and leaves it for its owner", () => {
    const nonce = writeViewerHandoff({ photoIds: ["x"] });
    expect(takeViewerHandoff("someone-else")).toBeNull();
    expect(takeViewerHandoff(nonce!)).toEqual({ photoIds: ["x"] });
  });

  it("only one handoff is ever stored — a second open replaces the first", () => {
    writeViewerHandoff({ n: 1 });
    writeViewerHandoff({ n: 2 });
    expect(storage.size).toBe(1);
  });

  it("a storage failure still opens the photo, just without a swipe list", () => {
    vi.stubGlobal("sessionStorage", {
      ...storage,
      setItem: () => { throw new DOMException("full", "QuotaExceededError"); },
    });
    expect(openViewerInNewWindow("b", { photoIds: ["b"] })).toBe(true);
    expect(opened).toEqual(["/photo/b"]);
    expect(console.error).toHaveBeenCalled();
  });

  it("corrupt handoff JSON is dropped, not thrown", () => {
    storage.setItem("sp_viewer_handoff", "{not json");
    expect(takeViewerHandoff("n")).toBeNull();
    expect(storage.size).toBe(0);
  });

  it("a blocked popup reports false and logs", () => {
    vi.stubGlobal("window", { open: () => null });
    expect(openViewerInNewWindow("b", {})).toBe(false);
    expect(console.error).toHaveBeenCalled();
  });

  it("a secure photo opens through the Secure Gallery page and writes nothing to storage", () => {
    expect(openSecureViewerInNewWindow("album-1", "blob/9")).toBe(true);
    expect(opened).toEqual([secureViewerWindowUrl("album-1", "blob/9")]);
    const url = new URL(opened[0], "http://x");
    expect(url.pathname).toBe("/secure-gallery");
    expect(url.searchParams.get("album")).toBe("album-1");
    expect(url.searchParams.get("open")).toBe("blob/9");
    expect(storage.size).toBe(0);
  });
});
