//! Switch a library from its old pets to the new detector's (O3).
//!
//! `POST /api/ai/pets/rebuild` — admin only, acts on the caller's library.
//! - Dry run by default: groups every new-model detection from scratch at
//!   `threshold` and reports what the Pets list would become — group sizes,
//!   which old names carry over and which are lost. Writes nothing.
//! - Apply (`dry_run: false`) needs `expect_changed` equal to a fresh plan's
//!   `changed`, and refuses while the backfill has photos left or while the
//!   library is already switched. One write transaction: every pet row and
//!   every detection whose pet changes is logged under a batch id first.
//!
//! **Names carry over by photo overlap.** Old and new rows are different
//! detections of the same photos, so a new group adopts an old pet's id (and
//! with it the name, URL and any secure-album references) when they share the
//! most photos — named pets first, same species only, each id at most once.
//! Old (`mnv2`) rows are kept, clusterless, so `/rebuild/undo` can put them
//! back exactly.
//!
//! After apply, new photos join pets through the incremental pass at the
//! batch's threshold (`pet_pipeline::active_link`).

use std::collections::{HashMap, HashSet};

use axum::extract::State;
use axum::http::HeaderMap;
use axum::Json;
use serde::{Deserialize, Serialize};
use sqlx::SqliteConnection;

use crate::ai::animal;
use crate::ai::face_clustering::Person;
use crate::ai::pet_pipeline::{load_pets, place_pets, LoadedPet, DEFAULT_LINK};
use crate::auth::middleware::AuthUser;
use crate::error::AppError;
use crate::state::AppState;

/// Accepted `threshold` range.
pub const MIN_THRESHOLD: f32 = 0.30;
pub const MAX_THRESHOLD: f32 = 0.95;
/// Groups listed individually in the summary.
const TOP_GROUPS: usize = 15;

/// A pet row as it is before the rebuild.
#[derive(Debug, Clone, sqlx::FromRow)]
pub struct OldPet {
    pub id: i64,
    pub label: Option<String>,
    pub species: String,
}

impl OldPet {
    fn name(&self) -> Option<&str> {
        self.label.as_deref().filter(|l| !l.trim().is_empty())
    }
}

/// Where a new-model detection goes.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Target {
    /// An old pet id the group adopted.
    Keep(i64),
    /// The k-th new pet row.
    Fresh(usize),
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct NamedImpact {
    pub id: i64,
    pub label: String,
    pub species: String,
    pub photos_before: usize,
    /// Photos of the group that adopted this id (0 ⇒ the name is lost).
    pub photos_after: usize,
    /// Photos both had.
    pub shared_photos: usize,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct GroupSize {
    pub species: String,
    pub photos: usize,
    /// The old name it carries, if any.
    pub label: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, PartialEq)]
pub struct Summary {
    pub threshold: f32,
    /// New-model detections (all of them get a pet).
    pub new_detections: usize,
    /// Old detections that currently have a pet (all of them lose it).
    pub old_detections: usize,
    /// Detections whose pet changes — what `expect_changed` confirms.
    pub changed: usize,
    pub photos_with_pets_before: usize,
    pub photos_with_pets_after: usize,
    /// Pets with ≥ 2 photos (what the Pets screen lists).
    pub pets_before: usize,
    pub pets_after: usize,
    pub largest_before: usize,
    pub largest_after: usize,
    pub new_pets: usize,
    /// Old pet rows no group adopted (deleted; restorable by undo).
    pub pets_removed: usize,
    pub named: Vec<NamedImpact>,
    pub names_lost: Vec<String>,
    /// The biggest new groups, by photos.
    pub top_groups: Vec<GroupSize>,
    /// Processed photos the pet detector has not seen yet (apply needs 0).
    pub backfill_remaining: i64,
}

#[derive(Debug)]
pub struct Plan {
    pub target: Vec<Target>,
    /// Species of each fresh pet.
    pub fresh_species: Vec<String>,
    pub summary: Summary,
}

