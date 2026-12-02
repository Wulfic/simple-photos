//! One-time People repair: re-cluster a library's faces from scratch with the
//! N8 algorithm (TODO §4g N8c, c2).
//!
//! `POST /api/ai/faces/recluster` — admin only, acts on the caller's library.
//! - Dry run by default (`dry_run` absent or `true`): computes the plan,
//!   writes nothing, returns counts — including `changed`, the number of faces
//!   that would move.
//! - `dry_run: false` must carry `expect_changed` equal to what a fresh plan
//!   computes inside the write transaction, else 409 and nothing is written.
//!   The count the owner confirmed is the count that gets applied.
//! - Every applied batch logs each moved face's old person and every person
//!   row as it was (migration 049) so `POST /api/ai/faces/recluster/undo`
//!   puts it back.
//!
//! `keep_named` (default **true**): faces of named people are anchors — those
//! people stay exactly as they are and only unnamed faces are regrouped.
//! Without it, names carry over by id adoption: each new group may take over
//! at most one old person id, greedily by (named first, most shared faces), so
//! an unchanged person keeps its id, name and URL. A name whose faces all
//! landed in a group that adopted a different named id is reported in
//! `names_lost` by the dry run.

use std::collections::{HashMap, HashSet};

use axum::extract::State;
use axum::http::HeaderMap;
use axum::Json;
use serde::{Deserialize, Serialize};
use sqlx::SqliteConnection;

use crate::ai::face_clustering::{FaceParams, Person};
use crate::ai::people::{cluster_blocking, load_faces, to_inputs, LoadedFace};
use crate::auth::middleware::AuthUser;
use crate::error::AppError;
use crate::state::AppState;

/// A person row as it is before the repair.
#[derive(Debug, Clone, sqlx::FromRow)]
pub struct OldPerson {
    pub id: i64,
    pub label: Option<String>,
}

impl OldPerson {
    fn named(&self) -> bool {
        self.label.as_deref().is_some_and(|l| !l.trim().is_empty())
    }
}

/// Where a face goes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Target {
    /// An existing person row (kept or adopted).
    Keep(i64),
    /// The k-th new person row.
    Fresh(usize),
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct NamedImpact {
    pub id: i64,
    pub label: String,
    pub faces_before: usize,
    /// Faces still in this id afterwards.
    pub faces_after: usize,
}

#[derive(Debug, Clone, Default, Serialize, PartialEq, Eq)]
pub struct Summary {
    pub keep_named: bool,
    pub faces: usize,
    /// Faces whose person changes. This is the number `expect_changed` confirms.
    pub changed: usize,
    /// People with ≥ 2 photos (what the People screen lists).
    pub people_before: usize,
    pub people_after: usize,
    pub largest_before: usize,
    pub largest_after: usize,
    pub new_people: usize,
    /// Person rows that end with no faces and are deleted (ghosts included).
    pub people_removed: usize,
    pub named: Vec<NamedImpact>,
    pub names_lost: Vec<String>,
}

#[derive(Debug)]
pub struct Plan {
    pub target: Vec<Target>,
    pub fresh: usize,
    pub summary: Summary,
}

