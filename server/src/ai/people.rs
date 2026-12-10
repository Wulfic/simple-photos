//! Faces → people in the database (N8, TODO §4g N8c).
//!
//! The algorithm is [`crate::ai::face_clustering::cluster_people`]; this module
//! loads a user's faces for it and writes its answer back.
//!
//! The background pass is **incremental**: every face that already has a
//! person is an anchor — it never moves, and two people are never merged. The
//! old pass re-clustered every face from scratch and then mapped each new group
//! onto the DB person of its first already-assigned face, which (a) folded one
//! person into another whenever a group spanned both, leaving the loser as an
//! empty "ghost" that still listed in People, (b) made a wrong merge permanent,
//! and (c) silently undid manual merges, splits and reassignments.

use std::collections::{HashMap, HashSet};

use sqlx::SqlitePool;

use crate::ai::face_clustering::{cluster_people, FaceInput, FaceOutcome, FaceParams, Person};

/// One face as loaded for clustering.
#[derive(Debug, Clone)]
pub struct LoadedFace {
    pub id: i64,
    pub cluster_id: Option<i64>,
    pub photo_id: String,
    pub px: f32,
    pub embedding: Vec<f32>,
}

/// Every face of `user_id`, ordered by id. The pixel size is the long bbox
/// edge in source pixels (bbox is stored normalised; the N8a evaluator used
/// this exact formula). A photo with unknown dimensions gives 0 ⇒ the face
/// never links, it can only join.
pub async fn load_faces<'e, E: sqlx::SqliteExecutor<'e>>(
    ex: E,
    user_id: &str,
) -> sqlx::Result<Vec<LoadedFace>> {
    let rows: Vec<(i64, Option<i64>, String, f64, Option<Vec<u8>>)> = sqlx::query_as(
        "SELECT d.id, d.cluster_id, d.photo_id, \
                CAST(CASE WHEN d.bbox_w <= 1.0 \
                          THEN MAX(d.bbox_w * COALESCE(p.width, 0), d.bbox_h * COALESCE(p.height, 0)) \
                          ELSE MAX(d.bbox_w, d.bbox_h) END AS REAL), \
                d.embedding \
         FROM face_detections d LEFT JOIN photos p ON p.id = d.photo_id \
         WHERE d.user_id = ?1 ORDER BY d.id",
    )
    .bind(user_id)
    .fetch_all(ex)
    .await?;
    Ok(rows
        .into_iter()
        .map(|(id, cluster_id, photo_id, px, emb)| LoadedFace {
            id,
            cluster_id,
            photo_id,
            px: px as f32,
            embedding: emb.map(|b| decode_embedding(&b)).unwrap_or_default(),
        })
        .collect())
}

/// Little-endian f32s; a blob whose length is not a multiple of 4 is unusable
/// (returned empty ⇒ the face is inert).
pub(crate) fn decode_embedding(bytes: &[u8]) -> Vec<f32> {
    if !bytes.len().is_multiple_of(4) {
        return vec![];
    }
    bytes
        .chunks_exact(4)
        .map(|c| f32::from_le_bytes([c[0], c[1], c[2], c[3]]))
        .collect()
}

/// Build the algorithm's input. `anchor` decides each face's anchor.
pub fn to_inputs(
    faces: &[LoadedFace],
    anchor: impl Fn(&LoadedFace) -> Option<i64>,
) -> Vec<FaceInput> {
    let mut photo_index: HashMap<&str, usize> = HashMap::new();
    faces
        .iter()
        .map(|f| {
            let next = photo_index.len();
            let photo = *photo_index.entry(f.photo_id.as_str()).or_insert(next);
            FaceInput {
                embedding: f.embedding.clone(),
                photo,
                px: f.px,
                anchor: anchor(f),
            }
        })
        .collect()
}

/// Run the algorithm off the async runtime (O(new × all) dot products here,
/// O(all²) for a full re-cluster).
pub async fn cluster_blocking(
    inputs: Vec<FaceInput>,
    params: FaceParams,
) -> anyhow::Result<FaceOutcome> {
    Ok(tokio::task::spawn_blocking(move || cluster_people(&inputs, &params)).await?)
}

/// What one incremental pass did.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct PassReport {
    pub faces: usize,
    pub placed: usize,
    pub joined_existing: usize,
    pub new_people: usize,
    /// Faces whose person vanished between load and write (left unplaced;
    /// the next pass places them).
    pub skipped_vanished: usize,
    pub ghosts_deleted: usize,
}

/// A person row only counts as a ghost once it is this old: the split
/// handler creates the row and moves faces into it in separate statements.
const GHOST_MIN_AGE: &str = "-5 minutes";

