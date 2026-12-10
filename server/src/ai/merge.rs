//! Merge people (face clusters) or pets (pet clusters), and undo a merge
//! (TODO.md §1 O2).
//!
//! `POST /api/ai/{faces|pets}/merge {cluster_ids: [target, ...sources], label?}`
//! moves every detection of the sources into the target and deletes the
//! sources, in ONE write transaction that also logs what it deleted and moved
//! (migration 051). `POST /api/ai/{faces|pets}/merge/undo {merge_id}` puts it
//! back.
//!
//! The handlers this replaces had no transaction (a failure mid-loop left a
//! half-merged person), deleted the target itself on `[5, 5]` (orphaning its
//! faces), dropped a named source's name when the target was unnamed, left the
//! sources' `person:`/`pet:` tags on the moved photos, and could not be undone.
//!
//! Faces and pets share this one path: the only differences are table names
//! and the tag convention, both in [`Kind`].

use std::collections::HashSet;

use serde::Serialize;
use sqlx::{SqliteConnection, SqlitePool};

use crate::ai::tagging;
use crate::error::AppError;

/// Most clusters one request may merge — a People screen selection, not a
/// bulk tool. Bounds the per-source statements in the transaction.
pub const MAX_MERGE_IDS: usize = 100;

/// Longest name a merge may set (same limit as rename).
const MAX_LABEL_LEN: usize = 100;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Kind {
    Face,
    Pet,
}

impl Kind {
    pub fn as_str(self) -> &'static str {
        match self {
            Kind::Face => "face",
            Kind::Pet => "pet",
        }
    }
    fn clusters(self) -> &'static str {
        match self {
            Kind::Face => "face_clusters",
            Kind::Pet => "pet_clusters",
        }
    }
    fn detections(self) -> &'static str {
        match self {
            Kind::Face => "face_detections",
            Kind::Pet => "pet_detections",
        }
    }
    /// `species` column, or NULL for faces (which have none).
    fn species_col(self) -> &'static str {
        match self {
            Kind::Face => "NULL",
            Kind::Pet => "species",
        }
    }
    async fn resync_tags(
        self,
        conn: &mut SqliteConnection,
        user_id: &str,
        cluster_id: i64,
    ) -> anyhow::Result<()> {
        match self {
            Kind::Face => tagging::resync_cluster_face_tags(conn, user_id, cluster_id).await,
            Kind::Pet => tagging::resync_cluster_pet_tags(conn, user_id, cluster_id).await,
        }
    }
}

#[derive(Debug, Clone, sqlx::FromRow)]
struct ClusterRow {
    id: i64,
    label: Option<String>,
    species: Option<String>,
    representative: Option<String>,
    photo_count: i64,
    created_at: String,
    updated_at: String,
}