/// Turn the algorithm's answer into concrete person ids. Pure.
pub fn plan(
    faces: &[LoadedFace],
    people: &[OldPerson],
    placed: &[Person],
    keep_named: bool,
) -> Plan {
    let mut taken: HashSet<i64> = HashSet::new();
    let mut overlap: HashMap<(usize, i64), usize> = HashMap::new();
    for (f, p) in faces.iter().zip(placed) {
        match *p {
            Person::Existing(id) => {
                taken.insert(id);
            }
            Person::New(k) => {
                if let Some(old) = f.cluster_id {
                    *overlap.entry((k, old)).or_default() += 1;
                }
            }
        }
    }
    let named: HashSet<i64> = people.iter().filter(|p| p.named()).map(|p| p.id).collect();
    let exists: HashSet<i64> = people.iter().map(|p| p.id).collect();
    let mut cand: Vec<(usize, i64, usize)> = overlap
        .into_iter()
        .filter(|((_, old), _)| exists.contains(old))
        .map(|((k, old), n)| (k, old, n))
        .collect();
    cand.sort_by(|a, b| {
        named
            .contains(&b.1)
            .cmp(&named.contains(&a.1))
            .then(b.2.cmp(&a.2))
            .then(a.1.cmp(&b.1))
            .then(a.0.cmp(&b.0))
    });
    let mut adopted: HashMap<usize, i64> = HashMap::new();
    for (k, old, _) in cand {
        if adopted.contains_key(&k) || taken.contains(&old) {
            continue;
        }
        adopted.insert(k, old);
        taken.insert(old);
    }
    let mut fresh_index: HashMap<usize, usize> = HashMap::new();
    let target: Vec<Target> = placed
        .iter()
        .map(|p| match *p {
            Person::Existing(id) => Target::Keep(id),
            Person::New(k) => match adopted.get(&k) {
                Some(&id) => Target::Keep(id),
                None => {
                    let next = fresh_index.len();
                    Target::Fresh(*fresh_index.entry(k).or_insert(next))
                }
            },
        })
        .collect();

    let changed = faces
        .iter()
        .zip(&target)
        .filter(|(f, t)| match t {
            Target::Keep(id) => f.cluster_id != Some(*id),
            Target::Fresh(_) => true,
        })
        .count();

    let before = group_stats(
        faces
            .iter()
            .map(|f| (f.cluster_id.map(Target::Keep), f.photo_id.as_str())),
    );
    let after = group_stats(
        target
            .iter()
            .zip(faces)
            .map(|(t, f)| (Some(*t), f.photo_id.as_str())),
    );

    let mut named_impact = Vec::new();
    let mut names_lost = Vec::new();
    for p in people.iter().filter(|p| p.named()) {
        let faces_before = faces.iter().filter(|f| f.cluster_id == Some(p.id)).count();
        let faces_after = target.iter().filter(|t| **t == Target::Keep(p.id)).count();
        let label = p.label.clone().unwrap_or_default();
        if faces_before > 0 && faces_after == 0 {
            names_lost.push(label.clone());
        }
        named_impact.push(NamedImpact {
            id: p.id,
            label,
            faces_before,
            faces_after,
        });
    }
    let kept_ids: HashSet<i64> = target
        .iter()
        .filter_map(|t| match t {
            Target::Keep(id) => Some(*id),
            Target::Fresh(_) => None,
        })
        .collect();

    Plan {
        fresh: fresh_index.len(),
        summary: Summary {
            keep_named,
            faces: faces.len(),
            changed,
            people_before: before.listed,
            people_after: after.listed,
            largest_before: before.largest,
            largest_after: after.largest,
            new_people: fresh_index.len(),
            people_removed: people.iter().filter(|p| !kept_ids.contains(&p.id)).count(),
            named: named_impact,
            names_lost,
        },
        target,
    }
}

struct GroupStats {
    listed: usize,
    largest: usize,
}

fn group_stats<'a>(rows: impl Iterator<Item = (Option<Target>, &'a str)>) -> GroupStats {
    let mut faces: HashMap<Target, usize> = HashMap::new();
    let mut photos: HashMap<Target, HashSet<&'a str>> = HashMap::new();
    for (t, photo) in rows {
        if let Some(t) = t {
            *faces.entry(t).or_default() += 1;
            photos.entry(t).or_default().insert(photo);
        }
    }
    GroupStats {
        listed: photos.values().filter(|p| p.len() >= 2).count(),
        largest: faces.values().copied().max().unwrap_or(0),
    }
}

async fn load_people(conn: &mut SqliteConnection, user_id: &str) -> sqlx::Result<Vec<OldPerson>> {
    sqlx::query_as("SELECT id, label FROM face_clusters WHERE user_id = ?1 ORDER BY id")
        .bind(user_id)
        .fetch_all(conn)
        .await
}

