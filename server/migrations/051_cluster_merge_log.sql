-- Migration 051: People/Pets merge log + "not the same" verdicts (TODO.md §1 O2)
--
-- `POST /api/ai/{faces|pets}/merge` deletes the source people/pets and moves
-- their detections into the target. Every merge records here what it deleted
-- and what it moved, so `POST /api/ai/{faces|pets}/merge/undo {merge_id}`
-- re-creates the deleted rows under their old ids and names and moves the
-- detections back.
--
-- `cluster_pair_verdicts` holds the owner's "Not the same" answers to a
-- "Same person?" suggestion, so the pair is never suggested again.
--
-- No FKs: the log must outlive the rows it describes.
--
-- Reverse (forward-only sqlx migrations have no down file):
--   DROP INDEX IF EXISTS idx_cluster_merges_user;
--   DROP TABLE IF EXISTS cluster_merge_faces;
--   DROP TABLE IF EXISTS cluster_merge_sources;
--   DROP TABLE IF EXISTS cluster_merges;
--   DROP TABLE IF EXISTS cluster_pair_verdicts;
-- Loses only the ability to undo past merges and the dismissed suggestions.
-- `ai::merge::tests::migration_051_documented_reverse_runs` runs it.

CREATE TABLE IF NOT EXISTS cluster_merges (
    merge_id             TEXT PRIMARY KEY,
    user_id              TEXT NOT NULL,
    -- 'face' (face_clusters) or 'pet' (pet_clusters).
    kind                 TEXT NOT NULL CHECK (kind IN ('face', 'pet')),
    target_id            INTEGER NOT NULL,
    -- The target's name before and after: undo restores `before` only while
    -- the name is still `after` (a rename since the merge wins).
    target_label_before  TEXT,
    target_label_after   TEXT,
    merged_at            TEXT NOT NULL,
    -- NULL until undone; an undone merge cannot be undone twice.
    undone_at            TEXT
);
CREATE INDEX IF NOT EXISTS idx_cluster_merges_user ON cluster_merges (user_id, kind);

-- One row per deleted source cluster, as it was.
CREATE TABLE IF NOT EXISTS cluster_merge_sources (
    merge_id        TEXT NOT NULL,
    cluster_id      INTEGER NOT NULL,
    label           TEXT,
    -- pet_clusters.species; NULL for faces.
    species         TEXT,
    representative  TEXT,
    photo_count     INTEGER NOT NULL,
    created_at      TEXT NOT NULL,
    updated_at      TEXT NOT NULL,
    PRIMARY KEY (merge_id, cluster_id)
);

-- One row per detection the merge moved into the target.
CREATE TABLE IF NOT EXISTS cluster_merge_faces (
    merge_id        TEXT NOT NULL,
    detection_id    INTEGER NOT NULL,
    old_cluster_id  INTEGER NOT NULL,
    PRIMARY KEY (merge_id, detection_id)
);

-- "Not the same" answers. The pair is stored low id first.
CREATE TABLE IF NOT EXISTS cluster_pair_verdicts (
    user_id     TEXT NOT NULL,
    kind        TEXT NOT NULL CHECK (kind IN ('face', 'pet')),
    a_id        INTEGER NOT NULL,
    b_id        INTEGER NOT NULL,
    verdict     TEXT NOT NULL CHECK (verdict IN ('different')),
    created_at  TEXT NOT NULL,
    PRIMARY KEY (user_id, kind, a_id, b_id),
    CHECK (a_id < b_id)
);
