/**
 * AddToAlbumModal — modal that lists the user's local (encrypted) albums and
 * lets them pick one to add the currently-selected blob IDs to. Manifest writes
 * go through the shared `utils/albumManifest.ts`, as everywhere else.
 *
 * Shared albums (Q12b) are listed below them: those go to the server by photo
 * id (`gallery/sharedAdd.ts`), and the modal toasts the outcome itself.
 */
import { useEffect, useRef, useState } from "react";
import { db, type CachedAlbum } from "../db";
import { saveAlbumManifest } from "../utils/albumManifest";
import { randomUuid } from "../utils/uuid";
import { expandBurstSelection } from "../utils/burstExpand";
import { isAlbumMember } from "../gallery/albumMembership";
import { Modal } from "./ui";
import { api } from "../api/client";
import { SHARED_BATCH_MAX } from "../api/sharing";
import type { SharedAlbumInfo } from "../types/sharing";
import {
  resolveShareRefs,
  sendInChunks,
  sharedAddMessage,
} from "../gallery/sharedAdd";
import { toast } from "../store/toast";

interface AddToAlbumModalProps {
  blobIds: string[];
  onClose: () => void;
  onAdded: (album: CachedAlbum, addedCount: number) => void;
  /** After an add to a SHARED album (already toasted here). Default: onClose. */
  onSharedAdded?: () => void;
}

