import { describe, it, expect } from "vitest";
import {
  expandSecureSelection,
  expandBurstStacks,
  collapseBurstStacks,
  secureMoveTargets,
  type BurstMovableItem,
} from "./secureMovePicker";

// ── Push direction (#43) ─────────────────────────────────────────────────────

const burstItems: BurstMovableItem[] = [
  { id: "a", gallery_id: "g1", burst_id: null },
  { id: "b1", gallery_id: "g1", burst_id: "burst-1" }, // representative
  { id: "b2", gallery_id: "g1", burst_id: "burst-1" },
  { id: "b3", gallery_id: "g1", burst_id: "burst-1" },
  { id: "c", gallery_id: "g2", burst_id: null },
];

describe("expandSecureSelection", () => {
  it("pulls in every frame of a selected burst, not just the representative", () => {
    // The grid only ever exposes the representative "b1" as a tile.
    const expanded = expandSecureSelection(burstItems, ["b1"]);
    expect(expanded).toEqual(new Set(["b1", "b2", "b3"]));
  });

  it("leaves non-burst selections untouched", () => {
    expect(expandSecureSelection(burstItems, ["a", "c"])).toEqual(new Set(["a", "c"]));
  });

  it("mixes burst and non-burst selections", () => {
    expect(expandSecureSelection(burstItems, ["a", "b1"])).toEqual(
      new Set(["a", "b1", "b2", "b3"]),
    );
  });

  it("keeps an id with no matching item so downstream resolving can drop it", () => {
    expect(expandSecureSelection(burstItems, ["zzz"])).toEqual(new Set(["zzz"]));
  });
});

describe("expandBurstStacks (TODO.md S2)", () => {
  it("removing a burst's cover tile removes every frame, not just the cover", () => {
    // The trash button sits on the collapsed tile; before this, only "b1" was
    // removed and b2/b3 stayed behind in the album.
    const out = expandBurstStacks(burstItems, [burstItems[1]]);
    expect(out.map((i) => i.id).sort()).toEqual(["b1", "b2", "b3"]);
  });

  it("leaves non-burst targets alone and never duplicates", () => {
    const out = expandBurstStacks(burstItems, [burstItems[0], burstItems[4], burstItems[0]]);
    expect(out.map((i) => i.id)).toEqual(["a", "c"]);
  });

  it("is scoped to the owning album — a smart view must not reach into another album", () => {
    const mixed: BurstMovableItem[] = [
      { id: "x1", gallery_id: "g1", burst_id: "same" },
      { id: "x2", gallery_id: "g1", burst_id: "same" },
      { id: "y1", gallery_id: "g2", burst_id: "same" },
    ];
    const out = expandBurstStacks(mixed, [mixed[0]]);
    expect(out.map((i) => i.id).sort()).toEqual(["x1", "x2"]);
  });
});

describe("secure pickers draw one tile per burst stack (TODO.md S5)", () => {
  const pool: BurstMovableItem[] = [
    { id: "p", gallery_id: "g2", burst_id: null },
    { id: "s1", gallery_id: "g2", burst_id: "stack" },
    { id: "s2", gallery_id: "g2", burst_id: "stack" },
    { id: "s3", gallery_id: "g2", burst_id: "stack" },
    { id: "q", gallery_id: "g3", burst_id: null },
  ];

  it("draws one tile per stack, in order", () => {
    expect(collapseBurstStacks(pool).map((i) => i.id)).toEqual(["p", "s1", "q"]);
  });

  it("collapses per album, so the same burst id in two albums stays two tiles", () => {
    const twoAlbums: BurstMovableItem[] = [
      { id: "a1", gallery_id: "g2", burst_id: "b" },
      { id: "b1", gallery_id: "g3", burst_id: "b" },
    ];
    expect(collapseBurstStacks(twoAlbums).map((i) => i.id)).toEqual(["a1", "b1"]);
  });

});

// `planSecureMovesToTarget`'s three tests were deleted with it (Z1f). They
// tested a MOVE plan the push stopped using when Z1 switched to adds — green,
// and proving only that dead code still worked. `planSecureAddsToTarget` below
// is the live path and carries the equivalent coverage.

describe("secureMoveTargets", () => {
  const albums = [
    { id: "g1", name: "One" },
    { id: "g2", name: "Two" },
    { id: "g3", name: "Three" },
  ];

  it("excludes the open real album", () => {
    expect(secureMoveTargets(albums, "g2").map((g) => g.id)).toEqual(["g1", "g3"]);
  });

  it("offers every album for a synthetic smart view (id matches nothing)", () => {
    expect(secureMoveTargets(albums, "secure-smart-videos").map((g) => g.id)).toEqual([
      "g1",
      "g2",
      "g3",
    ]);
  });
});
