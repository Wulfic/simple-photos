/**
 * FullGifCache (N3): scroll-back hits the cache; eviction respects pins, the
 * entry being inserted, and the byte budget.
 */
import { describe, it, expect, beforeEach, afterEach, vi } from "vitest";
import { FullGifCache } from "./fullGifCache";

let revoked: string[] = [];
let counter = 0;

beforeEach(() => {
  revoked = [];
  counter = 0;
  vi.stubGlobal("URL", {
    createObjectURL: () => `blob:gif/${++counter}`,
    revokeObjectURL: (url: string) => revoked.push(url),
  });
});

afterEach(() => vi.unstubAllGlobals());

const gif = (bytes: number) => new Blob([new Uint8Array(bytes)], { type: "image/gif" });

describe("FullGifCache", () => {
  it("keeps a GIF after its tile is gone, so scrolling back does not refetch", () => {
    const c = new FullGifCache(100);
    const url = c.put("a", gif(10));
    c.pin("a");
    c.unpin("a"); // tile unmounted
    expect(c.get("a")).toBe(url);
    expect(revoked).toEqual([]);
  });

  it("evicts least-recently-used first once over budget", () => {
    const c = new FullGifCache(25);
    const a = c.put("a", gif(10));
    c.put("b", gif(10));
    c.get("a"); // a is now newer than b
    c.put("c", gif(10));
    expect(c.get("b")).toBeNull();
    expect(c.get("a")).toBe(a);
    expect(c.bytes).toBe(20);
  });

  it("never evicts a GIF a mounted tile is showing", () => {
    const c = new FullGifCache(15);
    const a = c.put("a", gif(10));
    c.pin("a");
    c.put("b", gif(10));
    expect(c.get("a")).toBe(a);
    expect(c.get("b")).not.toBeNull(); // over budget, but b is the new entry
    c.unpin("a"); // now a may go
    expect(c.get("a")).toBeNull();
    expect(revoked).toContain(a);
  });

  it("a GIF bigger than the whole budget still plays", () => {
    const c = new FullGifCache(5);
    const url = c.put("huge", gif(50));
    expect(c.get("huge")).toBe(url);
    expect(revoked).toEqual([]);
  });

  it("put of a cached id returns the same URL without a second object URL", () => {
    const c = new FullGifCache(100);
    expect(c.put("a", gif(1))).toBe(c.put("a", gif(1)));
    expect(counter).toBe(1);
  });

  it("clear() revokes everything", () => {
    const c = new FullGifCache(100);
    c.put("a", gif(1));
    c.put("b", gif(1));
    c.pin("a");
    c.clear();
    expect(revoked.sort()).toEqual(["blob:gif/1", "blob:gif/2"]);
    expect(c.size).toBe(0);
    expect(c.bytes).toBe(0);
  });
});
