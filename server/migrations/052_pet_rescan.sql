-- Migration 052: pets re-detected with a real detector + embedding (TODO.md §1 O3)
--
-- Before O3 a "pet" was MobileNetV2 classifying the WHOLE photo (full-frame
-- box) and its "embedding" was that photo's 1000 ImageNet logits — scene and
-- breed, not the animal. The new pipeline (YOLOX-s boxes + DINOv2-small
-- embedding of each box) writes one row per animal, tagged with `model`.
-- Embeddings of different models are never compared.
--
-- * `pet_detections.model` — 'mnv2' for every row written before this
--   migration, 'yolox-dinov2s' for new ones.
-- * `pet_scans` — which photos the new pipeline has looked at (the backfill's
--   progress; `found` = rows stored, -1 = the image could not be loaded, so a
--   broken file is recorded instead of retried forever). Cascades with the
--   photo like the detections it summarises.
-- * `pet_rebuild_*` — undo log of `POST /api/ai/pets/rebuild`, which switches
--   a library from the old pets to the new ones: every pet row as it was and
--   every detection whose pet changed, under one batch id.
--
-- Reverse (forward-only sqlx migrations have no down file):
--   DROP TABLE IF EXISTS pet_rebuild_prev_pets;
--   DROP TABLE IF EXISTS pet_rebuild_prev_detections;
--   DROP TABLE IF EXISTS pet_rebuild_batches;
--   DROP TABLE IF EXISTS pet_scans;
--   DROP INDEX IF EXISTS idx_pet_det_user_model;
--   DELETE FROM pet_detections WHERE model != 'mnv2';
--   ALTER TABLE pet_detections DROP COLUMN model;
-- Run the reverse only after `/rebuild/undo` (or before any rebuild): it
-- deletes the new rows. The old binary runs fine WITH the column (it never
-- names it), so an image rollback needs no reverse at all.
-- `ai::pet_pipeline::tests::migration_052_documented_reverse_runs` runs it.

ALTER TABLE pet_detections ADD COLUMN model TEXT NOT NULL DEFAULT 'mnv2';
CREATE INDEX IF NOT EXISTS idx_pet_det_user_model ON pet_detections (user_id, model, cluster_id);

CREATE TABLE IF NOT EXISTS pet_scans (
    photo_id    TEXT NOT NULL REFERENCES photos(id) ON DELETE CASCADE,
    user_id     TEXT NOT NULL,
    model       TEXT NOT NULL,
    found       INTEGER NOT NULL,
    scanned_at  TEXT NOT NULL,
    PRIMARY KEY (photo_id, model)
);
CREATE INDEX IF NOT EXISTS idx_pet_scans_user ON pet_scans (user_id, model);

CREATE TABLE IF NOT EXISTS pet_rebuild_batches (
    batch_id    TEXT PRIMARY KEY,
    user_id     TEXT NOT NULL,
    -- The model the library was switched to, and the threshold used.
    model       TEXT NOT NULL,
    threshold   REAL NOT NULL,
    applied_at  TEXT NOT NULL,
    -- The dry-run summary that was confirmed (JSON).
    summary     TEXT NOT NULL,
    -- NULL until undone; an undone batch cannot be undone twice.
    undone_at   TEXT
);

-- Every detection whose pet the batch changed (old rows lose theirs, new rows
-- get one). No FKs: the log must outlive the rows it describes.
CREATE TABLE IF NOT EXISTS pet_rebuild_prev_detections (
    batch_id        TEXT NOT NULL,
    detection_id    INTEGER NOT NULL,
    old_cluster_id  INTEGER,
    new_cluster_id  INTEGER,
    PRIMARY KEY (batch_id, detection_id)
);

-- Every pet row of the user as it was before the batch.
CREATE TABLE IF NOT EXISTS pet_rebuild_prev_pets (
    batch_id        TEXT NOT NULL,
    cluster_id      INTEGER NOT NULL,
    label           TEXT,
    species         TEXT NOT NULL,
    representative  TEXT,
    photo_count     INTEGER NOT NULL,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL,
    PRIMARY KEY (batch_id, cluster_id)
);
