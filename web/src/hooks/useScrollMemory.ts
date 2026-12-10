/**
 * useScrollMemory — remembers the window scroll offset per "key" (usually the
 * route pathname) and restores it when the page re-mounts.
 *
 * Why this exists: the gallery and album grids scroll the document. Opening a
 * photo swaps the route's <Outlet> from the grid page to the full-screen
 * <Viewer>, which unmounts the grid. Coming back (the viewer's origin-aware
 * `navigate(backTo)` is a PUSH, so the browser's native scroll restoration does
 * NOT kick in) re-mounts the grid at the top — losing the user's place after
 * they may have scrolled past thousands of photos.
 *
 * The grid height is established asynchronously (live-query photos resolve, then
 * JustifiedGrid measures its width via ResizeObserver and lays out rows), so a
 * single scrollTo on mount races the layout and clamps short. We therefore
 * restore on a requestAnimationFrame loop, re-applying the target each frame
 * until the document is tall enough to reach it (or a short budget expires).
 *
 * @param key   Stable identity for the scrollable view (e.g. location.pathname).
 * @param ready Flips true once the grid has rendered items — gates restoration
 *              so we don't try to scroll an empty page.
 */
import { useEffect, useLayoutEffect, useRef, type RefObject } from "react";
import { RestoreGate, ScrollMemory } from "./scrollMemory";

// Module-level so positions survive component unmount (grid → viewer → grid).
// Separate books: a picker's own scroll box is on screen alongside the page.
const windowScrolls = new ScrollMemory();
const elementScrolls = new ScrollMemory();

// ~1s at 60fps — enough for live-query + grid layout to settle, bounded so we
// never spin forever if the content genuinely shrank below the saved offset.
const MAX_RESTORE_FRAMES = 60;

export function useScrollMemory(key: string, ready: boolean) {
  // The offset still owed for this key on the current mount. `undefined` means
  // "nothing to restore — resume saving immediately". Recomputed when the key
  // changes (e.g. navigating album A → album B without a full unmount).
  const pendingRef = useRef<number | undefined>(undefined);
  const lastKeyRef = useRef<string | null>(null);
  if (lastKeyRef.current !== key) {
    lastKeyRef.current = key;
    pendingRef.current = windowScrolls.saved(key);
  }

  // Live/leaving bookkeeping in a LAYOUT effect: its cleanup runs inside the
  // commit, ahead of the scroll event the browser fires when the route swap
  // collapses the page — the passive listener below is still attached then
  // and used to save that clamped offset over the real one (O8).
  useLayoutEffect(() => {
    windowScrolls.enter(key);
    return () => windowScrolls.leave(key);
  }, [key]);

  // Continuously remember the latest offset for this key. While a restoration
  // is still pending we ignore scroll events so the browser's reset-to-top on
  // mount (and our own scrollTo retries) don't clobber the remembered value.
  useEffect(() => {
    const onScroll = () => windowScrolls.record(key, window.scrollY, pendingRef.current !== undefined);
    window.addEventListener("scroll", onScroll, { passive: true });
    return () => window.removeEventListener("scroll", onScroll);
  }, [key]);

  // Restore once the grid is ready, retrying across frames until the page is
  // tall enough to honour the saved offset.
  useEffect(() => {
    if (!ready) return;
    const target = pendingRef.current;
    if (target === undefined) return;

    let frame = 0;
    let attempts = 0;
    const step = () => {
      const maxScroll = document.documentElement.scrollHeight - window.innerHeight;
      window.scrollTo(0, Math.min(target, Math.max(maxScroll, 0)));
      attempts += 1;
      if (maxScroll >= target || attempts >= MAX_RESTORE_FRAMES) {
        // Done — clear the pending flag so scroll saving resumes.
        pendingRef.current = undefined;
        return;
      }
      frame = requestAnimationFrame(step);
    };
    frame = requestAnimationFrame(step);
    return () => cancelAnimationFrame(frame);
  }, [key, ready]);
}

/**
 * useElementScrollMemory — the same memory for a scroll box inside the page,
 * e.g. an "add photos" picker that is rebuilt every time it opens (O8: the
 * owner scrolls thousands of photos into the picker, adds, and reopening it
 * started at the top).
 *
 * @param ref     The scrolling element.
 * @param key     Stable identity of what the box lists (e.g. the album id).
 * @param enabled True once the box holds its full, unfiltered list; restore
 *                waits for it, and nothing is recorded while it is false
 *                (a search-filtered list is a different list).
 */
export function useElementScrollMemory(
  ref: RefObject<HTMLElement | null>,
  key: string,
  enabled: boolean,
) {
  const gateRef = useRef(new RestoreGate());

  useLayoutEffect(() => {
    elementScrolls.enter(key);
    gateRef.current.reset();
    return () => elementScrolls.leave(key);
  }, [key]);

  // Tiles render synchronously with the list, so one layout-time assignment
  // restores before the first paint — no frame at the top.
  useLayoutEffect(() => {
    const el = ref.current;
    if (!gateRef.current.shouldRestore(enabled && el !== null) || !el) return;
    const target = elementScrolls.saved(key);
    if (target !== undefined) el.scrollTop = target;
  }, [ref, key, enabled]);

  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    const onScroll = () => elementScrolls.record(key, el.scrollTop, !enabled);
    el.addEventListener("scroll", onScroll, { passive: true });
    return () => el.removeEventListener("scroll", onScroll);
  }, [ref, key, enabled]);
}
