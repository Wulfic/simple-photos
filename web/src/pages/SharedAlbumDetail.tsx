/**
 * Shared album detail page (Q12b) — a justified grid of the album's photos
 * (the owner's and every member's), opening the read-only SharedViewer.
 *
 * ⋮ menu: Slideshow, then Delete for the owner or Leave for a member
 * (`albumMenuItems`). A photo is removable only where the server says
 * `can_remove` (album owner, or whoever added it). Photos are added from any
 * selection via "Add to album" → Shared albums (AddToAlbumModal).
 */
import { useCallback, useEffect, useMemo, useState } from "react";
import { useLocation, useParams } from "react-router-dom";
import { useAppNavigate } from "../hooks/useAppNavigate";
import { useScrollMemory } from "../hooks/useScrollMemory";
import { useIsBackupServer } from "../hooks/useIsBackupServer";
import { usePhotoSlideshow } from "../hooks/useSlideshow";
import { api } from "../api/client";
import AppHeader from "../components/AppHeader";
import AppIcon from "../components/AppIcon";
import AlbumMenu from "../components/AlbumMenu";
import DetailHeader from "../components/DetailHeader";
import JustifiedGrid from "../components/gallery/JustifiedGrid";
import SharedTile from "../components/SharedTile";
import SlideshowHost from "../components/viewer/SlideshowHost";
import SlideshowTriggers from "../components/viewer/SlideshowTriggers";
import SharePickerModal from "../components/SharePickerModal";
import { ConfirmDialog } from "../components/ui";
import { albumMenuItems } from "../gallery/albumMenu";
import { myMemberUserId, sharedMediaUrl, sharedSlides } from "../gallery/sharedViewer";
import { getEffectiveAspectRatio } from "../utils/thumbnailCss";
import { getErrorMessage } from "../utils/formatters";
import { toast } from "../store/toast";
import { useAuthStore } from "../store/auth";
import type {
  ShareUser,
  SharedAlbumInfo,
  SharedAlbumMember,
  SharedAlbumPhoto,
} from "../types/sharing";

