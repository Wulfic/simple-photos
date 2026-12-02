-- Migration 049: undo log for the People repair (TODO.md §4g N8c)
--
-- `POST /api/ai/faces/recluster` regroups every face of a library from scratch
-- (the old background pass had fused different people and left 273 empty
-- "ghost" people on the live box). Applying it moves thousands of faces the
-- owner can see, so every applied batch records, under one batch id:
--   * each moved face's old and new person (face_recluster_prev_faces), and
--   * every person row of the user as it was (face_recluster_prev_people) —
--     rows the repair deletes and labels it carries are both restorable.
-- `POST /api/ai/faces/recluster/undo {batch_id}` puts a batch back; a face
-- moved again after the batch keeps its newer person.
--
-- No FKs: an undo record must outlive the rows it describes.
--
-- Reverse (forward-only sqlx migrations have no down file):
--   DROP TABLE IF EXISTS face_recluster_prev_people;
--   DROP TABLE IF EXISTS face_recluster_prev_faces;
--   DROP TABLE IF EXISTS face_recluster_batches;
-- Loses only the undo history; people stay as repaired. The binary may be
-- rolled back without it (`set_ignore_missing`; old code never reads these).
-- `recluster::tests::the_documented_reverse_drops_the_tables` runs it.

CREATE TABLE IF NOT EXISTS face_recluster_batches (
    batch_id    TEXT PRIMARY KEY,
    user_id     TEXT NOT NULL,
    applied_at  TEXT NOT NULL,
    keep_named  INTEGER NOT NULL,
    -- The dry-run summary that was confirmed (JSON).
    summary     TEXT NOT NULL,
    -- NULL until undone; an undone batch cannot be undone twice.
    undone_at   TEXT
);

CREATE TABLE IF NOT EXISTS face_recluster_prev_faces (
    batch_id        TEXT NOT NULL,
    detection_id    INTEGER NOT NULL,
    old_cluster_id  INTEGER,
    new_cluster_id  INTEGER NOT NULL,
    PRIMARY KEY (batch_id, detection_id)
);

CREATE TABLE IF NOT EXISTS face_recluster_prev_people (
    batch_id        TEXT NOT NULL,
    cluster_id      INTEGER NOT NULL,
    label           TEXT,
    representative  TEXT,
    photo_count     INTEGER NOT NULL,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL,
    PRIMARY KEY (batch_id, cluster_id)
);
