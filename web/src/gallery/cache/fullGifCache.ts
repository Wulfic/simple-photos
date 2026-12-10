/**
 * Full-GIF cache — the single owner of every full-GIF object URL (N3).
 *
 * A grid tile whose thumbnail is a still downloads the whole GIF to animate it.
 * That URL used to be revoked the moment the tile unmounted, so scrolling back
 * downloaded (up to 24 MB per tile on the live secure album) all over again.
 * Entries now outlive their tile and are evicted least-recently-used once the
 * byte budget is exceeded — never while a mounted tile still pins them, and
 * never the entry being inserted (a single GIF larger than the whole budget
 * must still play).
 *
 * Same ownership rule as {@link ./thumbnailCache}: this module creates the URLs
 * it revokes, and nothing else may.
 */

/** Default byte budget. GIFs are already small in pixels; their bytes are frames. */
const DEFAULT_BUDGET_BYTES = 160 * 1024 * 1024;

interface Entry {
  url: string;
  bytes: number;
}

export class FullGifCache {
  private readonly budget: number;
  private readonly map = new Map<string, Entry>();
  private readonly pins = new Map<string, number>();
  private total = 0;

  constructor(budgetBytes = DEFAULT_BUDGET_BYTES) {
    this.budget = budgetBytes;
  }

  /** The cached URL for `blobId`, refreshing its recency. */
  get(blobId: string): string | null {
    const e = this.map.get(blobId);
    if (!e) return null;
    this.map.delete(blobId);
    this.map.set(blobId, e);
    return e.url;
  }

  /** Store `blob` for `blobId` (or return the existing URL) and evict over budget. */
  put(blobId: string, blob: Blob): string {
    const existing = this.get(blobId);
    if (existing) return existing;
    const entry: Entry = { url: URL.createObjectURL(blob), bytes: blob.size };
    this.map.set(blobId, entry);
    this.total += entry.bytes;
    this.evict(blobId);
    return entry.url;
  }

  pin(blobId: string): void {
    this.pins.set(blobId, (this.pins.get(blobId) ?? 0) + 1);
  }

  unpin(blobId: string): void {
    const n = this.pins.get(blobId);
    if (n === undefined) return;
    if (n <= 1) this.pins.delete(blobId);
    else this.pins.set(blobId, n - 1);
    this.evict(null);
  }

  /** Revoke everything — on lock / logout, when the page is going away. */
  clear(): void {
    for (const e of this.map.values()) URL.revokeObjectURL(e.url);
    this.map.clear();
    this.pins.clear();
    this.total = 0;
  }

  get size(): number {
    return this.map.size;
  }

  get bytes(): number {
    return this.total;
  }

  private evict(protect: string | null): void {
    if (this.total <= this.budget) return;
    for (const [key, e] of this.map) {
      if (this.total <= this.budget) break;
      if (key === protect || this.pins.has(key)) continue;
      URL.revokeObjectURL(e.url);
      this.map.delete(key);
      this.total -= e.bytes;
    }
  }
}

/** Shared instance used by every grid tile. */
export const fullGifCache = new FullGifCache();
