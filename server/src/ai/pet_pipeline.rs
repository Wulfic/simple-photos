//! Pets in the database (O3): store detections, backfill the library, and
//! place new detections into pets.
//!
//! * [`store_pets`] writes one `pet_detections` row per animal the detector
//!   found (model [`animal::MODEL`]) plus a `pet_scans` row for the photo.
//! * [`backfill_batch`] runs the new detector over photos the AI pipeline
//!   processed before O3 (no `pet_scans` row yet). It runs only when the main
//!   queue is empty.
//! * [`assign_new_pets`] is the incremental clustering pass, the pet twin of
//!   [`crate::ai::people::assign_new_faces`]: every detection that already has
//!   a pet is an ANCHOR and never moves, so names and manual merges survive. It
//!   replaces the from-scratch remap that folded two groups into one whenever
//!   they shared an old member. It only runs for a library that is SWITCHED
//!   to the new model (see [`active_link`]); until then the new rows wait,
//!   unclustered, and the old pets stay exactly as they are.

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::time::Instant;

use futures_util::stream::{self, StreamExt};
use sqlx::{SqliteConnection, SqlitePool};

use crate::ai::animal::{self, PetDetection};
use crate::ai::face_clustering::{FaceParams, Person};
use crate::ai::people::{cluster_blocking, decode_embedding, to_inputs, LoadedFace};

/// `pet_scans.found` for a photo whose image could not be loaded or whose
/// detection failed: recorded so it is not retried in a loop.
pub const SCAN_FAILED: i64 = -1;

/// Link similarity for a library with no approved rebuild (a fresh library
/// with no old pets), and the rebuild's default. Live study 12-08 (895
/// detections): burst pairs (same animal) link 76 %, two same-species pets of
/// one photo 31 %; 0.60 links 59 % of the latter. Errs toward splits: a split
/// is one "Same pet?" tap, a wrong merge has no split UI.
pub const DEFAULT_LINK: f32 = 0.70;
/// A pet box must be at least this long (source px) to start or bridge a pet.
/// Smaller animals only join their nearest pet.
pub const MIN_LINK_PX: f32 = 64.0;
/// Two animals in one photo are two animals (NMS already merged duplicate
/// boxes); only a near-identical pair — a collage copy — may share a pet.
pub const CANNOT_LINK_BELOW: f32 = 0.90;

/// Clustering parameters for a link threshold.
pub fn params(link: f32) -> FaceParams {
    FaceParams {
        link,
        min_link_px: MIN_LINK_PX,
        cannot_link_below: CANNOT_LINK_BELOW,
        merge: (link + 0.04).min(0.99),
    }
}

/// Tag every new-model pet row of `photo_id`: a pet's name, else its species.
async fn tag_photo_pets(
    conn: &mut SqliteConnection,
    user_id: &str,
    photo_id: &str,
) -> sqlx::Result<()> {
    sqlx::query(
        "INSERT OR IGNORE INTO photo_tags (photo_id, user_id, tag, created_at) \
         SELECT DISTINCT pd.photo_id, pd.user_id, \
                CASE WHEN pc.label IS NOT NULL AND pc.label != '' THEN 'pet:' || pc.label \
                     WHEN pc.id IS NOT NULL THEN 'pet:' || pc.species \
                     ELSE 'pet:' || pd.species END, \
                datetime('now') \
         FROM pet_detections pd LEFT JOIN pet_clusters pc ON pc.id = pd.cluster_id \
         WHERE pd.photo_id = ?1 AND pd.user_id = ?2 AND pd.model = ?3",
    )
    .bind(photo_id)
    .bind(user_id)
    .bind(animal::MODEL)
    .execute(conn)
    .await?;
    Ok(())
}

async fn upsert_scan(
    conn: &mut SqliteConnection,
    user_id: &str,
    photo_id: &str,
    found: i64,
) -> sqlx::Result<()> {
    sqlx::query(
        "INSERT INTO pet_scans (photo_id, user_id, model, found, scanned_at) \
         VALUES (?1, ?2, ?3, ?4, datetime('now')) \
         ON CONFLICT(photo_id, model) DO UPDATE SET found = excluded.found, \
             scanned_at = excluded.scanned_at",
    )
    .bind(photo_id)
    .bind(user_id)
    .bind(animal::MODEL)
    .bind(found)
    .execute(conn)
    .await?;
    Ok(())
}