export default function AddToAlbumModal({ blobIds, onClose, onAdded, onSharedAdded }: AddToAlbumModalProps) {
  const [albums, setAlbums] = useState<CachedAlbum[] | null>(null);
  const [sharedAlbums, setSharedAlbums] = useState<SharedAlbumInfo[] | null>(null);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [error, setError] = useState("");
  const [creating, setCreating] = useState(false);
  const [newName, setNewName] = useState("");
  const [creatingBusy, setCreatingBusy] = useState(false);
  const newNameInputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    let cancelled = false;
    db.albums.toArray().then((list) => {
      if (!cancelled) setAlbums(list.sort((a, b) => a.name.localeCompare(b.name)));
    });
    return () => { cancelled = true; };
  }, []);

  useEffect(() => {
    let cancelled = false;
    api.sharing.listAlbums().then(
      (list) => {
        if (!cancelled) setSharedAlbums([...list].sort((a, b) => a.name.localeCompare(b.name)));
      },
      (err: unknown) => {
        // Local albums still work; the shared section just stays empty.
        console.warn("[AddToAlbumModal] listing shared albums failed", err);
        if (!cancelled) setSharedAlbums([]);
      },
    );
    return () => { cancelled = true; };
  }, []);

  useEffect(() => {
    if (creating) newNameInputRef.current?.focus();
  }, [creating]);

  async function pickShared(album: SharedAlbumInfo) {
    if (busyId) return;
    setBusyId(album.id);
    setError("");
    try {
      // Whole burst stacks, like a manifest album.
      const expanded = await expandBurstSelection(blobIds);
      const rows = await db.photos.bulkGet(expanded);
      const { refs, unshareable } = resolveShareRefs(expanded, rows);
      const totals = await sendInChunks(refs, unshareable, SHARED_BATCH_MAX, (chunk) =>
        api.sharing.addPhotos(album.id, chunk),
      );
      const msg = sharedAddMessage(totals, album.name);
      console.info(`[AddToAlbumModal] shared add to ${album.id}`, { selected: blobIds.length, ...totals });
      if (msg.tone === "error") {
        setError(msg.text);
        return;
      }
      if (msg.tone === "success") toast.success(msg.text);
      else toast.info(msg.text);
      (onSharedAdded ?? onClose)();
    } catch (err: unknown) {
      console.error(`[AddToAlbumModal] shared add to ${album.id} failed`, err);
      // A SharedAddError's message already says how many landed first.
      setError(err instanceof Error ? err.message : "Failed to add to shared album");
    } finally {
      setBusyId(null);
    }
  }

  async function pickAlbum(album: CachedAlbum) {
    if (busyId) return;
    setBusyId(album.albumId);
    setError("");
    try {
      // Expand any collapsed burst representative to its full set of frames so
      // the whole stack lands in the album, not just the cover frame.
      const expanded = await expandBurstSelection(blobIds);
      // Skip photos already listed under another of their ids (the clients
      // name members differently, O9) — else one photo is listed twice.
      const members = new Set(album.photoBlobIds);
      const rows = await db.photos.bulkGet(expanded);
      const fresh = expanded.filter((id, i) => {
        const row = rows[i];
        return row ? !isAlbumMember(members, row) : !members.has(id);
      });
      const merged = [...new Set([...album.photoBlobIds, ...fresh])];
      const addedCount = merged.length - album.photoBlobIds.length;
      const cover = album.coverPhotoBlobId || merged[0] || undefined;
      const updated: CachedAlbum = {
        ...album,
        photoBlobIds: merged,
        coverPhotoBlobId: cover,
      };

      const stored = await saveAlbumManifest(updated);
      onAdded(stored, addedCount);
    } catch (err: unknown) {
      setError(err instanceof Error ? err.message : "Failed to add to album");
    } finally {
      setBusyId(null);
    }
  }

  async function createAndAdd(e: React.FormEvent) {
    e.preventDefault();
    const name = newName.trim();
    if (!name || creatingBusy || busyId) return;
    setCreatingBusy(true);
    setError("");
    try {
      const albumId = randomUuid();
      const createdAt = Date.now();
      // Expand collapsed burst representatives so the whole stack is added.
      const photoBlobIds = [...new Set(await expandBurstSelection(blobIds))];
      const coverPhotoBlobId = photoBlobIds[0] || undefined;

      // No previous manifest to replace, so this is a plain upload + persist.
      const stored = await saveAlbumManifest({
        albumId,
        manifestBlobId: "",
        name,
        createdAt,
        coverPhotoBlobId,
        photoBlobIds,
      });
      onAdded(stored, photoBlobIds.length);
    } catch (err: unknown) {
      console.error("[AddToAlbumModal] create-and-add failed", err);
      setError(err instanceof Error ? err.message : "Failed to create album");
    } finally {
      setCreatingBusy(false);
    }
  }

  return (
    <Modal
      onClose={onClose}
      size="md"
      zClassName="z-[60]"
      panelClassName="max-h-[80vh] flex flex-col"
      title={`Add ${blobIds.length} ${blobIds.length === 1 ? "item" : "items"} to album`}
    >
        {/* Create-new-album affordance — sticky at the top of the picker */}
        <div className="border-b border-edge">
          {creating ? (
            <form onSubmit={createAndAdd} className="flex items-center gap-2 px-4 py-3">
              <input
                ref={newNameInputRef}
                type="text"
                value={newName}
                onChange={(e) => setNewName(e.target.value)}
                placeholder="New album name"
                disabled={creatingBusy}
                className="input flex-1 min-w-0 py-1.5 disabled:opacity-50"
              />
              <button
                type="submit"
                disabled={!newName.trim() || creatingBusy}
                className="btn btn-primary btn-md shrink-0"
              >
                {creatingBusy ? "Creating…" : "Create & add"}
              </button>
              <button
                type="button"
                onClick={() => { setCreating(false); setNewName(""); }}
                disabled={creatingBusy}
                className="btn btn-ghost btn-md shrink-0"
              >
                Cancel
              </button>
            </form>
          ) : (
            <button
              onClick={() => setCreating(true)}
              disabled={busyId !== null}
              className="w-full flex items-center gap-2 px-4 py-3 text-left text-sm font-medium text-accent-600 dark:text-accent-400 hover:bg-surface-sunken dark:hover:bg-white/10 transition-colors disabled:opacity-50"
            >
              <svg className="w-5 h-5" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
                <path strokeLinecap="round" strokeLinejoin="round" d="M12 4v16m8-8H4" />
              </svg>
              New album
            </button>
          )}
        </div>

        <div className="flex-1 overflow-y-auto">
          {albums === null && (
            <p className="text-center text-sm text-fg-muted py-8">Loading albums…</p>
          )}
          {albums?.length === 0 && (sharedAlbums?.length ?? 0) === 0 && (
            <p className="text-center text-sm text-fg-muted py-8">
              No albums yet. Use “New album” above to create one.
            </p>
          )}
          {albums && albums.length > 0 && (
            <ul className="divide-y divide-edge">
              {albums.map((a) => (
                <li key={a.albumId}>
                  <button
                    onClick={() => pickAlbum(a)}
                    disabled={busyId !== null}
                    className="w-full text-left px-4 py-3 hover:bg-surface-sunken dark:hover:bg-white/10 transition-colors flex items-center justify-between disabled:opacity-50"
                  >
                    <span className="text-sm font-medium text-fg">{a.name}</span>
                    <span className="text-xs text-fg-muted">
                      {busyId === a.albumId ? "Adding…" : `${a.photoBlobIds.length} items`}
                    </span>
                  </button>
                </li>
              ))}
            </ul>
          )}
          {sharedAlbums && sharedAlbums.length > 0 && (
            <>
              <h3 className="px-4 pt-4 pb-1 text-xs font-semibold uppercase tracking-wide text-fg-muted">
                Shared albums
              </h3>
              <ul className="divide-y divide-edge">
                {sharedAlbums.map((sa) => (
                  <li key={sa.id}>
                    <button
                      onClick={() => pickShared(sa)}
                      disabled={busyId !== null}
                      className="w-full text-left px-4 py-3 hover:bg-surface-sunken dark:hover:bg-white/10 transition-colors flex items-center justify-between gap-3 disabled:opacity-50"
                    >
                      <span className="min-w-0">
                        <span className="block text-sm font-medium text-fg truncate">{sa.name}</span>
                        {!sa.is_owner && (
                          <span className="block text-xs text-fg-muted truncate">by {sa.owner_username}</span>
                        )}
                      </span>
                      <span className="text-xs text-fg-muted shrink-0">
                        {busyId === sa.id ? "Adding…" : `${sa.photo_count} items`}
                      </span>
                    </button>
                  </li>
                ))}
              </ul>
            </>
          )}
        </div>

        {error && (
          <p className="px-4 py-2 text-sm text-red-600 dark:text-red-400 border-t border-edge">
            {error}
          </p>
        )}
    </Modal>
  );
}