fn listed_and_largest<'a>(groups: impl Iterator<Item = &'a HashSet<&'a str>>) -> (usize, usize) {
    let mut listed = 0;
    let mut largest = 0;
    for g in groups {
        if g.len() >= 2 {
            listed += 1;
        }
        largest = largest.max(g.len());
    }
    (listed, largest)
}

/// Turn the algorithm's grouping of the new rows into pet ids. Pure.
///
/// `groups[i]` is row `i`'s group index. `old_rows` = (photo, old pet id) of
/// every old detection with a pet.
pub fn plan(
    pets: &[LoadedPet],
    groups: &[usize],
    old: &[OldPet],
    old_rows: &[(String, i64)],
    threshold: f32,
) -> Plan {
    let old_by_id: HashMap<i64, &OldPet> = old.iter().map(|p| (p.id, p)).collect();
    let mut old_photos: HashMap<i64, HashSet<&str>> = HashMap::new();
    for (photo, id) in old_rows {
        old_photos.entry(*id).or_default().insert(photo.as_str());
    }

    // Group k → its species and photos.
    let mut group_photos: HashMap<usize, HashSet<&str>> = HashMap::new();
    let mut group_species: HashMap<usize, &str> = HashMap::new();
    for (pet, &k) in pets.iter().zip(groups) {
        group_photos
            .entry(k)
            .or_default()
            .insert(pet.face.photo_id.as_str());
        group_species.entry(k).or_insert(pet.species.as_str());
    }

    // Candidate adoptions: (group, old id, shared photos), same species.
    let mut cand: Vec<(usize, i64, usize)> = Vec::new();
    for (&k, photos) in &group_photos {
        for (&id, ophotos) in &old_photos {
            let Some(o) = old_by_id.get(&id) else {
                continue;
            };
            if o.species != group_species[&k] {
                continue;
            }
            let shared = photos.intersection(ophotos).count();
            if shared > 0 {
                cand.push((k, id, shared));
            }
        }
    }
    let is_named = |id: &i64| old_by_id.get(id).is_some_and(|o| o.name().is_some());
    cand.sort_by(|a, b| {
        is_named(&b.1)
            .cmp(&is_named(&a.1))
            .then(b.2.cmp(&a.2))
            .then(a.1.cmp(&b.1))
            .then(a.0.cmp(&b.0))
    });
    let mut adopted: HashMap<usize, i64> = HashMap::new();
    let mut taken: HashSet<i64> = HashSet::new();
    for (k, id, _) in &cand {
        if adopted.contains_key(k) || taken.contains(id) {
            continue;
        }
        adopted.insert(*k, *id);
        taken.insert(*id);
    }

    // Fresh ids in first-row order (deterministic).
    let mut fresh_index: HashMap<usize, usize> = HashMap::new();
    let mut fresh_species: Vec<String> = Vec::new();
    let target: Vec<Target> = pets
        .iter()
        .zip(groups)
        .map(|(pet, &k)| match adopted.get(&k) {
            Some(&id) => Target::Keep(id),
            None => Target::Fresh(*fresh_index.entry(k).or_insert_with(|| {
                fresh_species.push(pet.species.clone());
                fresh_species.len() - 1
            })),
        })
        .collect();

    let changed = old_rows.len()
        + pets
            .iter()
            .zip(&target)
            .filter(|(pet, t)| match t {
                Target::Keep(id) => pet.face.cluster_id != Some(*id),
                Target::Fresh(_) => true,
            })
            .count();

    let (pets_before, largest_before) = listed_and_largest(old_photos.values());
    let (pets_after, largest_after) = listed_and_largest(group_photos.values());

    let mut named = Vec::new();
    let mut names_lost = Vec::new();
    let adopter: HashMap<i64, usize> = adopted.iter().map(|(k, id)| (*id, *k)).collect();
    let mut old_sorted: Vec<&OldPet> = old.iter().collect();
    old_sorted.sort_by_key(|o| o.id);
    for o in old_sorted {
        let Some(label) = o.name() else { continue };
        let before = old_photos.get(&o.id);
        let after = adopter.get(&o.id).and_then(|k| group_photos.get(k));
        let shared = match (before, after) {
            (Some(b), Some(a)) => b.intersection(a).count(),
            _ => 0,
        };
        let photos_after = after.map_or(0, HashSet::len);
        if photos_after == 0 {
            names_lost.push(label.to_string());
        }
        named.push(NamedImpact {
            id: o.id,
            label: label.to_string(),
            species: o.species.clone(),
            photos_before: before.map_or(0, HashSet::len),
            photos_after,
            shared_photos: shared,
        });
    }

    let mut top: Vec<(usize, GroupSize)> = group_photos
        .iter()
        .map(|(k, photos)| {
            (
                *k,
                GroupSize {
                    species: group_species[k].to_string(),
                    photos: photos.len(),
                    label: adopted
                        .get(k)
                        .and_then(|id| old_by_id.get(id))
                        .and_then(|o| o.name())
                        .map(str::to_string),
                },
            )
        })
        .collect();
    top.sort_by(|a, b| b.1.photos.cmp(&a.1.photos).then(a.0.cmp(&b.0)));

    let new_photos: HashSet<&str> = pets.iter().map(|p| p.face.photo_id.as_str()).collect();
    let old_photo_set: HashSet<&str> = old_rows.iter().map(|(p, _)| p.as_str()).collect();
    Plan {
        summary: Summary {
            threshold,
            new_detections: pets.len(),
            old_detections: old_rows.len(),
            changed,
            photos_with_pets_before: old_photo_set.len(),
            photos_with_pets_after: new_photos.len(),
            pets_before,
            pets_after,
            largest_before,
            largest_after,
            new_pets: fresh_species.len(),
            pets_removed: old.iter().filter(|o| !taken.contains(&o.id)).count(),
            named,
            names_lost,
            top_groups: top.into_iter().take(TOP_GROUPS).map(|(_, g)| g).collect(),
            backfill_remaining: 0,
        },
        target,
        fresh_species,
    }
}