/// The background pass: place every face without a person, keep everyone
/// else exactly where they are, then delete people left with no faces.
pub async fn assign_new_faces(
    pool: &SqlitePool,
    user_id: &str,
    params: FaceParams,
) -> anyhow::Result<PassReport> {
    let faces = load_faces(pool, user_id).await?;
    let mut report = PassReport {
        faces: faces.len(),
        ..PassReport::default()
    };
    if !faces.iter().any(|f| f.cluster_id.is_none()) {
        report.ghosts_deleted = delete_ghosts(pool, user_id).await?;
        return Ok(report);
    }

    let inputs = to_inputs(&faces, |f| f.cluster_id);
    let outcome = cluster_blocking(inputs, params).await?;

    let mut tx = crate::db::begin_write(pool).await?;
    let mut new_ids: HashMap<usize, i64> = HashMap::new();
    let mut touched: HashSet<i64> = HashSet::new();
    let mut placed_faces: Vec<i64> = Vec::new();
    for (face, person) in faces.iter().zip(&outcome.people) {
        if face.cluster_id.is_some() {
            continue;
        }
        let target = match *person {
            Person::Existing(id) => {
                report.joined_existing += 1;
                id
            }
            Person::New(k) => match new_ids.get(&k) {
                Some(&id) => id,
                None => {
                    let id = sqlx::query(
                        "INSERT INTO face_clusters (user_id, photo_count, created_at, updated_at) \
                         VALUES (?1, 0, datetime('now'), datetime('now'))",
                    )
                    .bind(user_id)
                    .execute(&mut *tx)
                    .await?
                    .last_insert_rowid();
                    new_ids.insert(k, id);
                    id
                }
            },
        };
        // Only a face that is STILL unplaced, into a person that STILL exists:
        // a manual assign/merge may have run since the load.
        let done = sqlx::query(
            "UPDATE face_detections SET cluster_id = ?1 \
             WHERE id = ?2 AND user_id = ?3 AND cluster_id IS NULL \
               AND EXISTS (SELECT 1 FROM face_clusters WHERE id = ?1 AND user_id = ?3)",
        )
        .bind(target)
        .bind(face.id)
        .bind(user_id)
        .execute(&mut *tx)
        .await?
        .rows_affected();
        if done == 1 {
            touched.insert(target);
            placed_faces.push(face.id);
        } else {
            report.skipped_vanished += 1;
        }
    }
    report.placed = placed_faces.len();
    report.joined_existing -= report.skipped_vanished.min(report.joined_existing);
    report.new_people = new_ids.len();

    for id in &touched {
        sqlx::query(
            "UPDATE face_clusters SET photo_count = (\
                 SELECT COUNT(DISTINCT photo_id) FROM face_detections \
                 WHERE cluster_id = ?1 AND user_id = ?2), updated_at = datetime('now') \
             WHERE id = ?1 AND user_id = ?2",
        )
        .bind(id)
        .bind(user_id)
        .execute(&mut *tx)
        .await?;
    }

    for face_id in &placed_faces {
        sqlx::query(
            "INSERT OR IGNORE INTO photo_tags (photo_id, user_id, tag, created_at) \
             SELECT fd.photo_id, fd.user_id, \
                    CASE WHEN fc.label IS NOT NULL AND fc.label != '' THEN 'person:' || fc.label \
                         ELSE 'person:Unknown Face #' || fc.id END, \
                    datetime('now') \
             FROM face_detections fd JOIN face_clusters fc ON fc.id = fd.cluster_id \
             WHERE fd.id = ?1",
        )
        .bind(face_id)
        .execute(&mut *tx)
        .await?;
    }
    tx.commit().await?;

    report.ghosts_deleted = delete_ghosts(pool, user_id).await?;

    let s = &outcome.stats;
    tracing::info!(
        user_id = %user_id,
        faces = report.faces,
        placed = report.placed,
        joined_existing = report.joined_existing,
        new_people = report.new_people,
        skipped_vanished = report.skipped_vanished,
        ghosts_deleted = report.ghosts_deleted,
        linkable = s.linkable,
        links = s.links,
        merged_by_pass = s.merged_by_pass,
        refused_guard = s.refused_guard,
        refused_cannot_link = s.refused_cannot_link,
        refused_anchor = s.refused_anchor,
        joined_neighbour = s.joined_neighbour,
        inert = s.inert,
        "AI clustering: incremental pass complete"
    );
    Ok(report)
}

