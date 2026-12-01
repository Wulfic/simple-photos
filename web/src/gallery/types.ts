/**
 * Gallery engine type definitions.
 *
 * These types form the contract between the thumbnail loading pipeline,
 * the cache layer, and the tile display components.
 */

/** All the information needed to resolve a photo's thumbnail. */
export interface ThumbnailSource {
  /** Primary blob ID (also used as IDB key) */
  blobId: string;
  /** Actual storage blob ID (may differ from blobId for copies) */
  storageBlobId?: string;
  /** Encrypted thumbnail blob ID (for encrypted-mode photos) */
  encryptedThumbBlobId?: string;
  /** Server-side photo record ID (for autoscanned / server-side photos) */
  serverPhotoId?: string;
  /** True when the photo is unencrypted on the server */
  serverSide?: boolean;
  /**
   * MIME type of the cached thumbnail, when the caller's row already knows it.
   *
   * Ids only — no bytes. `useThumbnailLoader` reads the bytes itself from the
   * `thumbs` table once the tile is on screen; passing them in meant every list
   * had to load every thumbnail before it could render one.
   */
  thumbnailMimeType?: string;
  /**
   * The item lives in a secure album (N3). Its decrypted thumbnail is
   * forgotten on lock, it is never in the IndexedDB thumbs table (securing
   * deletes the row), and a failed download does not fall back to the
   * regular-photo thumbnail URL, which cannot serve a secure blob id.
   */
  secure?: boolean;
}

/** Loading state for a thumbnail. */
export type ThumbnailState = "loading" | "cached" | "error" | "placeholder";

/** Result of the thumbnail loading pipeline. */
export interface ThumbnailResult {
  /** Object URL or data URL to display */
  url: string | null;
  /** MIME type of the resolved thumbnail */
  mimeType: string;
  /**
   * Whether the resolved thumbnail is itself an animated GIF (sniffed from its
   * bytes, N3). `undefined` while unknown — still loading. `false` once nothing
   * animated is coming (a still, a placeholder, an error), which is what lets a
   * GIF tile decide to fetch the full file.
   */
  animated?: boolean;
  /** Current loading state */
  state: ThumbnailState;
  /** Retry loading (e.g. after a transient error) */
  retry: () => void;
}

/** Media badge shown on a tile corner. */
export type MediaBadge = "video" | "gif" | "audio" | null;

/** Props for the unified ThumbnailTile component. */
export interface ThumbnailTileProps {
  /** Thumbnail resolution data */
  source: ThumbnailSource;
  /** Media type — drives badge and GIF autoplay */
  mediaType: "photo" | "gif" | "video" | "audio";
  /** Original filename (for alt text and audio overlay) */
  filename: string;
  /** Crop/edit metadata JSON string */
  cropData?: string | null;
  /** Stored pixel dimensions of the ORIGINAL (uncropped) image. Needed so the
   *  crop transform can be computed against the tile's clamped aspect ratio. */
  width?: number | null;
  height?: number | null;
  /** Video/audio duration in seconds */
  duration?: number;
  /** Photo subtype: "burst", "motion", "panorama", "equirectangular", "hdr" */
  photoSubtype?: string;
  /** Number of photos in a burst stack (only set on the representative frame) */
  burstCount?: number;
  /** Tile click handler */
  onClick: () => void;
  /** Long-press handler (selection mode) */
  onLongPress?: () => void;
  /** Whether the gallery is in selection mode */
  selectionMode?: boolean;
  /** Whether this tile is selected */
  isSelected?: boolean;
  /** Optional dimension self-heal callback */
  onDimensionMismatch?: (correctedWidth: number, correctedHeight: number) => void;
}