async fn backfill_remaining(conn: &mut SqliteConnection, user_id: &str) -> sqlx::Result<i64> {
    // Joined to `photos`: an orphaned processed row (no FK) is never scanned
    // and must not block apply forever (live 12-08: 33 such rows).
    sqlx::query_scalar(
        "SELECT COUNT(*) FROM ai_processed_photos ap \
         JOIN photos p ON p.id = ap.photo_id AND p.user_id = ap.user_id \
         WHERE ap.user_id = ?1 \
           AND NOT EXISTS (SELECT 1 FROM pet_scans s WHERE s.photo_id = ap.photo_id AND s.model = ?2)",
    )
    .bind(user_id)
    .bind(animal::MODEL)
    .fetch_one(conn)
    .await
}

async fn live_batch(conn: &mut SqliteConnection, user_id: &str) -> sqlx::Result<Option<String>> {
    sqlx::query_scalar(
        "SELECT batch_id FROM pet_rebuild_batches WHERE user_id = ?1 AND undone_at IS NULL \
         ORDER BY applied_at DESC, rowid DESC LIMIT 1",
    )
    .bind(user_id)
    .fetch_optional(conn)
    .await
}

async fn compute(
    conn: &mut SqliteConnection,
    user_id: &str,
    threshold: f32,
) -> anyhow::Result<(Vec<LoadedPet>, Plan)> {
    let pets = load_pets(&mut *conn, user_id).await?;
    let old: Vec<OldPet> = sqlx::query_as(
        "SELECT id, label, species FROM pet_clusters WHERE user_id = ?1 ORDER BY id",
    )
    .bind(user_id)
    .fetch_all(&mut *conn)
    .await?;
    let old_rows: Vec<(String, i64)> = sqlx::query_as(
        "SELECT photo_id, cluster_id FROM pet_detections \
         WHERE user_id = ?1 AND model != ?2 AND cluster_id IS NOT NULL ORDER BY id",
    )
    .bind(user_id)
    .bind(animal::MODEL)
    .fetch_all(&mut *conn)
    .await?;
    // No anchors: every new row is grouped from scratch.
    let groups = place_pets(&pets, threshold, |_| None)
        .await?
        .into_iter()
        .map(|p| match p {
            Person::New(k) => Ok(k),
            Person::Existing(id) => Err(anyhow::anyhow!(
                "unanchored rebuild placed a row in pet {id}"
            )),
        })
        .collect::<anyhow::Result<Vec<usize>>>()?;
    let mut plan = plan(&pets, &groups, &old, &old_rows, threshold);
    plan.summary.backfill_remaining = backfill_remaining(&mut *conn, user_id).await?;
    Ok((pets, plan))
}