/// Delete the user's people that hold no faces (older than
/// [`GHOST_MIN_AGE`]). Every deleted id and label is logged first: a ghost
/// holds no photos, so the label is the only thing lost, and the log line plus
/// the deploy-time DB backup is its recovery path.
pub async fn delete_ghosts(pool: &SqlitePool, user_id: &str) -> sqlx::Result<usize> {
    const GHOSTS: &str = "FROM face_clusters fc WHERE fc.user_id = ?1 \
         AND NOT EXISTS (SELECT 1 FROM face_detections d WHERE d.cluster_id = fc.id) \
         AND julianday(fc.updated_at) < julianday('now', ?2)";
    let mut tx = crate::db::begin_write(pool).await?;
    let ghosts: Vec<(i64, Option<String>)> =
        sqlx::query_as(&format!("SELECT fc.id, fc.label {GHOSTS}"))
            .bind(user_id)
            .bind(GHOST_MIN_AGE)
            .fetch_all(&mut *tx)
            .await?;
    if ghosts.is_empty() {
        return Ok(0);
    }
    let named: Vec<String> = ghosts
        .iter()
        .filter_map(|(id, l)| {
            l.as_ref()
                .filter(|l| !l.is_empty())
                .map(|l| format!("{id}={l}"))
        })
        .collect();
    tracing::info!(
        user_id = %user_id,
        count = ghosts.len(),
        ids = ?ghosts.iter().map(|g| g.0).collect::<Vec<_>>(),
        named = ?named,
        "AI clustering: deleting people with no faces (ghosts); recovery = this line + DB backup"
    );
    let deleted = sqlx::query(&format!(
        "DELETE FROM face_clusters WHERE id IN (SELECT fc.id {GHOSTS})"
    ))
    .bind(user_id)
    .bind(GHOST_MIN_AGE)
    .execute(&mut *tx)
    .await?
    .rows_affected() as usize;
    tx.commit().await?;
    if deleted != ghosts.len() {
        tracing::warn!(
            expected = ghosts.len(),
            deleted,
            "AI clustering: ghost count changed mid-delete"
        );
    }
    Ok(deleted)
}

#[cfg(test)]
pub(crate) mod tests {
    use super::*;
    use std::str::FromStr;

    pub(crate) async fn memory_pool() -> SqlitePool {
        let opts = sqlx::sqlite::SqliteConnectOptions::from_str("sqlite::memory:")
            .unwrap()
            .foreign_keys(false);
        let pool = sqlx::sqlite::SqlitePoolOptions::new()
            .max_connections(1)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();
        pool
    }

    pub(crate) const U: &str = "u1";

    pub(crate) async fn person_row(pool: &SqlitePool, id: i64, label: Option<&str>, age: &str) {
        sqlx::query(
            "INSERT INTO face_clusters (id, user_id, label, photo_count, created_at, updated_at) \
             VALUES (?1, ?2, ?3, 0, datetime('now', ?4), datetime('now', ?4))",
        )
        .bind(id)
        .bind(U)
        .bind(label)
        .bind(age)
        .execute(pool)
        .await
        .unwrap();
    }

    /// A face on its own 1000×1000 photo with a 0.2 bbox (200 px ⇒ linkable).
    pub(crate) async fn face_row(
        pool: &SqlitePool,
        photo: &str,
        cluster: Option<i64>,
        emb: &[f32],
    ) -> i64 {
        sqlx::query(
            "INSERT OR IGNORE INTO photos (id, user_id, filename, mime_type, width, height, created_at) \
             VALUES (?1, ?2, ?1, 'image/jpeg', 1000, 1000, datetime('now'))",
        )
        .bind(photo)
        .bind(U)
        .execute(pool)
        .await
        .unwrap();
        let bytes: Vec<u8> = emb.iter().flat_map(|v| v.to_le_bytes()).collect();
        sqlx::query(
            "INSERT INTO face_detections (photo_id, user_id, cluster_id, bbox_x, bbox_y, bbox_w, bbox_h, \
             confidence, embedding) VALUES (?1, ?2, ?3, 0.1, 0.1, 0.2, 0.2, 0.9, ?4)",
        )
        .bind(photo)
        .bind(U)
        .bind(cluster)
        .bind(bytes)
        .execute(pool)
        .await
        .unwrap()
        .last_insert_rowid()
    }

    pub(crate) fn axis(k: usize) -> Vec<f32> {
        let mut v = vec![0.0f32; 8];
        v[k] = 1.0;
        v
    }

    pub(crate) async fn cluster_of(pool: &SqlitePool, face: i64) -> Option<i64> {
        sqlx::query_scalar("SELECT cluster_id FROM face_detections WHERE id = ?1")
            .bind(face)
            .fetch_one(pool)
            .await
            .unwrap()
    }

