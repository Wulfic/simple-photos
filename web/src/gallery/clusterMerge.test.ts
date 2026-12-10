import { describe, it, expect } from "vitest";
import {
  planMerge,
  mergeLabel,
  mergeTitle,
  mergeBody,
  preferAsTarget,
  PEOPLE_NOUN,
  newQueue,
  current,
  remaining,
  skip,
  dismissed,
  withoutClusters,
  pairKey,
  reviewCopy,
  cardName,
  bannerText,
  type MergeCandidate,
  type SuggestionPair,
} from "./clusterMerge";

const c = (id: number, label: string | null, photoCount: number): MergeCandidate => ({ id, label, photoCount });

describe("planMerge", () => {
  it("keeps the named cluster as the target, even when it is smaller", () => {
    const p = planMerge([c(1, null, 90), c(2, "Ann", 3), c(3, null, 10)]);
    expect(p.targetId).toBe(2);
    expect(p.clusterIds).toEqual([2, 1, 3]);
    expect(p.needsNamePick).toBe(false);
    expect(p.keptName).toBe("Ann");
    expect(mergeLabel(p, null)).toBeUndefined();
  });

  it("among unnamed clusters keeps the biggest, then the oldest", () => {
    expect(planMerge([c(5, null, 3), c(9, " ", 8)]).targetId).toBe(9);
    expect(planMerge([c(9, null, 4), c(5, null, 4)]).targetId).toBe(5);
    expect(planMerge([c(9, null, 4), c(5, null, 4)]).keptName).toBeNull();
  });

  it("asks for a name when the selection carries two different names", () => {
    const p = planMerge([c(1, "Ann", 5), c(2, "Anna", 9), c(3, "Ann", 1)]);
    expect(p.needsNamePick).toBe(true);
    expect(p.names).toEqual(["Ann", "Anna"]);
    expect(p.keptName).toBeNull();
    expect(mergeLabel(p, "Ann")).toBe("Ann");
    expect(() => mergeLabel(p, null)).toThrow();
    expect(() => mergeLabel(p, "Bob")).toThrow();
  });

  it("ignores a repeated id and refuses fewer than two clusters", () => {
    // [5, 5] used to make the server delete person 5 (O2).
    expect(() => planMerge([c(5, null, 2), c(5, null, 2)])).toThrow();
    expect(() => planMerge([c(5, null, 2)])).toThrow();
    expect(planMerge([c(5, null, 2), c(5, null, 2), c(6, null, 1)]).clusterIds).toEqual([5, 6]);
  });

  it("says how many, under which name, and that it can be undone", () => {
    const p = planMerge([c(1, null, 4), c(2, "Ann", 3), c(3, null, 2)]);
    expect(mergeTitle(p, PEOPLE_NOUN)).toBe("Merge 3 people?");
    const body = mergeBody(p, PEOPLE_NOUN, null);
    expect(body).toContain("up to 9");
    expect(body).toContain("“Ann”");
    expect(body).toContain("undo");
    expect(mergeBody(planMerge([c(1, null, 1), c(2, null, 1)]), PEOPLE_NOUN, null)).toContain(
      "one unnamed person",
    );
  });

  it("preferAsTarget is a total order (reduce gives the same answer in any order)", () => {
    const xs = [c(4, null, 7), c(2, null, 7), c(8, "Z", 1), c(1, null, 99)];
    const fwd = xs.reduce(preferAsTarget).id;
    const back = [...xs].reverse().reduce(preferAsTarget).id;
    expect(fwd).toBe(8);
    expect(back).toBe(8);
  });
});

const pair = (t: number, o: number, s = 0.5): SuggestionPair => ({
  target: { id: t },
  other: { id: o },
  similarity: s,
});

describe("review queue", () => {
  it("walks pairs in order; skip moves one to the back", () => {
    let q = newQueue([pair(1, 2), pair(1, 3), pair(4, 5)]);
    expect(current(q)?.other.id).toBe(2);
    q = skip(q);
    expect(current(q)?.other.id).toBe(3);
    q = dismissed(q, current(q)!);
    q = dismissed(q, current(q)!);
    expect(current(q)?.other.id).toBe(2); // the skipped one comes back last
    expect(remaining(q)).toBe(1);
    expect(skip(q)).toEqual(q); // nothing to rotate with
    q = dismissed(q, current(q)!);
    expect(current(q)).toBeNull();
  });

  it("a merge drops every pair that mentions the merged-away cluster", () => {
    let q = newQueue([pair(1, 2), pair(2, 3), pair(4, 2), pair(1, 5), pair(6, 7)]);
    q = skip(q); // the stale ones go from the skipped list too
    q = withoutClusters(q, [2, 7]);
    expect([...q.pending, ...q.skipped].map(pairKey)).toEqual(["1-5"]);
  });

  it("pairKey ignores direction", () => {
    expect(pairKey(pair(9, 3))).toBe(pairKey(pair(3, 9)));
  });
});

describe("review copy (O3)", () => {
  it("speaks of pets on the Pets screens and people on the People screens", () => {
    const pet = reviewCopy("pet");
    expect([pet.title, pet.sameLabel, pet.listPath, pet.suggestionsPath]).toEqual([
      "Same pet?",
      "Same pet",
      "/albums/smart-pets",
      "/albums/smart-pets/suggestions",
    ]);
    expect(pet.question).not.toMatch(/person/);
    const face = reviewCopy("face");
    expect([face.title, face.listPath]).toEqual(["Same person?", "/albums/smart-people"]);
  });

  it("names an unnamed pet by species and keeps real names", () => {
    expect(cardName("pet", { label: null, species: "dog" })).toBe("Unknown dog");
    expect(cardName("pet", { label: " ", species: "cat" })).toBe("Unknown cat");
    expect(cardName("pet", { label: "Henry", species: "dog" })).toBe("Henry");
    expect(cardName("face", { label: null })).toBe("Unknown Person");
  });

  it("counts matches in the banner", () => {
    expect(bannerText("pet", 1)).toBe("1 possible match — the same pet may be listed more than once.");
    expect(bannerText("face", 3)).toMatch(/^3 possible matches — the same person/);
  });
});
