/**
 * Save Copy → the original's albums (O9; owner 12-07: "a copy joins every
 * album holding the original", the rule the Secure Gallery already follows).
 *
 * Regular albums are end-to-end-encrypted manifests only a client can write,
 * so the server's duplicate endpoint cannot file the copy itself; this runs
 * right after it returns. One manifest upload per album, through
 * `saveAlbumManifest` (upload-new-then-delete-old: a failure leaves that album
 * exactly as it was). A failed album is logged and reported, never retried
 * silently, and never undoes the copy.
 */
import { db, type CachedAlbum } from "../db";
import { saveAlbumManifest } from "../utils/albumManifest";
import { isAlbumMember, type AlbumKeySource } from "./albumMembership";

export interface CopyAlbumsResult {
  /** Names of the albums the copy was added to. */
  added: string[];
  /** Names of the albums whose manifest upload failed. */
  failed: string[];
}

export async function addCopyToOriginalsAlbums(
  original: AlbumKeySource,
  copyId: string,
  save: (album: CachedAlbum) => Promise<CachedAlbum> = saveAlbumManifest,
): Promise<CopyAlbumsResult> {
  if (!copyId) throw new Error("addCopyToOriginalsAlbums: empty copy id");

  const albums = (await db.albums.toArray())
    .filter((a) => {
      const members = new Set(a.photoBlobIds);
      return isAlbumMember(members, original) && !members.has(copyId);
    })
    .sort((a, b) => a.name.localeCompare(b.name));

  const result: CopyAlbumsResult = { added: [], failed: [] };
  for (const album of albums) {
    try {
      await save({ ...album, photoBlobIds: [...album.photoBlobIds, copyId] });
      result.added.push(album.name);
    } catch (err) {
      console.error(`[EDIT:saveCopy] Could not add the copy to album "${album.name}"`, err); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
      result.failed.push(album.name);
    }
  }
  if (albums.length > 0) {
    console.log("[EDIT:saveCopy] Copy filed into the original's albums", {
      copyId, added: result.added.length, failed: result.failed.length,
    });
  }
  return result;
}