/// Load, cluster from scratch (anchoring named people when `keep_named`), plan.
async fn compute(
    conn: &mut SqliteConnection,
    user_id: &str,
    keep_named: bool,
    params: FaceParams,
) -> anyhow::Result<(Vec<LoadedFace>, Plan)> {
    let faces = load_faces(&mut *conn, user_id).await?;
    let people = load_people(&mut *conn, user_id).await?;
    let named: HashSet<i64> = people.iter().filter(|p| p.named()).map(|p| p.id).collect();
    let inputs = to_inputs(&faces, |f| {
        f.cluster_id.filter(|c| keep_named && named.contains(c))
    });
    let outcome = cluster_blocking(inputs, params).await?;
    let plan = plan(&faces, &people, &outcome.people, keep_named);
    tracing::info!(
        user_id = %user_id,
        stats = ?outcome.stats,
        "AI recluster: clustering stats"
    );
    Ok((faces, plan))
}

#[derive(Debug, Deserialize)]
pub struct ReclusterRequest {
    pub dry_run: Option<bool>,
    pub expect_changed: Option<usize>,
    pub keep_named: Option<bool>,
}

#[derive(Debug, Serialize)]
pub struct ReclusterResponse {
    pub dry_run: bool,
    pub batch_id: Option<String>,
    pub summary: Summary,
}

/// `POST /api/ai/faces/recluster`
pub async fn recluster(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<ReclusterRequest>,
) -> Result<Json<ReclusterResponse>, AppError> {
    crate::setup::admin::require_admin(&state, &auth).await?;
    let dry_run = crate::photos::date_repair::is_dry_run(req.dry_run);
    let keep_named = req.keep_named != Some(false);
    let params = FaceParams {
        link: state.config.ai.face_similarity_threshold,
        ..FaceParams::default()
    };
    tracing::info!(user_id = %auth.user_id, dry_run, keep_named, "AI recluster: start");

    if dry_run {
        let mut conn = state.read_pool.acquire().await?;
        let (_, plan) = compute(&mut conn, &auth.user_id, keep_named, params)
            .await
            .map_err(internal)?;
        tracing::info!(user_id = %auth.user_id, summary = ?plan.summary, "AI recluster: dry run");
        return Ok(Json(ReclusterResponse {
            dry_run: true,
            batch_id: None,
            summary: plan.summary,
        }));
    }

    let Some(expect) = req.expect_changed else {
        tracing::warn!(user_id = %auth.user_id, "AI recluster refused: apply without expect_changed");
        return Err(AppError::BadRequest(
            "apply needs expect_changed = the dry run's `changed`".into(),
        ));
    };
    let (batch_id, summary) = apply(&state.pool, &auth.user_id, keep_named, params, expect).await?;
    crate::audit::log(
        &state,
        crate::audit::AuditEvent::FaceRecluster,
        Some(&auth.user_id),
        &headers,
        Some(serde_json::json!({ "action": "apply", "batch_id": batch_id, "changed": summary.changed })),
    )
    .await;
    tracing::info!(
        user_id = %auth.user_id, batch_id = %batch_id, summary = ?summary,
        "AI recluster: applied — reverse with POST /api/ai/faces/recluster/undo {{\"batch_id\":\"{batch_id}\",\"dry_run\":false}}",
    );
    Ok(Json(ReclusterResponse {
        dry_run: false,
        batch_id: Some(batch_id),
        summary,
    }))
}

fn internal(e: anyhow::Error) -> AppError {
    tracing::error!(error = %e, "AI recluster failed");
    AppError::Internal(e.to_string())
}

