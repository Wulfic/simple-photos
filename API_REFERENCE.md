# Simple Photos — Complete API Reference

All endpoints are prefixed with `/api` unless noted. Auth = `Authorization: Bearer <access_token>`. Admin = auth + admin role. Rate-limited endpoints noted with ⏱.

---

## Health

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/health` | None | — | `{ status: "ok", service: "simple-photos", version }` |
| `GET` | `/api/health` | None | — | same as `/health` — legacy alias kept for compose files written by `install.sh` / `install.ps1` |

---

## Setup (public — only work when 0 users exist, except `/setup/status`)

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/setup/status` | None | — | `{ setup_complete: bool, registration_open: bool, version: string }` |
| `POST` | `/api/setup/init` | None (0 users) | `{ username, password }` | **201** `{ user_id, username, message }` |
| `GET` | `/api/setup/discover` | None (0 users) | — | `{ servers: [{ address, name, version }] }` |
| `POST` | `/api/setup/pair` | None (0 users) | `{ main_server_url, username, password }` | **201** `{ message, user_id, username, access_token, refresh_token, main_server_url }` |
| `POST` | `/api/setup/verify-backup` | None (0 users) | `{ address, username, password }` | `{ address, name, version, api_key?, photo_count }` |

---

## Auth ⏱

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `POST` | `/api/auth/register` | None ⏱ | `{ username, password }` | **201** `{ user_id, username }` |
| `POST` | `/api/auth/login` | None ⏱ | `{ username, password }` | `{ access_token, refresh_token, expires_in }` OR `{ requires_totp: true, totp_session_token }` |
| `POST` | `/api/auth/login/totp` | None ⏱ | `{ totp_session_token, totp_code?, backup_code? }` | `{ access_token, refresh_token, expires_in }` |
| `POST` | `/api/auth/refresh` | None ⏱ | `{ refresh_token }` | `{ access_token, refresh_token, expires_in }` |
| `POST` | `/api/auth/logout` | None ⏱ | `{ refresh_token }` | **204** |
| `PUT` | `/api/auth/password` | Bearer ⏱ | `{ current_password, new_password }` | **200** |
| `POST` | `/api/auth/verify-password` | Bearer ⏱ | `{ password }` | **200** |