/// Record a scan of `photo_id` that stored no rows (`found` = 0 or
/// [`SCAN_FAILED`]).
pub async fn record_scan(
    pool: &SqlitePool,
    user_id: &str,
    photo_id: &str,
    found: i64,
) -> anyhow::Result<()> {
    let mut conn = pool.acquire().await?;
    upsert_scan(&mut conn, user_id, photo_id, found).await?;
    Ok(())
}

/// Store the pets found in `photo_id` and mark it scanned, in one write tx.
///
/// Idempotent: a photo that already has new-model rows (the pipeline re-ran
/// without its rows being cleared) keeps them — re-inserting would duplicate
/// every pet. Returns the number of rows the photo now has.
pub async fn store_pets(
    pool: &SqlitePool,
    user_id: &str,
    photo_id: &str,
    pets: &[PetDetection],
) -> anyhow::Result<i64> {
    let mut tx = crate::db::begin_write(pool).await?;
    let existing: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM pet_detections WHERE photo_id = ?1 AND user_id = ?2 AND model = ?3",
    )
    .bind(photo_id)
    .bind(user_id)
    .bind(animal::MODEL)
    .fetch_one(&mut *tx)
    .await?;
    let found = if existing > 0 {
        tracing::debug!(photo_id = %photo_id, existing, "pets: photo already scanned — rows kept");
        existing
    } else {
        for p in pets {
            let emb: Vec<u8> = p.embedding.iter().flat_map(|f| f.to_le_bytes()).collect();
            sqlx::query(
                "INSERT INTO pet_detections \
                 (photo_id, user_id, species, confidence, embedding, bbox_x, bbox_y, bbox_w, bbox_h, model) \
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
            )
            .bind(photo_id)
            .bind(user_id)
            .bind(p.species)
            .bind(p.confidence)
            .bind(&emb)
            .bind(p.bbox.x)
            .bind(p.bbox.y)
            .bind(p.bbox.w)
            .bind(p.bbox.h)
            .bind(animal::MODEL)
            .execute(&mut *tx)
            .await?;
        }
        pets.len() as i64
    };
    tag_photo_pets(&mut tx, user_id, photo_id).await?;
    upsert_scan(&mut tx, user_id, photo_id, found).await?;
    tx.commit().await?;
    Ok(found)
}

/// Photos the AI pipeline has processed but the pet detector has not seen,
/// newest first, for users with AI on (same rule as the main queue).
async fn backfill_candidates(
    pool: &SqlitePool,
    limit: usize,
    ai_default_enabled: bool,
) -> sqlx::Result<Vec<(String, String)>> {
    sqlx::query_as(
        "SELECT ap.photo_id, ap.user_id FROM ai_processed_photos ap \
         JOIN photos p ON p.id = ap.photo_id AND p.user_id = ap.user_id \
         WHERE NOT EXISTS (SELECT 1 FROM pet_scans s WHERE s.photo_id = ap.photo_id AND s.model = ?1) \
           AND ( \
             EXISTS (SELECT 1 FROM user_settings us WHERE us.user_id = ap.user_id \
                     AND us.key = 'ai_enabled' AND us.value = 'true') \
             OR (?3 = 1 AND NOT EXISTS (SELECT 1 FROM user_settings us \
                     WHERE us.user_id = ap.user_id AND us.key = 'ai_enabled')) \
           ) \
         ORDER BY p.created_at DESC LIMIT ?2",
    )
    .bind(animal::MODEL)
    .bind(limit as i64)
    .bind(ai_default_enabled as i32)
    .fetch_all(pool)
    .await
}

