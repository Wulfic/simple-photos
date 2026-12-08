//! "Same person?" suggestions (TODO.md §1 O2).
//!
//! The automatic clustering stays conservative (owner 12-03): a looser
//! threshold would also merge siblings. The people it leaves split — chiefly
//! one person across ages — are offered to the owner as pairs to confirm.
//!
//! Each person is the L2-normalised mean of its faces (the centroid). Pairs:
//! - **listed ↔ listed** (both on the People screen) at centroid cosine ≥
//!   [`LISTED_FLOOR`];
//! - **listed ↔ fragment** (a person the screen hides — in practice a one-photo
//!   person — that has a photo the client may render) at ≥ [`FRAGMENT_FLOOR`];
//!   owner 12-08: fragments are only worth a tap when they match strongly.
//!
//! Never fragment ↔ fragment. Dropped: **cannot-link** pairs (two faces of one
//! photo scoring < [`FaceParams::cannot_link_below`] — two people in one photo
//! are two people; the live snapshot's top raw pair, 0.68, was one) and pairs
//! the owner answered "Not the same" (`cluster_pair_verdicts`).
//!
//! Snapshot 12-08 (127 listed people): 28 listed pairs ≥ 0.30 after
//! cannot-link, 66 listed↔fragment pairs ≥ 0.45. The floors only bound the
//! queue — it is reviewed best-first.
//!
//! Computed on request (read pool, `spawn_blocking`): never stale after a
//! merge, and the People screen asks once per visit.

use std::collections::{HashMap, HashSet};
use std::time::Instant;

use serde::Serialize;
use sqlx::SqlitePool;

use crate::ai::face_clustering::FaceParams;
use crate::ai::handlers::{face_cluster_summaries_sql, fetch_face_clusters};
use crate::ai::models::FaceClusterSummary;
use crate::ai::people::decode_embedding;
use crate::error::AppError;

/// Centroid cosine floor for two people both on the People screen.
pub const LISTED_FLOOR: f32 = 0.30;
/// Centroid cosine floor for a hidden one-photo person joining a listed one.
pub const FRAGMENT_FLOOR: f32 = 0.45;
/// Most suggestions returned.
pub const MAX_SUGGESTIONS: usize = 200;

#[derive(Debug, Clone, Copy)]
pub struct Params {
    pub listed_floor: f32,
    pub fragment_floor: f32,
    pub cannot_link_below: f32,
}

impl Default for Params {
    fn default() -> Self {
        Self {
            listed_floor: LISTED_FLOOR,
            fragment_floor: FRAGMENT_FLOOR,
            cannot_link_below: FaceParams::default().cannot_link_below,
        }
    }
}

/// One face as the suggestion pass sees it.
#[derive(Debug, Clone)]
pub struct SugFace {
    pub cluster: i64,
    /// Any per-photo key: equal keys share a photo.
    pub photo: usize,
    pub embedding: Vec<f32>,
}

/// A candidate pair. `a` is always a listed person; `b` is listed or a fragment.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Pair {
    pub a: i64,
    pub b: i64,
    pub similarity: f32,
}

