/**
 * Keyed, concurrency-limited fetch queue (N3, TODO §4e).
 *
 * Secure tiles used to start one download per tile with no limit, no sharing
 * and no memory: scrolling past a screenful of tiles fired every request at
 * once, two tiles showing one blob downloaded it twice, and a download that
 * finished after its tile scrolled away was thrown on the floor — so scrolling
 * back downloaded it again. This queue fixes all three:
 *
 *  - at most `limit` jobs run at once; the rest wait in request order;
 *  - one job per key — a second request for the same key shares the first;
 *  - a job that has NOT started is dropped once every requester released it
 *    (the tile scrolled away before its turn — nothing was spent);
 *  - a job that HAS started always runs to completion. The job itself is what
 *    stores its result (in a cache), so the bytes are kept even when nobody is
 *    waiting any more.
 *
 * A dropped request resolves to `null`, never rejects: the requester already
 * said it does not care, and an unhandled rejection would be noise.
 */

export interface QueueTicket<T> {
  /** The job's result; `null` when the job was dropped before it started. */
  promise: Promise<T | null>;
  /** This requester no longer needs the result. Idempotent. */
  release(): void;
}

interface Job<T> {
  key: string;
  run: () => Promise<T>;
  waiters: number;
  started: boolean;
  promise: Promise<T | null>;
  settle: (value: T | null) => void;
  fail: (err: unknown) => void;
}

export class FetchQueue<T> {
  private readonly limit: number;
  private running = 0;
  private readonly pending: Job<T>[] = [];
  private readonly jobs = new Map<string, Job<T>>();

  constructor(limit: number) {
    if (!Number.isInteger(limit) || limit < 1) {
      throw new Error(`FetchQueue limit must be a positive integer, got ${limit}`);
    }
    this.limit = limit;
  }

  /**
   * Ask for `key`. `run` is used only if no job for `key` is queued or running.
   * The caller must `release()` when it stops caring (unmount, source change).
   */
  request(key: string, run: () => Promise<T>): QueueTicket<T> {
    let job = this.jobs.get(key);
    if (job) {
      job.waiters++;
    } else {
      let settle!: (value: T | null) => void;
      let fail!: (err: unknown) => void;
      const promise = new Promise<T | null>((resolve, reject) => {
        settle = resolve;
        fail = reject;
      });
      job = { key, run, waiters: 1, started: false, promise, settle, fail };
      this.jobs.set(key, job);
      this.pending.push(job);
      this.pump();
    }
    const held = job;
    let released = false;
    return {
      promise: held.promise,
      release: () => {
        if (released) return;
        released = true;
        held.waiters--;
        if (held.waiters <= 0 && !held.started) this.drop(held);
      },
    };
  }

  /** Jobs currently running (diagnostics and tests). */
  get active(): number {
    return this.running;
  }

  /** Jobs waiting for a slot (diagnostics and tests). */
  get queued(): number {
    return this.pending.length;
  }

  private drop(job: Job<T>): void {
    const i = this.pending.indexOf(job);
    if (i >= 0) this.pending.splice(i, 1);
    if (this.jobs.get(job.key) === job) this.jobs.delete(job.key);
    job.settle(null);
  }

  private pump(): void {
    while (this.running < this.limit && this.pending.length > 0) {
      const job = this.pending.shift() as Job<T>;
      job.started = true;
      this.running++;
      // Free the slot and the key BEFORE settling, so a request made by a
      // waiter's continuation (a retry after a failure) starts a fresh job
      // instead of joining this finished one.
      const done = () => {
        this.running--;
        if (this.jobs.get(job.key) === job) this.jobs.delete(job.key);
      };
      let run: Promise<T>;
      try {
        run = job.run();
      } catch (err) {
        run = Promise.reject(err);
      }
      run.then(
        (value) => {
          done();
          job.settle(value);
          this.pump();
        },
        (err: unknown) => {
          done();
          job.fail(err);
          this.pump();
        },
      );
    }
  }
}
