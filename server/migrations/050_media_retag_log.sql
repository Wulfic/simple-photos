-- Migration 050: undo log for re-tagging animated images (TODO.md §1 O1)
--
-- `media_type = 'gif'` means "animated image" (GIF album, badge, grid
-- autoplay). On CT132 (2026-12-03) ≈807 animated WebPs and 5 GIFs named
-- `.jpeg` were tagged `photo`: the classifiers were GIF-only and phone uploads
-- trusted an extension-derived MIME. `maintenance::animated_retag` reads each
-- `photo` row's content and re-tags the animated ones. One row here per photo
-- re-tagged, holding the old values, so
-- `POST /api/admin/maintenance/animated-retag/undo {run_id}` can put them back.
--
-- No FKs: the log must outlive the photo.
--
-- Reverse (forward-only sqlx migrations have no down file):
--   DROP INDEX IF EXISTS idx_media_retag_log_run;
--   DROP TABLE IF EXISTS media_retag_log;
-- Loses only the ability to undo a run. `maintenance::animated_retag::tests::
-- migration_050_documented_reverse_runs` runs it.

CREATE TABLE IF NOT EXISTS media_retag_log (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id         TEXT NOT NULL,
    photo_id       TEXT NOT NULL,
    old_media_type TEXT NOT NULL,
    old_mime_type  TEXT NOT NULL,
    new_media_type TEXT NOT NULL,
    new_mime_type  TEXT NOT NULL,
    retagged_at    TEXT NOT NULL,
    -- NULL until undone; an undone row is never undone twice.
    undone_at      TEXT
);

CREATE INDEX IF NOT EXISTS idx_media_retag_log_run ON media_retag_log (run_id);
