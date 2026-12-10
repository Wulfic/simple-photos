/**
 * Remembered scroll offsets per view key, and the rule for which scroll
 * events may write them (O8). Pure — `useScrollMemory` and
 * `useElementScrollMemory` are the React shells around it.
 *
 * Why the "live" rule exists: leaving a grid for the viewer swaps the route,
 * the page collapses to the viewer's height, and the browser clamps the
 * window to y≈200 and fires `scroll`. That event lands AFTER React has
 * removed the grid but BEFORE React's passive cleanup detaches the grid's
 * scroll listener — so the listener saved ~200 over the real position and
 * "back" restored the top (measured 12-08: 16000 → 208). `leave()` runs from
 * a layout-effect cleanup, synchronously in the commit, so it is always ahead
 * of that event.
 */
export class ScrollMemory {
  private readonly positions = new Map<string, number>();
  /** The view currently on screen; only its listener may record. */
  private live: string | null = null;

  /** The remembered offset for `key`, or undefined when there is nothing to restore. */
  saved(key: string): number | undefined {
    const y = this.positions.get(key);
    return y !== undefined && y > 0 ? y : undefined;
  }

  /** `key`'s view is on screen (layout-effect setup). */
  enter(key: string): void {
    this.live = key;
  }

  /** `key`'s view is leaving (layout-effect cleanup). */
  leave(key: string): void {
    if (this.live === key) this.live = null;
  }

  /**
   * A scroll event seen by `key`'s listener. Ignored unless `key` is the live
   * view, and while a restore for it is still settling (the mount's reset to
   * the top and the restore's own steps must not overwrite the target).
   */
  record(key: string, y: number, restoring = false): void {
    if (this.live !== key || restoring) return;
    this.positions.set(key, y);
  }
}

/**
 * When a scroll box restores (O8): once per opening. A box can close and
 * reopen while the component that owns its memory stays mounted — the Secure
 * Gallery's "add from Secure Gallery" picker toggles inside the page — so
 * "restore once per mount" restored only the first opening (browser probe,
 * 12-08: reopened at 0 instead of 2500).
 */
export class RestoreGate {
  private done = false;

  /** Called on every layout pass with whether the box is open and full;
   *  true exactly once per opening. */
  shouldRestore(open: boolean): boolean {
    if (!open) {
      this.done = false;
      return false;
    }
    if (this.done) return false;
    this.done = true;
    return true;
  }

  /** The box now lists something else (its key changed). */
  reset(): void {
    this.done = false;
  }
}
