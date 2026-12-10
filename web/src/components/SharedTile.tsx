/**
 * SharedTile — one tile of a shared album's grid (Q12b). The photo may be
 * another user's, so it has no IDB row: the thumbnail comes straight from the
 * server (`/api/photos/{ref}/thumb?token=`). Crop/rotation use the same style
 * primitives as the main grid's ThumbnailTile, and JustifiedGrid sizes the
 * tile to the crop-effective aspect, so a photo is framed the same for owner
 * and members.
 */
import { useState } from "react";
import type { SharedAlbumPhoto } from "../types/sharing";
import { getCropFillStyle, getThumbnailStyle } from "../utils/thumbnailCss";
import { formatDuration } from "../utils/gallery";

interface Props {
  photo: SharedAlbumPhoto;
  thumbUrl: string;
  onOpen: () => void;
  /** Only passed when the caller may remove it (`can_remove`). */
  onRemove?: () => void;
}

export default function SharedTile({ photo, thumbUrl, onOpen, onRemove }: Props) {
  const [failed, setFailed] = useState(false);
  const style =
    getCropFillStyle(photo.crop_metadata) ??
    getThumbnailStyle(photo.crop_metadata, photo.width, photo.height);
  const usesFill = style.position === "absolute";

  return (
    <div className="relative w-full h-full bg-surface-raised overflow-hidden cursor-pointer hover:opacity-90 transition-opacity group">
      <button
        type="button"
        onClick={onOpen}
        className="absolute inset-0 w-full h-full"
        aria-label={`Open ${photo.filename}`}
      >
        {failed ? (
          <span className="w-full h-full flex items-center justify-center text-fg-muted text-xs">
            Unavailable
          </span>
        ) : (
          <img
            src={thumbUrl}
            alt={photo.filename}
            loading="lazy"
            className={usesFill ? "" : "w-full h-full object-cover"}
            style={style}
            onError={() => {
              console.warn(`[SharedTile] thumbnail failed for ${photo.photo_ref}`);
              setFailed(true);
            }}
          />
        )}
      </button>
      {photo.media_type === "video" && photo.duration_secs != null && (
        <span className="pointer-events-none absolute bottom-1 right-1 px-1.5 py-0.5 rounded bg-black/60 text-white text-[11px] tabular-nums">
          {formatDuration(photo.duration_secs)}
        </span>
      )}
      {photo.media_type === "gif" && (
        <span className="pointer-events-none absolute bottom-1 right-1 px-1.5 py-0.5 rounded bg-black/60 text-white text-[11px] font-semibold">
          GIF
        </span>
      )}
      {onRemove && (
        <button
          type="button"
          onClick={onRemove}
          className="absolute top-1 right-1 hidden group-hover:block p-1 bg-black/60 text-white rounded"
          title="Remove from album"
          aria-label={`Remove ${photo.filename} from album`}
        >
          <svg className="w-3.5 h-3.5" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
            <path strokeLinecap="round" strokeLinejoin="round" d="M6 18L18 6M6 6l12 12" />
          </svg>
        </button>
      )}
    </div>
  );
}