/// Recompute the plan under the write lock and apply it iff it still moves
/// exactly `expect` faces. One transaction: all or nothing.
pub async fn apply(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    keep_named: bool,
    params: FaceParams,
    expect: usize,
) -> Result<(String, Summary), AppError> {
    let mut tx = crate::db::begin_write(pool).await?;
    let (faces, plan) = compute(&mut tx, user_id, keep_named, params)
        .await
        .map_err(internal)?;
    if plan.summary.changed != expect {
        tracing::warn!(
            user_id = %user_id, expect, changed = plan.summary.changed,
            "AI recluster refused: count changed since the dry run"
        );
        return Err(AppError::Conflict(format!(
            "the plan now moves {} faces, not {expect}; dry-run again",
            plan.summary.changed
        )));
    }
    let batch_id = uuid::Uuid::new_v4().to_string();
    sqlx::query(
        "INSERT INTO face_recluster_batches (batch_id, user_id, applied_at, keep_named, summary) \
         VALUES (?1, ?2, datetime('now'), ?3, ?4)",
    )
    .bind(&batch_id)
    .bind(user_id)
    .bind(keep_named)
    .bind(serde_json::to_string(&plan.summary).map_err(|e| AppError::Internal(e.to_string()))?)
    .execute(&mut *tx)
    .await?;
    sqlx::query(
        "INSERT INTO face_recluster_prev_people \
         (batch_id, cluster_id, label, representative, photo_count, created_at, updated_at) \
         SELECT ?1, id, label, representative, photo_count, created_at, updated_at \
         FROM face_clusters WHERE user_id = ?2",
    )
    .bind(&batch_id)
    .bind(user_id)
    .execute(&mut *tx)
    .await?;

    let mut fresh_ids = Vec::with_capacity(plan.fresh);
    for _ in 0..plan.fresh {
        let id = sqlx::query(
            "INSERT INTO face_clusters (user_id, photo_count, created_at, updated_at) \
             VALUES (?1, 0, datetime('now'), datetime('now'))",
        )
        .bind(user_id)
        .execute(&mut *tx)
        .await?
        .last_insert_rowid();
        fresh_ids.push(id);
    }
    let mut moved = 0usize;
    for (f, t) in faces.iter().zip(&plan.target) {
        let new_id = match *t {
            Target::Keep(id) => id,
            Target::Fresh(k) => fresh_ids[k],
        };
        if f.cluster_id == Some(new_id) {
            continue;
        }
        sqlx::query(
            "INSERT INTO face_recluster_prev_faces (batch_id, detection_id, old_cluster_id, new_cluster_id) \
             VALUES (?1, ?2, ?3, ?4)",
        )
        .bind(&batch_id)
        .bind(f.id)
        .bind(f.cluster_id)
        .bind(new_id)
        .execute(&mut *tx)
        .await?;
        sqlx::query("UPDATE face_detections SET cluster_id = ?1 WHERE id = ?2 AND user_id = ?3")
            .bind(new_id)
            .bind(f.id)
            .bind(user_id)
            .execute(&mut *tx)
            .await?;
        moved += 1;
    }
    if moved != plan.summary.changed {
        tracing::error!(
            moved,
            planned = plan.summary.changed,
            "AI recluster: moved count disagrees with plan; rolling back"
        );
        return Err(AppError::Internal(
            "recluster moved a different count than planned".into(),
        ));
    }
    let removed = finish_people(&mut tx, user_id, None).await?;
    tx.commit().await?;
    tracing::info!(user_id = %user_id, moved, removed, "AI recluster: committed");
    Ok((batch_id, plan.summary))
}

/// After faces move: drop people with no faces, recount every person, and
/// re-derive the user's `person:*` tags from scratch (they are AI-derived —
/// `ai_reprocess` clears them the same way).
///
/// `undo_of`: when undoing that batch, only the empty people the batch itself
/// created are dropped — the people it restored (ghosts included) stay, so the
/// undo is exact.
async fn finish_people(
    conn: &mut SqliteConnection,
    user_id: &str,
    undo_of: Option<&str>,
) -> sqlx::Result<u64> {
    let removed = sqlx::query(
        "DELETE FROM face_clusters WHERE user_id = ?1 \
         AND NOT EXISTS (SELECT 1 FROM face_detections d WHERE d.cluster_id = face_clusters.id) \
         AND (?2 IS NULL OR id NOT IN \
              (SELECT cluster_id FROM face_recluster_prev_people WHERE batch_id = ?2))",
    )
    .bind(user_id)
    .bind(undo_of)
    .execute(&mut *conn)
    .await?
    .rows_affected();
    sqlx::query(
        "UPDATE face_clusters SET photo_count = (\
             SELECT COUNT(DISTINCT d.photo_id) FROM face_detections d WHERE d.cluster_id = face_clusters.id), \
             updated_at = datetime('now') \
         WHERE user_id = ?1",
    )
    .bind(user_id)
    .execute(&mut *conn)
    .await?;
    sqlx::query("DELETE FROM photo_tags WHERE user_id = ?1 AND tag LIKE 'person:%'")
        .bind(user_id)
        .execute(&mut *conn)
        .await?;
    sqlx::query(
        "INSERT OR IGNORE INTO photo_tags (photo_id, user_id, tag, created_at) \
         SELECT DISTINCT fd.photo_id, ?1, \
                CASE WHEN fc.label IS NOT NULL AND fc.label != '' THEN 'person:' || fc.label \
                     ELSE 'person:Unknown Face #' || fc.id END, \
                datetime('now') \
         FROM face_detections fd JOIN face_clusters fc ON fc.id = fd.cluster_id \
         WHERE fd.user_id = ?1",
    )
    .bind(user_id)
    .execute(&mut *conn)
    .await?;
    Ok(removed)
}

