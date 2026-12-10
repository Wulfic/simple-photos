-- Migration 044: secure albums hold the photo, not a copy of it (TODO.md §4d, S2)
--
-- Until now every secure add produced a CLONE: a byte copy of the photo's blob
-- (phone uploads) or a decrypt/re-encrypt copy (server-side files), recorded in
-- `encrypted_gallery_items.blob_id`. Measured 2026-11-30: 11,362 clones, 36.9 GB,
-- every one byte-identical to ciphertext the server already held.
--
-- A membership row now says which kind it is (`storage_mode`):
--   'clone' — legacy: `blob_id` is a copy the membership owns; removal destroys it
--             (only the blobs `gallery::secure::clone_destroy_plan` proves it owns).
--   'moved' — `blob_id = original_blob_id = the photo's id`; nothing is copied, and
--             removal drops ONLY the membership row. Published blob/thumbnail ids
--             resolve live through the photo row.
-- Existing rows become 'clone', which is what they are.
--
-- `blob_id` loses its `REFERENCES blobs(id) ON DELETE CASCADE`: a moved row names a
-- PHOTO, which is not a `blobs` row (FKs are ON in production, so the insert would
-- fail), and a cascade from the photo's blob would silently drop the photo out of
-- the album and back into the main gallery. SQLite cannot drop an FK in place, so
-- the table is rebuilt; every column, index and trigger is recreated verbatim
-- (dumped from 001..043 on 2026-11-30). No table references this one.
--
-- A moved photo's only bytes are the original's, so the original must not be
-- deleted behind the album's back. The handlers refuse (409) to trash or delete a
-- secured id; `trg_secure_moved_original_no_delete` is the net under them, scoped
-- to rows whose owner still exists so that deleting a USER (which cascades into
-- photos) is not blocked by its own secure albums.
--
-- Reverse (forward-only sqlx migrations have no down file):
--   DROP TRIGGER IF EXISTS trg_secure_moved_original_no_delete;
--   ALTER TABLE encrypted_gallery_items DROP COLUMN storage_mode;
-- The blob FK is not restored (re-adding it would need every 'moved' row gone first,
-- and the old binary never relied on the cascade). NOTE: an old binary must NOT run
-- against 'moved' rows — its removal treats `blob_id` as a clone and would delete
-- the original. `gallery::secure::tests::migration_044_documented_reverse_runs`
-- runs the reverse.

CREATE TABLE encrypted_gallery_items_new (
    id                      TEXT PRIMARY KEY,
    gallery_id              TEXT NOT NULL REFERENCES encrypted_galleries(id) ON DELETE CASCADE,
    blob_id                 TEXT NOT NULL,
    added_at                TEXT NOT NULL,
    original_blob_id        TEXT,
    encrypted_blob_id       TEXT,
    encrypted_thumb_blob_id TEXT,
    original_photo_hash     TEXT,
    crop_metadata           TEXT,
    storage_mode            TEXT NOT NULL DEFAULT 'clone'
);

INSERT INTO encrypted_gallery_items_new
    (id, gallery_id, blob_id, added_at, original_blob_id, encrypted_blob_id,
     encrypted_thumb_blob_id, original_photo_hash, crop_metadata, storage_mode)
SELECT id, gallery_id, blob_id, added_at, original_blob_id, encrypted_blob_id,
       encrypted_thumb_blob_id, original_photo_hash, crop_metadata, 'clone'
FROM encrypted_gallery_items;

-- Drops the old table's indexes and triggers with it (the implicit DELETE of a
-- DROP TABLE fires no triggers, so the change log is not touched).
DROP TABLE encrypted_gallery_items;
ALTER TABLE encrypted_gallery_items_new RENAME TO encrypted_gallery_items;

CREATE INDEX IF NOT EXISTS idx_enc_gallery_items ON encrypted_gallery_items(gallery_id);
CREATE INDEX IF NOT EXISTS idx_enc_gallery_items_original ON encrypted_gallery_items(original_blob_id);
-- New: moved rows are looked up by blob_id (= photo id) on every feed and gate.
CREATE INDEX IF NOT EXISTS idx_enc_gallery_items_blob ON encrypted_gallery_items(blob_id);

-- 033, verbatim.
CREATE TRIGGER IF NOT EXISTS trg_photo_change_log_egi_insert
AFTER INSERT ON encrypted_gallery_items
FOR EACH ROW
BEGIN
    INSERT INTO photo_change_log (photo_id, user_id, seq, changed_at)
    SELECT
        p.id,
        p.user_id,
        (SELECT COALESCE(MAX(seq), 0) + 1 FROM photo_change_log),
        datetime('now')
    FROM photos p
    WHERE p.id = NEW.blob_id
       OR p.id = NEW.original_blob_id
       OR (NEW.original_blob_id IS NOT NULL
           AND p.encrypted_blob_id = NEW.original_blob_id)
    ON CONFLICT(photo_id) DO UPDATE SET
        seq        = (SELECT COALESCE(MAX(seq), 0) + 1 FROM photo_change_log),
        changed_at = excluded.changed_at;
END;

-- 033, verbatim.
CREATE TRIGGER IF NOT EXISTS trg_photo_change_log_egi_delete
AFTER DELETE ON encrypted_gallery_items
FOR EACH ROW
BEGIN
    INSERT INTO photo_change_log (photo_id, user_id, seq, changed_at)
    SELECT
        p.id,
        p.user_id,
        (SELECT COALESCE(MAX(seq), 0) + 1 FROM photo_change_log),
        datetime('now')
    FROM photos p
    WHERE p.id = OLD.blob_id
       OR p.id = OLD.original_blob_id
       OR (OLD.original_blob_id IS NOT NULL
           AND p.encrypted_blob_id = OLD.original_blob_id)
    ON CONFLICT(photo_id) DO UPDATE SET
        seq        = (SELECT COALESCE(MAX(seq), 0) + 1 FROM photo_change_log),
        changed_at = excluded.changed_at;
END;

-- 031, verbatim.
CREATE TRIGGER IF NOT EXISTS trg_scan_skipped_egi_delete
AFTER DELETE ON encrypted_gallery_items
FOR EACH ROW
WHEN OLD.original_photo_hash IS NOT NULL
BEGIN
    DELETE FROM scan_skipped_paths WHERE photo_hash = OLD.original_photo_hash;
END;

CREATE TRIGGER IF NOT EXISTS trg_secure_moved_original_no_delete
BEFORE DELETE ON photos
FOR EACH ROW
WHEN EXISTS (SELECT 1 FROM users u WHERE u.id = OLD.user_id)
 AND EXISTS (
    SELECT 1 FROM encrypted_gallery_items gi
    JOIN encrypted_galleries g ON g.id = gi.gallery_id
    WHERE gi.storage_mode = 'moved'
      AND g.user_id = OLD.user_id
      AND (gi.original_blob_id = OLD.id OR gi.blob_id = OLD.id)
)
BEGIN
    SELECT RAISE(ABORT, 'secure_original: this photo is in a secure album; remove it from the album first');
END;
