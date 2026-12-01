-- Migration 046: undo log for regenerating oversized GIF thumbnails (TODO.md §4e, N3f)
--
-- Server-made animated GIF thumbnails were upscaled and palette-less: on CT132
-- (2026-11-30) the 1,389 in secure albums averaged 4.2 MB, the largest 47 MB
-- for a 21.7 MB GIF. N3b fixed the generator for new thumbnails;
-- `maintenance::gif_thumbs` regenerates the existing ones. Each regeneration
-- writes a NEW encrypted thumbnail blob, repoints `photos.encrypted_thumb_blob_id`
-- at it, and moves the old blob into the F1 quarantine (`quarantined_blobs`,
-- reason 'gif_thumb_regen').
--
-- One row per photo repointed, holding both ids, so
-- `POST /api/admin/maintenance/gif-thumbnails/undo {run_id}` can put the old
-- thumbnail back while it is still in quarantine. After a purge of the run the
-- old bytes are gone and these rows are history only.
--
-- No FKs: the log must outlive the photo and both blobs.
--
-- Reverse (forward-only sqlx migrations have no down file):
--   DROP INDEX IF EXISTS idx_gif_thumb_regens_run;
--   DROP TABLE IF EXISTS gif_thumb_regens;
-- Loses only the ability to undo a run. `maintenance::gif_thumbs::tests::
-- migration_046_documented_reverse_runs` runs it.

CREATE TABLE IF NOT EXISTS gif_thumb_regens (
    id                INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id            TEXT NOT NULL,
    photo_id          TEXT NOT NULL,
    old_thumb_blob_id TEXT NOT NULL,
    new_thumb_blob_id TEXT NOT NULL,
    old_size          INTEGER NOT NULL,
    new_size          INTEGER NOT NULL,
    regenerated_at    TEXT NOT NULL,
    -- NULL until undone; an undone row is never undone twice.
    undone_at         TEXT
);

CREATE INDEX IF NOT EXISTS idx_gif_thumb_regens_run ON gif_thumb_regens (run_id);