/// Candidate pairs, best first. Pure and deterministic.
///
/// `listed` = people on the People screen; every other person with a usable
/// face is a potential fragment. `dismissed` holds `(low id, high id)`.
pub fn candidate_pairs(
    faces: &[SugFace],
    listed: &HashSet<i64>,
    dismissed: &HashSet<(i64, i64)>,
    p: &Params,
) -> Vec<Pair> {
    // Only the dominant dimensionality is comparable (a legacy 128-d
    // embedding next to 512-d ArcFace).
    let mut dims: HashMap<usize, usize> = HashMap::new();
    for f in faces {
        *dims.entry(f.embedding.len()).or_default() += 1;
    }
    let Some(dim) = dims
        .into_iter()
        .filter(|(d, _)| *d > 0)
        .max_by_key(|&(d, n)| (n, d))
        .map(|(d, _)| d)
    else {
        return vec![];
    };

    let mut unit: Vec<Option<Vec<f32>>> = Vec::with_capacity(faces.len());
    for f in faces {
        unit.push(
            (f.embedding.len() == dim)
                .then(|| normalise(&f.embedding))
                .flatten(),
        );
    }

    // Per person: centroid sum and faces by photo.
    let mut sum: HashMap<i64, Vec<f32>> = HashMap::new();
    let mut by_photo: HashMap<i64, HashMap<usize, Vec<usize>>> = HashMap::new();
    for (i, f) in faces.iter().enumerate() {
        let Some(u) = &unit[i] else { continue };
        let s = sum.entry(f.cluster).or_insert_with(|| vec![0.0; dim]);
        for (acc, v) in s.iter_mut().zip(u) {
            *acc += v;
        }
        by_photo
            .entry(f.cluster)
            .or_default()
            .entry(f.photo)
            .or_default()
            .push(i);
    }
    let cent: HashMap<i64, Vec<f32>> = sum
        .into_iter()
        .filter_map(|(c, s)| normalise(&s).map(|u| (c, u)))
        .collect();

    let mut listed_ids: Vec<i64> = cent
        .keys()
        .copied()
        .filter(|c| listed.contains(c))
        .collect();
    listed_ids.sort_unstable();
    let mut fragment_ids: Vec<i64> = cent
        .keys()
        .copied()
        .filter(|c| !listed.contains(c))
        .collect();
    fragment_ids.sort_unstable();

    let conflict = |a: i64, b: i64| -> bool {
        let (pa, pb) = (&by_photo[&a], &by_photo[&b]);
        let (small, other) = if pa.len() <= pb.len() {
            (pa, pb)
        } else {
            (pb, pa)
        };
        small.iter().any(|(photo, xs)| {
            other.get(photo).is_some_and(|ys| {
                xs.iter().any(|&x| {
                    ys.iter().any(|&y| match (&unit[x], &unit[y]) {
                        (Some(u), Some(v)) => dot(u, v) < p.cannot_link_below,
                        _ => false,
                    })
                })
            })
        })
    };

    let mut out: Vec<Pair> = Vec::new();
    let mut consider = |a: i64, b: i64, floor: f32| {
        let s = dot(&cent[&a], &cent[&b]);
        if s < floor || dismissed.contains(&(a.min(b), a.max(b))) || conflict(a, b) {
            return;
        }
        out.push(Pair {
            a,
            b,
            similarity: s,
        });
    };
    for (i, &a) in listed_ids.iter().enumerate() {
        for &b in &listed_ids[i + 1..] {
            consider(a, b, p.listed_floor);
        }
        for &b in &fragment_ids {
            consider(a, b, p.fragment_floor);
        }
    }
    out.sort_by(|x, y| {
        y.similarity
            .total_cmp(&x.similarity)
            .then(x.a.cmp(&y.a))
            .then(x.b.cmp(&y.b))
    });
    out
}

fn normalise(v: &[f32]) -> Option<Vec<f32>> {
    let n = v.iter().map(|x| x * x).sum::<f32>().sqrt();
    (n > 0.0 && n.is_finite()).then(|| v.iter().map(|x| x / n).collect())
}

fn dot(a: &[f32], b: &[f32]) -> f32 {
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}

/// One suggestion as the clients get it.
#[derive(Debug, Clone, Serialize)]
pub struct MergeSuggestion {
    /// The person that remains if the owner says "Same person" — named first,
    /// then the one with more photos.
    pub target: FaceClusterSummary,
    pub other: FaceClusterSummary,
    pub similarity: f32,
}

fn named(s: &FaceClusterSummary) -> bool {
    s.label.as_deref().is_some_and(|l| !l.trim().is_empty())
}

/// Order a pair as (target, other).
pub fn choose_target(
    a: FaceClusterSummary,
    b: FaceClusterSummary,
) -> (FaceClusterSummary, FaceClusterSummary) {
    let key = |s: &FaceClusterSummary| (named(s), s.photo_count, std::cmp::Reverse(s.id));
    if key(&b) > key(&a) {
        (b, a)
    } else {
        (a, b)
    }
}

/// Summaries for `ids` (any photo count), eligible representative only.
async fn summaries_by_id(
    pool: &SqlitePool,
    user_id: &str,
    ids: &[i64],
) -> sqlx::Result<Vec<FaceClusterSummary>> {
    let mut out = Vec::with_capacity(ids.len());
    for chunk in ids.chunks(500) {
        let json = serde_json::to_string(chunk).expect("ids serialise");
        out.extend(
            sqlx::query_as::<_, FaceClusterSummary>(&face_cluster_summaries_sql(
                "fc.id IN (SELECT value FROM json_each(?2))",
            ))
            .bind(user_id)
            .bind(json)
            .fetch_all(pool)
            .await?,
        );
    }
    Ok(out)
}

