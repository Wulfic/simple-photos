/**
 * Albums page — lists user albums (encrypted via IndexedDB manifests),
 * smart/default albums (Favorites, Photos, Videos, GIFs, Audio),
 * and shared albums (server-managed, multi-user).
 */
import { useEffect, useRef, useState } from "react";
import { useAppNavigate } from "../hooks/useAppNavigate";
import { api } from "../api/client";
import { decrypt, encrypt, sha256Hex } from "../crypto/crypto";
import { db, type CachedAlbum, type CachedPhoto } from "../db";
import { resolveThumb } from "../db/thumbs";
import { useLiveQuery } from "dexie-react-hooks";
import AppHeader from "../components/AppHeader";
import AppIcon from "../components/AppIcon";
import { getErrorMessage } from "../utils/formatters";
import { diagnosticLogger } from "../utils/diagnosticLogger";
import { loadWithRetry } from "../utils/loadWithRetry";
import { cachedDiscover, rememberDiscover, type DiscoverSection } from "../gallery/discoverCache";
import { albumCoverCandidates } from "../gallery/albumCover";
import { clusterFaceBox } from "../utils/thumbnailCss";
import { FaceFramedImg } from "../components/FaceFramedImg";
import { randomUuid } from "../utils/uuid";
import { toast } from "../store/toast";
import { useIsBackupServer } from "../hooks/useIsBackupServer";
import { usePhotoSummary } from "../hooks/usePhotoSummary";
import { recreateAlbumsFromServer, takeoutSettled } from "../utils/takeoutAlbums";
import { setMaterializedAt, shouldReconstruct } from "../utils/takeoutLatch";
import { useAuthStore } from "../store/auth";
import { useSecureAdd } from "../store/secureAdd";
import { useSecureBlobFilter } from "../gallery/hooks/useSecureBlobFilter";
import { countRegularAlbum, reconcileAlbumCount } from "../hooks/useAlbumPhotos";
import { resolveSmartAlbumCounts } from "../gallery/smartAlbumCounts";
import type { FaceCluster, PetCluster } from "../api/ai";

import type { ShareUser, SharedAlbumInfo } from "../types/sharing";
import { sharedMediaUrl } from "../gallery/sharedViewer";
import { AlbumGridSkeleton } from "../components/skeletons";
import SharePickerModal from "../components/SharePickerModal";

