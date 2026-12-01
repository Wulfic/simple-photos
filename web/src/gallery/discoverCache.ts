/**
 * The Albums page's last People / Pets / Memories / Trips lists (D2, TODO §4f).
 *
 * Owner report: those rows took 5–10 s to appear. D1 made the server answer in
 * under half a second; this makes every return to the page paint the last
 * lists at once while the refresh runs (stale-while-revalidate). The network
 * result always replaces what is shown.
 *
 * Memory only, on purpose: names of people and places are this account's data,
 * and nothing here is written to browser storage. `clearDiscoverCache` runs on
 * logout so a second account in the same tab never sees the first one's lists.
 */
export type DiscoverSection = "people" | "pets" | "memories" | "trips";

const cache = new Map<DiscoverSection, unknown>();

/** The last list shown for `section`, or `undefined` if none this session. */
export function cachedDiscover<T>(section: DiscoverSection): T | undefined {
  return cache.get(section) as T | undefined;
}

export function rememberDiscover<T>(section: DiscoverSection, data: T): void {
  cache.set(section, data);
}

export function clearDiscoverCache(): void {
  cache.clear();
}