### 2FA

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/auth/2fa/status` | Bearer | — | `{ totp_enabled: bool }` |
| `POST` | `/api/auth/2fa/setup` | Bearer | — | `{ otpauth_uri, backup_codes: [string] }` |
| `POST` | `/api/auth/2fa/confirm` | Bearer ⏱ | `{ totp_code }` | **200** |
| `POST` | `/api/auth/2fa/disable` | Bearer ⏱ | `{ totp_code }` | **204** |

---

## Blobs

| Method | Path | Auth | Request Body | Headers | Response |
|--------|------|------|-------------|---------|----------|
| `POST` | `/api/blobs` | Bearer | raw bytes (streaming) | `x-blob-type` (photo\|gif\|video\|audio\|thumbnail\|video_thumbnail\|album_manifest), `x-client-hash` (SHA-256 hex), `x-content-hash` (pre-encryption hash) | **201** `{ blob_id, upload_time, size }` |
| `GET` | `/api/blobs` | Bearer | — | Query: `blob_type`, `after`, `limit` | `{ blobs: [{ id, blob_type, size_bytes, client_hash, upload_time, content_hash }], next_cursor? }` |
| `GET` | `/api/blobs/{id}` | Bearer | — | Supports `Range`, `If-None-Match` → ETag/304 | binary stream (`application/octet-stream`) |
| `DELETE` | `/api/blobs/{id}` | Bearer | — | — | **204** |
| `GET` | `/api/blobs/{id}/thumb` | Bearer | — | — | binary stream (thumbnail via `encrypted_thumb_blob_id` join) |

---

## Photos

| Method | Path | Auth | Request Body / Headers | Response |
|--------|------|------|----------------------|----------|
| `GET` | `/api/photos` | Bearer | Query: `after`, `limit`, `media_type`, `favorites_only` | `{ photos: [PhotoRecord], next_cursor? }` |
| `POST` | `/api/photos/register` | Bearer | `{ filename, file_path, mime_type, media_type?, size_bytes, width?, height?, duration_secs?, taken_at?, latitude?, longitude? }` | **201** `{ photo_id, thumb_path, photo_hash }` |
| `POST` | `/api/photos/register-encrypted` | Bearer | `{ filename, mime_type, media_type?, width?, height?, duration_secs?, taken_at?, latitude?, longitude?, encrypted_blob_id, encrypted_thumb_blob_id?, photo_hash?, photo_subtype?, burst_id?, motion_video_blob_id?, camera_model? }` | **201** `{ photo_id }`, or **200** `{ photo_id, duplicate: true, encrypted_blob_id, encrypted_thumb_blob_id }` when a photo already holds this blob or `photo_hash` — the blob ids are the **existing** photo's, and a client must record those, not the ones it just uploaded |
| `POST` | `/api/photos/lookup-hashes` | Bearer | `{ hashes: [photo_hash, …] }` (≤ 500, each 1–128 chars) | **200** `{ matches: { <photo_hash>: { photo_id, encrypted_blob_id, encrypted_thumb_blob_id } } }` — only this user's photos that have an encrypted blob; a miss is absent. Read-only: ask before uploading, adopt a hit instead of sending bytes. **400** over the limit |
| `POST` | `/api/photos/upload` | Bearer | raw bytes; Headers: `X-Filename`, `X-Mime-Type`, optional `X-Source-Album`, `X-Source-Album-Title` | **201** `{ photo_id, filename, file_path, size_bytes, photo_hash }` (or **200** with existing record if hash dedup matches) |
| `GET` | `/api/photos/{id}/file` | Bearer | — | streaming file; supports Range, ETag, 304 |
| `GET` | `/api/photos/{id}/thumb` | Bearer | — | `image/jpeg` stream; or **202** `{ status: "pending" }` |
| `GET` | `/api/photos/{id}/web` | Bearer | — | streaming file (same as `/file` — only browser-native formats are stored) |
| `GET` | `/api/photos/{id}/source-file` | Bearer | — | the **original unconverted** upload, `Content-Disposition: attachment`; **404** if the photo was never converted |
| `GET` | `/api/photos/{id}/motion-video` | Bearer | — | `video/mp4` — the embedded clip of a motion photo; **400** if the photo is not one |
| `PUT` | `/api/photos/{id}/favorite` | Bearer | — | `{ id, is_favorite }` |
| `PUT` | `/api/photos/{id}/crop` | Bearer | `{ crop_metadata?: string (JSON) }` | `{ id, crop_metadata }` |
| `DELETE` | `/api/photos/{id}` | Bearer | — | **204** (soft-deletes to trash) |

**PhotoRecord fields:** `id, filename, file_path, mime_type, media_type, size_bytes, width, height, duration_secs, taken_at, latitude, longitude, thumb_path, created_at, is_favorite, crop_metadata, camera_model, photo_hash`

> **Secure-album gate and caching, for every media route above.** All five
> projections of a photo — `/file`, `/source-file`, `/thumb` (and its
> `/thumbnail` alias), `/web`, `/motion-video` — plus `/api/blobs/{id}` and
> `/api/blobs/{id}/thumb` serve secure-gallery content over the **same URLs** as
> ordinary content. When the item is in a secure album they additionally require
> the unlock token, as `x-gallery-token` or `?gallery_token=` (the query form
> exists because `<img>`/`<video>` cannot set headers); without it they answer
> **401**, and a genuine **404** still takes precedence so the gate is not an
> existence oracle.
>
> The response's `Cache-Control` states which kind of content was served:
> `private, max-age=86400` for a photo projection, `private, max-age=31536000,
> immutable` for a content-addressed blob, and **`no-store, no-cache,
> must-revalidate` whenever the item is in a secure album** — a browser cache
> entry would outlive both the unlock token and the session. Every other `/api/`
> response is `no-store`. Clients should treat the header as authoritative
> rather than caching media by URL shape.

**Upload album headers:** a client that can see the folder a file came from (the
web Import page's folder picker) declares its Google Takeout album with
`X-Source-Album` (the folder name) and optionally `X-Source-Album-Title` (the real
title from that folder's `metadata.json`). Both values are **percent-encoded** —
header values are bytes, so a non-Latin-1 album name cannot be sent raw. The
server percent-decodes, sanitises them like any user-typed album name, and
rejects Google's date/container folders. Membership is recorded even when the
upload hash-dedups to an existing photo, because Takeout ships the same bytes in
every album folder a photo belongs to. An upload carrying `X-Source-Album` is
never deferred for background conversion (there would be no photo row to attach
the membership to).

### Takeout Source Albums

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/photos/source-albums` | Bearer | — | `{ albums: [{ name, title, source, photo_ids: [string] }] }` |
| `POST` | `/api/photos/source-albums/dismiss` | Bearer | `{ album_id }` | `{ dismissed: bool, name: string \| null }` |

The authoritative `album → [photo_id]` mapping captured at import time, keyed by
photo id (so it survives filename collisions and `-edited` dedup). Not
admin-gated — each user reads only their own. Regular albums are end-to-end
encrypted manifests the server cannot build, so clients materialize them from
this mapping; see the album-name/title semantics under **Admin — Import**.

Clients derive each album's local id deterministically as
`"src-" + sha256_hex("<source> <name>")` — from `name` (the folder), never
`title` — so web and Android converge on one album instead of two.

`dismiss` tombstones an album the user deleted. Reconstruction is otherwise
unstoppable: deleting a reconstructed album removes it locally, and the next
rebuild recreates it from this same untouched mapping, on every device. The
tombstone filters the album out of `GET /source-albums`, so every client honours
the deletion without knowing tombstones exist. `album_id` is the local `src-…`
id; the server recomputes the hash over the caller's own albums to resolve it
back to `(source, name)`, which is why a retitle can't resurrect a dismissed
album and one user can never dismiss another's. `dismissed: false` means the id
matched no source album (an ordinary user-created album) — not an error.
Membership and photos are untouched.