export default function Albums() {
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  // Surface errors as a dismissible toast (#8), e.g. sharing an album to
  // yourself ("Cannot add yourself as a member"), instead of an inline bar.
  useEffect(() => {
    if (error) {
      toast.error(error);
      setError("");
    }
  }, [error]);
  const isBackupServer = useIsBackupServer();
  const { accessToken, username } = useAuthStore();
  // localStorage is already per-origin, so the origin *is* the server: scoping
  // the Takeout latch by user is all that's left to keep two accounts sharing a
  // browser from suppressing each other's reconstruction.
  const latchScope = username;
  const [showCreate, setShowCreate] = useState(false);
  const [newAlbumName, setNewAlbumName] = useState("");
  const navigate = useAppNavigate();
  const secureAddTarget = useSecureAdd((s) => s.target);
  const cancelSecureAdd = useSecureAdd((s) => s.cancel);

  // Shared albums state
  const [sharedAlbums, setSharedAlbums] = useState<SharedAlbumInfo[]>([]);
  const [sharedLoading, setSharedLoading] = useState(true);
  const [showCreateShared, setShowCreateShared] = useState(false);
  const [newSharedName, setNewSharedName] = useState("");
  const [shareUsers, setShareUsers] = useState<ShareUser[]>([]);
  const [sharePickerAlbumId, setSharePickerAlbumId] = useState<string | null>(null);
  const [confirmDeleteSharedId, setConfirmDeleteSharedId] = useState<string | null>(null);

  // People clusters
  // D2: start from the lists last shown this session; the load replaces them.
  const [peopleClusters, setPeopleClusters] = useState<FaceCluster[]>(
    () => cachedDiscover<FaceCluster[]>("people") ?? [],
  );
  const [peopleThumbUrls, setPeopleThumbUrls] = useState<Record<number, string>>({});

  // Pet clusters
  const [petClusters, setPetClusters] = useState<PetCluster[]>(
    () => cachedDiscover<PetCluster[]>("pets") ?? [],
  );
  const [petThumbUrls, setPetThumbUrls] = useState<Record<number, string>>({});

  // Memories
  const [memories, setMemories] = useState<Array<{
    id: string; name: string; city: string; country: string;
    date_label: string; photo_count: number;
    first_photo_id: string | null; first_thumb_path: string | null;
  }>>(() => cachedDiscover("memories") ?? []);
  const [memoryThumbUrls, setMemoryThumbUrls] = useState<Record<string, string>>({});

  // Trips (multi-day smart location albums)
  const [trips, setTrips] = useState<Array<{
    id: string; name: string; city: string; country: string;
    country_code: string; start_date: string; end_date: string;
    date_label: string; photo_count: number; day_count: number;
    first_photo_id: string | null; first_thumb_path: string | null;
  }>>(() => cachedDiscover("trips") ?? []);
  const [tripThumbUrls, setTripThumbUrls] = useState<Record<string, string>>({});

  // Encrypted photos from IndexedDB (for smart album counts)
  const encryptedPhotos = useLiveQuery(() => db.photos.toArray());

  // Blob IDs currently inside a secure gallery. Album + smart counts must
  // exclude these so a card's badge matches the secure-filtered grid the detail
  // view renders (#12 wrong counts, #16 secure items leaking into counts). Live
  // polled so securing a photo on another device updates the badges here.
  const { secureBlobIds, refreshSecureBlobIds, startPolling } = useSecureBlobFilter();
  useEffect(() => {
    void refreshSecureBlobIds();
    startPolling();
    // refresh/startPolling are stable for the hook's lifetime.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Server-precomputed counts (Issue 3): render smart-album badges instantly on
  // a cold/empty cache — before the local IndexedDB mirror has finished syncing
  // — instead of showing 0 until a full re-sync completes. Once IDB holds photos
  // the live local counts below take over (they reflect instant favorite
  // toggles etc.); the summary is purely the cold-start bridge.
  const photoSummary = usePhotoSummary();

  const albums = useLiveQuery(() => db.albums.orderBy("name").toArray());

  // Lets a retrying section load stop once the page is gone (N7).
  const mountedRef = useRef(true);
  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  useEffect(() => {
    loadAlbums();
    loadSharedAlbums();
    loadPeopleClusters();
    loadPetClusters();
    loadMemories();
    loadTrips();
  }, []);

  // Materialize Google Takeout albums automatically — but only ONCE the local
  // photo mirror has stopped growing (sync settled), NOT on every mount. Firing
  // mid-sync produced albums with partial membership that then needed repeated
  // re-runs (each re-encrypting + re-uploading manifests), which is what made
  // reconstruction crawl on large libraries. We debounce on the local photo
  // count: when it holds steady for a beat the current sync pass is done, so we
  // run a single reconstruction.
  //
  // The "already done" latch is persisted (see utils/takeoutLatch.ts) rather
  // than held in a ref: refs reset on every mount, so simply navigating back to
  // this page re-ran the whole pass. It re-opens on its own whenever the mirror
  // size changes, so a premature stop still self-heals.
  //
  // Idempotent + best-effort; the parallel, no-op-skipping reconstruction
  // (utils/takeoutAlbums.ts) makes any redundant pass cheap. saveAlbumManifest
  // writes to db.albums, so the reactive `albums` live query above picks up new
  // albums on its own.
  const lastUnmatchedRef = useRef(-1);
  useEffect(() => {
    const count = encryptedPhotos?.length ?? 0;
    if (count === 0 || !latchScope) return;
    if (!shouldReconstruct(latchScope, count)) return;
    // Wait for the count to hold steady (~sync settled) before doing the work;
    // each new photo synced resets this timer via the effect cleanup.
    const timer = setTimeout(() => {
      recreateAlbumsFromServer()
        .then((r) => {
          if (takeoutSettled(r, lastUnmatchedRef.current)) {
            setMaterializedAt(latchScope, count);
          }
          lastUnmatchedRef.current = r.photosUnmatched;
        })
        .catch((e) =>
          console.error("[Albums] automatic Takeout album recreation failed", e),
        );
    }, 4000);
    return () => clearTimeout(timer);
  }, [encryptedPhotos, latchScope]);

  // Reconcile every tile's persisted count once the mirror is loaded, so the
  // next visit renders the right number before any of this work happens again.
  useEffect(() => {
    if (!albums || !encryptedPhotos || encryptedPhotos.length === 0) return;
    void Promise.all(
      albums.map((a) =>
        reconcileAlbumCount(
          a.albumId,
          countRegularAlbum(a, encryptedPhotos, secureBlobIds),
        ),
      ),
    );
  }, [albums, encryptedPhotos, secureBlobIds]);

  // N7: the discover sections used to load once inside an empty catch, so a
  // server busy processing (these lists 500'd) dropped the section with no
  // trace. Every failure is now reported, what is shown stays, and the load is
  // retried. A disabled AI/geo feature answers [] — that is not an error.
  async function loadDiscoverSection<T>(
    section: DiscoverSection,
    load: () => Promise<T>,
    apply: (data: T) => void,
  ) {
    const data = await loadWithRetry(load, {
      isCancelled: () => !mountedRef.current,
      onError: (err, attempt, willRetry) => {
        const error = getErrorMessage(err);
        console.warn(`[Albums] ${section} list failed (attempt ${attempt})`, err);
        diagnosticLogger.warn("Albums", `${section} list failed`, { attempt, willRetry, error });
      },
    });
    if (data !== undefined && mountedRef.current) {
      rememberDiscover(section, data);
      apply(data);
    }
  }

  function loadPeopleClusters() {
    return loadDiscoverSection("people", () => api.ai.listFaceClusters(), setPeopleClusters);
  }

  function loadPetClusters() {
    return loadDiscoverSection("pets", () => api.ai.listPetClusters(), setPetClusters);
  }

  function loadMemories() {
    return loadDiscoverSection("memories", () => api.geo.listMemories(), setMemories);
  }

  function loadTrips() {
    return loadDiscoverSection("trips", () => api.geo.listTrips(), setTrips);
  }

  // Load thumbnails for people clusters
  useEffect(() => {
    if (peopleClusters.length === 0) return;
    let cancelled = false;
    const created: string[] = [];
    (async () => {
      const urls: Record<number, string> = {};
      for (const c of peopleClusters) {
        if (!c.representative) continue;
        const photo = await db.photos.where("serverPhotoId").equals(c.representative).first();
        if (cancelled) return;
        const thumb = await resolveThumb(photo);
        if (cancelled) return;
        if (thumb) {
          const u = URL.createObjectURL(new Blob([thumb.data], { type: thumb.mime }));
          created.push(u);
          urls[c.id] = u;
        } else {
          // Fallback: serve thumbnail directly from the server
          urls[c.id] = accessToken
            ? `${api.photos.thumbUrl(c.representative)}?token=${accessToken}`
            : api.photos.thumbUrl(c.representative);
        }
      }
      if (!cancelled) setPeopleThumbUrls(urls);
    })();
    // Revoke object URLs this run created on dep-change / unmount (prevents a
    // leak that otherwise compounds every time accessToken rotates).
    return () => { cancelled = true; created.forEach((u) => URL.revokeObjectURL(u)); };
  }, [peopleClusters, accessToken]);

  // Load thumbnails for pet clusters
  useEffect(() => {
    if (petClusters.length === 0) return;
    let cancelled = false;
    const created: string[] = [];
    (async () => {
      const urls: Record<number, string> = {};
      for (const c of petClusters) {
        if (!c.representative) continue;
        const photo = await db.photos.where("serverPhotoId").equals(c.representative).first();
        if (cancelled) return;
        const thumb = await resolveThumb(photo);
        if (cancelled) return;
        if (thumb) {
          const u = URL.createObjectURL(new Blob([thumb.data], { type: thumb.mime }));
          created.push(u);
          urls[c.id] = u;
        } else {
          urls[c.id] = accessToken
            ? `${api.photos.thumbUrl(c.representative)}?token=${accessToken}`
            : api.photos.thumbUrl(c.representative);
        }
      }
      if (!cancelled) setPetThumbUrls(urls);
    })();
    return () => { cancelled = true; created.forEach((u) => URL.revokeObjectURL(u)); };
  }, [petClusters, accessToken]);

  // Load thumbnails for memories
  useEffect(() => {
    if (memories.length === 0) return;
    let cancelled = false;
    const created: string[] = [];
    (async () => {
      const urls: Record<string, string> = {};
      for (const m of memories) {
        if (!m.first_photo_id) continue;
        const photo = await db.photos.where("serverPhotoId").equals(m.first_photo_id).first();
        if (cancelled) return;
        const thumb = await resolveThumb(photo);
        if (cancelled) return;
        if (thumb) {
          const u = URL.createObjectURL(new Blob([thumb.data], { type: thumb.mime }));
          created.push(u);
          urls[m.id] = u;
        } else if (m.first_photo_id) {
          urls[m.id] = accessToken
            ? `${api.photos.thumbUrl(m.first_photo_id)}?token=${accessToken}`
            : api.photos.thumbUrl(m.first_photo_id);
        }
      }
      if (!cancelled) setMemoryThumbUrls(urls);
    })();
    return () => { cancelled = true; created.forEach((u) => URL.revokeObjectURL(u)); };
  }, [memories, accessToken]);

  // Load thumbnails for trips
  useEffect(() => {
    if (trips.length === 0) return;
    let cancelled = false;
    const created: string[] = [];
    (async () => {
      const urls: Record<string, string> = {};
      for (const t of trips) {
        if (!t.first_photo_id) continue;
        const photo = await db.photos.where("serverPhotoId").equals(t.first_photo_id).first();
        if (cancelled) return;
        const thumb = await resolveThumb(photo);
        if (cancelled) return;
        if (thumb) {
          const u = URL.createObjectURL(new Blob([thumb.data], { type: thumb.mime }));
          created.push(u);
          urls[t.id] = u;
        } else {
          urls[t.id] = accessToken
            ? `${api.photos.thumbUrl(t.first_photo_id)}?token=${accessToken}`
            : api.photos.thumbUrl(t.first_photo_id);
        }
      }
      if (!cancelled) setTripThumbUrls(urls);
    })();
    return () => { cancelled = true; created.forEach((u) => URL.revokeObjectURL(u)); };
  }, [trips, accessToken]);

  // Compute encrypted smart album counts + first thumbnails from IndexedDB.
  //
  // Secure-excluded: photos moved into a secure gallery stay in db.photos but
  // are hidden from the main gallery + smart album grids, so their counts must
  // exclude them too or the card badge over-reports vs the grid (#12/#16).
  const visiblePhotos = encryptedPhotos
    ? (secureBlobIds.size > 0
        ? encryptedPhotos.filter(p => !secureBlobIds.has(p.blobId))
        : encryptedPhotos)
    : encryptedPhotos;

  // Server-summary-first (#42). See `smartAlbumCounts` for why the mirror is
  // only a fallback: it omits every row still awaiting client-side encryption.
  const encryptedPhotoCounts = resolveSmartAlbumCounts(photoSummary, visiblePhotos);

  // Find the first photo for each category (secure-excluded so a secured photo
  // can't surface as a smart-album cover). Note this no longer filters on the
  // photo carrying thumbnail bytes — those live in the `thumbs` table now, so
  // the card resolves them itself; requiring them here would have found no cover
  // at all.
  function findCoverPhoto(filter: (p: CachedPhoto) => boolean): CachedPhoto | undefined {
    if (!visiblePhotos) return undefined;
    return visiblePhotos.find(filter);
  }

  // Cover for "Recently Added" = the most-recently-imported item (by addedAt,
  // falling back to takenAt for un-backfilled entries).
  const recentCover = visiblePhotos
    ? [...visiblePhotos].sort(
        (a, b) => (b.addedAt ?? b.takenAt ?? 0) - (a.addedAt ?? a.takenAt ?? 0),
      )[0]
    : undefined;

  const smartAlbumCovers = {
    recent: recentCover,
    favorites: findCoverPhoto(p => !!p.isFavorite),
    photos: findCoverPhoto(p => p.mediaType === "photo" || p.mediaType === "gif"),
    gifs: findCoverPhoto(p => p.mediaType === "gif"),
    videos: findCoverPhoto(p => p.mediaType === "video"),
    audio: findCoverPhoto(p => p.mediaType === "audio"),
  };

  async function loadAlbums() {
    setLoading(true);
    try {
      const res = await api.blobs.list({ blob_type: "album_manifest" });
      const serverAlbumIds = new Set<string>();

      // Manifest blobs are immutable — editing an album uploads a NEW blob id
      // and drops the old one — so a blob id we already hold locally proves our
      // cached copy is byte-for-byte the server's. Index what we have by blob id
      // and skip those entirely: no download, no decrypt, no write. In the
      // steady state this turns the whole page mount into one `list` call.
      const cachedByBlobId = new Map<string, CachedAlbum>();
      for (const a of await db.albums.toArray()) {
        if (a.manifestBlobId) cachedByBlobId.set(a.manifestBlobId, a);
      }

      for (const blob of res.blobs) {
        const known = cachedByBlobId.get(blob.id);
        if (known) {
          serverAlbumIds.add(known.albumId);
          continue;
        }
        try {
          const encrypted = await api.blobs.download(blob.id);
          const decrypted = await decrypt(encrypted);
          const payload = JSON.parse(new TextDecoder().decode(decrypted));

          serverAlbumIds.add(payload.album_id);
          const previous = await db.albums.get(payload.album_id);
          await db.albums.put({
            albumId: payload.album_id,
            manifestBlobId: blob.id,
            name: payload.name,
            createdAt: new Date(payload.created_at).getTime(),
            coverPhotoBlobId: payload.cover_photo_blob_id,
            photoBlobIds: payload.photo_blob_ids || [],
            // Keep the last count so the tile keeps rendering a number while the
            // live resolution catches up, instead of blanking on every sync.
            cachedCount: previous?.cachedCount,
          });
        } catch {
          // Skip albums we can't decrypt
        }
      }

      // Remove stale albums from IndexedDB that no longer exist on the server
      const localAlbums = await db.albums.toArray();
      const staleIds = localAlbums
        .map((a) => a.albumId)
        .filter((id) => !serverAlbumIds.has(id));
      if (staleIds.length > 0) {
        await db.albums.bulkDelete(staleIds);
      }
    } catch (err: unknown) {
      setError(getErrorMessage(err));
    } finally {
      setLoading(false);
    }
  }

  async function createAlbum(e: React.FormEvent) {
    e.preventDefault();
    if (!newAlbumName.trim()) return;

    try {
      const albumId = randomUuid();
      const payload = JSON.stringify({
        v: 1,
        album_id: albumId,
        name: newAlbumName.trim(),
        created_at: new Date().toISOString(),
        cover_photo_blob_id: null,
        photo_blob_ids: [],
      });

      const encrypted = await encrypt(new TextEncoder().encode(payload));
      const hash = await sha256Hex(new Uint8Array(encrypted));
      const res = await api.blobs.upload(encrypted, "album_manifest", hash);

      await db.albums.put({
        albumId,
        manifestBlobId: res.blob_id,
        name: newAlbumName.trim(),
        createdAt: Date.now(),
        photoBlobIds: [],
      });

      setNewAlbumName("");
      setShowCreate(false);
    } catch (err: unknown) {
      setError(getErrorMessage(err));
    }
  }

  // ── Shared Album Handlers ────────────────────────────────────────────────

  async function loadSharedAlbums() {
    setSharedLoading(true);
    try {
      const list = await api.sharing.listAlbums();
      setSharedAlbums(list);
    } catch {
      // Sharing might not be available
    } finally {
      setSharedLoading(false);
    }
  }

  async function createSharedAlbum(e: React.FormEvent) {
    e.preventDefault();
    if (!newSharedName.trim()) return;
    try {
      await api.sharing.createAlbum(newSharedName.trim());
      setNewSharedName("");
      setShowCreateShared(false);
      await loadSharedAlbums();
    } catch (err: unknown) {
      setError(getErrorMessage(err));
    }
  }

  async function deleteSharedAlbum(albumId: string) {
    try {
      await api.sharing.deleteAlbum(albumId);
      setConfirmDeleteSharedId(null);
      await loadSharedAlbums();
    } catch (err: unknown) {
      setError(getErrorMessage(err));
    }
  }

  async function openSharePicker(albumId: string) {
    setSharePickerAlbumId(albumId);
    try {
      const users = await api.sharing.listUsers();
      setShareUsers(users);
    } catch (err: unknown) {
      setError(getErrorMessage(err));
    }
  }

  async function addMemberToAlbum(userId: string) {
    if (!sharePickerAlbumId) return;
    try {
      await api.sharing.addMember(sharePickerAlbumId, userId);
      await loadSharedAlbums();
    } catch (err: unknown) {
      setError(getErrorMessage(err));
    }
  }

  return (
    <div className="min-h-screen bg-canvas">
      <AppHeader />

      <main className="p-4">
        {/* Secure-add banner: shown while picking photos to move into a secure
            album. Open any album below to multi-select, then "Add to 🔒". */}
        {secureAddTarget && (
          <div className="flex items-center justify-between gap-3 mb-4 p-3 rounded-lg bg-accent-50 dark:bg-accent-900/30 border border-accent-200 dark:border-accent-800">
            <span className="text-sm font-medium text-accent-800 dark:text-accent-200">
              🔒 Open an album — or your main <strong>Gallery</strong> — to pick photos to add to <strong>{secureAddTarget.galleryName}</strong>
            </span>
            <button
              onClick={() => {
                const target = secureAddTarget.galleryId;
                cancelSecureAdd();
                navigate(`/secure-gallery?album=${target}`);
              }}
              className="btn btn-secondary btn-md shrink-0"
            >
              Cancel
            </button>
          </div>
        )}
        {/* ── User Albums ────────────────────────────────────────────────── */}
        <div className="flex items-center justify-between mb-3">
          <h2 className="text-sm font-semibold text-fg-muted uppercase tracking-wider">Albums</h2>
          {!isBackupServer && (
          <button
            onClick={() => setShowCreate(!showCreate)}
            className="btn btn-primary btn-md inline-flex items-center"
          >
            <svg className="w-4 h-4" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
              <path strokeLinecap="round" strokeLinejoin="round" d="M12 4.5v15m7.5-7.5h-15" />
            </svg>
            New Album
          </button>
          )}
        </div>

      {!isBackupServer && showCreate && (
        <form onSubmit={createAlbum} className="mb-6 flex gap-2">
          <input
            type="text"
            value={newAlbumName}
            onChange={(e) => setNewAlbumName(e.target.value)}
            placeholder="Album name"
            maxLength={200}
            className="input flex-1"
            autoFocus
          />
          <button
            type="submit"
            className="btn btn-primary btn-md"
          >
            Create
          </button>
        </form>
      )}

      {/* Errors surface via the global toast host (#8) */}

      <div className="grid grid-cols-3 sm:grid-cols-4 md:grid-cols-5 lg:grid-cols-6 gap-3">
        {/* ── Smart albums pinned at top ────────────────────────────────── */}
        <SmartAlbumCard
          label="Recently Added"
          count={encryptedPhotoCounts?.recent ?? 0}
          coverPhoto={smartAlbumCovers.recent}
          onClick={() => navigate("/albums/smart-recent")}
        />
        <SmartAlbumCard
          label="Favorites"
          count={encryptedPhotoCounts?.favorites ?? 0}
          coverPhoto={smartAlbumCovers.favorites}
          onClick={() => navigate("/albums/smart-favorites")}
        />
        <SmartAlbumCard
          label="Photos"
          count={encryptedPhotoCounts?.photos ?? 0}
          coverPhoto={smartAlbumCovers.photos}
          onClick={() => navigate("/albums/smart-photos")}
        />
        <SmartAlbumCard
          label="GIFs"
          count={encryptedPhotoCounts?.gifs ?? 0}
          coverPhoto={smartAlbumCovers.gifs}
          onClick={() => navigate("/albums/smart-gifs")}
        />
        <SmartAlbumCard
          label="Videos"
          count={encryptedPhotoCounts?.videos ?? 0}
          coverPhoto={smartAlbumCovers.videos}
          onClick={() => navigate("/albums/smart-videos")}
        />
        {(encryptedPhotoCounts?.audio ?? 0) > 0 && (
          <SmartAlbumCard
            label="Audio"
            count={encryptedPhotoCounts?.audio ?? 0}
            coverPhoto={smartAlbumCovers.audio}
            onClick={() => navigate("/albums/smart-audio")}
          />
        )}

        {/* ── User-created albums ───────────────────────────────────────── */}
        {loading && (!albums || albums.length === 0) && (
          <div className="col-span-full">
            <AlbumGridSkeleton />
          </div>
        )}
        {!loading && (!albums || albums.length === 0) && (
          <p className="col-span-full text-fg-muted text-center py-12">
            No albums yet. Create one to get started.
          </p>
        )}
        {albums?.map((album) => (
          <AlbumCard
            key={album.albumId}
            album={album}
            count={countRegularAlbum(album, encryptedPhotos, secureBlobIds)}
            onClick={() => navigate(`/albums/${album.albumId}`)}
          />
        ))}
      </div>

      {/* ── People ─────────────────────────────────────────────────────────── */}
      {peopleClusters.length > 0 && (
        <div className="mt-8">
          <h2
            className="text-sm font-semibold text-fg-muted uppercase tracking-wider mb-3 cursor-pointer hover:text-fg transition-colors inline-block"
            onClick={() => navigate("/albums/smart-people")}
          >People</h2>
          {/* One-row layout: cap to lg-grid-cols (6). When more exist, the
              last slot becomes a "See N more" tile that opens the full page. */}
          <div className="grid grid-cols-3 sm:grid-cols-4 md:grid-cols-5 lg:grid-cols-6 gap-4">
            {(peopleClusters.length > 6 ? peopleClusters.slice(0, 5) : peopleClusters).map((cluster) => (
              <div
                key={cluster.id}
                onClick={() => navigate(`/albums/smart-people/${cluster.id}`)}
                className="card card-interactive p-3 cursor-pointer"
              >
                <div className="relative aspect-square bg-surface-raised rounded-full mb-2 mx-auto w-20 h-20 flex items-center justify-center overflow-hidden">
                  {peopleThumbUrls[cluster.id] ? (
                    // Same face framing as the full People page (#48d): this
                    // row rendered a plain cover-crop, so the same person's
                    // tile was framed differently in two places.
                    <FaceFramedImg
                      src={peopleThumbUrls[cluster.id]}
                      alt={cluster.label || "Unknown"}
                      box={clusterFaceBox(cluster)}
                    />
                  ) : (
                    <svg className="w-10 h-10 text-fg-muted" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={1.5}>
                      <path strokeLinecap="round" strokeLinejoin="round" d="M15.75 6a3.75 3.75 0 11-7.5 0 3.75 3.75 0 017.5 0zM4.501 20.118a7.5 7.5 0 0114.998 0A17.933 17.933 0 0112 21.75c-2.676 0-5.216-.584-7.499-1.632z" />
                    </svg>
                  )}
                </div>
                <p className="font-medium text-center text-sm truncate">
                  {cluster.label || "Unknown Person"}
                </p>
                <p className="text-xs text-fg-muted text-center">
                  {cluster.photo_count} photo{cluster.photo_count !== 1 ? "s" : ""}
                </p>
              </div>
            ))}
            {peopleClusters.length > 6 && (
              <div
                onClick={() => navigate("/albums/smart-people")}
                className="card card-interactive p-3 cursor-pointer flex flex-col items-center justify-center text-center"
              >
                <div className="w-20 h-20 rounded-full bg-accent-50 dark:bg-accent-900/30 flex items-center justify-center mb-2">
                  <svg className="w-8 h-8 text-accent-600 dark:text-accent-400" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
                    <path strokeLinecap="round" strokeLinejoin="round" d="M9 5l7 7-7 7" />
                  </svg>
                </div>
                <p className="font-medium text-sm text-accent-600 dark:text-accent-400">
                  See {peopleClusters.length - 5} more
                </p>
              </div>
            )}
          </div>
        </div>
      )}

      {/* ── Pets ───────────────────────────────────────────────────────────── */}
      {petClusters.length > 0 && (
        <div className="mt-8">
          <h2
            className="text-sm font-semibold text-fg-muted uppercase tracking-wider mb-3 cursor-pointer hover:text-fg transition-colors inline-block"
            onClick={() => navigate("/albums/smart-pets")}
          >Pets</h2>
          {/* One-row layout — see People section comment. */}
          <div className="grid grid-cols-3 sm:grid-cols-4 md:grid-cols-5 lg:grid-cols-6 gap-4">
            {(petClusters.length > 6 ? petClusters.slice(0, 5) : petClusters).map((cluster) => (
              <div
                key={cluster.id}
                onClick={() => navigate(`/albums/smart-pets/${cluster.id}`)}
                className="card card-interactive p-3 cursor-pointer"
              >
                {/* `relative` is load-bearing, not tidying: FaceFramedImg
                    positions the image absolutely, so without a positioned
                    ancestor here the blown-up thumb escapes the tile entirely. */}
                <div className="relative aspect-square bg-surface-raised rounded-full mb-2 mx-auto w-20 h-20 flex items-center justify-center overflow-hidden">
                  {petThumbUrls[cluster.id] ? (
                    // Same pet framing as the full Pets page (#48d) — the
                    // mistake #48(d) already caught on the People row.
                    <FaceFramedImg
                      src={petThumbUrls[cluster.id]}
                      alt={cluster.label || cluster.species}
                      box={clusterFaceBox(cluster)}
                    />
                  ) : (
                    <svg className="w-10 h-10 text-fg-muted" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={1.5}>
                      <path strokeLinecap="round" strokeLinejoin="round" d="M12 6.75a.75.75 0 110-1.5.75.75 0 010 1.5zM12 12.75a.75.75 0 110-1.5.75.75 0 010 1.5zM12 18.75a.75.75 0 110-1.5.75.75 0 010 1.5z" />
                    </svg>
                  )}
                </div>
                <p className="font-medium text-center text-sm truncate">
                  {cluster.label || `Unknown ${cluster.species}`}
                </p>
                <p className="text-xs text-fg-muted text-center">
                  {cluster.photo_count} photo{cluster.photo_count !== 1 ? "s" : ""}
                </p>
              </div>
            ))}
            {petClusters.length > 6 && (
              <div
                onClick={() => navigate("/albums/smart-pets")}
                className="card card-interactive p-3 cursor-pointer flex flex-col items-center justify-center text-center"
              >
                <div className="w-20 h-20 rounded-full bg-accent-50 dark:bg-accent-900/30 flex items-center justify-center mb-2">
                  <svg className="w-8 h-8 text-accent-600 dark:text-accent-400" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
                    <path strokeLinecap="round" strokeLinejoin="round" d="M9 5l7 7-7 7" />
                  </svg>
                </div>
                <p className="font-medium text-sm text-accent-600 dark:text-accent-400">
                  See {petClusters.length - 5} more
                </p>
              </div>
            )}
          </div>
        </div>
      )}

      {/* ── Memories ───────────────────────────────────────────────────────── */}
      {memories.length > 0 && (
        <div className="mt-8">
          <h2
            className="text-sm font-semibold text-fg-muted uppercase tracking-wider mb-3 cursor-pointer hover:text-fg transition-colors inline-block"
            onClick={() => navigate("/albums/smart-memories")}
          >Memories</h2>
          {/* One-row layout: cap to md-grid-cols (4). When more exist, the
              last slot becomes a "See N more" tile that opens the full page. */}
          <div className="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 gap-4">
            {(memories.length > 4 ? memories.slice(0, 3) : memories).map((memory) => (
              <div
                key={memory.id}
                onClick={() => navigate(`/albums/smart-memories/${memory.id}`)}
                className="card card-interactive cursor-pointer overflow-hidden"
              >
                <div className="aspect-video bg-surface-raised flex items-center justify-center overflow-hidden">
                  {memoryThumbUrls[memory.id] ? (
                    <img
                      src={memoryThumbUrls[memory.id]}
                      alt={memory.name}
                      className="w-full h-full object-cover"
                    />
                  ) : (
                    <svg className="w-8 h-8 text-fg-muted" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={1.5}>
                      <path strokeLinecap="round" strokeLinejoin="round" d="M15 10.5a3 3 0 11-6 0 3 3 0 016 0z" />
                      <path strokeLinecap="round" strokeLinejoin="round" d="M19.5 10.5c0 7.142-7.5 11.25-7.5 11.25S4.5 17.642 4.5 10.5a7.5 7.5 0 1115 0z" />
                    </svg>
                  )}
                </div>
                <div className="p-3">
                  <p className="font-medium text-sm truncate">{memory.name}</p>
                  <p className="text-xs text-fg-muted">
                    {memory.photo_count} photo{memory.photo_count !== 1 ? "s" : ""} · {memory.country}
                  </p>
                </div>
              </div>
            ))}
            {memories.length > 4 && (
              <div
                onClick={() => navigate("/albums/smart-memories")}
                className="card card-interactive cursor-pointer overflow-hidden flex flex-col items-center justify-center text-center p-6"
              >
                <div className="w-12 h-12 rounded-full bg-accent-50 dark:bg-accent-900/30 flex items-center justify-center mb-2">
                  <svg className="w-6 h-6 text-accent-600 dark:text-accent-400" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
                    <path strokeLinecap="round" strokeLinejoin="round" d="M9 5l7 7-7 7" />
                  </svg>
                </div>
                <p className="font-medium text-sm text-accent-600 dark:text-accent-400">
                  See {memories.length - 3} more
                </p>
              </div>
            )}
          </div>
        </div>
      )}

      {/* ── Trips (multi-day smart location albums) ───────────────────────── */}
      {trips.length > 0 && (
        <div className="mt-8">
          <h2
            className="text-sm font-semibold text-fg-muted uppercase tracking-wider mb-3 cursor-pointer hover:text-fg transition-colors inline-block"
            onClick={() => navigate("/albums/smart-trips")}
          >Trips</h2>
          {/* One-row layout — see Memories section comment. */}
          <div className="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 gap-4">
            {(trips.length > 4 ? trips.slice(0, 3) : trips).map((trip) => (
              <div
                key={trip.id}
                onClick={() => navigate(`/albums/smart-trips/${trip.id}`)}
                className="card card-interactive cursor-pointer overflow-hidden"
              >
                <div className="aspect-video bg-surface-raised flex items-center justify-center overflow-hidden">
                  {tripThumbUrls[trip.id] ? (
                    <img
                      src={tripThumbUrls[trip.id]}
                      alt={trip.name}
                      className="w-full h-full object-cover"
                    />
                  ) : (
                    <svg className="w-8 h-8 text-fg-muted" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={1.5}>
                      <path strokeLinecap="round" strokeLinejoin="round" d="M9 6.75V15m6-6v8.25m.503 3.498 4.875-2.437c.381-.19.622-.58.622-1.006V4.82c0-.836-.88-1.38-1.628-1.006l-3.869 1.934c-.317.159-.69.159-1.006 0L9.503 3.252a1.125 1.125 0 0 0-1.006 0L3.622 5.689C3.24 5.88 3 6.27 3 6.695V19.18c0 .836.88 1.38 1.628 1.006l3.869-1.934c.317-.159.69-.159 1.006 0l4.994 2.497c.317.158.69.158 1.006 0Z" />
                    </svg>
                  )}
                </div>
                <div className="p-3">
                  <p className="font-medium text-sm truncate">{trip.city}</p>
                  <p className="text-xs text-fg-muted truncate">
                    {trip.date_label}
                  </p>
                  <p className="text-xs text-fg-muted">
                    {trip.photo_count} photo{trip.photo_count !== 1 ? "s" : ""} · {trip.day_count} day{trip.day_count !== 1 ? "s" : ""} · {trip.country}
                  </p>
                </div>
              </div>
            ))}
            {trips.length > 4 && (
              <div
                onClick={() => navigate("/albums/smart-trips")}
                className="card card-interactive cursor-pointer overflow-hidden flex flex-col items-center justify-center text-center p-6"
              >
                <div className="w-12 h-12 rounded-full bg-accent-50 dark:bg-accent-900/30 flex items-center justify-center mb-2">
                  <svg className="w-6 h-6 text-accent-600 dark:text-accent-400" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
                    <path strokeLinecap="round" strokeLinejoin="round" d="M9 5l7 7-7 7" />
                  </svg>
                </div>
                <p className="font-medium text-sm text-accent-600 dark:text-accent-400">
                  See {trips.length - 3} more
                </p>
              </div>
            )}
          </div>
        </div>
      )}

      {/* ── Shared Albums ───────────────────────────────────────── */}
      <div className="mt-8">
        <div className="flex items-center justify-between mb-4">
          <h2 className="text-lg font-semibold text-fg">Shared Albums</h2>
        </div>

        {showCreateShared && (
          <form onSubmit={createSharedAlbum} className="mb-4 flex gap-2">
            <input
              type="text"
              value={newSharedName}
              onChange={(e) => setNewSharedName(e.target.value)}
              placeholder="Shared album name"
              maxLength={200}
              className="input flex-1"
              autoFocus
            />
            <button type="submit" className="btn btn-success btn-md">
              Create
            </button>
          </form>
        )}

        {/* Share user picker modal */}
        {sharePickerAlbumId && (
          <SharePickerModal
            title="Share with User"
            users={shareUsers}
            onPick={(id) => { addMemberToAlbum(id); setSharePickerAlbumId(null); }}
            onClose={() => setSharePickerAlbumId(null)}
          />
        )}

        <div className="grid grid-cols-3 sm:grid-cols-4 md:grid-cols-5 lg:grid-cols-6 gap-3">
          {sharedLoading && sharedAlbums.length === 0 && (
            <p className="col-span-full text-fg-muted text-center py-8">
              Loading shared albums...
            </p>
          )}
          {!sharedLoading && sharedAlbums.length === 0 && (
            <p className="col-span-full text-fg-muted text-center py-8">
              No shared albums yet. Create one to share photos with other users.
            </p>
          )}
          {sharedAlbums.map((sa) => (
            <div
              key={sa.id}
              className="card card-interactive p-2 cursor-pointer relative group"
            >
              <div
                onClick={() => navigate(`/shared/${sa.id}`)}
                className="relative aspect-square overflow-hidden bg-gradient-to-br from-green-50 to-accent-50 dark:from-green-900/20 dark:to-accent-900/20 rounded mb-1.5 flex flex-col items-center justify-center"
              >
                {sa.cover_photo_ref ? (
                  <>
                    {/* Cover = the album's first photo in grid order (Q12b). */}
                    <img
                      src={sharedMediaUrl(sa.cover_photo_ref, "thumb", accessToken)}
                      alt=""
                      loading="lazy"
                      className="absolute inset-0 w-full h-full object-cover"
                    />
                    <span className="absolute bottom-1 right-1 px-1.5 py-0.5 rounded bg-black/60 text-white text-[11px] tabular-nums">
                      {sa.photo_count} · {sa.member_count} member{sa.member_count !== 1 ? "s" : ""}
                    </span>
                  </>
                ) : (
                  <>
                    <span className="text-xl font-semibold text-green-600 dark:text-green-400">{sa.photo_count}</span>
                    <span className="text-xs text-fg-muted mt-0.5">{sa.member_count} member{sa.member_count !== 1 ? "s" : ""}</span>
                  </>
                )}
              </div>
              <p className="font-medium text-sm truncate">{sa.name}</p>
              <p className="text-xs text-fg-muted">
                {sa.is_owner ? "You" : sa.owner_username}
              </p>

              {/* Actions (owner only) */}
              {sa.is_owner && (
                <div className="absolute top-2 right-2 hidden group-hover:flex gap-1">
                  <button
                    onClick={(e) => { e.stopPropagation(); openSharePicker(sa.id); }}
                    className="p-1 bg-white dark:bg-gray-700 rounded shadow text-green-600 hover:text-green-700"
                    title="Share"
                  >
                    <AppIcon name="shared" />
                  </button>
                  <button
                    onClick={(e) => {
                      e.stopPropagation();
                      if (confirmDeleteSharedId === sa.id) {
                        deleteSharedAlbum(sa.id);
                      } else {
                        setConfirmDeleteSharedId(sa.id);
                      }
                    }}
                    className={`p-1 bg-white dark:bg-gray-700 rounded shadow ${
                      confirmDeleteSharedId === sa.id
                        ? "text-red-700 bg-red-50 dark:bg-red-900/30"
                        : "text-red-500 hover:text-red-700"
                    }`}
                    title={confirmDeleteSharedId === sa.id ? "Click again to confirm" : "Delete"}
                  >
                    <AppIcon name="trashcan" />
                  </button>
                </div>
              )}
            </div>
          ))}
        </div>
      </div>
      </main>
    </div>
  );
}

// ── Album Card with cover thumbnail ──────────────────────────────────────────

function AlbumCard({ album, count, onClick }: { album: CachedAlbum; count: number; onClick: () => void }) {
  const [thumbUrl, setThumbUrl] = useState<string | null>(null);

  // The chosen cover while it is still a member, else the first photo (Q4).
  const candidates = albumCoverCandidates(album);
  const candidateKey = candidates.join("|");
  useEffect(() => {
    let cancelled = false;
    if (candidateKey === "") return;

    (async () => {
      // The manifest may name a photo by IDB key, server photo id or (Android)
      // encrypted blob id — O9. A candidate this browser can't resolve (secured,
      // not synced yet) falls through to the next.
      for (const id of candidateKey.split("|")) {
        const localPhoto =
          (await db.photos.get(id)) ??
          (await db.photos.where("serverPhotoId").equals(id).first()) ??
          (await db.photos.filter((p) => p.storageBlobId === id).first());
        if (cancelled) return;
        if (!localPhoto) continue;
        const thumb = await resolveThumb(localPhoto);
        if (cancelled) return;
        if (!thumb) continue;
        setThumbUrl(URL.createObjectURL(new Blob([thumb.data], { type: thumb.mime })));
        return;
      }
    })();

    return () => { cancelled = true; };
  }, [candidateKey]);

  useEffect(() => {
    return () => {
      if (thumbUrl) URL.revokeObjectURL(thumbUrl);
    };
  }, [thumbUrl]);

  return (
    <div
      onClick={onClick}
      className="card card-interactive p-2 cursor-pointer"
    >
      <div className="aspect-square bg-surface-raised rounded mb-1.5 flex items-center justify-center overflow-hidden">
        {thumbUrl ? (
          <img src={thumbUrl} alt={album.name} className="w-full h-full object-cover" />
        ) : (
          <span className="text-fg-muted text-2xl">
            {count}
          </span>
        )}
      </div>
      <p className="font-medium text-sm truncate">{album.name}</p>
      <p className="text-xs text-fg-muted">
        {count} {count === 1 ? "item" : "items"}
      </p>
    </div>
  );
}

// ── Smart Album Card with cover thumbnail ────────────────────────────────────

function SmartAlbumCard({
  label,
  count,
  onClick,
  coverPhoto,
}: {
  label: string;
  count: number;
  onClick: () => void;
  /** The first matching CachedPhoto for this category — its thumbnail is
   *  resolved from the thumbs cache here, not carried on the row. */
  coverPhoto?: CachedPhoto;
}) {
  const [thumbUrl, setThumbUrl] = useState<string | null>(null);

  const coverBlobId = coverPhoto?.blobId;
  useEffect(() => {
    let cancelled = false;
    let url: string | null = null;

    void (async () => {
      const thumb = await resolveThumb(coverPhoto);
      if (cancelled) return;
      if (!thumb) {
        setThumbUrl(null);
        return;
      }
      url = URL.createObjectURL(new Blob([thumb.data], { type: thumb.mime }));
      setThumbUrl(url);
    })();

    return () => {
      cancelled = true;
      if (url) URL.revokeObjectURL(url);
    };
    // The photo's identity is what decides the cover; `coverPhoto` itself is a
    // fresh object on every live-query emission.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [coverBlobId, coverPhoto?.thumbnailMimeType, coverPhoto?.mediaType]);

  // Revoke previous object URL when thumbUrl changes
  useEffect(() => {
    return () => {
      if (thumbUrl) URL.revokeObjectURL(thumbUrl);
    };
  }, [thumbUrl]);

  return (
    <div
      onClick={onClick}
      className="card card-interactive p-2 cursor-pointer"
    >
      <div className="aspect-square bg-surface-raised rounded mb-1.5 flex items-center justify-center overflow-hidden">
        {thumbUrl ? (
          <img src={thumbUrl} alt={label} className="w-full h-full object-cover" />
        ) : (
          <span className="text-fg-muted text-2xl">{count}</span>
        )}
      </div>
      <p className="font-medium text-sm truncate">{label}</p>
      <p className="text-xs text-fg-muted">
        {count} items
      </p>
    </div>
  );
}