/// How many processed photos still wait for the pet detector (progress log).
async fn backfill_remaining(pool: &SqlitePool) -> sqlx::Result<i64> {
    // Joined to `photos`: a processed row can outlive its photo (no FK) and
    // could never be scanned (live 12-08: 33 such rows).
    sqlx::query_scalar(
        "SELECT COUNT(*) FROM ai_processed_photos ap \
         JOIN photos p ON p.id = ap.photo_id AND p.user_id = ap.user_id \
         WHERE NOT EXISTS (SELECT 1 FROM pet_scans s WHERE s.photo_id = ap.photo_id AND s.model = ?1)",
    )
    .bind(animal::MODEL)
    .fetch_one(pool)
    .await
}

async fn scan_one(
    pool: &SqlitePool,
    storage_root: &PathBuf,
    jwt_secret: &str,
    photo_id: &str,
    user_id: &str,
) -> anyhow::Result<i64> {
    use crate::ai::processor::{load_detection_image, load_media_row};
    let Some(row) = load_media_row(pool, photo_id, user_id).await? else {
        return Ok(0); // gone since the candidate query; its scan row would cascade anyway
    };
    let img = match load_detection_image(pool, storage_root, jwt_secret, photo_id, user_id, &row)
        .await
    {
        Ok(img) => img,
        Err(reason) => {
            tracing::debug!(photo_id = %photo_id, reason = %reason, "pet backfill: no image — recorded as failed");
            record_scan(pool, user_id, photo_id, SCAN_FAILED).await?;
            return Ok(SCAN_FAILED);
        }
    };
    let detected = tokio::task::spawn_blocking(move || animal::detect_pets(&img)).await?;
    match detected {
        Ok(Some(pets)) => store_pets(pool, user_id, photo_id, &pets).await,
        // Models unloaded mid-run cannot happen (OnceLock), but never mark a
        // photo scanned without having looked at it.
        Ok(None) => Ok(0),
        Err(e) => {
            tracing::warn!(photo_id = %photo_id, error = %e, "pet backfill: detection failed — recorded as failed");
            record_scan(pool, user_id, photo_id, SCAN_FAILED).await?;
            Ok(SCAN_FAILED)
        }
    }
}

/// Scan up to `limit` not-yet-scanned photos. Returns how many were handled
/// (0 when nothing is left or the pet models cannot be loaded).
/// `ensure_models` loads the AI models (idempotent) — called only when there
/// is something to scan, so an idle server never loads them for nothing.
pub async fn backfill_batch(
    pool: &SqlitePool,
    storage_root: &PathBuf,
    jwt_secret: &str,
    limit: usize,
    ai_default_enabled: bool,
    ensure_models: impl FnOnce(),
) -> anyhow::Result<usize> {
    let todo = backfill_candidates(pool, limit, ai_default_enabled).await?;
    if todo.is_empty() {
        return Ok(0);
    }
    ensure_models();
    if !animal::available() {
        // init_pet_models already logged why at WARN, once.
        return Ok(0);
    }
    let start = Instant::now();
    let concurrency = crate::ai::session::ai_pool_plan().0.max(1);
    let photos = todo.len();
    // Owned items: borrowing `todo` here trips the "FnOnce is not general
    // enough" higher-ranked lifetime error inside the processor's spawned task.
    let results: Vec<i64> = stream::iter(todo)
        .map(|(photo_id, user_id)| async move {
            match scan_one(pool, storage_root, jwt_secret, &photo_id, &user_id).await {
                Ok(n) => n,
                Err(e) => {
                    // A DB error: leave the photo unscanned (retried next
                    // batch); the processor's backoff stops a hot loop.
                    tracing::warn!(photo_id = %photo_id, error = %e, "pet backfill: photo failed");
                    0
                }
            }
        })
        .buffer_unordered(concurrency)
        .collect()
        .await;
    let remaining = backfill_remaining(pool).await?;
    tracing::info!(
        photos,
        pets_found = results.iter().filter(|n| **n > 0).sum::<i64>(),
        failed = results.iter().filter(|n| **n == SCAN_FAILED).count(),
        remaining,
        elapsed_ms = start.elapsed().as_millis(),
        "pet backfill: batch complete"
    );
    Ok(photos)
}

