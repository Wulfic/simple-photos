/**
 * Shared albums API client — create albums, manage members, and add/remove
 * photos from shared albums visible to multiple users.
 *
 * Maps to server routes: `/api/sharing/*`.
 */
import { request } from "./core";
import type {
  SharedAlbumInfo,
  SharedAlbumMember,
  SharedAlbumPhoto,
  SharedBatchResult,
} from "../types/sharing";

/** Server cap on one batch add (`MAX_BATCH_REFS`). */
export const SHARED_BATCH_MAX = 500;

// ── Shared Albums API ────────────────────────────────────────────────────────

export const sharingApi = {
  /** List shared albums the user owns or is a member of */
  listAlbums: () => request<SharedAlbumInfo[]>("/sharing/albums"),

  /** Create a new shared album */
  createAlbum: (name: string) =>
    request<{ id: string; name: string; created_at: string }>(
      "/sharing/albums",
      {
        method: "POST",
        body: JSON.stringify({ name }),
      }
    ),

  /** Delete a shared album (owner only) */
  deleteAlbum: (albumId: string) =>
    request<void>(`/sharing/albums/${albumId}`, { method: "DELETE" }),

  /** List members of a shared album */
  listMembers: (albumId: string) =>
    request<SharedAlbumMember[]>(`/sharing/albums/${albumId}/members`),

  /** Add a member to a shared album */
  addMember: (albumId: string, userId: string) =>
    request<{ member_id: string; user_id: string }>(
      `/sharing/albums/${albumId}/members`,
      {
        method: "POST",
        body: JSON.stringify({ user_id: userId }),
      }
    ),

  /**
   * Remove a member (owner), or leave the album (a member passing their own
   * user id). A departed member's photos are hidden from the album, not deleted.
   */
  removeMember: (albumId: string, userId: string) =>
    request<void>(`/sharing/albums/${albumId}/members/${userId}`, {
      method: "DELETE",
    }),

  /** List photos in a shared album (grid order, with grid fields) */
  listPhotos: (albumId: string) =>
    request<SharedAlbumPhoto[]>(`/sharing/albums/${albumId}/photos`),

  /**
   * Add the caller's own library photos (server photo ids) — at most
   * {@link SHARED_BATCH_MAX} per call; `addPhotosToSharedAlbum` chunks.
   */
  addPhotos: (albumId: string, photoRefs: string[]) =>
    request<SharedBatchResult>(`/sharing/albums/${albumId}/photos/batch`, {
      method: "POST",
      body: JSON.stringify({ photo_refs: photoRefs }),
    }),

  /** Remove a photo from a shared album (album owner, or whoever added it) */
  removePhoto: (albumId: string, entryId: string) =>
    request<void>(`/sharing/albums/${albumId}/photos/${entryId}`, {
      method: "DELETE",
    }),

  /** List all users for the member picker */
  listUsers: () =>
    request<Array<{ id: string; username: string }>>("/sharing/users"),
};