#[derive(Debug, Deserialize)]
pub struct RebuildRequest {
    pub dry_run: Option<bool>,
    pub expect_changed: Option<usize>,
    pub threshold: Option<f32>,
}

#[derive(Debug, Serialize)]
pub struct RebuildResponse {
    pub dry_run: bool,
    pub batch_id: Option<String>,
    pub summary: Summary,
}

fn internal(e: anyhow::Error) -> AppError {
    tracing::error!(error = %e, "AI pet rebuild failed");
    AppError::Internal(e.to_string())
}

/// `threshold` absent ⇒ the default; outside the accepted range ⇒ 400.
pub fn check_threshold(t: Option<f32>) -> Result<f32, AppError> {
    let t = t.unwrap_or(DEFAULT_LINK);
    if !(MIN_THRESHOLD..=MAX_THRESHOLD).contains(&t) {
        return Err(AppError::BadRequest(format!(
            "threshold must be within {MIN_THRESHOLD}..={MAX_THRESHOLD}"
        )));
    }
    Ok(t)
}

/// `POST /api/ai/pets/rebuild`
pub async fn rebuild(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<RebuildRequest>,
) -> Result<Json<RebuildResponse>, AppError> {
    crate::setup::admin::require_admin(&state, &auth).await?;
    let dry_run = crate::photos::date_repair::is_dry_run(req.dry_run);
    let threshold = check_threshold(req.threshold).inspect_err(|_| {
        tracing::warn!(user_id = %auth.user_id, threshold = ?req.threshold, "AI pet rebuild refused: threshold out of range")
    })?;
    tracing::info!(user_id = %auth.user_id, dry_run, threshold, "AI pet rebuild: start");

    if dry_run {
        let mut conn = state.read_pool.acquire().await?;
        let start = std::time::Instant::now();
        let (_, plan) = compute(&mut conn, &auth.user_id, threshold)
            .await
            .map_err(internal)?;
        tracing::info!(
            user_id = %auth.user_id,
            elapsed_ms = start.elapsed().as_millis(),
            summary = ?plan.summary,
            "AI pet rebuild: dry run"
        );
        return Ok(Json(RebuildResponse {
            dry_run: true,
            batch_id: None,
            summary: plan.summary,
        }));
    }

    let Some(expect) = req.expect_changed else {
        tracing::warn!(user_id = %auth.user_id, "AI pet rebuild refused: apply without expect_changed");
        return Err(AppError::BadRequest(
            "apply needs expect_changed = the dry run's `changed`".into(),
        ));
    };
    let (batch_id, summary) = apply(&state.pool, &auth.user_id, threshold, expect).await?;
    crate::audit::log(
        &state,
        crate::audit::AuditEvent::PetRebuild,
        Some(&auth.user_id),
        &headers,
        Some(serde_json::json!({ "action": "apply", "batch_id": batch_id, "changed": summary.changed, "threshold": threshold })),
    )
    .await;
    tracing::info!(
        user_id = %auth.user_id, batch_id = %batch_id, summary = ?summary,
        "AI pet rebuild: applied — reverse with POST /api/ai/pets/rebuild/undo {{\"batch_id\":\"{batch_id}\",\"dry_run\":false}}",
    );
    Ok(Json(RebuildResponse {
        dry_run: false,
        batch_id: Some(batch_id),
        summary,
    }))
}

