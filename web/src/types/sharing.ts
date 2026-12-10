/**
 * Shared types for album sharing and collaboration.
 */

/** A user that an album can be shared with. */
export type ShareUser = { id: string; username: string };

/** `GET /api/sharing/albums` row. */
export interface SharedAlbumInfo {
  id: string;
  name: string;
  owner_username: string;
  is_owner: boolean;
  photo_count: number;
  member_count: number;
  /** First photo in grid order, `null` when the album shows nothing (Q12b). */
  cover_photo_ref: string | null;
  created_at: string;
}

/** `GET /api/sharing/albums/:id/members` row. */
export interface SharedAlbumMember {
  id: string;
  user_id: string;
  username: string;
  added_at: string;
}

/**
 * `GET /api/sharing/albums/:id/photos` row — only photos the caller can fetch,
 * in grid order (date taken, newest first). Media is served by the server at
 * `/api/photos/{photo_ref}/file|thumb` to the owner AND every member.
 */
export interface SharedAlbumPhoto {
  /** Album entry id — what removal takes. */
  id: string;
  /** Server photo id. */
  photo_ref: string;
  ref_type: string;
  added_at: string;
  added_by_user_id: string | null;
  added_by_username: string | null;
  owner_user_id: string;
  filename: string;
  mime_type: string;
  media_type: string;
  width: number;
  height: number;
  taken_at: string | null;
  created_at: string;
  duration_secs: number | null;
  photo_subtype: string | null;
  crop_metadata: string | null;
  /** The caller owns the album or added this photo. */
  can_remove: boolean;
}

/** One photo the batch add did not take, and why. */
export interface SharedBatchRefusal {
  photo_ref: string;
  /** `not_owned` = missing or someone else's; `secure` = in a Secure Gallery. */
  reason: "not_owned" | "secure";
}

/** `POST /api/sharing/albums/:id/photos/batch` response. */
export interface SharedBatchResult {
  added: number;
  already: number;
  refused: SharedBatchRefusal[];
}
