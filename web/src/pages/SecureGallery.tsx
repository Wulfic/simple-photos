/**
 * Password-protected secure gallery page.
 *
 * Unlocked with the account password. Every secured photo lives in the
 * Secure Gallery (L1, TODO §4f): photos are IMPORTED there from the regular
 * gallery, and custom secure albums are subsets of it. Removing from an album
 * or deleting an album keeps photos secure; only "Move out of Secure" from the
 * Secure Gallery (or a smart view of it) returns them to the main gallery.
 */
import { useState, useCallback, useEffect, useRef } from "react";
import { useLocation, useSearchParams } from "react-router-dom";
import { useAppNavigate } from "../hooks/useAppNavigate";
import { useScrollMemory } from "../hooks/useScrollMemory";
import { usePhotoSelection } from "../hooks/usePhotoSelection";
import { api } from "../api/client";
import { db } from "../db";
import AppHeader from "../components/AppHeader";
import AppIcon from "../components/AppIcon";
import JustifiedGrid from "../components/gallery/JustifiedGrid";
import { getErrorMessage } from "../utils/formatters";
import { getEffectiveAspectRatio } from "../utils/thumbnailCss";
import {
  expandSecureSelection,
  collapseBurstStacks,
  planSecureAddsToTarget,
  secureMoveTargets,
} from "../gallery/secureMovePicker";
import { addableToAlbum, secureViewKind, splitSecureGalleries } from "../gallery/secureLibrary";
import { isConflict } from "../api/core";
import { useIsBackupServer } from "../hooks/useIsBackupServer";
import { useAuthStore } from "../store/auth";
import {
  setGalleryToken as persistGalleryToken,
  getGalleryToken,
  clearGalleryToken,
  hasFreshGalleryToken,
  isGalleryTokenRejection,
} from "../utils/galleryToken";
import { useSecureAdd } from "../store/secureAdd";
import {
  SecureGalleryItem,
  SecureAlbumCover,
  SecureSmartAlbumCover,
} from "../gallery";
import {
  computeSecureSmartAlbums,
  filterSecureSmartAlbum,
  isSecureSmartAlbum,
  type SecureSmartAlbum,
} from "../gallery/secureSmartAlbums";
import type { SecureGalleryItem as SecureItem } from "../api/galleries";
import { useAlbumSort } from "../hooks/useAlbumSort";
import AlbumSortControl from "../components/AlbumSortControl";
import { sortSecureItems } from "../gallery/secureSort";
import { GallerySkeleton, AlbumGridSkeleton } from "../components/skeletons";
import { ConfirmDialog } from "../components/ui";
import { secureAlbumDeletePrompt } from "../gallery/albumRemoval";
import {
  planSecureRemoval,
  executeSecureRemoval,
  secureRemovalOutcome,
  readSecureFlash,
  type SecureRemovalPlan,
} from "../gallery/secureRemoval";

interface Gallery {
  id: string;
  name: string;
  created_at: string;
  item_count: number;
  /** `library` = the Secure Gallery (L1); `album` (or absent, older server) = a custom album. */
  kind?: string | null;
  /** The album's first feed item (N3a); null for an empty album. */
  cover_blob_id?: string | null;
  cover_thumb_blob_id?: string | null;
}

// Item shape from the secure-gallery API (per-album and aggregate). `gallery_id`
// is always present; `gallery_name` only on the aggregate feed.
type GalleryItem = SecureItem;

/** Synthesize a Gallery card from a computed secure smart album. */
function smartToGallery(sa: SecureSmartAlbum): Gallery {
  return { id: sa.id, name: sa.label, created_at: "", item_count: sa.count };
}

/**
 * Secure Albums page.
 *
 * Flow: password gate → album list → album detail with items.
 * Uses the user's account password (not a per-album password).
 */
