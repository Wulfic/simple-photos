/** Zustand store for the gallery thumbnail size preference (persists to localStorage). */
import { create } from "zustand";
import {
  parseThumbnailSize,
  thumbnailSizeSpec,
  THUMBNAIL_SIZE_STORAGE_KEY,
  type ThumbnailSize,
} from "./thumbnailSizes";

export type { ThumbnailSize } from "./thumbnailSizes";

interface ThumbnailSizeState {
  thumbnailSize: ThumbnailSize;
  setThumbnailSize: (size: ThumbnailSize) => void;
  /** Returns Tailwind grid classes (used as fallback for non-justified grids). */
  gridClasses: () => string;
  /** Target row height in pixels for the justified flex-row grid layout. */
  targetRowHeight: () => number;
}

/**
 * Zustand store for the thumbnail size, persisted to localStorage. The sizes
 * themselves (Small / Normal / Large / Huge) live in `thumbnailSizes.ts`.
 */
function loadThumbnailSize(): ThumbnailSize {
  const raw = localStorage.getItem(THUMBNAIL_SIZE_STORAGE_KEY);
  const size = parseThumbnailSize(raw);
  if (raw !== null && raw !== size) {
    console.warn(`thumbnailSize: unknown stored value "${raw}", using "${size}"`);
  }
  return size;
}

export const useThumbnailSizeStore = create<ThumbnailSizeState>((set, get) => ({
  thumbnailSize: loadThumbnailSize(),

  /** Set the thumbnail size explicitly, persisting to localStorage. */
  setThumbnailSize: (size: ThumbnailSize) => {
    localStorage.setItem(THUMBNAIL_SIZE_STORAGE_KEY, size);
    set({ thumbnailSize: size });
  },

  gridClasses: () => thumbnailSizeSpec(get().thumbnailSize).gridClasses,

  targetRowHeight: () => thumbnailSizeSpec(get().thumbnailSize).rowHeight,
}));
