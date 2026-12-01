-- Migration 048: every user's secure media lives in one "Secure Gallery" (TODO.md §4f, L1)
--
-- Owner (2026-12-01): import from the regular gallery INTO an always-present
-- Secure Gallery; custom secure albums are subsets of it. Removing a photo from
-- an album, or deleting an album, must leave the photo secure. Until now
-- "secured" meant "has any album membership" and Secure Gallery was a smart
-- album derived from them, so deleting an album returned its photos to the
-- main gallery.
--
-- Now each user has ONE gallery of kind 'library' (deterministic id
-- 'lib-<user_id>', so a primary and its backup name it identically and the
-- backup's upsert can never collide on the unique index below). Invariant kept
-- by the handlers: every secured photo has a library membership; album
-- memberships are additional rows (the existing multi-album adoption path).
--
-- Backfill: one library gallery per user with any membership, and one library
-- row per distinct secured photo (`blob_id`), copied verbatim from that photo's
-- EARLIEST membership — same blob ids, same storage_mode, same crop. A copied
-- 'clone' row shares its clone with the donor; `clone_is_shared` already
-- refuses to destroy a shared clone. Measured live 2026-12-01: 1 user, 11,452
-- memberships, 11,362 distinct photos, all 'moved' ⇒ 11,362 library rows.
--
-- Reverse (forward-only sqlx migrations have no down file):
--   DELETE FROM encrypted_gallery_items
--     WHERE gallery_id IN (SELECT id FROM encrypted_galleries WHERE kind = 'library');
--   DELETE FROM encrypted_galleries WHERE kind = 'library';
--   DROP INDEX IF EXISTS idx_enc_galleries_one_library;
--   ALTER TABLE encrypted_galleries DROP COLUMN kind;
-- CAUTION: photos secured ONLY in the library after this migration (imported
-- with a new client) have no album row; the reverse returns them to the main
-- gallery. `gallery::secure::tests::migration_048_documented_reverse_runs`
-- runs the reverse.

ALTER TABLE encrypted_galleries ADD COLUMN kind TEXT NOT NULL DEFAULT 'album';

CREATE UNIQUE INDEX IF NOT EXISTS idx_enc_galleries_one_library
    ON encrypted_galleries(user_id) WHERE kind = 'library';

INSERT INTO encrypted_galleries (id, user_id, name, password_hash, created_at, kind)
SELECT 'lib-' || g.user_id, g.user_id, 'Secure Gallery', 'account-auth',
       MIN(gi.added_at), 'library'
FROM encrypted_galleries g
JOIN encrypted_gallery_items gi ON gi.gallery_id = g.id
GROUP BY g.user_id;

INSERT INTO encrypted_gallery_items
    (id, gallery_id, blob_id, added_at, original_blob_id, encrypted_blob_id,
     encrypted_thumb_blob_id, original_photo_hash, crop_metadata, storage_mode)
SELECT 'lib-' || d.id, 'lib-' || d.user_id, d.blob_id, d.added_at, d.original_blob_id,
       d.encrypted_blob_id, d.encrypted_thumb_blob_id, d.original_photo_hash,
       d.crop_metadata, d.storage_mode
FROM (
    SELECT gi.*, g.user_id,
           ROW_NUMBER() OVER (PARTITION BY g.user_id, gi.blob_id
                              ORDER BY gi.added_at ASC, gi.id ASC) AS rn
    FROM encrypted_gallery_items gi
    JOIN encrypted_galleries g ON g.id = gi.gallery_id
    WHERE g.kind = 'album'
) d
WHERE d.rn = 1;
