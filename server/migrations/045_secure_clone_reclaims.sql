-- Migration 045: undo log for reclaiming legacy secure-album clones (TODO.md §4d, S5)
--
-- Before migration 044 every secure add byte-copied the photo into a clone blob.
-- `maintenance::secure_reclaim` turns each provably-redundant clone membership
-- into a 'moved' one (pointing at the original photo) and quarantines the clone
-- blob through `quarantined_blobs` (040, reason 'secure_clone'). Measured on
-- CT132 2026-11-30: 11,362 clones / 11,421 memberships / 36.9 GB.
--
-- One row per membership rewritten, holding exactly what the rewrite overwrote,
-- so `POST /api/admin/maintenance/secure-clones/undo {run_id}` can put every row
-- back once the clone blob is out of quarantine. After a purge of the run the
-- clone bytes are gone and these rows are history only.
--
-- No FKs: the log must outlive the membership (a removal after reclaim) and the
-- blob (quarantined).
--
-- Reverse (forward-only sqlx migrations have no down file):
--   DROP INDEX IF EXISTS idx_secure_clone_reclaims_run;
--   DROP TABLE IF EXISTS secure_clone_reclaims;
-- Loses only the ability to undo a run. `maintenance::secure_reclaim::tests::
-- migration_045_documented_reverse_runs` runs it.

CREATE TABLE IF NOT EXISTS secure_clone_reclaims (
    id                          INTEGER PRIMARY KEY AUTOINCREMENT,
    run_id                      TEXT NOT NULL,
    item_id                     TEXT NOT NULL,
    clone_blob_id               TEXT NOT NULL,
    original_photo_id           TEXT NOT NULL,
    old_encrypted_blob_id       TEXT,
    old_encrypted_thumb_blob_id TEXT,
    reclaimed_at                TEXT NOT NULL,
    -- NULL until undone; an undone row is never undone twice.
    undone_at                   TEXT
);

CREATE INDEX IF NOT EXISTS idx_secure_clone_reclaims_run ON secure_clone_reclaims (run_id);