#[derive(Debug, Deserialize)]
pub struct UndoRequest {
    pub batch_id: String,
    pub dry_run: Option<bool>,
}

#[derive(Debug, Serialize, PartialEq, Eq)]
pub struct UndoResponse {
    pub dry_run: bool,
    /// Faces put back in their old person.
    pub restored: usize,
    /// Faces left alone because they were moved again after the batch.
    pub skipped_moved_since: usize,
    pub people_restored: usize,
}

/// `POST /api/ai/faces/recluster/undo`
pub async fn recluster_undo(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<UndoRequest>,
) -> Result<Json<UndoResponse>, AppError> {
    crate::setup::admin::require_admin(&state, &auth).await?;
    let dry_run = crate::photos::date_repair::is_dry_run(req.dry_run);
    let batch_id = req.batch_id.trim();
    if batch_id.is_empty() {
        tracing::warn!(user_id = %auth.user_id, "AI recluster undo refused: empty batch_id");
        return Err(AppError::BadRequest("batch_id is empty".into()));
    }
    let resp = undo(&state.pool, &auth.user_id, batch_id, dry_run).await?;
    if !dry_run {
        crate::audit::log(
            &state,
            crate::audit::AuditEvent::FaceRecluster,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({ "action": "undo", "batch_id": batch_id, "restored": resp.restored })),
        )
        .await;
    }
    tracing::info!(user_id = %auth.user_id, batch_id, dry_run, result = ?resp, "AI recluster undo");
    Ok(Json(resp))
}