    #[tokio::test]
    async fn load_faces_reports_pixel_size_from_the_photo() {
        let pool = memory_pool().await;
        let f = face_row(&pool, "p1", None, &axis(0)).await;
        let faces = load_faces(&pool, U).await.unwrap();
        assert_eq!(faces.len(), 1);
        assert_eq!(faces[0].id, f);
        assert!((faces[0].px - 200.0).abs() < 0.01, "px = {}", faces[0].px);
        assert_eq!(faces[0].embedding, axis(0));
    }

    /// The N8 remap bug, end to end: two existing people who look identical
    /// (the owner split them by hand) plus a new face like both. The pass must
    /// place the new face and leave both people — and every assigned face —
    /// exactly as they were.
    #[tokio::test]
    async fn a_pass_never_moves_an_assigned_face_or_merges_people() {
        let pool = memory_pool().await;
        person_row(&pool, 10, Some("Ann"), "-1 day").await;
        person_row(&pool, 20, None, "-1 day").await;
        let a1 = face_row(&pool, "a1", Some(10), &axis(0)).await;
        let a2 = face_row(&pool, "a2", Some(10), &axis(0)).await;
        let b1 = face_row(&pool, "b1", Some(20), &axis(0)).await;
        let b2 = face_row(&pool, "b2", Some(20), &axis(0)).await;
        // Manually assigned to Ann although it looks like nobody.
        let odd = face_row(&pool, "o1", Some(10), &axis(5)).await;
        let new = face_row(&pool, "n1", None, &axis(0)).await;

        let r = assign_new_faces(&pool, U, FaceParams::default())
            .await
            .unwrap();

        assert_eq!(cluster_of(&pool, a1).await, Some(10));
        assert_eq!(cluster_of(&pool, a2).await, Some(10));
        assert_eq!(cluster_of(&pool, b1).await, Some(20));
        assert_eq!(cluster_of(&pool, b2).await, Some(20));
        assert_eq!(cluster_of(&pool, odd).await, Some(10));
        let placed = cluster_of(&pool, new).await;
        assert!(
            matches!(placed, Some(10) | Some(20)),
            "new face → {placed:?}"
        );
        assert_eq!(r.placed, 1);
        assert_eq!(r.joined_existing, 1);
        assert_eq!(r.new_people, 0);
        let people: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM face_clusters")
            .fetch_one(&pool)
            .await
            .unwrap();
        assert_eq!(people, 2, "a person was merged away or a ghost created");
    }

    #[tokio::test]
    async fn new_faces_become_new_people_with_counts_and_tags() {
        let pool = memory_pool().await;
        let f1 = face_row(&pool, "p1", None, &axis(1)).await;
        let f2 = face_row(&pool, "p2", None, &axis(1)).await;
        let r = assign_new_faces(&pool, U, FaceParams::default())
            .await
            .unwrap();
        assert_eq!(r.new_people, 1);
        let c = cluster_of(&pool, f1).await.expect("placed");
        assert_eq!(cluster_of(&pool, f2).await, Some(c));
        let count: i64 = sqlx::query_scalar("SELECT photo_count FROM face_clusters WHERE id = ?1")
            .bind(c)
            .fetch_one(&pool)
            .await
            .unwrap();
        assert_eq!(count, 2);
        let tags: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM photo_tags WHERE tag = ?1")
            .bind(format!("person:Unknown Face #{c}"))
            .fetch_one(&pool)
            .await
            .unwrap();
        assert_eq!(tags, 2);
    }

    /// Ghosts (people with no faces) are deleted — unless just created, which
    /// is the split handler's insert-then-move window.
    #[tokio::test]
    async fn ghosts_are_deleted_but_fresh_people_are_not() {
        let pool = memory_pool().await;
        person_row(&pool, 1, Some("Gone"), "-1 day").await;
        person_row(&pool, 2, None, "-1 day").await;
        person_row(&pool, 3, None, "-10 seconds").await;
        person_row(&pool, 4, None, "-1 day").await;
        face_row(&pool, "p1", Some(4), &axis(0)).await;
        face_row(&pool, "p2", None, &axis(3)).await;

        let r = assign_new_faces(&pool, U, FaceParams::default())
            .await
            .unwrap();
        assert_eq!(r.ghosts_deleted, 2);
        let left: Vec<i64> =
            sqlx::query_scalar("SELECT id FROM face_clusters WHERE id <= 4 ORDER BY id")
                .fetch_all(&pool)
                .await
                .unwrap();
        assert_eq!(left, vec![3, 4]);
    }
}
