/**
 * Gallery thumbnail sizes (O6) — the single table every size consumer reads.
 *
 * Adding a size is one row here: the Settings dropdown, the justified-grid row
 * height and the fixed-column fallback all come from this table.
 *
 * Stored ids are the values the old Normal/Large toggle wrote to localStorage
 * ("normal" | "large"), kept verbatim so a saved choice survives the switch to
 * the dropdown without a migration. Anything unknown falls back to Normal.
 *
 * All thumbnails are at most 512 px on the long edge (server + both clients),
 * so Large and Huge upscale on high-DPI screens — accepted by the owner 12-08.
 */

export const THUMBNAIL_SIZES = [
  {
    id: "small",
    label: "Small",
    description: "Short rows — the most photos per screen.",
    rowHeight: 120,
    gridClasses:
      "grid grid-cols-4 md:grid-cols-5 lg:grid-cols-6 xl:grid-cols-8 gap-2",
  },
  {
    id: "normal",
    label: "Normal",
    description: "Compact rows showing more photos (default).",
    rowHeight: 180,
    gridClasses:
      "grid grid-cols-3 md:grid-cols-4 lg:grid-cols-5 xl:grid-cols-6 gap-2",
  },
  {
    id: "large",
    label: "Large",
    description: "Taller rows for bigger photo previews.",
    rowHeight: 280,
    gridClasses:
      "grid grid-cols-2 md:grid-cols-3 lg:grid-cols-4 xl:grid-cols-5 gap-2",
  },
  {
    id: "huge",
    label: "Huge",
    description: "The biggest previews — a few photos per row.",
    rowHeight: 400,
    gridClasses:
      "grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4 gap-2",
  },
] as const;

export type ThumbnailSizeSpec = (typeof THUMBNAIL_SIZES)[number];
export type ThumbnailSize = ThumbnailSizeSpec["id"];

const DEFAULT_SPEC: ThumbnailSizeSpec = THUMBNAIL_SIZES[1];
export const DEFAULT_THUMBNAIL_SIZE: ThumbnailSize = DEFAULT_SPEC.id;

/** localStorage key — unchanged from the Normal/Large toggle. */
export const THUMBNAIL_SIZE_STORAGE_KEY = "thumbnailSize";

/** Map a stored value (possibly from an older build, or junk) onto a size. */
export function parseThumbnailSize(raw: string | null | undefined): ThumbnailSize {
  const hit = THUMBNAIL_SIZES.find((s) => s.id === raw);
  return hit ? hit.id : DEFAULT_THUMBNAIL_SIZE;
}

export function thumbnailSizeSpec(size: ThumbnailSize): ThumbnailSizeSpec {
  // parseThumbnailSize guarantees membership; the fallback keeps a bad caller safe.
  return THUMBNAIL_SIZES.find((s) => s.id === size) ?? DEFAULT_SPEC;
}