/// Put a batch back. A face moved again since the batch (manual fix, later
/// repair) keeps its newer person and is counted in `skipped_moved_since`.
pub async fn undo(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    batch_id: &str,
    dry_run: bool,
) -> Result<UndoResponse, AppError> {
    let mut tx = crate::db::begin_write(pool).await?;
    let open: Option<i64> = sqlx::query_scalar(
        "SELECT 1 FROM face_recluster_batches WHERE batch_id = ?1 AND user_id = ?2 AND undone_at IS NULL",
    )
    .bind(batch_id)
    .bind(user_id)
    .fetch_optional(&mut *tx)
    .await?;
    if open.is_none() {
        tracing::warn!(user_id = %user_id, batch_id, "AI recluster undo refused: no open batch");
        return Err(AppError::NotFound);
    }
    const STILL_THERE: &str =
        "FROM face_recluster_prev_faces pf JOIN face_detections d ON d.id = pf.detection_id \
         WHERE pf.batch_id = ?1 AND d.user_id = ?2 AND d.cluster_id IS pf.new_cluster_id";
    let restorable: i64 = sqlx::query_scalar(&format!("SELECT COUNT(*) {STILL_THERE}"))
        .bind(batch_id)
        .bind(user_id)
        .fetch_one(&mut *tx)
        .await?;
    let total: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM face_recluster_prev_faces WHERE batch_id = ?1")
            .bind(batch_id)
            .fetch_one(&mut *tx)
            .await?;
    let missing_people: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM face_recluster_prev_people pp WHERE pp.batch_id = ?1 \
         AND NOT EXISTS (SELECT 1 FROM face_clusters fc WHERE fc.id = pp.cluster_id)",
    )
    .bind(batch_id)
    .fetch_one(&mut *tx)
    .await?;
    let resp = UndoResponse {
        dry_run,
        restored: restorable as usize,
        skipped_moved_since: (total - restorable) as usize,
        people_restored: missing_people as usize,
    };
    if dry_run {
        return Ok(resp);
    }
    sqlx::query(
        "INSERT OR IGNORE INTO face_clusters (id, user_id, label, representative, photo_count, created_at, updated_at) \
         SELECT cluster_id, ?2, label, representative, photo_count, created_at, updated_at \
         FROM face_recluster_prev_people WHERE batch_id = ?1",
    )
    .bind(batch_id)
    .bind(user_id)
    .execute(&mut *tx)
    .await?;
    let restored = sqlx::query(
        "UPDATE face_detections SET cluster_id = (\
             SELECT pf.old_cluster_id FROM face_recluster_prev_faces pf \
             WHERE pf.batch_id = ?1 AND pf.detection_id = face_detections.id) \
         WHERE user_id = ?2 AND id IN (SELECT pf.detection_id FROM face_recluster_prev_faces pf \
             JOIN face_detections d ON d.id = pf.detection_id \
             WHERE pf.batch_id = ?1 AND d.cluster_id IS pf.new_cluster_id)",
    )
    .bind(batch_id)
    .bind(user_id)
    .execute(&mut *tx)
    .await?
    .rows_affected();
    // Labels: a person whose id was adopted keeps its row; put its label back.
    sqlx::query(
        "UPDATE face_clusters SET label = (\
             SELECT pp.label FROM face_recluster_prev_people pp \
             WHERE pp.batch_id = ?1 AND pp.cluster_id = face_clusters.id) \
         WHERE user_id = ?2 AND id IN (SELECT cluster_id FROM face_recluster_prev_people WHERE batch_id = ?1)",
    )
    .bind(batch_id)
    .bind(user_id)
    .execute(&mut *tx)
    .await?;
    finish_people(&mut tx, user_id, Some(batch_id)).await?;
    sqlx::query(
        "UPDATE face_recluster_batches SET undone_at = datetime('now') WHERE batch_id = ?1",
    )
    .bind(batch_id)
    .execute(&mut *tx)
    .await?;
    tx.commit().await?;
    if restored as usize != resp.restored {
        tracing::warn!(
            planned = resp.restored,
            restored,
            "AI recluster undo: restored count differs"
        );
    }
    Ok(UndoResponse {
        restored: restored as usize,
        ..resp
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::ai::people::tests::{axis, cluster_of, face_row, memory_pool, person_row, U};
    use sqlx::SqlitePool;

    fn lf(id: i64, cluster: Option<i64>, photo: &str) -> LoadedFace {
        LoadedFace {
            id,
            cluster_id: cluster,
            photo_id: photo.into(),
            px: 200.0,
            embedding: vec![],
        }
    }

    fn op(id: i64, label: Option<&str>) -> OldPerson {
        OldPerson {
            id,
            label: label.map(Into::into),
        }
    }

    #[test]
    fn unchanged_people_keep_their_ids() {
        let faces = [
            lf(1, Some(10), "a"),
            lf(2, Some(10), "b"),
            lf(3, Some(20), "c"),
        ];
        let people = [op(10, Some("Ann")), op(20, None)];
        let p = plan(
            &faces,
            &people,
            &[Person::New(0), Person::New(0), Person::New(1)],
            false,
        );
        assert_eq!(
            p.target,
            vec![Target::Keep(10), Target::Keep(10), Target::Keep(20)]
        );
        assert_eq!(p.summary.changed, 0);
        assert_eq!(p.fresh, 0);
        assert_eq!(p.summary.people_removed, 0);
    }

    /// The live blob: one named person holding two people. The bigger part
    /// keeps the id (and so the name); the rest becomes a new person.
    #[test]
    fn a_split_person_keeps_its_name_on_the_bigger_part() {
        let faces = [
            lf(1, Some(10), "a"),
            lf(2, Some(10), "b"),
            lf(3, Some(10), "c"),
            lf(4, Some(10), "d"),
            lf(5, Some(10), "e"),
        ];
        let people = [op(10, Some("Ann")), op(99, None)];
        let placed = [
            Person::New(0),
            Person::New(1),
            Person::New(0),
            Person::New(1),
            Person::New(0),
        ];
        let p = plan(&faces, &people, &placed, false);
        assert_eq!(p.target[0], Target::Keep(10));
        assert_eq!(p.target[1], Target::Fresh(0));
        assert_eq!(p.summary.changed, 2);
        assert_eq!(
            p.summary.named,
            vec![NamedImpact {
                id: 10,
                label: "Ann".into(),
                faces_before: 5,
                faces_after: 3
            }]
        );
        assert!(p.summary.names_lost.is_empty());
        assert_eq!(p.summary.people_removed, 1, "ghost 99 goes");
        assert_eq!(p.summary.largest_before, 5);
        assert_eq!(p.summary.largest_after, 3);
    }

    #[test]
    fn a_named_id_wins_over_a_bigger_unnamed_one_and_lost_names_are_reported() {
        let faces = [
            lf(1, Some(10), "a"),
            lf(2, Some(10), "b"),
            lf(3, Some(10), "c"),
            lf(4, Some(20), "d"),
            lf(5, Some(30), "e"),
            lf(6, Some(30), "f"),
        ];
        let people = [op(10, None), op(20, Some("Bob")), op(30, Some("Cy"))];
        let p = plan(&faces, &people, &[Person::New(0); 6], false);
        // Named first, then overlap: Cy (2 faces) beats Bob (1) and unnamed 10 (3).
        assert!(
            p.target.iter().all(|t| *t == Target::Keep(30)),
            "{:?}",
            p.target
        );
        assert_eq!(p.summary.names_lost, vec!["Bob".to_string()]);
        assert_eq!(p.summary.changed, 4);
    }

    type Snapshot = (Vec<(i64, Option<i64>)>, Vec<(i64, Option<String>)>);

    async fn snapshot(pool: &SqlitePool) -> Snapshot {
        let faces = sqlx::query_as("SELECT id, cluster_id FROM face_detections ORDER BY id")
            .fetch_all(pool)
            .await
            .unwrap();
        let people = sqlx::query_as("SELECT id, label FROM face_clusters ORDER BY id")
            .fetch_all(pool)
            .await
            .unwrap();
        (faces, people)
    }

    async fn batches(pool: &SqlitePool) -> i64 {
        sqlx::query_scalar("SELECT COUNT(*) FROM face_recluster_batches")
            .fetch_one(pool)
            .await
            .unwrap()
    }

    /// Ann's row holds two different looks (the merge bug); 30 is a named ghost.
    async fn blob_library(pool: &SqlitePool) -> (i64, i64, i64, i64) {
        person_row(pool, 10, Some("Ann"), "-1 day").await;
        person_row(pool, 30, Some("Old"), "-1 day").await;
        let a1 = face_row(pool, "a1", Some(10), &axis(0)).await;
        let a2 = face_row(pool, "a2", Some(10), &axis(0)).await;
        let b1 = face_row(pool, "b1", Some(10), &axis(1)).await;
        let b2 = face_row(pool, "b2", Some(10), &axis(1)).await;
        (a1, a2, b1, b2)
    }

    async fn dry(pool: &SqlitePool, keep_named: bool) -> Summary {
        let mut conn = pool.acquire().await.unwrap();
        compute(&mut conn, U, keep_named, FaceParams::default())
            .await
            .unwrap()
            .1
            .summary
    }

    #[tokio::test]
    async fn the_dry_run_writes_nothing() {
        let pool = memory_pool().await;
        blob_library(&pool).await;
        let before = snapshot(&pool).await;
        let s = dry(&pool, false).await;
        assert_eq!(s.changed, 2);
        assert_eq!(snapshot(&pool).await, before);
        assert_eq!(batches(&pool).await, 0);
    }

    #[tokio::test]
    async fn apply_refuses_a_count_that_is_not_the_plan() {
        let pool = memory_pool().await;
        blob_library(&pool).await;
        let before = snapshot(&pool).await;
        for wrong in [0, 1, 3, 4000] {
            let err = apply(&pool, U, false, FaceParams::default(), wrong)
                .await
                .unwrap_err();
            assert!(
                matches!(err, AppError::Conflict(_)),
                "expect {wrong}: {err:?}"
            );
        }
        assert_eq!(
            snapshot(&pool).await,
            before,
            "a refused apply wrote something"
        );
        assert_eq!(batches(&pool).await, 0);
    }

    #[tokio::test]
    async fn apply_splits_the_blob_and_undo_puts_everything_back() {
        let pool = memory_pool().await;
        let (a1, a2, b1, b2) = blob_library(&pool).await;
        let before = snapshot(&pool).await;

        let (batch, s) = apply(&pool, U, false, FaceParams::default(), 2)
            .await
            .unwrap();
        assert_eq!(s.changed, 2);
        assert_eq!(cluster_of(&pool, a1).await, cluster_of(&pool, a2).await);
        assert_eq!(cluster_of(&pool, b1).await, cluster_of(&pool, b2).await);
        assert_ne!(cluster_of(&pool, a1).await, cluster_of(&pool, b1).await);
        let ghost: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM face_clusters WHERE id = 30")
            .fetch_one(&pool)
            .await
            .unwrap();
        assert_eq!(ghost, 0, "ghost not removed");
        let tags: i64 =
            sqlx::query_scalar("SELECT COUNT(*) FROM photo_tags WHERE tag = 'person:Ann'")
                .fetch_one(&pool)
                .await
                .unwrap();
        assert_eq!(tags, 2, "Ann's tags should follow her two remaining photos");

        let applied = snapshot(&pool).await;
        let preview = undo(&pool, U, &batch, true).await.unwrap();
        assert_eq!(preview.restored, 2);
        assert_eq!(snapshot(&pool).await, applied, "undo dry run wrote");

        let done = undo(&pool, U, &batch, false).await.unwrap();
        assert_eq!(done.restored, 2);
        assert_eq!(snapshot(&pool).await, before, "undo is not exact");
        assert!(
            matches!(undo(&pool, U, &batch, false).await, Err(AppError::NotFound)),
            "undone twice"
        );
    }

    #[tokio::test]
    async fn undo_leaves_a_face_moved_again_since_the_batch() {
        let pool = memory_pool().await;
        let (_, _, b1, _) = blob_library(&pool).await;
        let (batch, _) = apply(&pool, U, false, FaceParams::default(), 2)
            .await
            .unwrap();
        // The owner fixes b1 by hand after the repair.
        sqlx::query("UPDATE face_detections SET cluster_id = 10 WHERE id = ?1")
            .bind(b1)
            .execute(&pool)
            .await
            .unwrap();
        let r = undo(&pool, U, &batch, false).await.unwrap();
        assert_eq!(r.skipped_moved_since, 1);
        assert_eq!(r.restored, 1);
        assert_eq!(cluster_of(&pool, b1).await, Some(10));
    }

    #[tokio::test]
    async fn keep_named_leaves_named_people_exactly_as_they_are() {
        let pool = memory_pool().await;
        blob_library(&pool).await;
        let s = dry(&pool, true).await;
        assert_eq!(s.changed, 0, "a named person was regrouped: {s:?}");
        assert!(s.keep_named);
    }

    /// The reverse quoted in `049_face_recluster_log.sql`, read from the file
    /// and run.
    #[tokio::test]
    async fn the_documented_reverse_drops_the_tables() {
        let pool = memory_pool().await;
        let sql = include_str!("../../migrations/049_face_recluster_log.sql");
        let drops: Vec<&str> = sql
            .lines()
            .filter_map(|l| l.trim_start_matches("--").trim().strip_prefix("DROP "))
            .collect();
        assert_eq!(drops.len(), 3, "reverse block changed shape");
        for d in drops {
            sqlx::query(&format!("DROP {d}"))
                .execute(&pool)
                .await
                .unwrap();
        }
        let left: i64 = sqlx::query_scalar(
            "SELECT COUNT(*) FROM sqlite_master WHERE name LIKE 'face_recluster%'",
        )
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(left, 0);
        // People are untouched by the reverse.
        person_row(&pool, 1, None, "-1 day").await;
    }
}
