/**
 * SecureAlbumCover — decrypted cover thumbnail for a secure album card.
 *
 * The cover ids come with the album list (`GET /galleries/secure`, N3a). This
 * used to fetch the album's ENTIRE item list just to read its first row — 6 MB
 * for the live main album, for every card, on every open of the secure section.
 * Falls back to the lock glyph for an empty album or a failed load.
 */
import { useMemo } from "react";
import { useThumbnailLoader } from "../hooks/useThumbnailLoader";
import type { ThumbnailSource } from "../types";

export default function SecureAlbumCover({
  coverBlobId,
  coverThumbBlobId,
}: {
  coverBlobId: string | null | undefined;
  coverThumbBlobId: string | null | undefined;
}) {
  if (!coverBlobId) return <span className="text-xl">🔒</span>;
  return <SecureCoverImg blobId={coverBlobId} thumbBlobId={coverThumbBlobId ?? undefined} />;
}

/** A secure item's decrypted thumbnail, or the lock glyph. Shared with the smart-album covers. */
export function SecureCoverImg({ blobId, thumbBlobId }: { blobId: string; thumbBlobId?: string }) {
  const source = useMemo<ThumbnailSource>(
    () => ({ blobId, encryptedThumbBlobId: thumbBlobId, secure: true }),
    [blobId, thumbBlobId],
  );
  const thumb = useThumbnailLoader(source, true);
  if (!thumb.url) return <span className="text-xl">🔒</span>;
  return <img src={thumb.url} alt="Album cover" className="w-full h-full object-cover" />;
}
