-- Migration 047: GIF thumbnails the N3f regeneration already looked at and kept (TODO.md §4e, N3g)
--
-- N3f picks every server-made GIF whose encrypted thumbnail is over min_bytes,
-- biggest first. Live (CT132, 2026-12-01) a regenerated thumbnail is still
-- several MB (GIFs animate fully — owner's call), and a "not smaller" one keeps
-- its size, so without a record of what was done every batch re-picked the
-- same biggest photos and never reached the rest.
--
-- A photo is not a candidate while its CURRENT thumbnail id is either a
-- non-undone `gif_thumb_regens.new_thumb_blob_id` (this job's own output) or a
-- row here (this job found regenerating it would not help). Keyed on the
-- thumbnail blob id: a photo whose thumbnail later changes is eligible again.
--
-- reason: 'not_smaller' | 'source_missing'. Rows are history only — nothing
-- reads them except the candidate scan; no FKs, the blob may be gone later.
--
-- Reverse (forward-only sqlx migrations have no down file):
--   DROP TABLE IF EXISTS gif_thumb_kept;
-- Loses only the memory of kept photos: the next scan offers them again.
-- `maintenance::gif_thumbs::tests::migration_047_documented_reverse_runs` runs it.

CREATE TABLE IF NOT EXISTS gif_thumb_kept (
    thumb_blob_id TEXT PRIMARY KEY,
    photo_id      TEXT NOT NULL,
    size_bytes    INTEGER NOT NULL,
    reason        TEXT NOT NULL,
    kept_at       TEXT NOT NULL
);