/// Re-derive every `pet:` tag of the user: a pet's name, else its species,
/// for every detection with a pet; the species for new-model detections still
/// waiting for one. Pet tags are AI-derived (`ai_reprocess` clears them too).
async fn retag_all_pets(conn: &mut SqliteConnection, user_id: &str) -> sqlx::Result<()> {
    sqlx::query("DELETE FROM photo_tags WHERE user_id = ?1 AND tag LIKE 'pet:%'")
        .bind(user_id)
        .execute(&mut *conn)
        .await?;
    sqlx::query(
        "INSERT OR IGNORE INTO photo_tags (photo_id, user_id, tag, created_at) \
         SELECT DISTINCT pd.photo_id, ?1, \
                CASE WHEN pc.label IS NOT NULL AND pc.label != '' THEN 'pet:' || pc.label \
                     WHEN pc.id IS NOT NULL THEN 'pet:' || pc.species \
                     ELSE 'pet:' || pd.species END, \
                datetime('now') \
         FROM pet_detections pd LEFT JOIN pet_clusters pc ON pc.id = pd.cluster_id \
         WHERE pd.user_id = ?1 AND (pd.cluster_id IS NOT NULL OR pd.model = ?2)",
    )
    .bind(user_id)
    .bind(animal::MODEL)
    .execute(&mut *conn)
    .await?;
    Ok(())
}

async fn recount(conn: &mut SqliteConnection, user_id: &str) -> sqlx::Result<()> {
    sqlx::query(
        "UPDATE pet_clusters SET photo_count = (\
             SELECT COUNT(DISTINCT d.photo_id) FROM pet_detections d WHERE d.cluster_id = pet_clusters.id), \
             updated_at = datetime('now') \
         WHERE user_id = ?1",
    )
    .bind(user_id)
    .execute(conn)
    .await?;
    Ok(())
}