export default function SharedAlbumDetail() {
  const { albumId } = useParams<{ albumId: string }>();
  const navigate = useAppNavigate();
  const { pathname } = useLocation();
  const isBackupServer = useIsBackupServer();
  const accessToken = useAuthStore((s) => s.accessToken);
  const username = useAuthStore((s) => s.username);

  const [album, setAlbum] = useState<SharedAlbumInfo | null>(null);
  const [notFound, setNotFound] = useState(false);
  const [photos, setPhotos] = useState<SharedAlbumPhoto[]>([]);
  const [members, setMembers] = useState<SharedAlbumMember[]>([]);
  const [loading, setLoading] = useState(true);
  const [showMembers, setShowMembers] = useState(false);
  const [shareUsers, setShareUsers] = useState<ShareUser[]>([]);
  const [showSharePicker, setShowSharePicker] = useState(false);
  const [pendingRemove, setPendingRemove] = useState<SharedAlbumPhoto | null>(null);
  const [confirm, setConfirm] = useState<"leave" | "delete" | null>(null);
  const [busy, setBusy] = useState(false);

  const isOwner = album?.is_owner ?? false;

  const fail = useCallback((what: string, err: unknown) => {
    console.error(`[SharedAlbumDetail] ${what} failed (album ${albumId})`, err);
    toast.error(getErrorMessage(err));
  }, [albumId]);

  const loadAlbum = useCallback(async () => {
    if (!albumId) return;
    setLoading(true);
    try {
      const albums = await api.sharing.listAlbums();
      const found = albums.find((a) => a.id === albumId) ?? null;
      setAlbum(found);
      // Not listed = deleted, or the caller left / was removed.
      setNotFound(found === null);
      if (!found) return;
      const [photoList, memberList] = await Promise.all([
        api.sharing.listPhotos(albumId),
        api.sharing.listMembers(albumId),
      ]);
      setPhotos(photoList);
      setMembers(memberList);
    } catch (err: unknown) {
      fail("load", err);
    } finally {
      setLoading(false);
    }
  }, [albumId, fail]);

  useEffect(() => {
    void loadAlbum();
  }, [loadAlbum]);

  useScrollMemory(pathname, photos.length > 0);

  const slides = useMemo(() => sharedSlides(photos), [photos]);
  const slideshow = usePhotoSlideshow(slides);
  const slideUrl = useCallback(
    (ref: string) => sharedMediaUrl(ref, "file", useAuthStore.getState().accessToken),
    [],
  );

  async function removePhoto(photo: SharedAlbumPhoto) {
    setBusy(true);
    try {
      await api.sharing.removePhoto(albumId!, photo.id);
      setPhotos((prev) => prev.filter((p) => p.id !== photo.id));
      toast.success("Removed from album");
    } catch (err: unknown) {
      fail(`remove ${photo.id}`, err);
    } finally {
      setBusy(false);
      setPendingRemove(null);
    }
  }

  async function leaveAlbum() {
    const me = myMemberUserId(members, username);
    if (!me) {
      console.error(`[SharedAlbumDetail] leave: ${username ?? "(no user)"} is not in the member list of ${albumId}`);
      toast.error("Couldn't find you in this album's members");
      setConfirm(null);
      return;
    }
    setBusy(true);
    try {
      await api.sharing.removeMember(albumId!, me);
      toast.success(`Left ${album?.name ?? "the album"}`);
      navigate("/albums");
    } catch (err: unknown) {
      fail("leave", err);
    } finally {
      setBusy(false);
      setConfirm(null);
    }
  }

  async function deleteAlbum() {
    setBusy(true);
    try {
      await api.sharing.deleteAlbum(albumId!);
      toast.success(`Deleted ${album?.name ?? "the album"}`);
      navigate("/albums");
    } catch (err: unknown) {
      fail("delete", err);
    } finally {
      setBusy(false);
      setConfirm(null);
    }
  }

  async function openSharePicker() {
    try {
      setShareUsers(await api.sharing.listUsers());
      setShowSharePicker(true);
    } catch (err: unknown) {
      fail("list users", err);
    }
  }

  async function addMember(userId: string) {
    try {
      await api.sharing.addMember(albumId!, userId);
      setShowSharePicker(false);
      await loadAlbum();
    } catch (err: unknown) {
      fail("add member", err);
    }
  }

  async function removeMember(userId: string) {
    try {
      await api.sharing.removeMember(albumId!, userId);
      // Their photos leave the album with them (hidden, not deleted).
      await loadAlbum();
    } catch (err: unknown) {
      fail("remove member", err);
    }
  }

  if (!albumId) {
    return <p className="p-4 text-red-600">Invalid album ID</p>;
  }

  if (notFound) {
    return (
      <div className="min-h-screen bg-canvas">
        <AppHeader />
        <main className="p-4">
          <DetailHeader backTo="/albums" title="Shared album" />
          <p className="text-fg-muted text-center py-12">
            This shared album is gone, or you're no longer a member.
          </p>
        </main>
      </div>
    );
  }

  return (
    <div className="min-h-screen bg-canvas">
      <AppHeader />

      <main className="p-4">
        <DetailHeader
          backTo="/albums"
          title={album?.name || "Shared Album"}
          actions={
            <>
              <button
                onClick={() => setShowMembers(!showMembers)}
                title="Members"
                className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-md text-sm font-medium transition-all duration-200 text-fg-muted bg-white dark:bg-white/10 border border-edge hover:bg-surface-sunken dark:hover:bg-white/20 shadow-sm"
              >
                <AppIcon name="shared" />
                <span>{members.length}</span>
              </button>
              {isOwner && !isBackupServer && (
                <button
                  onClick={openSharePicker}
                  className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-md text-sm font-medium transition-all duration-200 text-fg-muted bg-white dark:bg-white/10 border border-edge hover:bg-surface-sunken dark:hover:bg-white/20 shadow-sm"
                >
                  <svg className="w-4 h-4" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
                    <path strokeLinecap="round" strokeLinejoin="round" d="M19 7.5v3m0 0v3m0-3h3m-3 0h-3m-2.25-4.125a3.375 3.375 0 11-6.75 0 3.375 3.375 0 016.75 0zM4 19.235v-.11a6.375 6.375 0 0112.75 0v.109A12.318 12.318 0 0110.374 21c-2.331 0-4.512-.645-6.374-1.766z" />
                  </svg>
                  <span className="hidden sm:inline">Add Member</span>
                </button>
              )}
              {album && (
                <AlbumMenu
                  items={albumMenuItems(isOwner ? "shared-owner" : "shared-member", {
                    slides: slideshow.totalSlides,
                    items: photos.length,
                    readOnly: isBackupServer,
                  })}
                  on={{
                    slideshow: () => slideshow.start(0),
                    leave: () => setConfirm("leave"),
                    delete: () => setConfirm("delete"),
                  }}
                />
              )}
            </>
          }
        >
          <SlideshowTriggers slideshow={slideshow} />
        </DetailHeader>

        {album && !isOwner && (
          <p className="text-xs text-fg-muted mb-3">Shared by {album.owner_username}</p>
        )}

        {showMembers && (
          <div className="card mb-4 p-4">
            <h3 className="text-sm font-semibold mb-2">Members</h3>
            {members.length === 0 && <p className="text-sm text-fg-muted">No members yet.</p>}
            <ul className="space-y-1">
              {members.map((m) => (
                <li key={m.id} className="flex items-center justify-between text-sm py-1">
                  <span>{m.username}</span>
                  {isOwner && !isBackupServer && (
                    <button
                      onClick={() => removeMember(m.user_id)}
                      className="text-red-500 hover:text-red-700 text-xs"
                    >
                      Remove
                    </button>
                  )}
                </li>
              ))}
            </ul>
          </div>
        )}

        {showSharePicker && (
          <SharePickerModal
            title="Add Member"
            users={shareUsers}
            onPick={(id) => addMember(id)}
            onClose={() => setShowSharePicker(false)}
          />
        )}

        {pendingRemove && (
          <ConfirmDialog
            title="Remove from album?"
            body={`"${pendingRemove.filename}" leaves this shared album. The photo itself is not deleted.`}
            confirmLabel="Remove"
            cancelLabel="Cancel"
            busy={busy}
            busyLabel="Removing…"
            onCancel={() => setPendingRemove(null)}
            onConfirm={() => void removePhoto(pendingRemove)}
          />
        )}

        {confirm === "leave" && (
          <ConfirmDialog
            title={`Leave ${album?.name ?? "this album"}?`}
            body="You won't see this album any more, and the photos you added are hidden from it until the owner adds you again."
            confirmLabel="Leave"
            cancelLabel="Cancel"
            tone="danger"
            busy={busy}
            busyLabel="Leaving…"
            onCancel={() => setConfirm(null)}
            onConfirm={() => void leaveAlbum()}
          />
        )}

        {confirm === "delete" && (
          <ConfirmDialog
            title={`Delete ${album?.name ?? "this album"}?`}
            body={`Every member loses access. The ${photos.length} photo${photos.length === 1 ? "" : "s"} in it are not deleted.`}
            confirmLabel="Delete"
            cancelLabel="Cancel"
            tone="danger"
            busy={busy}
            busyLabel="Deleting…"
            onCancel={() => setConfirm(null)}
            onConfirm={() => void deleteAlbum()}
          />
        )}

        {loading && photos.length === 0 ? (
          <p className="text-fg-muted text-center py-12">Loading…</p>
        ) : photos.length === 0 ? (
          <div className="text-center py-12 border-2 border-dashed border-edge-strong rounded-lg">
            <p className="text-fg-muted mb-2">No photos in this shared album yet</p>
            <p className="text-fg-muted text-sm">
              Select photos in your library, then Add to album → Shared albums
            </p>
          </div>
        ) : (
          <JustifiedGrid
            items={photos}
            getAspectRatio={(p) => getEffectiveAspectRatio(p.width, p.height, p.crop_metadata)}
            getKey={(p) => p.id}
            renderItem={(photo) => (
              <SharedTile
                photo={photo}
                thumbUrl={sharedMediaUrl(photo.photo_ref, "thumb", accessToken)}
                onOpen={() =>
                  navigate(`/shared/${albumId}/photo/${photo.photo_ref}`, { state: { items: photos } })
                }
                onRemove={photo.can_remove && !isBackupServer ? () => setPendingRemove(photo) : undefined}
              />
            )}
          />
        )}
      </main>

      <SlideshowHost slideshow={slideshow} remoteUrl={slideUrl} />
    </div>
  );
}