/// The link threshold the incremental pass uses for `user_id`, or `None`
/// while the library still shows its old (pre-O3) pets and waits for a
/// rebuild. A library is switched by its latest not-undone rebuild batch,
/// or automatically when it has no old pets to carry over.
pub async fn active_link(pool: &SqlitePool, user_id: &str) -> sqlx::Result<Option<f32>> {
    let approved: Option<f64> = sqlx::query_scalar(
        "SELECT threshold FROM pet_rebuild_batches \
         WHERE user_id = ?1 AND undone_at IS NULL ORDER BY applied_at DESC, rowid DESC LIMIT 1",
    )
    .bind(user_id)
    .fetch_optional(pool)
    .await?;
    if let Some(t) = approved {
        return Ok(Some(t as f32));
    }
    let legacy: bool = sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM pet_detections \
                        WHERE user_id = ?1 AND model != ?2 AND cluster_id IS NOT NULL)",
    )
    .bind(user_id)
    .bind(animal::MODEL)
    .fetch_one(pool)
    .await?;
    Ok((!legacy).then_some(DEFAULT_LINK))
}

/// One new-model pet row as loaded for clustering.
#[derive(Debug, Clone)]
pub struct LoadedPet {
    pub face: LoadedFace,
    pub species: String,
}

/// Every new-model pet row of `user_id`, ordered by id; `px` is the long box
/// edge in source pixels (0 when the photo's size is unknown ⇒ never links).
pub async fn load_pets<'e, E: sqlx::SqliteExecutor<'e>>(
    ex: E,
    user_id: &str,
) -> sqlx::Result<Vec<LoadedPet>> {
    let rows: Vec<(i64, Option<i64>, String, String, f64, Option<Vec<u8>>)> = sqlx::query_as(
        "SELECT d.id, d.cluster_id, d.photo_id, d.species, \
                CAST(MAX(COALESCE(d.bbox_w, 0) * COALESCE(p.width, 0), \
                         COALESCE(d.bbox_h, 0) * COALESCE(p.height, 0)) AS REAL), \
                d.embedding \
         FROM pet_detections d LEFT JOIN photos p ON p.id = d.photo_id \
         WHERE d.user_id = ?1 AND d.model = ?2 ORDER BY d.id",
    )
    .bind(user_id)
    .bind(animal::MODEL)
    .fetch_all(ex)
    .await?;
    Ok(rows
        .into_iter()
        .map(|(id, cluster_id, photo_id, species, px, emb)| LoadedPet {
            face: LoadedFace {
                id,
                cluster_id,
                photo_id,
                px: px as f32,
                embedding: emb.map(|b| decode_embedding(&b)).unwrap_or_default(),
            },
            species,
        })
        .collect())
}

/// Run the clustering algorithm per species (a dog and a cat never share a
/// pet). `anchor` decides each row's anchor. Returns each row's placement in
/// input order; `New(k)` indexes are made unique across species.
pub async fn place_pets(
    pets: &[LoadedPet],
    link: f32,
    anchor: impl Fn(&LoadedPet) -> Option<i64>,
) -> anyhow::Result<Vec<Person>> {
    let mut by_species: HashMap<&str, Vec<usize>> = HashMap::new();
    for (i, p) in pets.iter().enumerate() {
        by_species.entry(p.species.as_str()).or_default().push(i);
    }
    let mut species: Vec<&str> = by_species.keys().copied().collect();
    species.sort_unstable();
    let mut out = vec![Person::New(usize::MAX); pets.len()];
    let mut offset = 0usize;
    for s in species {
        let idx = &by_species[s];
        let faces: Vec<LoadedFace> = idx.iter().map(|&i| pets[i].face.clone()).collect();
        let anchors: HashMap<i64, Option<i64>> = idx
            .iter()
            .map(|&i| (pets[i].face.id, anchor(&pets[i])))
            .collect();
        let inputs = to_inputs(&faces, |f| anchors[&f.id]);
        let outcome = cluster_blocking(inputs, params(link)).await?;
        let mut max_new = 0usize;
        for (&i, placed) in idx.iter().zip(outcome.people) {
            out[i] = match placed {
                Person::New(k) => {
                    max_new = max_new.max(k + 1);
                    Person::New(offset + k)
                }
                existing => existing,
            };
        }
        offset += max_new;
    }
    Ok(out)
}

