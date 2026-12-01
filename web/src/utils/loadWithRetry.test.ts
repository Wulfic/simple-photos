import { describe, expect, it, vi } from "vitest";
import { loadWithRetry, SECTION_RETRY_DELAYS_MS } from "./loadWithRetry";

/** A load that fails `failures` times, then returns `value`. */
function flaky<T>(failures: number, value: T) {
  let calls = 0;
  const load = vi.fn(async () => {
    calls++;
    if (calls <= failures) throw new Error(`HTTP 500 #${calls}`);
    return value;
  });
  return load;
}

const noSleep = vi.fn(async (_ms: number) => {});

describe("loadWithRetry (N7)", () => {
  it("returns the first success without reporting anything", async () => {
    const onError = vi.fn();
    const load = flaky(0, ["alice"]);
    await expect(loadWithRetry(load, { onError, sleep: noSleep })).resolves.toEqual(["alice"]);
    expect(load).toHaveBeenCalledTimes(1);
    expect(onError).not.toHaveBeenCalled();
  });

  it("recovers from a server that fails while it is busy, reporting each failure", async () => {
    const onError = vi.fn();
    const sleep = vi.fn(async (_ms: number) => {});
    const load = flaky(2, ["alice"]);
    await expect(loadWithRetry(load, { onError, sleep })).resolves.toEqual(["alice"]);
    expect(load).toHaveBeenCalledTimes(3);
    expect(onError.mock.calls.map(([, attempt, willRetry]) => [attempt, willRetry])).toEqual([
      [1, true],
      [2, true],
    ]);
    expect(sleep.mock.calls.map(([ms]) => ms)).toEqual([5_000, 20_000]);
  });

  it("gives up after the last delay, says so, and never throws", async () => {
    const onError = vi.fn();
    const load = flaky(99, ["never"]);
    await expect(loadWithRetry(load, { onError, sleep: noSleep })).resolves.toBeUndefined();
    expect(load).toHaveBeenCalledTimes(SECTION_RETRY_DELAYS_MS.length + 1);
    const last = onError.mock.calls[onError.mock.calls.length - 1];
    expect(last?.[1]).toBe(SECTION_RETRY_DELAYS_MS.length + 1);
    expect(last?.[2]).toBe(false);
    expect(String(last?.[0])).toContain("HTTP 500");
  });

  it("stops retrying once the page is gone", async () => {
    let mounted = true;
    const onError = vi.fn();
    const load = flaky(99, ["x"]);
    const sleep = vi.fn(async () => {
      mounted = false;
    });
    await expect(
      loadWithRetry(load, { onError, sleep, isCancelled: () => !mounted }),
    ).resolves.toBeUndefined();
    expect(load).toHaveBeenCalledTimes(1);
  });

  it("an empty list is a success, not a failure", async () => {
    const onError = vi.fn();
    await expect(loadWithRetry(async () => [], { onError, sleep: noSleep })).resolves.toEqual([]);
    expect(onError).not.toHaveBeenCalled();
  });
});
