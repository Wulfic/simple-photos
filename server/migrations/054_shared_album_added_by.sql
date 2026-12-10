-- Migration 054: who added each shared-album photo (TODO.md §2b Q12)
--
-- Owner rule (session 38): only the album owner or whoever added a photo may
-- remove it. Until now `shared_album_photos` had no record of the adder, and
-- `remove_photo` let ANY member remove ANY photo.
--
-- Backfill: `add_photo` has always required the caller to own the referenced
-- photo/blob, so the item's owner IS the adder for every existing row. A row
-- whose item no longer exists keeps NULL — only the album owner can remove it.
--
-- The index serves the per-request media access check
-- (`sharing::access::viewable_photo_owner`), which looks a photo up by
-- `photo_ref` across every album.
--
-- Reverse (forward-only sqlx migrations have no down file):
--   DROP INDEX IF EXISTS idx_shared_album_photos_ref;
--   ALTER TABLE shared_album_photos DROP COLUMN added_by_user_id;
-- The pre-054 binary runs fine WITH the column and index (it never names
-- them), so an image rollback needs no reverse.
-- `sharing::access::tests::migration_054_documented_reverse_runs` runs it.

ALTER TABLE shared_album_photos ADD COLUMN added_by_user_id TEXT;

UPDATE shared_album_photos
   SET added_by_user_id = (SELECT user_id FROM photos WHERE photos.id = shared_album_photos.photo_ref)
 WHERE ref_type = 'photo';

UPDATE shared_album_photos
   SET added_by_user_id = (SELECT user_id FROM blobs WHERE blobs.id = shared_album_photos.photo_ref)
 WHERE ref_type = 'blob';

CREATE INDEX IF NOT EXISTS idx_shared_album_photos_ref ON shared_album_photos(photo_ref);