/// Recompute the plan under the write lock and apply it iff it still changes
/// exactly `expect` detections. One transaction: all or nothing.
pub async fn apply(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    threshold: f32,
    expect: usize,
) -> Result<(String, Summary), AppError> {
    let mut tx = crate::db::begin_write(pool).await?;
    if let Some(b) = live_batch(&mut tx, user_id).await? {
        tracing::warn!(user_id = %user_id, batch_id = %b, "AI pet rebuild refused: already switched");
        return Err(AppError::Conflict(format!(
            "this library was already rebuilt (batch {b}); undo it first"
        )));
    }
    let (pets, plan) = compute(&mut tx, user_id, threshold)
        .await
        .map_err(internal)?;
    if plan.summary.backfill_remaining > 0 {
        tracing::warn!(user_id = %user_id, remaining = plan.summary.backfill_remaining, "AI pet rebuild refused: backfill unfinished");
        return Err(AppError::Conflict(format!(
            "the pet backfill still has {} photos to scan; apply once it is 0",
            plan.summary.backfill_remaining
        )));
    }
    if plan.summary.changed != expect {
        tracing::warn!(user_id = %user_id, expect, changed = plan.summary.changed, "AI pet rebuild refused: count changed since the dry run");
        return Err(AppError::Conflict(format!(
            "the plan now changes {} detections, not {expect}; dry-run again",
            plan.summary.changed
        )));
    }
    let batch_id = uuid::Uuid::new_v4().to_string();
    sqlx::query(
        "INSERT INTO pet_rebuild_batches (batch_id, user_id, model, threshold, applied_at, summary) \
         VALUES (?1, ?2, ?3, ?4, datetime('now'), ?5)",
    )
    .bind(&batch_id)
    .bind(user_id)
    .bind(animal::MODEL)
    .bind(threshold)
    .bind(serde_json::to_string(&plan.summary).map_err(|e| AppError::Internal(e.to_string()))?)
    .execute(&mut *tx)
    .await?;
    sqlx::query(
        "INSERT INTO pet_rebuild_prev_pets \
         (batch_id, cluster_id, label, species, representative, photo_count, created_at, updated_at) \
         SELECT ?1, id, label, species, representative, photo_count, created_at, updated_at \
         FROM pet_clusters WHERE user_id = ?2",
    )
    .bind(&batch_id)
    .bind(user_id)
    .execute(&mut *tx)
    .await?;
    // Old detections lose their pet (logged first).
    sqlx::query(
        "INSERT INTO pet_rebuild_prev_detections (batch_id, detection_id, old_cluster_id, new_cluster_id) \
         SELECT ?1, id, cluster_id, NULL FROM pet_detections \
         WHERE user_id = ?2 AND model != ?3 AND cluster_id IS NOT NULL",
    )
    .bind(&batch_id)
    .bind(user_id)
    .bind(animal::MODEL)
    .execute(&mut *tx)
    .await?;
    let cleared = sqlx::query(
        "UPDATE pet_detections SET cluster_id = NULL \
         WHERE user_id = ?1 AND model != ?2 AND cluster_id IS NOT NULL",
    )
    .bind(user_id)
    .bind(animal::MODEL)
    .execute(&mut *tx)
    .await?
    .rows_affected() as usize;

    let mut fresh_ids = Vec::with_capacity(plan.fresh_species.len());
    for species in &plan.fresh_species {
        let id = sqlx::query(
            "INSERT INTO pet_clusters (user_id, species, photo_count, created_at, updated_at) \
             VALUES (?1, ?2, 0, datetime('now'), datetime('now'))",
        )
        .bind(user_id)
        .bind(species)
        .execute(&mut *tx)
        .await?
        .last_insert_rowid();
        fresh_ids.push(id);
    }
    let mut placed = 0usize;
    for (pet, t) in pets.iter().zip(&plan.target) {
        let new_id = match *t {
            Target::Keep(id) => id,
            Target::Fresh(k) => fresh_ids[k],
        };
        if pet.face.cluster_id == Some(new_id) {
            continue;
        }
        sqlx::query(
            "INSERT INTO pet_rebuild_prev_detections (batch_id, detection_id, old_cluster_id, new_cluster_id) \
             VALUES (?1, ?2, ?3, ?4)",
        )
        .bind(&batch_id)
        .bind(pet.face.id)
        .bind(pet.face.cluster_id)
        .bind(new_id)
        .execute(&mut *tx)
        .await?;
        sqlx::query("UPDATE pet_detections SET cluster_id = ?1 WHERE id = ?2 AND user_id = ?3")
            .bind(new_id)
            .bind(pet.face.id)
            .bind(user_id)
            .execute(&mut *tx)
            .await?;
        placed += 1;
    }
    if cleared + placed != plan.summary.changed {
        tracing::error!(
            cleared,
            placed,
            planned = plan.summary.changed,
            "AI pet rebuild: changed count disagrees with plan; rolling back"
        );
        return Err(AppError::Internal(
            "pet rebuild changed a different count than planned".into(),
        ));
    }
    // Adopted pets keep id + name; their old cover may not show the new
    // animal, so the list picks a fresh one (logged in prev_pets for undo).
    sqlx::query("UPDATE pet_clusters SET representative = NULL WHERE user_id = ?1")
        .bind(user_id)
        .execute(&mut *tx)
        .await?;
    let removed = sqlx::query(
        "DELETE FROM pet_clusters WHERE user_id = ?1 \
         AND NOT EXISTS (SELECT 1 FROM pet_detections d WHERE d.cluster_id = pet_clusters.id)",
    )
    .bind(user_id)
    .execute(&mut *tx)
    .await?
    .rows_affected();
    recount(&mut tx, user_id).await?;
    retag_all_pets(&mut tx, user_id).await?;
    tx.commit().await?;
    tracing::info!(user_id = %user_id, batch_id = %batch_id, cleared, placed, removed, "AI pet rebuild: committed");
    Ok((batch_id, plan.summary))
}

#[derive(Debug, Deserialize)]
pub struct UndoRequest {
    pub batch_id: String,
    pub dry_run: Option<bool>,
}