### Encrypted Sync

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/photos/encrypted-sync` | Bearer | Query: `after`, `limit` | `{ photos: [{ id, filename, mime_type, media_type, size_bytes, width, height, duration_secs, taken_at, created_at, encrypted_blob_id, encrypted_thumb_blob_id, is_favorite, crop_metadata, photo_hash }], next_cursor? }` |

### Date Repair (batch, dry run by default)

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `POST` | `/api/photos/dates/repair` | Bearer | `{ dry_run?: bool (default true), items: [{ photo_id, taken_at (RFC 3339), expect_taken_at: string \| null }] }` (1–500 items) | `{ dry_run, batch_id?, counts: { change, unchanged, stale, not_found, protected }, items: [{ photo_id, outcome, current_taken_at?, new_taken_at }] }` |
| `POST` | `/api/photos/dates/repair/undo` | Bearer | `{ dry_run?: bool (default true), batch_id }` | `{ dry_run, batch_id, counts, items: [{ photo_id, outcome, current_taken_at?, restore_taken_at? }] }` — **404** if no un-undone batch |

Only `dry_run: false` writes. `expect_taken_at` is required (compare-and-set: a row
holding a different instant is `stale` and left alone; `null` = the column is NULL).
Another user's photo is `not_found`. A server-file row (non-empty `file_path`: web upload,
Takeout, library scan) is `protected` — its date came from the file. Refused (400): empty list, > 500 items, duplicate
`photo_id`, a date ≤ 1970-01-01 or > now + 1 day. An applied call that changes ≥ 1 row
returns a `batch_id`; undo restores `taken_at`, `photo_year`, `photo_month` and
`taken_at_offset` exactly, skipping rows edited since (`stale`), once per batch.

### Edit Copies & Duplicates

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `POST` | `/api/photos/{id}/duplicate` | Bearer | `{ crop_metadata?: string }` | **201** `{ id, source_photo_id, filename, crop_metadata }` |
| `POST` | `/api/photos/{id}/copies` | Bearer | `{ name?, edit_metadata: string (JSON) }` | `{ id, photo_id, name, edit_metadata }` |
| `GET` | `/api/photos/{id}/copies` | Bearer | — | `{ copies: [{ id, name, edit_metadata, created_at }] }` |
| `DELETE` | `/api/photos/{id}/copies/{copy_id}` | Bearer | — | `{ ok: true }` |



---

## Trash (30-day retention)

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/trash` | Bearer | Query: `after`, `limit` | `{ items: [TrashItem], next_cursor? }` |
| `DELETE` | `/api/trash` | Bearer | — | `{ deleted, message }` |
| `DELETE` | `/api/trash/{id}` | Bearer | — | **204** (permanent delete) |
| `POST` | `/api/trash/{id}/restore` | Bearer | — | **204** |
| `GET` | `/api/trash/{id}/thumb` | Bearer | — | `image/jpeg` stream |
| `POST` | `/api/blobs/{id}/trash` | Bearer | `{ filename, mime_type, media_type?, size_bytes?, width?, height?, duration_secs?, taken_at?, thumbnail_blob_id? }` | `{ trash_id, expires_at }` |

**TrashItem fields:** `id, photo_id, filename, file_path, mime_type, media_type, size_bytes, width, height, duration_secs, taken_at, latitude, longitude, thumb_path, deleted_at, expires_at, encrypted_blob_id, thumbnail_blob_id`

---

## Secure Galleries

| Method | Path | Auth | Request Body / Headers | Response |
|--------|------|------|----------------------|----------|
| `GET` | `/api/galleries/secure` | Bearer | — | `{ galleries: [{ id, name, created_at, item_count }] }` |
| `POST` | `/api/galleries/secure` | Bearer | `{ name }` | **201** `{ gallery_id, name }` |
| `POST` | `/api/galleries/secure/unlock` | Bearer | `{ password }` | `{ gallery_token, expires_in }` |
| `GET` | `/api/galleries/secure/blob-ids` | Bearer | — | `{ blob_ids: [string] }` |
| `DELETE` | `/api/galleries/secure/{id}` | Bearer | — | **204** |
| `GET` | `/api/galleries/secure/{id}/items` | Bearer | Header: `x-gallery-token` | `{ items: [SecureItem] }` |
| `GET` | `/api/galleries/secure/items` | Bearer | Header: `x-gallery-token` | `{ items: [SecureItem] }` (every album; adds `gallery_name`) |
| `POST` | `/api/galleries/secure/{id}/items` | Bearer | `{ blob_id }` | **201** `{ item_id, new_blob_id, adopted? }` — **409** if already in *this* album |
| `DELETE` | `/api/galleries/secure/{id}/items/{item_id}` | Bearer | — | **204** (drops the membership; bytes and hiding survive while another album holds it) |

**SecureItem fields:** `id, blob_id, added_at, gallery_id, gallery_name?,
galleries, encrypted_thumb_blob_id, width, height, media_type, photo_subtype,
burst_id, duration_secs, motion_video_blob_id, crop_metadata, renditions, taken_at,
filename` — `taken_at` is the date the feed is ordered by (newest first); `filename`
is the photo's name, for a client-side Name sort (N9).

