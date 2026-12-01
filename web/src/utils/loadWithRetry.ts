/**
 * Load-with-retry for page sections that must not silently vanish (N7).
 *
 * The Albums page's People / Pets / Memories / Trips sections used to load
 * once inside an empty `catch {}`: a failed request (the server 500'd while
 * processing) dropped the section with nothing logged and no second attempt.
 * This reports every failure and tries again after each delay; the caller keeps
 * whatever it last showed until a load succeeds.
 */

/** Waits between attempts: a server busy with a processing pass gets ~1.5 min. */
export const SECTION_RETRY_DELAYS_MS: readonly number[] = [5_000, 20_000, 60_000];

export interface RetryOptions {
  /** One wait per retry; the number of attempts is `delaysMs.length + 1`. */
  delaysMs?: readonly number[];
  /** Called on every failure — never skip it: it is the only record. */
  onError: (err: unknown, attempt: number, willRetry: boolean) => void;
  /** Stop between attempts (e.g. the page unmounted). */
  isCancelled?: () => boolean;
  /** Injectable for tests. */
  sleep?: (ms: number) => Promise<void>;
}

const realSleep = (ms: number) => new Promise<void>((resolve) => setTimeout(resolve, ms));

/**
 * Resolve with `load()`'s value, retrying after each delay on failure. Resolves
 * `undefined` after the last failure or when cancelled. Never rejects.
 */
export async function loadWithRetry<T>(
  load: () => Promise<T>,
  { delaysMs = SECTION_RETRY_DELAYS_MS, onError, isCancelled = () => false, sleep = realSleep }: RetryOptions,
): Promise<T | undefined> {
  for (let attempt = 1; attempt <= delaysMs.length + 1; attempt++) {
    if (isCancelled()) return undefined;
    try {
      return await load();
    } catch (err) {
      const willRetry = attempt <= delaysMs.length && !isCancelled();
      onError(err, attempt, willRetry);
      if (!willRetry) return undefined;
      await sleep(delaysMs[attempt - 1]);
    }
  }
  return undefined;
}