/// What one incremental pass did.
#[derive(Debug, Default, Clone, PartialEq, Eq)]
pub struct PetPassReport {
    /// The library still shows its old pets; nothing was placed.
    pub waiting_for_rebuild: bool,
    pub pets: usize,
    pub placed: usize,
    pub joined_existing: usize,
    pub new_pets: usize,
    pub skipped_vanished: usize,
}

/// Place every new-model detection without a pet; keep the rest where they are.
pub async fn assign_new_pets(pool: &SqlitePool, user_id: &str) -> anyhow::Result<PetPassReport> {
    let Some(link) = active_link(pool, user_id).await? else {
        return Ok(PetPassReport {
            waiting_for_rebuild: true,
            ..PetPassReport::default()
        });
    };
    let pets = load_pets(pool, user_id).await?;
    let mut report = PetPassReport {
        pets: pets.len(),
        ..PetPassReport::default()
    };
    if !pets.iter().any(|p| p.face.cluster_id.is_none()) {
        return Ok(report);
    }
    let placed = place_pets(&pets, link, |p| p.face.cluster_id).await?;

    let mut tx = crate::db::begin_write(pool).await?;
    let mut new_ids: HashMap<usize, i64> = HashMap::new();
    let mut touched: HashSet<i64> = HashSet::new();
    for (pet, person) in pets.iter().zip(&placed) {
        if pet.face.cluster_id.is_some() {
            continue;
        }
        let (target, joined) = match *person {
            Person::Existing(id) => (id, true),
            Person::New(k) => match new_ids.get(&k) {
                Some(&id) => (id, false),
                None => {
                    let id = sqlx::query(
                        "INSERT INTO pet_clusters (user_id, species, photo_count, created_at, updated_at) \
                         VALUES (?1, ?2, 0, datetime('now'), datetime('now'))",
                    )
                    .bind(user_id)
                    .bind(&pet.species)
                    .execute(&mut *tx)
                    .await?
                    .last_insert_rowid();
                    new_ids.insert(k, id);
                    (id, false)
                }
            },
        };
        // Only a row that is STILL unplaced, into a pet that STILL exists: a
        // merge may have run since the load.
        let done = sqlx::query(
            "UPDATE pet_detections SET cluster_id = ?1 \
             WHERE id = ?2 AND user_id = ?3 AND cluster_id IS NULL \
               AND EXISTS (SELECT 1 FROM pet_clusters WHERE id = ?1 AND user_id = ?3)",
        )
        .bind(target)
        .bind(pet.face.id)
        .bind(user_id)
        .execute(&mut *tx)
        .await?
        .rows_affected();
        if done == 1 {
            touched.insert(target);
            report.placed += 1;
            if joined {
                report.joined_existing += 1;
            }
        } else {
            report.skipped_vanished += 1;
        }
    }
    report.new_pets = new_ids.len();
    for id in &touched {
        sqlx::query(
            "UPDATE pet_clusters SET photo_count = (\
                 SELECT COUNT(DISTINCT photo_id) FROM pet_detections \
                 WHERE cluster_id = ?1 AND user_id = ?2), updated_at = datetime('now') \
             WHERE id = ?1 AND user_id = ?2",
        )
        .bind(id)
        .bind(user_id)
        .execute(&mut *tx)
        .await?;
        crate::ai::tagging::resync_cluster_pet_tags(&mut tx, user_id, *id).await?;
    }
    tx.commit().await?;
    tracing::info!(
        user_id = %user_id,
        link,
        pets = report.pets,
        placed = report.placed,
        joined_existing = report.joined_existing,
        new_pets = report.new_pets,
        skipped_vanished = report.skipped_vanished,
        "AI pet clustering: incremental pass complete"
    );
    Ok(report)
}

#[cfg(test)]
#[path = "pet_pipeline_tests.rs"]
pub(crate) mod tests;