#[derive(Debug, Serialize, PartialEq, Eq)]
pub struct UndoResponse {
    pub dry_run: bool,
    /// Old detections given their old pet back.
    pub restored: usize,
    /// New-model detections that go back to waiting (unplaced).
    pub unplaced: usize,
    /// Old pet rows re-created.
    pub pets_restored: usize,
    /// Names given since the rebuild to pets the undo deletes.
    pub names_dropped: Vec<String>,
}

/// `POST /api/ai/pets/rebuild/undo`
pub async fn rebuild_undo(
    State(state): State<AppState>,
    auth: AuthUser,
    headers: HeaderMap,
    Json(req): Json<UndoRequest>,
) -> Result<Json<UndoResponse>, AppError> {
    crate::setup::admin::require_admin(&state, &auth).await?;
    let dry_run = crate::photos::date_repair::is_dry_run(req.dry_run);
    let batch_id = req.batch_id.trim();
    if batch_id.is_empty() {
        tracing::warn!(user_id = %auth.user_id, "AI pet rebuild undo refused: empty batch_id");
        return Err(AppError::BadRequest("batch_id is empty".into()));
    }
    let resp = undo(&state.pool, &auth.user_id, batch_id, dry_run).await?;
    if !dry_run {
        crate::audit::log(
            &state,
            crate::audit::AuditEvent::PetRebuild,
            Some(&auth.user_id),
            &headers,
            Some(serde_json::json!({ "action": "undo", "batch_id": batch_id, "restored": resp.restored })),
        )
        .await;
    }
    tracing::info!(user_id = %auth.user_id, batch_id, dry_run, result = ?resp, "AI pet rebuild undo");
    Ok(Json(resp))
}

