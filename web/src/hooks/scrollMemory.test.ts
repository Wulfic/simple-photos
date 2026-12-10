import { describe, expect, it } from "vitest";
import { RestoreGate, ScrollMemory } from "./scrollMemory";

// O8: the sequences a real browser produced (W0, 12-08), replayed against the
// bookkeeping. The order of calls is the order React and the browser run them.
describe("ScrollMemory", () => {
  it("keeps the place when the page collapses on the way to the viewer", () => {
    const m = new ScrollMemory();
    m.enter("/gallery");
    m.record("/gallery", 16000);
    // Route swap: layout cleanup runs in the commit…
    m.leave("/gallery");
    // …then the browser clamps the collapsed page and the still-attached
    // listener sees it (16000 → 208 before the fix).
    m.record("/gallery", 208);

    expect(m.saved("/gallery")).toBe(16000);
  });

  it("an old view's late listener cannot write over it after a switch", () => {
    const m = new ScrollMemory();
    m.enter("secure-gallery:a");
    m.record("secure-gallery:a", 5000);
    m.leave("secure-gallery:a");
    m.enter("secure-gallery:b");
    m.record("secure-gallery:a", 0); // the album list is short: clamped

    expect(m.saved("secure-gallery:a")).toBe(5000);
  });

  it("a view coming back records again", () => {
    const m = new ScrollMemory();
    m.enter("/gallery");
    m.record("/gallery", 16000);
    m.leave("/gallery");
    m.enter("/gallery");
    m.record("/gallery", 17000);

    expect(m.saved("/gallery")).toBe(17000);
  });

  it("ignores scroll while a restore is settling", () => {
    const m = new ScrollMemory();
    m.enter("/gallery");
    m.record("/gallery", 16000);
    m.record("/gallery", 0, true);

    expect(m.saved("/gallery")).toBe(16000);
  });

  it("has nothing to restore for an unseen view or the top", () => {
    const m = new ScrollMemory();
    m.enter("/gallery");
    expect(m.saved("/gallery")).toBeUndefined();
    m.record("/gallery", 0);
    expect(m.saved("/gallery")).toBeUndefined();
  });
});

describe("RestoreGate", () => {
  it("restores once per opening, also when the owner stays mounted", () => {
    const g = new RestoreGate();
    expect(g.shouldRestore(true)).toBe(true); // first open
    expect(g.shouldRestore(true)).toBe(false); // re-render while open
    expect(g.shouldRestore(false)).toBe(false); // closed (or filtered)
    expect(g.shouldRestore(true)).toBe(true); // reopened: restore again
  });

  it("restores again for a new list", () => {
    const g = new RestoreGate();
    g.shouldRestore(true);
    g.reset();
    expect(g.shouldRestore(true)).toBe(true);
  });
});
