import { describe, expect, it } from "vitest";
import {
  chunkRefs,
  resolveShareRefs,
  sendInChunks,
  SharedAddError,
  sharedAddMessage,
  type SharedAddTotals,
} from "./sharedAdd";
import type { SharedBatchResult } from "../types/sharing";

const zero: SharedAddTotals = { added: 0, already: 0, secure: 0, notOwned: 0, unshareable: 0 };

describe("resolveShareRefs (Q12b)", () => {
  it("maps blob ids to server photo ids, deduped, counting rows that have none", () => {
    const r = resolveShareRefs(
      ["b1", "b2", "b3", "b4", "b5"],
      [{ serverPhotoId: "p1" }, {}, undefined, { serverPhotoId: "p1" }, { serverPhotoId: "p5" }],
    );
    expect(r.refs).toEqual(["p1", "p5"]);
    expect(r.unshareable).toBe(2);
  });
});

describe("chunkRefs", () => {
  it("splits at the server cap and refuses a zero cap", () => {
    const refs = Array.from({ length: 1001 }, (_, i) => `p${i}`);
    expect(chunkRefs(refs, 500).map((c) => c.length)).toEqual([500, 500, 1]);
    expect(chunkRefs([], 500)).toEqual([]);
    expect(() => chunkRefs(refs, 0)).toThrow();
  });
});

describe("sendInChunks", () => {
  it("sums every chunk's answer and splits refusals by reason", async () => {
    const calls: number[] = [];
    const totals = await sendInChunks(["a", "b", "c"], 1, 2, async (chunk): Promise<SharedBatchResult> => {
      calls.push(chunk.length);
      return chunk[0] === "a"
        ? { added: 1, already: 1, refused: [] }
        : { added: 0, already: 0, refused: [{ photo_ref: "c", reason: "secure" }] };
    });
    expect(calls).toEqual([2, 1]);
    expect(totals).toEqual({ added: 1, already: 1, secure: 1, notOwned: 0, unshareable: 1 });
  });

  it("stops at a failed chunk and reports what already landed", async () => {
    let n = 0;
    const run = sendInChunks(["a", "b", "c"], 0, 1, async () => {
      n += 1;
      if (n === 2) throw new Error("HTTP 500");
      return { added: 1, already: 0, refused: [] };
    });
    await expect(run).rejects.toBeInstanceOf(SharedAddError);
    await run.catch((err: SharedAddError) => {
      expect(err.partial.added).toBe(1);
      expect(err.message).toContain("1 added before it failed");
    });
    expect(n).toBe(2);
  });
});

describe("sharedAddMessage", () => {
  it("leads with what was added and names what wasn't", () => {
    expect(sharedAddMessage({ ...zero, added: 3 }, "Trip")).toEqual({
      tone: "success",
      text: "Added 3 items to Trip",
    });
    expect(
      sharedAddMessage({ ...zero, added: 1, already: 2, unshareable: 1, notOwned: 1, secure: 1 }, "Trip").text,
    ).toBe("Added 1 item to Trip (2 already there, 2 can't be shared, 1 in Secure Gallery)");
  });

  it("says 'already' only when nothing was refused", () => {
    expect(sharedAddMessage({ ...zero, already: 2 }, "Trip")).toEqual({ tone: "info", text: "Already in Trip" });
    expect(sharedAddMessage({ ...zero, secure: 2 }, "Trip")).toEqual({
      tone: "error",
      text: "Nothing added to Trip (2 in Secure Gallery)",
    });
  });
});