/// Put the library back on its old pets: old pet rows and old memberships
/// exactly as logged, every new-model detection unplaced (waiting), pets the
/// batch or later passes created deleted. Refused while a pet merge made after
/// the batch is still live (undo that first) — its log names pets this undo
/// deletes.
pub async fn undo(
    pool: &sqlx::SqlitePool,
    user_id: &str,
    batch_id: &str,
    dry_run: bool,
) -> Result<UndoResponse, AppError> {
    let mut tx = crate::db::begin_write(pool).await?;
    let applied_at: Option<String> = sqlx::query_scalar(
        "SELECT applied_at FROM pet_rebuild_batches WHERE batch_id = ?1 AND user_id = ?2 AND undone_at IS NULL",
    )
    .bind(batch_id)
    .bind(user_id)
    .fetch_optional(&mut *tx)
    .await?;
    let Some(applied_at) = applied_at else {
        tracing::warn!(user_id = %user_id, batch_id, "AI pet rebuild undo refused: no open batch");
        return Err(AppError::NotFound);
    };
    let merges_since: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM cluster_merges WHERE user_id = ?1 AND kind = 'pet' \
         AND undone_at IS NULL AND merged_at >= ?2",
    )
    .bind(user_id)
    .bind(&applied_at)
    .fetch_one(&mut *tx)
    .await?;
    if merges_since > 0 {
        tracing::warn!(user_id = %user_id, batch_id, merges_since, "AI pet rebuild undo refused: pet merges since");
        return Err(AppError::Conflict(format!(
            "{merges_since} pet merge(s) were made after this rebuild; undo them first"
        )));
    }
    let restorable: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM pet_rebuild_prev_detections pr JOIN pet_detections d ON d.id = pr.detection_id \
         WHERE pr.batch_id = ?1 AND d.user_id = ?2 AND pr.old_cluster_id IS NOT NULL AND d.model != ?3",
    )
    .bind(batch_id)
    .bind(user_id)
    .bind(animal::MODEL)
    .fetch_one(&mut *tx)
    .await?;
    let unplaced: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM pet_detections WHERE user_id = ?1 AND model = ?2 AND cluster_id IS NOT NULL",
    )
    .bind(user_id)
    .bind(animal::MODEL)
    .fetch_one(&mut *tx)
    .await?;
    let missing: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM pet_rebuild_prev_pets pp WHERE pp.batch_id = ?1 \
         AND NOT EXISTS (SELECT 1 FROM pet_clusters pc WHERE pc.id = pp.cluster_id)",
    )
    .bind(batch_id)
    .fetch_one(&mut *tx)
    .await?;
    let names_dropped: Vec<String> = sqlx::query_scalar(
        "SELECT label FROM pet_clusters WHERE user_id = ?1 AND label IS NOT NULL AND label != '' \
         AND id NOT IN (SELECT cluster_id FROM pet_rebuild_prev_pets WHERE batch_id = ?2) ORDER BY id",
    )
    .bind(user_id)
    .bind(batch_id)
    .fetch_all(&mut *tx)
    .await?;
    let resp = UndoResponse {
        dry_run,
        restored: restorable as usize,
        unplaced: unplaced as usize,
        pets_restored: missing as usize,
        names_dropped,
    };
    if dry_run {
        return Ok(resp);
    }
    sqlx::query("UPDATE pet_detections SET cluster_id = NULL WHERE user_id = ?1 AND model = ?2")
        .bind(user_id)
        .bind(animal::MODEL)
        .execute(&mut *tx)
        .await?;
    sqlx::query(
        "DELETE FROM pet_clusters WHERE user_id = ?1 \
         AND id NOT IN (SELECT cluster_id FROM pet_rebuild_prev_pets WHERE batch_id = ?2)",
    )
    .bind(user_id)
    .bind(batch_id)
    .execute(&mut *tx)
    .await?;
    sqlx::query(
        "INSERT OR IGNORE INTO pet_clusters (id, user_id, label, species, representative, photo_count, created_at, updated_at) \
         SELECT cluster_id, ?2, label, species, representative, photo_count, created_at, updated_at \
         FROM pet_rebuild_prev_pets WHERE batch_id = ?1",
    )
    .bind(batch_id)
    .bind(user_id)
    .execute(&mut *tx)
    .await?;
    // Adopted pets get back the name, species and cover they had before the
    // batch (a rename made since is reverted with it).
    sqlx::query(
        "UPDATE pet_clusters SET \
             label = (SELECT pp.label FROM pet_rebuild_prev_pets pp WHERE pp.batch_id = ?1 AND pp.cluster_id = pet_clusters.id), \
             species = (SELECT pp.species FROM pet_rebuild_prev_pets pp WHERE pp.batch_id = ?1 AND pp.cluster_id = pet_clusters.id), \
             representative = (SELECT pp.representative FROM pet_rebuild_prev_pets pp WHERE pp.batch_id = ?1 AND pp.cluster_id = pet_clusters.id) \
         WHERE user_id = ?2",
    )
    .bind(batch_id)
    .bind(user_id)
    .execute(&mut *tx)
    .await?;
    let restored = sqlx::query(
        "UPDATE pet_detections SET cluster_id = (\
             SELECT pr.old_cluster_id FROM pet_rebuild_prev_detections pr \
             WHERE pr.batch_id = ?1 AND pr.detection_id = pet_detections.id) \
         WHERE user_id = ?2 AND model != ?3 AND id IN (\
             SELECT detection_id FROM pet_rebuild_prev_detections \
             WHERE batch_id = ?1 AND old_cluster_id IS NOT NULL)",
    )
    .bind(batch_id)
    .bind(user_id)
    .bind(animal::MODEL)
    .execute(&mut *tx)
    .await?
    .rows_affected() as usize;
    recount(&mut tx, user_id).await?;
    retag_all_pets(&mut tx, user_id).await?;
    sqlx::query("UPDATE pet_rebuild_batches SET undone_at = datetime('now') WHERE batch_id = ?1")
        .bind(batch_id)
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;
    tracing::info!(user_id = %user_id, batch_id, restored, "AI pet rebuild undo: committed");
    Ok(UndoResponse { restored, ..resp })
}

#[cfg(test)]
#[path = "pets_rebuild_tests.rs"]
mod tests;