> **A photo may be in several secure albums (Z1).** `gallery_id` names the album
> this row is filed in — on the aggregate feed that is the *oldest* membership,
> because the feed collapses the others into one tile. `galleries` is the full
> set, `[{ id, name }]`, **oldest membership first**, and both feeds publish it
> with the same meaning; `gallery_name` is the singular legacy field and is set
> only by the aggregate `/items` feed.
>
> Read `galleries` before confirming a removal. `DELETE …/items/{item_id}` drops
> **one membership**: with siblings remaining, the clone's bytes are kept and the
> original stays hidden from the main gallery; only the last removal un-secures
> the photo. A client that tells the user "this returns to your regular gallery"
> without checking is stating something false about hidden media. An empty or
> absent array means *unknown* (a pre-Z1 server) — it does not mean "no other
> album", and must not be read as licence to make that promise.
>
> The subtype/burst/duration/motion fields are read from the **hidden**
> original**, not the clone — see `list_gallery_items` — which is what lets the
> secure viewer play videos, pan panoramas and collapse bursts like the main
> gallery does. `crop_metadata` is the opposite: it lives on the item itself
> (#31) so a secure edit never leaks back onto the original.
>
> `renditions` is the #49 ladder of the hidden video, same shape as on a sync
> record (`[{ short_edge, width, height, is_source, blob_id, codec, size_bytes }]`,
> highest first). **Empty is the normal case and means "draw no picker".** It is
> non-empty only for a video secured *after* its rungs were generated — rung
> generation is gated on gallery eligibility, so securing first means no ladder
> is ever produced. The rung `blob_id`s belong to the hidden original and are
> gated by the same unlock token this listing required, so fetching one via
> `GET /api/blobs/{id}` needs `x-gallery-token` (or `?gallery_token=`). The
> `is_source` rung names the *original's* blob, not this item's clone: treat
> "Original" as "the item's own payload", never as a blob to fetch.

---

## Shared Albums

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/sharing/albums` | Bearer | — | `[{ id, name, owner_username, is_owner, photo_count, member_count, created_at }]` |
| `POST` | `/api/sharing/albums` | Bearer | `{ name }` | **201** `{ id, name, created_at }` |
| `DELETE` | `/api/sharing/albums/{id}` | Bearer (owner) | — | **204** |
| `GET` | `/api/sharing/albums/{id}/members` | Bearer (member) | — | `[{ id, user_id, username, added_at }]` |
| `POST` | `/api/sharing/albums/{id}/members` | Bearer (owner) | `{ user_id }` | **201** `{ member_id, user_id }` |
| `DELETE` | `/api/sharing/albums/{id}/members/{user_id}` | Bearer (owner) | — | **204** |
| `GET` | `/api/sharing/albums/{id}/photos` | Bearer (member) | — | `[{ id, photo_ref, ref_type, added_at }]` |
| `POST` | `/api/sharing/albums/{id}/photos` | Bearer (member) | `{ photo_ref, ref_type: "photo"\|"blob" }` | **201** `{ photo_id }` |
| `DELETE` | `/api/sharing/albums/{album_id}/photos/{photo_id}` | Bearer (member) | — | **204** |
| `GET` | `/api/sharing/users` | Bearer | — | `[{ id, username }]` |

---

## Tags & Search

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/tags` | Bearer | — | `{ tags: [string] }` |
| `GET` | `/api/photos/{id}/tags` | Bearer | — | `{ photo_id, tags: [string] }` |
| `POST` | `/api/photos/{id}/tags` | Bearer | `{ tag }` | **201** |
| `DELETE` | `/api/photos/{id}/tags` | Bearer | `{ tag }` | **204** |
| `GET` | `/api/search` | Bearer | Query: `q`, `limit` | `{ results: [{ id, filename, media_type, mime_type, thumb_path, created_at, taken_at, latitude, longitude, width, height, tags }] }` |

---

## AI Recognition

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/ai/status` | Bearer | — | `{ enabled, gpu_available, photos_processed, photos_pending, face_detections, face_clusters, object_detections, pet_detections, pet_clusters, face_model_loaded, object_model_loaded, degraded_mode, allow_heuristic_fallback }` |
| `POST` | `/api/ai/toggle` | Bearer | `{ enabled }` | **200** |
| `POST` | `/api/ai/reprocess` | Bearer | `{ photo_ids?: [string] }` | `{ cleared, message }` |
| `GET` | `/api/ai/faces` | Bearer | — | `[{ id, label, photo_count, representative, rep_bbox_x, rep_bbox_y, rep_bbox_w, rep_bbox_h, created_at, updated_at }]` |
| `POST` | `/api/ai/faces/merge` | Bearer | `{ cluster_ids: [i64], label?: string }` — `cluster_ids[0]` remains; ids distinct, ≥ 2, ≤ 100 | `{ merged_into, photo_count, merge_id, label, faces_moved }` · **400** duplicate / unknown id (nothing changed) |
| `POST` | `/api/ai/faces/merge/undo` | Bearer | `{ merge_id }` | `{ merge_id, restored_clusters, restored_faces, skipped_faces, target_label_restored }` · **404** unknown · **409** already undone / target gone |
| `GET` | `/api/ai/faces/suggestions` | Bearer | — | `[{ target: <face cluster>, other: <face cluster>, similarity }]` — "Same person?" pairs, best first (O2) |
| `POST` | `/api/ai/faces/suggestions/dismiss` | Bearer | `{ a, b }` | **204** — "Not the same"; never suggested again |
| `POST` | `/api/ai/faces/split` | Bearer | `{ detection_ids: [i64] }` | **200** |
| `GET` | `/api/ai/faces/{cluster_id}/photos` | Bearer | — | `[{ id, photo_id, cluster_id, bbox_x, bbox_y, bbox_w, bbox_h, confidence, created_at }]` |
| `PUT` | `/api/ai/faces/{cluster_id}/name` | Bearer | `{ name }` | **200** |
| `GET` | `/api/ai/objects` | Bearer | — | `[{ class_name, photo_count, avg_confidence }]` |
| `GET` | `/api/ai/objects/{class_name}/photos` | Bearer | — | `[{ id, photo_id, class_name, confidence, bbox_x, bbox_y, bbox_w, bbox_h, created_at }]` |
| `GET` | `/api/ai/pets` | Bearer | — | `[{ id, label, species, photo_count, representative, rep_bbox_x, rep_bbox_y, rep_bbox_w, rep_bbox_h, created_at, updated_at }]` |
| `POST` | `/api/ai/pets/merge` | Bearer | `{ cluster_ids: [i64], label?: string }` (as faces) | as faces |
| `POST` | `/api/ai/pets/merge/undo` | Bearer | `{ merge_id }` | as faces |
| `GET` | `/api/ai/pets/suggestions` | Bearer | — | `[{ target: <pet cluster>, other: <pet cluster>, similarity }]` — "Same pet?" pairs, same species, best first; empty until the library is rebuilt (O3) |
| `POST` | `/api/ai/pets/suggestions/dismiss` | Bearer | `{ a, b }` | **204** — "Not the same"; never suggested again |
| `POST` | `/api/ai/pets/rebuild` | Admin | `{ dry_run?: bool (default true), expect_changed?: usize, threshold?: f32 (0.30–0.95, default 0.70) }` — acts on the caller's library | `{ dry_run, batch_id, summary: { threshold, new_detections, old_detections, changed, photos_with_pets_before/after, pets_before/after, largest_before/after, new_pets, pets_removed, named: [{ id, label, species, photos_before, photos_after, shared_photos }], names_lost, top_groups: [{ species, photos, label }], backfill_remaining } }` · **400** apply without `expect_changed` / bad threshold · **409** count changed, backfill unfinished, or already rebuilt |
| `POST` | `/api/ai/pets/rebuild/undo` | Admin | `{ batch_id, dry_run?: bool (default true) }` | `{ dry_run, restored, unplaced, pets_restored, names_dropped }` · **404** unknown / already undone · **409** a pet merge was made after the rebuild (undo it first) |
| `GET` | `/api/ai/pets/{cluster_id}/photos` | Bearer | — | `[{ id, photo_id, cluster_id, species, confidence, created_at }]` |
| `PUT` | `/api/ai/pets/{cluster_id}/name` | Bearer | `{ name }` | **200** |

> List endpoints return **bare JSON arrays**, not wrapper objects. Cluster
> ids are numeric (`i64`); `representative` is a photo id usable with
> `/api/photos/{id}/thumb`.
>
> On both cluster lists, `representative` is resolved to a photo the caller may
> actually render — a detection sitting on a secure-album photo is skipped. A
> cluster with no eligible photo at all is **not listed** (it used to list with a
> `null` representative). The three `…/photos` drill-downs likewise omit
> detections on secure-album photos, and stay one row per **detection** — a
> photo with two faces of one person appears twice, so de-duplicate `photo_id`
> before keying a grid on it. The four `rep_bbox_*` are that
> photo's detection box, normalised 0–1 against the whole image, for framing the
> tile; all four are `null` together whenever no box resolved, so treat a missing
> width/height as "draw a plain crop" rather than substituting a default.

---

## Geolocation & Timeline

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/settings/geo` | Bearer | — | `{ enabled, scrub_on_upload, photos_with_location, photos_without_location, unique_countries, unique_cities }` |
| `POST` | `/api/settings/geo` | Bearer | `{ enabled?, scrub_on_upload? }` | **200** (empty body) |
| `GET` | `/api/geo/locations` | Bearer | — | `[{ city, state, country, country_code, photo_count }]` |
| `GET` | `/api/geo/locations/{country}/{city}` | Bearer | — | `[PhotoSummary]` |
| `GET` | `/api/geo/countries` | Bearer | — | `[{ country, country_code, photo_count }]` |
| `GET` | `/api/geo/map` | Bearer | — | `[PhotoSummary]` |
| `GET` | `/api/geo/timeline` | Bearer | — | `[{ year, photo_count }]` |
| `GET` | `/api/geo/timeline/{year}` | Bearer | — | `[{ year, month, photo_count }]` |
| `GET` | `/api/geo/timeline/{year}/{month}` | Bearer | — | `[PhotoSummary]` |
| `GET` | `/api/geo/memories` | Bearer | — | `[{ id, name, city, country, date_label, photo_count, first_photo_id, first_thumb_path }]` |
| `GET` | `/api/geo/memories/{memory_id}/photos` | Bearer | — | `[PhotoSummary]` |
| `GET` | `/api/geo/trips` | Bearer | — | `[{ id, name, city, state, country, country_code, start_date, end_date, date_label, photo_count, day_count, first_photo_id, first_thumb_path }]` |
| `GET` | `/api/geo/trips/{trip_id}/photos` | Bearer | — | `[PhotoSummary]` |
| `POST` | `/api/geo/scrub` | Bearer | `{ confirm: true }` | `{ scrubbed_photos }` |

**PhotoSummary fields:** `id, filename, thumb_path, taken_at, latitude, longitude`

> List endpoints return **bare JSON arrays**, not wrapper objects.

---

## Library Export

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `POST` | `/api/export` | Bearer | `{ size_limit }` (bytes per zip) | `ExportJob` |
| `GET` | `/api/export/status` | Bearer | — | `{ job: ExportJob, files: [ExportFile] }` |
| `GET` | `/api/export/files` | Bearer | — | `{ files: [ExportFile] }` |
| `GET` | `/api/export/files/{id}/download` | Bearer | — | `application/zip` stream |
| `DELETE` | `/api/export/{job_id}` | Bearer | — | **204** |

**ExportJob fields:** `id, status, size_limit, created_at, completed_at, error`
**ExportFile fields:** `id, job_id, filename, size_bytes, created_at, expires_at, download_url`

---

## Server Activity & Transcode Status

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/status/activity` | Bearer | — | `{ ai, geo, active, ai_progress: { running, active, total, done, pending }, geo_progress: { running, active, total, done, pending, available, downloading } }` |
| `GET` | `/api/admin/conversion-status` | Bearer | — | `{ active, total, done }` |
| `GET` | `/api/transcode/status` | Bearer | — | `{ gpu_available, accel_type, video_encoder, device, gpu_enabled, fallback_to_cpu }` |

---

## Google Photos Import / Metadata

| Method | Path | Auth | Request Body / Headers | Response |
|--------|------|------|----------------------|----------|
| `POST` | `/api/import/metadata` | Bearer | `{ metadata: GooglePhotosMetadata, photo_id?, blob_id? }` | **201** `{ metadata_id, storage_path? }` |
| `POST` | `/api/import/metadata/batch` | Bearer | `{ entries: [{ metadata, photo_id?, blob_id? }] }` | `{ imported, failed, results: [{ index, metadata_id?, error? }] }` |
| `POST` | `/api/import/metadata/upload` | Bearer | raw JSON sidecar bytes; Headers: `X-Photo-Id`, `X-Blob-Id` | **201** `{ metadata_id, storage_path? }` |
| `GET` | `/api/photos/{id}/metadata` | Bearer | — | `{ metadata: [PhotoMetadataRecord], next_cursor? }` |
| `DELETE` | `/api/photos/{id}/metadata` | Bearer | — | **204** |

---

## Client Logs

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `POST` | `/api/client-logs` | Bearer | `{ session_id, entries: [{ level, tag, message, context?, client_ts }] }` | `{ inserted }` |
| `GET` | `/api/admin/client-logs` | Admin | Query: `user_id`, `session_id`, `level`, `after`, `limit` | `{ logs: [{ id, user_id, session_id, level, tag, message, context?, client_ts, created_at }], next_cursor? }` |

---

## Settings

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/settings/storage-stats` | Bearer | — | `{ photo_bytes, photo_count, video_bytes, video_count, other_blob_bytes, other_blob_count, user_total_bytes, fs_total_bytes, fs_free_bytes }` |
| `GET` | `/api/settings/audio-backup` | Bearer | — | `{ audio_backup_enabled: bool }` |

---

## Downloads (public)

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/downloads/android` | None | — | APK binary (`application/vnd.android.package-archive`) or **404** with error JSON |

---

## Admin — User Management

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `POST` | `/api/admin/users` | Admin | `{ username, password, role?: "admin"\|"user" }` | **201** `{ user_id, username, role }` |
| `GET` | `/api/admin/users` | Admin | — | `[{ id, username, role, totp_enabled, created_at }]` |
| `DELETE` | `/api/admin/users/{id}` | Admin | — | **204** |
| `PUT` | `/api/admin/users/{id}/role` | Admin | `{ role: "admin"\|"user" }` | `{ message, user_id, role }` |
| `PUT` | `/api/admin/users/{id}/password` | Admin | `{ new_password }` | `{ message }` |
| `DELETE` | `/api/admin/users/{id}/2fa` | Admin | — | `{ message }` |
| `POST` | `/api/admin/users/{id}/2fa/setup` | Admin | — | `{ otpauth_uri, backup_codes }` |
| `POST` | `/api/admin/users/{id}/2fa/confirm` | Admin | `{ totp_code }` | `{ message }` |

---

## Admin — Storage & Server Config

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/admin/storage` | Admin | — | `{ storage_path, message }` |
| `PUT` | `/api/admin/storage` | Admin | `{ path }` | `{ storage_path, message }` |
| `GET` | `/api/admin/browse` | Admin | Query: `path` | `{ current_path, parent_path?, directories: [{ name, path }], writable }` |
| `GET` | `/api/admin/port` | Admin | — | `{ port, message }` |
| `PUT` | `/api/admin/port` | Admin | `{ port: u16 }` | `{ port, message }` |
| `POST` | `/api/admin/restart` | Admin | — | `{ message }` |
| `GET` | `/api/admin/ssl` | Admin | — | `{ enabled, cert_path?, key_path?, message }` |
| `PUT` | `/api/admin/ssl` | Admin | `{ enabled, cert_path?, key_path? }` | `{ enabled, cert_path?, key_path?, message }` |

---

## Admin — Server Import & Scan

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/admin/import/scan` | Admin | Query: `path` | `{ directory, files: [{ name, path, size, mime_type, modified? }], total_size }` |
| `GET` | `/api/admin/import/file` | Admin | Query: `path` | streaming binary |
| `POST` | `/api/admin/photos/scan` | Admin | — | `{ registered, metadata_updated, skipped_audio, message }` |
| `POST` | `/api/admin/photos/auto-scan` | Admin | — | `{ message: "Scan complete", new_count }` |
| `GET` | `/api/admin/import/google-photos/scan` | Admin | Query: `path` | `{ directory, media_files, sidecar_files, paired, unpaired_media: [string], unpaired_sidecars: [string] }` |
| `POST` | `/api/admin/import/google-photos` | Admin | `{ path }` | `{ photos_imported, metadata_imported, albums_recorded, errors: [string] }` |
| `POST` | `/api/admin/import/google-photos/backfill-albums` | Admin | `{ path }` | `{ directory, albums_seen, albums_recorded, albums_retitled, photos_matched, photos_unmatched, shadowed_skipped, errors: [string], errors_total }` |

Album membership is captured at import time into `photo_source_albums`, which
clients read from `GET /api/photos/source-albums` to rebuild album manifests. A
library imported before that capture existed has no membership rows, and
re-scanning cannot repair it — the scan skips already-registered files before the
album code runs. `backfill-albums` is that repair: it re-walks a Takeout tree,
matches files to existing photos by content hash, and records only membership —
no photo or metadata inserts. It is idempotent and safe to re-run.

Each membership carries two names. `album_name` is the Takeout **folder** name
and is the album's identity: clients derive the deterministic album id
`"src-" + sha256(source + " " + album_name)` from it, so it must stay stable even
though Google mangles it on export (special characters → `_`, truncation, `(1)`
collision counters). `album_title` is the album's real Google Photos name, read
from the album folder's own `metadata.json`; it is a **display** name only and is
`null` for older exports that ship no album metadata (clients then fall back to
the folder name). `albums_retitled` counts distinct albums whose title this run
filled in or corrected on rows that already existed — re-running a backfill is how
a library backfilled before titles shipped acquires them.

---

## Admin — Encryption Key

Encryption is always enabled (AES-256-GCM). The client derives a key from the user's credentials and sends it to the server so server-side operations (autoscan) can process photos autonomously.

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `POST` | `/api/admin/encryption/store-key` | Admin | `{ key: string (64-char hex, 32-byte AES-256-GCM key) }` | **200** `{ message: "Encryption key stored" }` |

**Errors:** `400` invalid key format, `401`/`403` not admin.

---

---

## Admin — Backup Servers

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/admin/backup/servers` | Admin | — | `{ servers: [{ id, name, address, sync_frequency_hours, last_sync_at, last_sync_status, last_sync_error, enabled, created_at }] }` |
| `POST` | `/api/admin/backup/servers` | Admin | `{ name, address, api_key?, sync_frequency_hours? }` | **201** `{ id, name, address, sync_frequency_hours }` |
| `PUT` | `/api/admin/backup/servers/{id}` | Admin | `{ name?, address?, api_key?, sync_frequency_hours?, enabled? }` | `{ message, id }` |
| `DELETE` | `/api/admin/backup/servers/{id}` | Admin | — | **204** |
| `GET` | `/api/admin/backup/servers/{id}/status` | Admin | — | `{ reachable, version?, error? }` |
| `GET` | `/api/admin/backup/servers/{id}/logs` | Admin | — | `[{ id, server_id, started_at, completed_at, status, photos_synced, bytes_synced, error }]` |
| `POST` | `/api/admin/backup/servers/{id}/sync` | Admin | — | `{ message: "Sync started", sync_id }` |
| `POST` | `/api/admin/backup/servers/{id}/recover` | Admin | — | **202** `{ message, recovery_id }` |
| `GET` | `/api/admin/backup/servers/{id}/photos` | Admin | — | `[BackupPhotoRecord]` (proxied from backup server) |
| `GET` | `/api/admin/backup/discover` | Admin | — | `{ servers: [{ address, name, version }] }` |

### Backup Mode

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/admin/backup/mode` | Admin | — | `{ mode, server_ip, server_address, port, api_key? }` |
| `POST` | `/api/admin/backup/mode` | Admin | `{ mode: "primary"\|"backup" }` | `{ mode, server_ip, server_address, port, api_key? }` |

### Audio Backup Toggle

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `PUT` | `/api/admin/audio-backup` | Admin | `{ audio_backup_enabled: bool }` | `{ audio_backup_enabled, message }` |

---

## Backup Serve (server-to-server, X-API-Key auth)

These endpoints are called by the primary server to sync/recover from a backup. Auth via `X-API-Key` header.

| Method | Path | Auth | Request Body / Headers | Response |
|--------|------|------|----------------------|----------|
| `GET` | `/api/backup/list` | X-API-Key | — | `[{ id, filename, file_path, mime_type, media_type, size_bytes, width, height, duration_secs, taken_at, latitude, longitude, thumb_path, created_at }]` |
| `GET` | `/api/backup/list-trash` | X-API-Key | — | `[{ id, file_path, size_bytes }]` |
| `GET` | `/api/backup/download/{photo_id}` | X-API-Key | — | streaming binary; Response header: `X-File-Path` |
| `GET` | `/api/backup/download/{photo_id}/thumb` | X-API-Key | — | `image/jpeg` stream |
| `POST` | `/api/backup/receive` | X-API-Key | raw bytes; Headers: `X-Photo-Id`, `X-File-Path`, `X-Source` ("photos"\|"trash"), `X-Content-Hash` (SHA-256 hex, optional) | `{ status: "ok", photo_id, size_bytes }` |
| `POST` | `/api/backup/receive-photo-rows` | X-API-Key | `{ rows: [{ id, user_id, filename, mime_type, media_type, size_bytes, width, height, duration_secs?, taken_at?, latitude?, longitude?, camera_model?, is_favorite, photo_hash?, crop_metadata?, created_at, encrypted_blob_id?, encrypted_thumb_blob_id?, tags? }] }` (≤200). Rows whose primary `file_path` is `''` (bytes live in a blob). Stored with `file_path = ''`; no path is accepted. | `{ accepted: [id], failed: [{ id, error }] }` |
| `POST` | `/api/backup/receive-trash-rows` | X-API-Key | `{ rows: [{ id, photo_id, …same row fields…, deleted_at, expires_at }] }` (≤200). Upserts the trash row, removes the backup's `photos` row with `id = photo_id` only; blobs kept. Empty `id`/`photo_id` refused. | `{ accepted: [id], failed: [{ id, error }] }` |

---

## Admin — Diagnostics

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/admin/diagnostics/config` | Admin | — | `{ diagnostics_enabled, client_diagnostics_enabled }` |
| `PUT` | `/api/admin/diagnostics/config` | Admin | `{ diagnostics_enabled?, client_diagnostics_enabled? }` | `{ diagnostics_enabled, client_diagnostics_enabled }` |
| `GET` | `/api/admin/diagnostics` | Admin | — | Full `DiagnosticsResponse` (see below) or `{ enabled: false, server: { version, uptime_seconds, started_at }, message }` when disabled |
| `GET` | `/api/admin/audit-logs` | Admin | Query: `event_type`, `user_id`, `ip_address`, `after`, `before`, `limit` | `{ logs: [{ id, event_type, user_id, username, ip_address, user_agent, details, created_at }], next_cursor?, total }` |

**DiagnosticsResponse shape:**
```json
{
  "enabled": true,
  "server": { "version", "uptime_seconds", "rust_version", "os", "arch", "memory_rss_bytes", "cpu_seconds", "pid", "storage_root", "db_path", "tls_enabled", "max_blob_size_mb", "started_at" },
  "database": { "size_bytes", "wal_size_bytes", "table_counts": { "users": N, ... }, "journal_mode", "page_size", "page_count", "freelist_count" },
  "storage": { "total_bytes", "file_count", "disk_total_bytes", "disk_available_bytes", "disk_used_percent" },
  "users": { "total_users", "admin_count", "totp_enabled_count" },
  "photos": { "total_photos", "encrypted_count", "total_file_bytes", "total_thumb_bytes", "photos_with_thumbs", "photos_by_media_type": {}, "oldest_photo", "newest_photo", "favorited_count", "tagged_count" },
  "audit": { "total_entries", "entries_last_24h", "entries_last_7d", "events_by_type": {}, "recent_failures": [{ "event_type", "ip_address", "user_agent", "created_at", "details" }] },
  "client_logs": { "total_entries", "entries_last_24h", "entries_last_7d", "by_level": {}, "unique_sessions" },
  "backup": { "server_count", "total_sync_logs", "last_sync_at" },
  "performance": { "db_ping_ms", "cache_hit_ratio" }
}
```

---

## External Diagnostics (HTTP Basic Auth — admin credentials)

Auth: `Authorization: Basic base64(username:password)` — must be an admin user.

| Method | Path | Auth | Request Body | Response |
|--------|------|------|-------------|----------|
| `GET` | `/api/external/diagnostics/health` | Basic | — | `{ status, version, uptime_seconds, started_at, memory_rss_bytes, cpu_seconds, db_ping_ms, disk_used_percent, total_photos, total_users }` |
| `GET` | `/api/external/diagnostics` | Basic | — | Full `DiagnosticsResponse` (same shape as admin diagnostics above) |
| `GET` | `/api/external/diagnostics/storage` | Basic | — | `{ storage: StorageStats, photos: { total_photos, total_file_bytes, total_thumb_bytes, photos_by_media_type }, database: { size_bytes, wal_size_bytes } }` |
| `GET` | `/api/external/diagnostics/audit` | Basic | — | `{ audit: AuditSummary, users: UserStats, client_logs: ClientLogSummary }` |

---

## Error Format

All errors return JSON:
```json
{
  "error": "Human-readable message"
}
```

Common status codes: `400` (bad request), `401` (unauthorized), `403` (forbidden/admin required), `404` (not found), `409` (conflict), `429` (rate limited), `500` (internal).

An unknown path under `/api` (any method, with or without a token) is `404 {"error": "Not found"}` — never the web app's `index.html`.
