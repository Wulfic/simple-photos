/**
 * FetchQueue (N3): limit, sharing, dropping unstarted work, keeping started work.
 */
import { describe, it, expect } from "vitest";
import { FetchQueue } from "./fetchQueue";

/** A job whose completion the test controls. */
function deferred<T>() {
  let resolve!: (v: T) => void;
  let reject!: (e: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

const flush = () => new Promise((r) => setTimeout(r, 0));

describe("FetchQueue", () => {
  it("never runs more than `limit` jobs at once", async () => {
    const q = new FetchQueue<string>(2);
    const gates = [deferred<string>(), deferred<string>(), deferred<string>()];
    let started = 0;
    const tickets = gates.map((g, i) =>
      q.request(`k${i}`, () => {
        started++;
        return g.promise;
      }),
    );
    expect(started).toBe(2);
    expect(q.queued).toBe(1);

    gates[0].resolve("a");
    await flush();
    expect(started).toBe(3);
    gates[1].resolve("b");
    gates[2].resolve("c");
    expect(await Promise.all(tickets.map((t) => t.promise))).toEqual(["a", "b", "c"]);
    expect(q.active).toBe(0);
  });

  it("shares one job between two requests for the same key", async () => {
    const q = new FetchQueue<string>(4);
    let runs = 0;
    const g = deferred<string>();
    const a = q.request("same", () => {
      runs++;
      return g.promise;
    });
    const b = q.request("same", () => {
      runs++;
      return Promise.resolve("never");
    });
    g.resolve("bytes");
    expect(await a.promise).toBe("bytes");
    expect(await b.promise).toBe("bytes");
    expect(runs).toBe(1);
  });

  it("drops a queued job once every requester released it, without running it", async () => {
    const q = new FetchQueue<string>(1);
    const busy = deferred<string>();
    q.request("busy", () => busy.promise);
    let ran = false;
    const t = q.request("scrolled-past", () => {
      ran = true;
      return Promise.resolve("x");
    });
    t.release();
    expect(await t.promise).toBeNull();
    expect(q.queued).toBe(0);

    busy.resolve("done");
    await flush();
    expect(ran).toBe(false);
  });

  it("keeps a queued job while any requester still wants it", async () => {
    const q = new FetchQueue<string>(1);
    const busy = deferred<string>();
    q.request("busy", () => busy.promise);
    const a = q.request("shared", () => Promise.resolve("kept"));
    const b = q.request("shared", () => Promise.resolve("unused"));
    a.release();
    busy.resolve("done");
    expect(await b.promise).toBe("kept");
  });

  it("finishes a started job even when its only requester left (the job stores its own result)", async () => {
    const q = new FetchQueue<string>(1);
    const g = deferred<string>();
    const stored: string[] = [];
    const t = q.request("k", async () => {
      const v = await g.promise;
      stored.push(v); // stands in for thumbnailCache.getOrCreate
      return v;
    });
    t.release(); // tile unmounted mid-download
    g.resolve("decrypted");
    expect(await t.promise).toBe("decrypted");
    expect(stored).toEqual(["decrypted"]);
  });

  it("a failed job frees its slot and a retry made on failure runs afresh", async () => {
    const q = new FetchQueue<string>(1);
    const first = q.request("k", () => Promise.reject(new Error("503")));
    // Retry from the rejection continuation itself — the earliest moment a
    // tile can ask again. It must not join the job that just failed.
    const retried = first.promise.catch(() => {
      expect(q.active).toBe(0);
      return q.request("k", () => Promise.resolve("ok")).promise;
    });
    expect(await retried).toBe("ok");
    await expect(first.promise).rejects.toThrow("503");
    const second = q.request("k", () => Promise.resolve("ok"));
    expect(await second.promise).toBe("ok");
    expect(q.active).toBe(0);
  });

  it("a job that throws synchronously rejects instead of wedging the slot", async () => {
    const q = new FetchQueue<string>(1);
    const bad = q.request("bad", () => {
      throw new Error("sync");
    });
    await expect(bad.promise).rejects.toThrow("sync");
    expect(await q.request("next", () => Promise.resolve("ok")).promise).toBe("ok");
  });

  it("refuses a nonsensical limit", () => {
    expect(() => new FetchQueue(0)).toThrow();
  });
});
