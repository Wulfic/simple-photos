import { describe, expect, it } from "vitest";
import { secureOpenIndex } from "./secureDeepLink";

const it_ = (blob_id: string, burst_id?: string) => ({ blob_id, burst_id });

describe("secureOpenIndex (V1 secure new-window link)", () => {
  it("opens the item's own page", () => {
    const d = [it_("a"), it_("b")];
    expect(secureOpenIndex(d, d, "b")).toBe(1);
  });
  it("a burst frame opens its cover's page", () => {
    const all = [it_("a"), it_("cover", "k"), it_("frame", "k")];
    const display = [all[0], all[1]];
    expect(secureOpenIndex(display, all, "frame")).toBe(1);
  });
  it("an item not in the album opens nothing", () => {
    expect(secureOpenIndex([it_("a")], [it_("a")], "gone")).toBeNull();
  });
});