/// The user's "Same person?" queue.
pub async fn face_suggestions(
    pool: &SqlitePool,
    user_id: &str,
) -> Result<Vec<MergeSuggestion>, AppError> {
    let started = Instant::now();
    let listed_rows = fetch_face_clusters(pool, user_id).await?;
    let rows: Vec<(i64, String, Vec<u8>)> = sqlx::query_as(
        "SELECT cluster_id, photo_id, embedding FROM face_detections \
         WHERE user_id = ?1 AND cluster_id IS NOT NULL AND embedding IS NOT NULL",
    )
    .bind(user_id)
    .fetch_all(pool)
    .await?;
    let dismissed: HashSet<(i64, i64)> = sqlx::query_as::<_, (i64, i64)>(
        "SELECT a_id, b_id FROM cluster_pair_verdicts WHERE user_id = ?1 AND kind = 'face'",
    )
    .bind(user_id)
    .fetch_all(pool)
    .await?
    .into_iter()
    .collect();

    let n_faces = rows.len();
    let mut photo_index: HashMap<String, usize> = HashMap::new();
    let faces: Vec<SugFace> = rows
        .into_iter()
        .map(|(cluster, photo, emb)| {
            let next = photo_index.len();
            SugFace {
                cluster,
                photo: *photo_index.entry(photo).or_insert(next),
                embedding: decode_embedding(&emb),
            }
        })
        .collect();
    let listed: HashSet<i64> = listed_rows.iter().map(|s| s.id).collect();
    let n_dismissed = dismissed.len();
    let pairs = tokio::task::spawn_blocking(move || {
        candidate_pairs(&faces, &listed, &dismissed, &Params::default())
    })
    .await
    .map_err(|e| AppError::Internal(format!("suggestion pass panicked: {e}")))?;

    let mut summary: HashMap<i64, FaceClusterSummary> =
        listed_rows.into_iter().map(|s| (s.id, s)).collect();
    let mut wanted: Vec<i64> = pairs
        .iter()
        .flat_map(|p| [p.a, p.b])
        .filter(|id| !summary.contains_key(id))
        .collect();
    wanted.sort_unstable();
    wanted.dedup();
    for s in summaries_by_id(pool, user_id, &wanted).await? {
        summary.insert(s.id, s);
    }

    let candidates = pairs.len();
    let mut unrenderable = 0usize;
    let mut out = Vec::new();
    for p in pairs {
        // A fragment with no eligible photo (all in the Secure Gallery) must not
        // be shown — the People list hides it for the same reason (§4i d4).
        let (Some(a), Some(b)) = (summary.get(&p.a), summary.get(&p.b)) else {
            unrenderable += 1;
            continue;
        };
        let (target, other) = choose_target(a.clone(), b.clone());
        out.push(MergeSuggestion {
            target,
            other,
            similarity: p.similarity,
        });
        if out.len() == MAX_SUGGESTIONS {
            break;
        }
    }
    tracing::info!(
        user_id = %user_id,
        faces = n_faces,
        candidates,
        unrenderable,
        dismissed = n_dismissed,
        returned = out.len(),
        elapsed_ms = started.elapsed().as_millis() as u64,
        "People merge suggestions computed"
    );
    Ok(out)
}

/// Record "Not the same" for a pair of the user's people.
pub async fn dismiss_face_pair(
    pool: &SqlitePool,
    user_id: &str,
    a: i64,
    b: i64,
) -> Result<(), AppError> {
    if a == b {
        return Err(AppError::BadRequest(
            "A person cannot differ from itself".into(),
        ));
    }
    let (lo, hi) = (a.min(b), a.max(b));
    let mut tx = crate::db::begin_write(pool).await?;
    let owned: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM face_clusters WHERE user_id = ?1 AND id IN (?2, ?3)",
    )
    .bind(user_id)
    .bind(lo)
    .bind(hi)
    .fetch_one(&mut *tx)
    .await?;
    if owned != 2 {
        return Err(AppError::NotFound);
    }
    sqlx::query(
        "INSERT OR IGNORE INTO cluster_pair_verdicts (user_id, kind, a_id, b_id, verdict, created_at) \
         VALUES (?1, 'face', ?2, ?3, 'different', datetime('now'))",
    )
    .bind(user_id)
    .bind(lo)
    .bind(hi)
    .execute(&mut *tx)
    .await?;
    tx.commit().await?;
    tracing::info!(user_id = %user_id, a = lo, b = hi, "People suggestion dismissed: not the same");
    Ok(())
}

#[cfg(test)]
#[path = "suggestions_tests.rs"]
mod tests;