fn named(label: &Option<String>) -> Option<&str> {
    label.as_deref().map(str::trim).filter(|l| !l.is_empty())
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct MergeOutcome {
    pub merged_into: i64,
    pub photo_count: i64,
    /// Pass to `/merge/undo`.
    pub merge_id: String,
    /// The merged cluster's name afterwards (None = unnamed).
    pub label: Option<String>,
    pub faces_moved: u64,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct UndoOutcome {
    pub merge_id: String,
    pub restored_clusters: usize,
    pub restored_faces: u64,
    /// Logged detections no longer in the target (moved or deleted since the
    /// merge) — left where they are.
    pub skipped_faces: u64,
    /// False when the target was renamed after the merge (the rename wins).
    pub target_label_restored: bool,
}

/// Check a merge request before touching the database. Returns
/// `(target, sources, label)`.
pub fn validate(
    cluster_ids: &[i64],
    label: Option<&str>,
) -> Result<(i64, Vec<i64>, Option<String>), AppError> {
    let Some((&target, sources)) = cluster_ids.split_first() else {
        return Err(AppError::BadRequest(
            "Need at least 2 clusters to merge".into(),
        ));
    };
    if sources.is_empty() {
        return Err(AppError::BadRequest(
            "Need at least 2 clusters to merge".into(),
        ));
    }
    if cluster_ids.len() > MAX_MERGE_IDS {
        return Err(AppError::BadRequest(format!(
            "At most {MAX_MERGE_IDS} clusters per merge"
        )));
    }
    let distinct: HashSet<i64> = cluster_ids.iter().copied().collect();
    if distinct.len() != cluster_ids.len() {
        // `[5, 5]` used to move 5 into 5 and then delete 5.
        return Err(AppError::BadRequest(
            "Each cluster may appear only once in a merge".into(),
        ));
    }
    let label = match label.map(str::trim) {
        None => None,
        Some("") => return Err(AppError::BadRequest("Name cannot be empty".into())),
        Some(l) if l.len() > MAX_LABEL_LEN => {
            return Err(AppError::BadRequest("Name too long (max 100 chars)".into()))
        }
        Some(l) => Some(l.to_string()),
    };
    Ok((target, sources.to_vec(), label))
}

/// Merge `cluster_ids[1..]` into `cluster_ids[0]` for `user_id`.
pub async fn merge(
    pool: &SqlitePool,
    user_id: &str,
    kind: Kind,
    cluster_ids: &[i64],
    label: Option<&str>,
) -> Result<MergeOutcome, AppError> {
    let (target, sources, label) = validate(cluster_ids, label)?;
    let (clusters, detections) = (kind.clusters(), kind.detections());

    let mut tx = crate::db::begin_write(pool).await?;
    let mut rows: Vec<ClusterRow> = Vec::with_capacity(cluster_ids.len());
    for &id in cluster_ids {
        let row: Option<ClusterRow> = sqlx::query_as(&format!(
            "SELECT id, label, {species} AS species, representative, photo_count, created_at, updated_at \
             FROM {clusters} WHERE id = ?1 AND user_id = ?2",
            species = kind.species_col()
        ))
        .bind(id)
        .bind(user_id)
        .fetch_optional(&mut *tx)
        .await?;
        match row {
            Some(r) => rows.push(r),
            // Dropping `tx` rolls back; nothing has been written yet anyway.
            None => return Err(AppError::BadRequest(format!("Cluster {id} not found"))),
        }
    }
    let (target_row, source_rows) = rows.split_first().expect("validated non-empty");

    let new_label: Option<String> = label
        .or_else(|| named(&target_row.label).map(str::to_string))
        .or_else(|| {
            source_rows
                .iter()
                .find_map(|r| named(&r.label).map(str::to_string))
        });

    let merge_id = uuid::Uuid::new_v4().to_string();
    sqlx::query(
        "INSERT INTO cluster_merges (merge_id, user_id, kind, target_id, target_label_before, \
         target_label_after, merged_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, datetime('now'))",
    )
    .bind(&merge_id)
    .bind(user_id)
    .bind(kind.as_str())
    .bind(target)
    .bind(&target_row.label)
    .bind(&new_label)
    .execute(&mut *tx)
    .await?;

    let mut faces_moved = 0u64;
    for src in source_rows {
        sqlx::query(
            "INSERT INTO cluster_merge_sources (merge_id, cluster_id, label, species, representative, \
             photo_count, created_at, updated_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
        )
        .bind(&merge_id)
        .bind(src.id)
        .bind(&src.label)
        .bind(&src.species)
        .bind(&src.representative)
        .bind(src.photo_count)
        .bind(&src.created_at)
        .bind(&src.updated_at)
        .execute(&mut *tx)
        .await?;
        sqlx::query(&format!(
            "INSERT INTO cluster_merge_faces (merge_id, detection_id, old_cluster_id) \
             SELECT ?1, id, cluster_id FROM {detections} WHERE cluster_id = ?2 AND user_id = ?3"
        ))
        .bind(&merge_id)
        .bind(src.id)
        .bind(user_id)
        .execute(&mut *tx)
        .await?;
        faces_moved += sqlx::query(&format!(
            "UPDATE {detections} SET cluster_id = ?1 WHERE cluster_id = ?2 AND user_id = ?3"
        ))
        .bind(target)
        .bind(src.id)
        .bind(user_id)
        .execute(&mut *tx)
        .await?
        .rows_affected();
        sqlx::query(&format!(
            "DELETE FROM {clusters} WHERE id = ?1 AND user_id = ?2"
        ))
        .bind(src.id)
        .bind(user_id)
        .execute(&mut *tx)
        .await?;
    }

    let photo_count = recount(&mut tx, kind, user_id, target).await?;
    sqlx::query(&format!(
        "UPDATE {clusters} SET label = ?1, updated_at = datetime('now') WHERE id = ?2 AND user_id = ?3"
    ))
    .bind(&new_label)
    .bind(target)
    .bind(user_id)
    .execute(&mut *tx)
    .await?;
    kind.resync_tags(&mut tx, user_id, target).await?;
    tx.commit().await?;

    tracing::info!(
        user_id = %user_id,
        kind = kind.as_str(),
        merge_id = %merge_id,
        target,
        sources = ?sources,
        faces_moved,
        photo_count,
        label = ?new_label,
        "Merged clusters; undo = POST /api/ai/{}s/merge/undo with this merge_id",
        kind.as_str()
    );
    Ok(MergeOutcome {
        merged_into: target,
        photo_count,
        merge_id,
        label: new_label,
        faces_moved,
    })
}

/// Undo one merge of `user_id`'s.
pub async fn undo(
    pool: &SqlitePool,
    user_id: &str,
    kind: Kind,
    merge_id: &str,
) -> Result<UndoOutcome, AppError> {
    let (clusters, detections) = (kind.clusters(), kind.detections());
    let mut tx = crate::db::begin_write(pool).await?;

    let m: Option<(i64, Option<String>, Option<String>, Option<String>)> = sqlx::query_as(
        "SELECT target_id, target_label_before, target_label_after, undone_at FROM cluster_merges \
         WHERE merge_id = ?1 AND user_id = ?2 AND kind = ?3",
    )
    .bind(merge_id)
    .bind(user_id)
    .bind(kind.as_str())
    .fetch_optional(&mut *tx)
    .await?;
    let Some((target, label_before, label_after, undone_at)) = m else {
        return Err(AppError::NotFound);
    };
    if let Some(at) = undone_at {
        return Err(AppError::Conflict(format!(
            "Merge {merge_id} was already undone at {at}"
        )));
    }
    let current_label: Option<Option<String>> = sqlx::query_scalar(&format!(
        "SELECT label FROM {clusters} WHERE id = ?1 AND user_id = ?2"
    ))
    .bind(target)
    .bind(user_id)
    .fetch_optional(&mut *tx)
    .await?;
    let Some(current_label) = current_label else {
        // Merged into something else, or emptied and removed, since.
        return Err(AppError::Conflict(format!(
            "The merged cluster {target} no longer exists; undo the later merge first"
        )));
    };

    let sources: Vec<ClusterRow> = sqlx::query_as(
        "SELECT cluster_id AS id, label, species, representative, photo_count, created_at, updated_at \
         FROM cluster_merge_sources WHERE merge_id = ?1 ORDER BY cluster_id",
    )
    .bind(merge_id)
    .fetch_all(&mut *tx)
    .await?;
    for s in &sources {
        // AUTOINCREMENT never reuses an id, so the old id is free.
        match kind {
            Kind::Face => sqlx::query(
                "INSERT INTO face_clusters (id, user_id, label, representative, photo_count, \
                 created_at, updated_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
            )
            .bind(s.id)
            .bind(user_id)
            .bind(&s.label)
            .bind(&s.representative)
            .bind(s.photo_count)
            .bind(&s.created_at)
            .bind(&s.updated_at),
            Kind::Pet => sqlx::query(
                "INSERT INTO pet_clusters (id, user_id, label, species, representative, photo_count, \
                 created_at, updated_at) VALUES (?1, ?2, ?3, COALESCE(?8, 'unknown'), ?4, ?5, ?6, ?7)",
            )
            .bind(s.id)
            .bind(user_id)
            .bind(&s.label)
            .bind(&s.representative)
            .bind(s.photo_count)
            .bind(&s.created_at)
            .bind(&s.updated_at)
            .bind(&s.species),
        }
        .execute(&mut *tx)
        .await?;
    }

    let logged: i64 =
        sqlx::query_scalar("SELECT COUNT(*) FROM cluster_merge_faces WHERE merge_id = ?1")
            .bind(merge_id)
            .fetch_one(&mut *tx)
            .await?;
    // Only detections still in the target: one reassigned or merged elsewhere
    // since is a later decision and stays where it is.
    let restored_faces = sqlx::query(&format!(
        "UPDATE {detections} SET cluster_id = \
             (SELECT m.old_cluster_id FROM cluster_merge_faces m \
              WHERE m.merge_id = ?1 AND m.detection_id = {detections}.id) \
         WHERE user_id = ?2 AND cluster_id = ?3 \
           AND id IN (SELECT detection_id FROM cluster_merge_faces WHERE merge_id = ?1)"
    ))
    .bind(merge_id)
    .bind(user_id)
    .bind(target)
    .execute(&mut *tx)
    .await?
    .rows_affected();
    let skipped_faces = (logged as u64).saturating_sub(restored_faces);

    let target_label_restored = current_label == label_after;
    if target_label_restored {
        sqlx::query(&format!(
            "UPDATE {clusters} SET label = ?1 WHERE id = ?2 AND user_id = ?3"
        ))
        .bind(&label_before)
        .bind(target)
        .bind(user_id)
        .execute(&mut *tx)
        .await?;
    }

    recount(&mut tx, kind, user_id, target).await?;
    for s in &sources {
        recount(&mut tx, kind, user_id, s.id).await?;
    }
    kind.resync_tags(&mut tx, user_id, target).await?;
    for s in &sources {
        kind.resync_tags(&mut tx, user_id, s.id).await?;
    }
    sqlx::query("UPDATE cluster_merges SET undone_at = datetime('now') WHERE merge_id = ?1")
        .bind(merge_id)
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;

    tracing::info!(
        user_id = %user_id,
        kind = kind.as_str(),
        merge_id = %merge_id,
        target,
        restored_clusters = sources.len(),
        restored_faces,
        skipped_faces,
        target_label_restored,
        "Undid cluster merge"
    );
    if skipped_faces > 0 {
        tracing::warn!(
            merge_id = %merge_id,
            skipped_faces,
            "Merge undo left detections that moved after the merge where they are"
        );
    }
    Ok(UndoOutcome {
        merge_id: merge_id.to_string(),
        restored_clusters: sources.len(),
        restored_faces,
        skipped_faces,
        target_label_restored,
    })
}

/// Set a cluster's `photo_count` to its distinct photos; returns it.
async fn recount(
    conn: &mut SqliteConnection,
    kind: Kind,
    user_id: &str,
    cluster_id: i64,
) -> sqlx::Result<i64> {
    let (clusters, detections) = (kind.clusters(), kind.detections());
    let n: i64 = sqlx::query_scalar(&format!(
        "SELECT COUNT(DISTINCT photo_id) FROM {detections} WHERE cluster_id = ?1 AND user_id = ?2"
    ))
    .bind(cluster_id)
    .bind(user_id)
    .fetch_one(&mut *conn)
    .await?;
    sqlx::query(&format!(
        "UPDATE {clusters} SET photo_count = ?1, updated_at = datetime('now') \
         WHERE id = ?2 AND user_id = ?3"
    ))
    .bind(n)
    .bind(cluster_id)
    .bind(user_id)
    .execute(&mut *conn)
    .await?;
    Ok(n)
}

#[cfg(test)]
#[path = "merge_tests.rs"]
mod tests;