export default function SecureGallery() {
  const navigate = useAppNavigate();
  const [searchParams] = useSearchParams();
  const isBackupServer = useIsBackupServer();
  const startSecureAdd = useSecureAdd((s) => s.start);

  // Auth gate state. Restore from the session unlock token so returning from
  // the photo viewer (which remounts this page) lands back IN the secure album
  // instead of the password gate — and, combined with the ?album auto-select
  // effect below, restores the exact album you were viewing (#6: closing a
  // secure photo dumped you out of the secure gallery).
  //
  // CRITICAL: gate on token *freshness*, not mere presence. The token lives in
  // sessionStorage (whole tab lifetime) but the server only honours it for one
  // hour. Keying `authenticated` off `!!token` meant an expired token skipped
  // the password gate yet every secure request 401'd → "no password prompt AND
  // nothing loads". `hasFreshGalleryToken()` re-prompts once the token is stale.
  const persistedFresh = hasFreshGalleryToken();
  const persistedToken = persistedFresh ? (getGalleryToken() ?? "") : "";
  const [authenticated, setAuthenticated] = useState(persistedFresh);
  const [galleryToken, setGalleryToken] = useState(persistedToken);
  const [password, setPassword] = useState("");
  const [authError, setAuthError] = useState("");
  const [authLoading, setAuthLoading] = useState(false);

  // Gallery list state
  const [galleries, setGalleries] = useState<Gallery[]>([]);
  const [galleriesLoading, setGalleriesLoading] = useState(false);
  // The item feed waits for the first list: it reads the Secure Gallery's id.
  const [galleriesLoaded, setGalleriesLoaded] = useState(false);
  const { library, albums } = splitSecureGalleries(galleries);
  const libraryId = library?.id;
  const [selectedGallery, setSelectedGallery] = useState<Gallery | null>(null);
  // Date / Name sort (N9) — the regular albums' control, remembered per secure album.
  const { sort, displaySort, selectField } = useAlbumSort(
    selectedGallery ? `secure:${selectedGallery.id}` : undefined,
  );

  // Gallery items state
  const [items, setItems] = useState<GalleryItem[]>([]);
  const [itemsLoading, setItemsLoading] = useState(false);

  // Every secured photo, once: the Secure Gallery's own feed (L1), or the
  // aggregate feed on an older server. Drives the smart albums (Photos / GIFs /
  // Videos / Audio) and the albums' "Add from Secure Gallery" picker. Refreshed
  // on every mutation.
  const [allItems, setAllItems] = useState<GalleryItem[]>([]);
  const [allItemsLoading, setAllItemsLoading] = useState(false);

  // Visible secure smart albums (non-empty types only), recomputed as the feed
  // changes. Cheap pure derivation — no memo needed. Declared here so the
  // ?album restore effect (below) can reference it.
  const smartAlbums = computeSecureSmartAlbums(allItems);

  // Preserve scroll position per secure album when opening a photo and
  // returning. Keyed by the selected gallery so each album restores its own.
  useScrollMemory(`secure-gallery:${selectedGallery?.id ?? ""}`, items.length > 0);

  // Create album state
  const [showCreate, setShowCreate] = useState(false);
  const [newName, setNewName] = useState("");
  const [creating, setCreating] = useState(false);

  // An album's picker (L1): ADD photos to the open album FROM the Secure
  // Gallery. (Before L1 this moved items in from the other albums.)
  const [showMovePicker, setShowMovePicker] = useState(false);
  const [moveSelected, setMoveSelected] = useState<Set<string>>(new Set());
  const [moving, setMoving] = useState(false);

  // Push direction (#43): select items in the OPEN album and ADD them to another
  // secure album (Z1) — they stay here too. This was a move until Z1, which is
  // the bug Z1 was filed for: a "+"-shaped control that silently un-filed the
  // photo from the album you were looking at.
  // Reuses the shared multi-select hook so behaviour matches every other grid.
  const pushSelect = usePhotoSelection();
  const [showMoveTarget, setShowMoveTarget] = useState(false);
  const [movingPush, setMovingPush] = useState(false);

  // Error / success
  const [error, setError] = useState("");
  const [success, setSuccess] = useState("");

  // Pending removal — one tile or a whole selection (Z1d, S2/S3). Held as state
  // rather than run inline behind `confirm()`, because the question is
  // conditional: what removal does depends on how many OTHER secure albums hold
  // each photo, and one of the three answers is "we don't know, so don't ask".
  // The plan comes from `gallery/secureRemoval`, shared with the viewer (F4).
  const [pendingRemoval, setPendingRemoval] = useState<SecureRemovalPlan<GalleryItem> | null>(null);
  const [removing, setRemoving] = useState(false);

  // Pending album deletion — the other prompt on this page that used to be a
  // `window.confirm`.
  const [pendingDelete, setPendingDelete] = useState<Gallery | null>(null);
  const [deletingAlbum, setDeletingAlbum] = useState(false);

  // A removal confirmed in the secure viewer closes it and lands here (F4,
  // Android parity); its toast arrives as route state. Consume it with a
  // `replace` so a reload or Back/Forward does not replay a stale toast — the
  // second run sees `state: null` and returns, so this cannot loop.
  const location = useLocation();
  useEffect(() => {
    const flash = readSecureFlash(location.state);
    if (!flash) return;
    setSuccess(flash.success);
    setError(flash.error);
    navigate(`${location.pathname}${location.search}`, { replace: true, state: null });
  }, [location.state, location.pathname, location.search, navigate]);

  // A ref so the URL-sync effect can read the current gallery without being
  // in its dependency array (avoids infinite-loop risk).
  const selectedGalleryRef = useRef(selectedGallery);
  useEffect(() => { selectedGalleryRef.current = selectedGallery; }, [selectedGallery]);

  // Drop a stale token from sessionStorage on mount so the central API client
  // (api/core.ts) stops attaching a dead X-Gallery-Token to every request.
  // Runs once; fresh tokens are left untouched so #6 (return-from-viewer)
  // still works.
  useEffect(() => {
    if (!hasFreshGalleryToken()) clearGalleryToken();
  }, []);

  // Return to the password gate when the unlock token is no longer accepted
  // (expired past its 1-hour TTL, or invalidated by a server restart that
  // rotated the JWT secret). Without this the user is stranded: "unlocked" per
  // the UI but unable to load anything and with no way to re-enter the password.
  const lock = useCallback((message?: string) => {
    clearGalleryToken();
    setGalleryToken("");
    setAuthenticated(false);
    setSelectedGallery(null);
    setItems([]);
    setAuthError(message ?? "");
  }, []);

  // When the browser Back button removes the ?album param, return to the
  // album list without navigating away from the page entirely.
  useEffect(() => {
    if (!searchParams.get("album") && selectedGalleryRef.current !== null) {
      setSelectedGallery(null);
      setItems([]);
    }
  }, [searchParams]); // eslint-disable-line react-hooks/exhaustive-deps

  // Re-select the album named in ?album=… once galleries are loaded. This
  // restores the album detail view when returning from the photo viewer (the
  // page remounted with selectedGallery=null but the URL still points at the
  // album).
  useEffect(() => {
    const albumId = searchParams.get("album");
    if (!authenticated || !albumId || selectedGallery) return;
    // Smart album: synthesize the selection from the aggregate feed once loaded.
    // Fixes return-from-viewer landing back INSIDE a smart album.
    if (isSecureSmartAlbum(albumId)) {
      const sa = smartAlbums.find((s) => s.id === albumId);
      if (sa) setSelectedGallery(smartToGallery(sa));
      return;
    }
    if (galleries.length > 0) {
      const g = galleries.find((x) => x.id === albumId);
      if (g) setSelectedGallery(g);
    }
  }, [authenticated, searchParams, galleries, selectedGallery, smartAlbums]);

  // Load galleries after auth
  const loadGalleries = useCallback(async () => {
    setGalleriesLoading(true);
    try {
      const res = await api.secureGalleries.list();
      setGalleries(res.galleries);
    } catch (err: unknown) {
      console.error("[SecureGallery] Failed to load albums", err);
      setError("Failed to load albums.");
    } finally {
      setGalleriesLoading(false);
      setGalleriesLoaded(true);
    }
  }, []);

  useEffect(() => {
    if (authenticated) loadGalleries();
  }, [authenticated, loadGalleries]);

  // Load the aggregate item feed for the secure smart albums. Token-gated like
  // per-album items — a rejected token means the session lapsed → back to gate.
  const loadAllItems = useCallback(async () => {
    if (!galleryToken) return;
    setAllItemsLoading(true);
    try {
      const res = libraryId
        ? await api.secureGalleries.listItems(libraryId, galleryToken)
        : await api.secureGalleries.listAllItems(galleryToken);
      setAllItems(res.items);
    } catch (err: unknown) {
      if (isGalleryTokenRejection(err)) {
        lock("Your secure session expired. Enter your password to continue.");
      } else {
        console.error("[SecureGallery] Failed to load aggregate items", err);
        setError("Failed to load secure albums.");
      }
    } finally {
      setAllItemsLoading(false);
    }
  }, [galleryToken, lock, libraryId]);

  useEffect(() => {
    if (authenticated && galleriesLoaded) loadAllItems();
  }, [authenticated, galleriesLoaded, loadAllItems]);

  // Load items for selected gallery
  const loadItems = useCallback(
    async (galleryId: string) => {
      setItemsLoading(true);
      try {
        const res = await api.secureGalleries.listItems(galleryId, galleryToken);
        setItems(res.items);
      } catch (err: unknown) {
        // A rejected token means the session lapsed — send the user back to the
        // gate to re-unlock instead of stranding them on a permanently empty
        // album with a generic error.
        if (isGalleryTokenRejection(err)) {
          lock("Your secure session expired. Enter your password to continue.");
        } else {
          setError("Failed to load album items.");
        }
      } finally {
        setItemsLoading(false);
      }
    },
    [galleryToken, lock]
  );

  // Real album → fetch its items with the gallery token. Smart album → derive
  // items from the already-loaded aggregate feed (no per-gallery request).
  useEffect(() => {
    if (selectedGallery && !isSecureSmartAlbum(selectedGallery.id)) {
      loadItems(selectedGallery.id);
    }
  }, [selectedGallery, loadItems]);

  useEffect(() => {
    if (selectedGallery && isSecureSmartAlbum(selectedGallery.id)) {
      setItems(filterSecureSmartAlbum(allItems, selectedGallery.id));
    }
  }, [selectedGallery, allItems]);

  // Reset the push selection whenever the open album changes (or we return to
  // the list) so a selection never carries across albums or lingers on Back.
  useEffect(() => {
    pushSelect.clear();
    setShowMoveTarget(false);
  }, [selectedGallery?.id]); // eslint-disable-line react-hooks/exhaustive-deps

  // Handle password auth
  async function handleUnlock(e: React.FormEvent) {
    e.preventDefault();
    setAuthError("");
    setAuthLoading(true);
    try {
      const res = await api.secureGalleries.unlock(password);
      setGalleryToken(res.gallery_token);
      // Persist to sessionStorage so media requests (thumbnails in this grid,
      // and the full Viewer opened on a separate route) can present the token
      // to the server's secure-album gate.
      persistGalleryToken(res.gallery_token);
      setAuthenticated(true);
      setPassword("");
    } catch (err: unknown) {
      setAuthError(getErrorMessage(err, "Invalid password"));
    } finally {
      setAuthLoading(false);
    }
  }

  // Create new gallery
  async function handleCreate(e: React.FormEvent) {
    e.preventDefault();
    if (!newName.trim()) return;
    setCreating(true);
    setError("");
    try {
      await api.secureGalleries.create(newName.trim());
      setSuccess(`Album "${newName.trim()}" created.`);
      setNewName("");
      setShowCreate(false);
      await loadGalleries();
      await loadAllItems();
    } catch (err: unknown) {
      setError(getErrorMessage(err));
    } finally {
      setCreating(false);
    }
  }

  // Delete album — offered inside the album (no per-tile trash icon, owner
  // 2026-12-01). Its photos stay in the Secure Gallery (L1); still `danger`
  // because the album itself is gone.
  async function confirmDeleteAlbum() {
    const gallery = pendingDelete;
    if (!gallery || deletingAlbum) return;
    setDeletingAlbum(true);
    try {
      await api.secureGalleries.delete(gallery.id);
      setSuccess(`Album "${gallery.name}" deleted. Its photos are still in your Secure Gallery.`);
      if (selectedGallery?.id === gallery.id) {
        setSelectedGallery(null);
        setItems([]);
        navigate("/secure-gallery", { replace: true });
      }
      await loadGalleries();
      await loadAllItems();
    } catch (err: unknown) {
      setError(getErrorMessage(err));
    } finally {
      setDeletingAlbum(false);
      setPendingDelete(null);
    }
  }

  // Ask about removing tiles from the current secure album — one tile from its
  // trash button, or a whole selection from the selection bar.
  //
  // Since Z1 a photo may live in several secure albums, so removal has two
  // genuinely different outcomes — the photo returns to the regular gallery, or
  // it stays hidden because another secure album still holds it — and the user
  // is entitled to know which one they are agreeing to BEFORE agreeing.
  //
  // A burst tile stands in for every frame, so the tiles are expanded FIRST and
  // the prompt describes that expanded set (S2): removing only the tapped cover
  // stranded the other frames in the album while the cover alone came back.
  // The whole plan lives in `gallery/secureRemoval`, shared with the viewer.
  function requestRemoval(tiles: GalleryItem[]) {
    if (!selectedGallery) return;
    const plan = planSecureRemoval(items, tiles, {
      id: selectedGallery.id,
      // A smart view's name ("Videos") is never the owning album's; the planner
      // ignores it there and names the owning album instead.
      name: selectedGallery.name,
      // With a Secure Gallery: album = un-file, library/smart = move out (L1).
      libraryId,
    });
    if (plan) setPendingRemoval(plan);
  }

  // Perform the removal the dialog just described.
  // The server drops each membership row. Whether the original photo becomes
  // visible again in the regular gallery depends on whether this was its LAST
  // secure membership — `/galleries/secure/blob-ids` stops reporting the id only
  // once none remain.
  async function confirmRemoval() {
    if (!pendingRemoval || removing || !selectedGallery) return;
    setRemoving(true);
    const result = await executeSecureRemoval(pendingRemoval, {
      removeItem: (galleryId, itemId) => api.secureGalleries.removeItem(galleryId, itemId),
      dropCacheRow: (blobId) => db.photos.delete(blobId),
    });
    // The toast reports what actually happened, from the prompt's own counts —
    // an unconditional "returned to your gallery" was false whenever another
    // secure album still held the photo (Z1d).
    const outcome = secureRemovalOutcome(result);
    setSuccess(outcome.success);
    setError(outcome.error);
    setPendingRemoval(null);
    pushSelect.clear();
    setRemoving(false);
    // Smart items re-derive from the refreshed feed; real views re-fetch.
    await refreshAll();
  }

  // Recovery path for the `blocked` verdict: re-fetch the feeds, which is the
  // only thing that can turn "unknown membership" into a real answer. Without
  // this the refusal would be a dead end, and a dead end is how a fail-closed
  // guard gets deleted by the next person who hits it.
  async function refreshForRemoval() {
    if (!selectedGallery) return;
    setPendingRemoval(null);
    await refreshAll();
  }

  const viewKind = selectedGallery ? secureViewKind(selectedGallery.id, libraryId) : undefined;

  // The album picker's pool (L1): Secure Gallery photos this album lacks. Drawn
  // one tile per burst stack, badged with its frame count, like every other
  // secure grid (S5); the add expands a picked tile back to its whole stack.
  const addableItems = viewKind === "album" ? addableToAlbum(allItems, items) : [];
  const addableTiles = collapseBurstStacks(addableItems);
  const addableStackSizes = new Map<string, number>();
  for (const it of addableItems) {
    if (it.burst_id) {
      addableStackSizes.set(it.burst_id, (addableStackSizes.get(it.burst_id) ?? 0) + 1);
    }
  }

  // Albums the current selection can be added INTO: every custom album but the
  // open one. The Secure Gallery is never a target — everything is already in it.
  const moveTargets = selectedGallery ? secureMoveTargets(albums, selectedGallery.id) : [];

  function toggleMoveSelect(itemId: string) {
    setMoveSelected((prev) => {
      const next = new Set(prev);
      if (next.has(itemId)) next.delete(itemId);
      else next.add(itemId);
      return next;
    });
  }

  /**
   * Add `selectedIds` (tiles of `pool`) to album `targetGalleryId`. A burst tile
   * carries every frame (or a burst is split across albums); each add is
   * isolated so one failure never aborts the rest. 409 = already there, which
   * is the server answering authoritatively — a no-op, not a failure.
   */
  async function addItemsTo(
    targetGalleryId: string,
    pool: GalleryItem[],
    selectedIds: Iterable<string>,
  ): Promise<{ added: number; already: number; failed: number }> {
    const expanded = expandSecureSelection(pool, selectedIds);
    const adds = planSecureAddsToTarget(pool, expanded);
    let added = 0;
    let already = 0;
    let failed = 0;
    for (const ad of adds) {
      try {
        await api.secureGalleries.addItem(targetGalleryId, ad.blobId);
        added++;
      } catch (err) {
        if (isConflict(err)) {
          already++;
        } else {
          console.error("[SecureGallery] add to album failed", err); // nosemgrep: javascript.lang.security.audit.unsafe-formatstring.unsafe-formatstring
          failed++;
        }
      }
    }
    return { added, already, failed };
  }

  async function refreshAll() {
    await loadAllItems();
    await loadGalleries();
    if (selectedGallery && viewKind !== "smart") await loadItems(selectedGallery.id);
  }

  // The album picker's "Add here": Secure Gallery photos into the open album.
  async function handleAddFromLibrary() {
    if (!selectedGallery || moveSelected.size === 0 || moving) return;
    setMoving(true);
    setError("");
    setSuccess("");
    const { added, already, failed } = await addItemsTo(selectedGallery.id, addableItems, moveSelected);
    if (added > 0) setSuccess(`Added ${added} item${added !== 1 ? "s" : ""} to "${selectedGallery.name}".`);
    else if (already > 0 && failed === 0) setSuccess(`Those photos are already in "${selectedGallery.name}".`);
    if (failed > 0) setError(`${failed} item${failed !== 1 ? "s" : ""} couldn't be added.`);
    setMoveSelected(new Set());
    setShowMovePicker(false);
    setMoving(false);
    await refreshAll();
  }

  // Add the selection to another album (#43, an ADD since Z1): works from the
  // Secure Gallery, a smart view, or an album — the photos stay where they are.
  async function addSelectedTo(targetGalleryId: string) {
    if (!selectedGallery || pushSelect.selectedIds.size === 0 || movingPush) return;
    setMovingPush(true);
    setError("");
    setSuccess("");
    const targetName = galleries.find((g) => g.id === targetGalleryId)?.name ?? "the album";
    const { added, already, failed } = await addItemsTo(targetGalleryId, items, pushSelect.selectedIds);
    if (added > 0) setSuccess(`Added ${added} item${added !== 1 ? "s" : ""} to "${targetName}".`);
    else if (already > 0 && failed === 0) setSuccess(`Those photos are already in "${targetName}".`);
    if (failed > 0) setError(`${failed} item${failed !== 1 ? "s" : ""} couldn't be added.`);
    pushSelect.clear();
    setShowMoveTarget(false);
    setMovingPush(false);
    await refreshAll();
  }

  // Collapse burst stacks → one tile / viewer page per burst (the album still
  // physically holds every frame). Counts come from the full list for the badge.
  const secureBurstCounts = new Map<string, number>();
  for (const it of items) {
    if (it.burst_id) secureBurstCounts.set(it.burst_id, (secureBurstCounts.get(it.burst_id) ?? 0) + 1);
  }
  const seenBursts = new Set<string>();
  const collapsedItems = items.filter((it) => {
    if (!it.burst_id) return true;
    if (seenBursts.has(it.burst_id)) return false;
    seenBursts.add(it.burst_id);
    return true;
  });
  // Sorted AFTER the collapse, so a burst sorts by its representative frame
  // (#52's rule). The grid and the viewer's page order both read this.
  const displayItems = sortSecureItems(collapsedItems, sort);

  // ── Password Gate ───────────────────────────────────────────────────────────

  if (!authenticated) {
    return (
      <div className="min-h-screen bg-canvas">
        <AppHeader />
        <main className="max-w-md mx-auto p-4 mt-16">
          <div className="card shadow-card-hover p-8">
            <div className="text-center mb-6">
              <div className="w-16 h-16 mx-auto mb-4 bg-accent-100 dark:bg-accent-900/30 rounded-full flex items-center justify-center">
                <AppIcon name="locks" size="w-8 h-8" />
              </div>
              <h2 className="text-xl font-bold text-fg">
                Secure Albums
              </h2>
              <p className="text-sm text-fg-muted mt-2">
                Enter your account password to access your secure albums.
              </p>
            </div>

            <form onSubmit={handleUnlock} className="space-y-4">
              <div>
                <label className="block text-sm font-medium text-fg-muted mb-1">
                  Password
                </label>
                <input
                  type="password"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  className="input"
                  required
                  autoFocus
                  autoComplete="current-password"
                  placeholder="Enter your password"
                />
              </div>

              {authError && (
                <p className="text-sm text-red-600 dark:text-red-400 bg-red-50 dark:bg-red-900/30 rounded p-2">
                  {authError}
                </p>
              )}

              <button
                type="submit"
                disabled={authLoading || !password}
                className="btn btn-primary btn-md w-full"
              >
                {authLoading ? (
                  <span className="flex items-center justify-center gap-2">
                    <span className="w-4 h-4 border-2 border-white border-t-transparent rounded-full animate-spin" />
                    Verifying…
                  </span>
                ) : (
                  "Unlock"
                )}
              </button>
            </form>
          </div>
        </main>
      </div>
    );
  }

  // ── Album Detail View ────────────────────────────────────────────────────

  if (selectedGallery) {
    return (
      <div className="min-h-screen bg-canvas">
        <AppHeader />
        <main className="p-4">
          {/* Back + title + actions */}
          <div className="flex items-center justify-between mb-6">
            <div className="flex items-center gap-3">
              <button
                onClick={() => {
                  setSelectedGallery(null);
                  setItems([]);
                  // Replace the current history entry so the browser Back
                  // button returns to the album list, not an orphaned URL.
                  navigate("/secure-gallery", { replace: true });
                }}
                className="text-accent-600 hover:text-accent-700 text-sm font-medium flex items-center gap-1"
              >
                <AppIcon name="back-arrow" />
                Back
              </button>
              <h2 className="text-xl font-semibold dark:text-white flex items-center gap-2">
                <span>🔒</span> {selectedGallery.name}
              </h2>
              <span className="text-fg-muted text-sm">{displayItems.length} items</span>
              {displayItems.length > 1 && (
                <AlbumSortControl sort={displaySort} onSelectField={selectField} />
              )}
            </div>
            {!isBackupServer && !pushSelect.selectionMode && (
              <div className="flex gap-2">
                {items.length > 0 && (
                  <button
                    onClick={() => pushSelect.enterEmpty()}
                    className="btn btn-secondary btn-md inline-flex items-center"
                    title="Select photos to add to an album or remove"
                  >
                    Select
                  </button>
                )}
                {/* The Secure Gallery is where photos come IN from the regular
                    gallery (L1): browse your albums and pick, as before. */}
                {viewKind === "library" && (
                  <button
                    onClick={() => {
                      startSecureAdd(selectedGallery.id, selectedGallery.name);
                      navigate("/albums");
                    }}
                    className="btn btn-primary btn-md inline-flex items-center gap-1"
                    title="Bring photos from your regular gallery into Secure"
                  >
                    <svg className="w-4 h-4" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
                      <path strokeLinecap="round" strokeLinejoin="round" d="M12 4.5v15m7.5-7.5h-15" />
                    </svg>
                    Import
                  </button>
                )}
                {/* A custom album is filled FROM the Secure Gallery. */}
                {viewKind === "album" && (
                  <>
                    <button
                      onClick={() => { setShowMovePicker((v) => !v); setMoveSelected(new Set()); }}
                      className={`btn btn-md inline-flex items-center gap-1 ${showMovePicker ? "btn-secondary" : "btn-primary"}`}
                      title="Add photos from your Secure Gallery"
                    >
                      {showMovePicker ? "Done" : "+ Add photos"}
                    </button>
                    <button
                      onClick={() => setPendingDelete(selectedGallery)}
                      className="btn btn-secondary btn-md text-red-600 dark:text-red-400"
                      title="Delete this album — its photos stay in your Secure Gallery"
                    >
                      Delete album
                    </button>
                  </>
                )}
              </div>
            )}
          </div>

          {/* Selection bar: add to an album, or remove. Mirrors the main
              gallery's selection bar. */}
          {pushSelect.selectionMode && (
            <div className="flex items-center justify-between gap-3 mb-4 p-3 bg-accent-50 dark:bg-accent-900/30 rounded-lg">
              <div className="flex items-center gap-3">
                <button
                  onClick={() => pushSelect.clear()}
                  className="text-fg-muted hover:text-fg"
                  aria-label="Cancel selection"
                >
                  <svg className="w-5 h-5" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
                    <path strokeLinecap="round" strokeLinejoin="round" d="M6 18L18 6M6 6l12 12" />
                  </svg>
                </button>
                <span className="text-sm font-medium tabular-nums">
                  {pushSelect.selectedIds.size} selected
                </span>
                <button
                  onClick={() =>
                    pushSelect.selectedIds.size === displayItems.length
                      ? pushSelect.clear()
                      : pushSelect.setAll(displayItems.map((i) => i.id))
                  }
                  className="text-accent-600 dark:text-accent-400 text-sm hover:underline"
                >
                  {displayItems.length > 0 && pushSelect.selectedIds.size === displayItems.length
                    ? "Deselect All"
                    : "Select All"}
                </button>
              </div>
              <div className="flex items-center gap-2">
                {moveTargets.length > 0 && (
                  <button
                    onClick={() => setShowMoveTarget(true)}
                    disabled={pushSelect.selectedIds.size === 0 || movingPush}
                    className="btn btn-primary btn-md inline-flex items-center gap-1.5"
                    title="Add the selected photos to an album — they stay here too"
                  >
                    {`Add to album (${pushSelect.selectedIds.size})`}
                  </button>
                )}
                {/* Album: un-file (photos stay secure). Secure Gallery / smart
                    view: move out of Secure. The dialog states which (L1). */}
                <button
                  onClick={() =>
                    requestRemoval(displayItems.filter((i) => pushSelect.selectedIds.has(i.id)))
                  }
                  disabled={pushSelect.selectedIds.size === 0 || removing}
                  className="btn btn-secondary btn-md inline-flex items-center gap-1.5"
                  title={
                    viewKind === "album"
                      ? "Remove from this album — they stay in your Secure Gallery"
                      : "Move out of Secure — back to your regular gallery"
                  }
                >
                  {viewKind === "album"
                    ? `Remove from album (${pushSelect.selectedIds.size})`
                    : `Move out of Secure (${pushSelect.selectedIds.size})`}
                </button>
              </div>
            </div>
          )}

          {/* The album's "Add photos" picker: from the Secure Gallery (L1). */}
          {showMovePicker && !isBackupServer && viewKind === "album" && (
            <div className="card p-4 mb-6">
              <div className="flex items-center justify-between mb-3 gap-3">
                <h3 className="text-sm font-semibold text-fg-muted min-w-0 truncate">
                  Add from your Secure Gallery
                  <span className="tabular-nums"> ({moveSelected.size} selected)</span>
                </h3>
                <button
                  onClick={handleAddFromLibrary}
                  disabled={moveSelected.size === 0 || moving}
                  className="btn btn-primary btn-md shrink-0 whitespace-nowrap"
                >
                  {moving ? "Adding…" : `Add here (${moveSelected.size})`}
                </button>
              </div>
              {addableTiles.length === 0 && (
                <p className="text-sm text-fg-muted">
                  Everything in your Secure Gallery is already in this album. Import more
                  photos into the Secure Gallery first.
                </p>
              )}
              <div className="grid grid-cols-3 sm:grid-cols-4 md:grid-cols-6 lg:grid-cols-8 gap-2">
                {addableTiles.map((it) => {
                  const selected = moveSelected.has(it.id);
                  return (
                    // ONE toggle, on the tile. The wrapper used to toggle too,
                    // and the tile's click bubbles into it — select, then
                    // deselect, every click: nothing could ever be picked here.
                    <div
                      key={it.id}
                      className={`relative aspect-square rounded overflow-hidden cursor-pointer ${selected ? "ring-2 ring-accent-500" : ""}`}
                    >
                      <SecureGalleryItem
                        item={it}
                        burstCount={it.burst_id ? addableStackSizes.get(it.burst_id) : undefined}
                        onClick={() => toggleMoveSelect(it.id)}
                      />
                      {selected && (
                        <div className="absolute top-1 right-1 w-5 h-5 rounded-full bg-green-500 flex items-center justify-center z-10 pointer-events-none">
                          <svg className="w-3 h-3 text-white" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={3}>
                            <path strokeLinecap="round" strokeLinejoin="round" d="M5 13l4 4L19 7" />
                          </svg>
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>
            </div>
          )}

          {error && (
            <p className="text-red-600 dark:text-red-400 text-sm mb-4 p-3 bg-red-50 dark:bg-red-900/30 rounded">
              {error}
            </p>
          )}
          {success && (
            <p className="text-green-600 dark:text-green-400 text-sm mb-4 p-3 bg-green-50 dark:bg-green-900/30 rounded">
              {success}
            </p>
          )}

          {(viewKind === "smart" ? allItemsLoading : itemsLoading) ? (
            <GallerySkeleton />
          ) : items.length === 0 ? (
            <div className="text-center py-16 border-2 border-dashed border-edge rounded-lg">
              <span className="text-4xl mb-3 block">🖼️</span>
              <p className="text-fg-muted text-sm mb-3">
                {viewKind === "library"
                  ? "Nothing in your Secure Gallery yet. Import photos from your regular gallery to hide them here."
                  : "This album is empty."}
              </p>
              {!isBackupServer && viewKind === "library" && (
                <button
                  onClick={() => {
                    startSecureAdd(selectedGallery.id, selectedGallery.name);
                    navigate("/albums");
                  }}
                  className="btn btn-primary btn-md"
                >
                  Import photos
                </button>
              )}
              {!isBackupServer && viewKind === "album" && !showMovePicker && (
                <button
                  onClick={() => { setShowMovePicker(true); setMoveSelected(new Set()); }}
                  className="btn btn-primary btn-md"
                >
                  Add from Secure Gallery
                </button>
              )}
            </div>
          ) : (
            <JustifiedGrid
              items={displayItems}
              getAspectRatio={(item) =>
                getEffectiveAspectRatio(item.width, item.height, item.crop_metadata)
              }
              getKey={(item) => item.id}
              renderItem={(item, idx) => {
                const pushSelected = pushSelect.selectedIds.has(item.id);
                return (
                <div
                  className={`group relative w-full h-full ${
                    pushSelect.selectionMode && pushSelected ? "ring-2 ring-accent-500 rounded" : ""
                  }`}
                >
                  <SecureGalleryItem
                    item={item}
                    burstCount={item.burst_id ? secureBurstCounts.get(item.burst_id) : undefined}
                    onClick={() =>
                      pushSelect.selectionMode
                        ? pushSelect.toggle(item.id)
                        : navigate(`/photo/${item.blob_id}`, {
                        state: {
                          photoIds: displayItems.map((i) => i.blob_id),
                          currentIndex: idx,
                          secureGallery: true,
                          secureAlbumId: selectedGallery?.id,
                          // Lets the viewer's remove say "move out" vs "un-file" (L1).
                          secureLibraryId: libraryId,
                          // Full (un-collapsed) item list, including every frame of
                          // every burst — the Viewer's BurstStrip needs this to show
                          // burst frames, since secured photos never sync into the
                          // local IDB photo cache it normally reads subtype/burst
                          // info from (they're intentionally excluded from main
                          // gallery sync).
                          secureItems: items,
                        },
                      })
                    }
                  />
                  {pushSelect.selectionMode && pushSelected && (
                    <div className="absolute top-1 right-1 w-5 h-5 rounded-full bg-green-500 flex items-center justify-center z-10 pointer-events-none">
                      <svg className="w-3 h-3 text-white" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={3}>
                        <path strokeLinecap="round" strokeLinejoin="round" d="M5 13l4 4L19 7" />
                      </svg>
                    </div>
                  )}
                </div>
                );
              }}
            />
          )}

          {/* Removal confirmation (Z1d). Two verdicts render here: `confirm`
              asks the question with an accurate body, `blocked` refuses and
              offers the refresh that can resolve the unknown. Neither is a
              `window.confirm`, which could not have said either thing. */}
          {pendingRemoval && pendingRemoval.verdict.kind === "confirm" && (
            <ConfirmDialog
              title={pendingRemoval.verdict.title}
              body={pendingRemoval.verdict.body}
              confirmLabel={pendingRemoval.mode === "library" ? "Move out of Secure" : "Remove"}
              cancelLabel="Cancel"
              busy={removing}
              busyLabel={pendingRemoval.mode === "library" ? "Moving…" : "Removing…"}
              onConfirm={confirmRemoval}
              onCancel={() => setPendingRemoval(null)}
            />
          )}
          {pendingRemoval && pendingRemoval.verdict.kind === "blocked" && (
            <ConfirmDialog
              title={pendingRemoval.verdict.title}
              body={pendingRemoval.verdict.body}
              confirmLabel="Refresh"
              cancelLabel="Cancel"
              onConfirm={refreshForRemoval}
              onCancel={() => setPendingRemoval(null)}
            />
          )}

          {/* Target-album picker (#43): which album to ADD the selection to. */}
          {showMoveTarget && (
            <div
              className="fixed inset-0 z-50 flex items-center justify-center bg-black/50 p-4"
              onClick={() => { if (!movingPush) setShowMoveTarget(false); }}
            >
              <div className="card p-5 w-full max-w-sm" onClick={(e) => e.stopPropagation()}>
                <h3 className="text-base font-semibold text-fg mb-3 flex items-center gap-2">
                  <span>🔒</span>
                  Add {pushSelect.selectedIds.size} item{pushSelect.selectedIds.size !== 1 ? "s" : ""} to
                </h3>
                {/* Z1: this ADDS. Said plainly, because the same control used to
                    move, and a user who learned the old behaviour will otherwise
                    assume this empties the current album. */}
                <p className="text-xs text-fg-muted mb-3">
                  {pushSelect.selectedIds.size !== 1 ? "They stay" : "It stays"} in “
                  {selectedGallery?.name ?? "this album"}” as well.
                </p>
                {moveTargets.length === 0 ? (
                  <p className="text-sm text-fg-muted">
                    No albums to add to yet — create one from the Secure list.
                  </p>
                ) : (
                  <div className="space-y-1 max-h-72 overflow-y-auto">
                    {moveTargets.map((t) => (
                      <button
                        key={t.id}
                        onClick={() => addSelectedTo(t.id)}
                        disabled={movingPush}
                        className="w-full text-left px-3 py-2 rounded-md hover:bg-surface-raised flex items-center gap-2 disabled:opacity-50"
                      >
                        <span className="shrink-0">🔒</span>
                        <span className="truncate">{t.name}</span>
                      </button>
                    ))}
                  </div>
                )}
                <div className="flex justify-end mt-4">
                  <button
                    onClick={() => setShowMoveTarget(false)}
                    disabled={movingPush}
                    className="btn btn-secondary btn-md"
                  >
                    {movingPush ? "Adding…" : "Cancel"}
                  </button>
                </div>
              </div>
            </div>
          )}
          {pendingDelete && (
            <ConfirmDialog
              title={secureAlbumDeletePrompt(pendingDelete.name, pendingDelete.item_count).title}
              body={secureAlbumDeletePrompt(pendingDelete.name, pendingDelete.item_count).body}
              confirmLabel="Delete album"
              cancelLabel="Cancel"
              tone="danger"
              busy={deletingAlbum}
              busyLabel="Deleting…"
              onConfirm={confirmDeleteAlbum}
              onCancel={() => setPendingDelete(null)}
            />
          )}
        </main>
      </div>
    );
  }

  // ── Album List View ─────────────────────────────────────────────────────────

  return (
    <div className="min-h-screen bg-canvas">
      <AppHeader />
      <main className="p-4">
        {/* Header */}
        <div className="flex items-center justify-between mb-6">
          <div>
            <h2 className="text-xl font-semibold dark:text-white flex items-center gap-2">
              <span>🔒</span> Secure
            </h2>
            <p className="text-fg-muted text-sm mt-1">
              Import private photos into your Secure Gallery, then organize them into albums.
            </p>
          </div>
          {!showCreate && !isBackupServer && (
            <button
              onClick={() => {
                setShowCreate(true);
                setError("");
                setSuccess("");
              }}
              className="btn btn-primary btn-md"
            >
              + New Album
            </button>
          )}
        </div>

        {/* Messages */}
        {error && (
          <p className="text-red-600 dark:text-red-400 text-sm mb-4 p-3 bg-red-50 dark:bg-red-900/30 rounded">
            {error}
          </p>
        )}
        {success && (
          <p className="text-green-600 dark:text-green-400 text-sm mb-4 p-3 bg-green-50 dark:bg-green-900/30 rounded">
            {success}
          </p>
        )}

        {/* Create album form */}
        {showCreate && (
          <form
            onSubmit={handleCreate}
            className="card p-5 mb-6 space-y-3"
          >
            <h3 className="text-sm font-semibold text-fg-muted">
              Create New Album
            </h3>
            <div>
              <label className="block text-sm font-medium text-fg-muted mb-1">
                Album Name
              </label>
              <input
                type="text"
                value={newName}
                onChange={(e) => setNewName(e.target.value)}
                placeholder="e.g. Private Photos"
                className="input"
                required
                maxLength={100}
                autoFocus
              />
            </div>
            <div className="flex gap-2">
              <button
                type="submit"
                disabled={creating || !newName.trim()}
                className="btn btn-primary btn-md"
              >
                {creating ? "Creating…" : "Create Album"}
              </button>
              <button
                type="button"
                onClick={() => {
                  setShowCreate(false);
                  setNewName("");
                }}
                className="btn btn-secondary btn-md"
              >
                Cancel
              </button>
            </div>
          </form>
        )}

        {/* The Secure Gallery: always first, always present (L1). Every secured
            photo is here; imports land here. */}
        {library && (
          <div
            className="card card-interactive p-3 mb-6 cursor-pointer flex items-center gap-4"
            onClick={() => {
              setSelectedGallery(library);
              navigate(`/secure-gallery?album=${library.id}`);
            }}
          >
            <div className="w-24 h-24 shrink-0 bg-surface-raised rounded flex items-center justify-center overflow-hidden">
              <SecureAlbumCover
                coverBlobId={library.cover_blob_id}
                coverThumbBlobId={library.cover_thumb_blob_id}
              />
            </div>
            <div className="min-w-0 flex-1">
              <p className="font-semibold flex items-center gap-1">
                <span>🔒</span> {library.name}
              </p>
              <p className="text-sm text-fg-muted">
                {library.item_count} item{library.item_count !== 1 ? "s" : ""}
              </p>
            </div>
            {!isBackupServer && (
              <button
                onClick={(e) => {
                  e.stopPropagation();
                  startSecureAdd(library.id, library.name);
                  navigate("/albums");
                }}
                className="btn btn-primary btn-md shrink-0"
              >
                Import
              </button>
            )}
          </div>
        )}

        {/* Smart albums — filters over the Secure Gallery; only non-empty types. */}
        {smartAlbums.length > 0 && (
          <div className="mb-8">
            <h3 className="text-sm font-semibold text-fg-muted mb-3">Smart albums</h3>
            <div className="grid grid-cols-3 sm:grid-cols-4 md:grid-cols-5 lg:grid-cols-6 gap-3">
              {smartAlbums.map((sa) => (
                <div
                  key={sa.id}
                  className="card card-interactive p-2 cursor-pointer relative"
                  onClick={() => {
                    setSelectedGallery(smartToGallery(sa));
                    navigate(`/secure-gallery?album=${sa.id}`);
                  }}
                >
                  <div className="aspect-square bg-surface-raised rounded mb-1.5 flex items-center justify-center overflow-hidden">
                    <SecureSmartAlbumCover item={sa.coverItem} />
                  </div>
                  <p className="font-medium text-sm truncate flex items-center gap-1">
                    <span className="shrink-0">🔒</span>
                    <span className="truncate">{sa.label}</span>
                  </p>
                  <p className="text-xs text-fg-muted">
                    {sa.count} item{sa.count !== 1 ? "s" : ""}
                  </p>
                </div>
              ))}
            </div>
          </div>
        )}

        {/* Custom albums — subsets of the Secure Gallery. No trash icon on the
            tiles (owner 2026-12-01): open an album to delete it. */}
        <h3 className="text-sm font-semibold text-fg-muted mb-3">Albums</h3>
        {galleriesLoading && galleries.length === 0 ? (
          <AlbumGridSkeleton />
        ) : albums.length === 0 ? (
          <div className="card text-center py-10">
            <p className="text-fg-muted font-medium">No albums yet</p>
            <p className="text-sm text-fg-muted mt-1">
              Create an album, then add photos to it from your Secure Gallery.
            </p>
            {!showCreate && !isBackupServer && (
              <button onClick={() => setShowCreate(true)} className="btn btn-primary btn-md mt-4">
                + New Album
              </button>
            )}
          </div>
        ) : (
          <div className="grid grid-cols-3 sm:grid-cols-4 md:grid-cols-5 lg:grid-cols-6 gap-3">
            {albums.map((g) => (
              <div
                key={g.id}
                className="card card-interactive p-2 cursor-pointer relative"
                onClick={() => {
                  setSelectedGallery(g);
                  // Push a history entry so the browser Back button returns
                  // here to the album list rather than jumping to the
                  // previous page (e.g. the main gallery).
                  navigate(`/secure-gallery?album=${g.id}`);
                }}
              >
                <div className="aspect-square bg-surface-raised rounded mb-1.5 flex items-center justify-center overflow-hidden">
                  <SecureAlbumCover
                    coverBlobId={g.cover_blob_id}
                    coverThumbBlobId={g.cover_thumb_blob_id}
                  />
                </div>
                <p className="font-medium text-sm truncate flex items-center gap-1">
                  <span className="shrink-0">🔒</span>
                  <span className="truncate">{g.name}</span>
                </p>
                <p className="text-xs text-fg-muted">
                  {g.item_count} item{g.item_count !== 1 ? "s" : ""}
                </p>
              </div>
            ))}
          </div>
        )}
      </main>

      {/* Album deletion from the list (kept for the ?album restore race). */}
      {pendingDelete && (
        <ConfirmDialog
          title={secureAlbumDeletePrompt(pendingDelete.name, pendingDelete.item_count).title}
          body={secureAlbumDeletePrompt(pendingDelete.name, pendingDelete.item_count).body}
          confirmLabel="Delete album"
          cancelLabel="Cancel"
          tone="danger"
          busy={deletingAlbum}
          busyLabel="Deleting…"
          onConfirm={confirmDeleteAlbum}
          onCancel={() => setPendingDelete(null)}
        />
      )}
    </div>
  );
}
