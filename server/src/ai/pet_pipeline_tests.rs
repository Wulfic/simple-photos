//! Tests for [`super`] — pet storage, backfill selection, switching and the
//! incremental pass (O3).

use super::*;
use crate::ai::models::BoundingBox;
use crate::ai::people::tests::{axis, memory_pool, U};

pub(crate) async fn exec(pool: &SqlitePool, sql: &str) {
    sqlx::query(sql).execute(pool).await.unwrap();
}

pub(crate) async fn photo(pool: &SqlitePool, id: &str) {
    sqlx::query(
        "INSERT OR IGNORE INTO photos (id, user_id, filename, mime_type, width, height, created_at) \
         VALUES (?1, ?2, ?1, 'image/jpeg', 1000, 1000, datetime('now'))",
    )
    .bind(id)
    .bind(U)
    .execute(pool)
    .await
    .unwrap();
}

pub(crate) async fn pet_cluster(pool: &SqlitePool, id: i64, species: &str, label: Option<&str>) {
    sqlx::query(
        "INSERT INTO pet_clusters (id, user_id, label, species, photo_count, created_at, updated_at) \
         VALUES (?1, ?2, ?3, ?4, 0, 'x', 'x')",
    )
    .bind(id)
    .bind(U)
    .bind(label)
    .bind(species)
    .execute(pool)
    .await
    .unwrap();
}

/// A pet row on `photo` (created 1000×1000) with a 0.2 box ⇒ 200 px.
pub(crate) async fn pet_row(
    pool: &SqlitePool,
    photo_id: &str,
    cluster: Option<i64>,
    species: &str,
    model: &str,
    emb: &[f32],
) -> i64 {
    photo(pool, photo_id).await;
    let bytes: Vec<u8> = emb.iter().flat_map(|v| v.to_le_bytes()).collect();
    sqlx::query(
        "INSERT INTO pet_detections (photo_id, user_id, cluster_id, species, confidence, embedding, \
         bbox_x, bbox_y, bbox_w, bbox_h, model) VALUES (?1, ?2, ?3, ?4, 0.9, ?5, 0.1, 0.1, 0.2, 0.2, ?6)",
    )
    .bind(photo_id)
    .bind(U)
    .bind(cluster)
    .bind(species)
    .bind(bytes)
    .bind(model)
    .execute(pool)
    .await
    .unwrap()
    .last_insert_rowid()
}

pub(crate) async fn cluster_of(pool: &SqlitePool, det: i64) -> Option<i64> {
    sqlx::query_scalar("SELECT cluster_id FROM pet_detections WHERE id = ?1")
        .bind(det)
        .fetch_one(pool)
        .await
        .unwrap()
}

pub(crate) async fn snapshot(
    pool: &SqlitePool,
) -> (Vec<(i64, Option<i64>)>, Vec<(i64, Option<String>, i64)>) {
    let dets = sqlx::query_as("SELECT id, cluster_id FROM pet_detections ORDER BY id")
        .fetch_all(pool)
        .await
        .unwrap();
    let pets = sqlx::query_as("SELECT id, label, photo_count FROM pet_clusters ORDER BY id")
        .fetch_all(pool)
        .await
        .unwrap();
    (dets, pets)
}

fn found(species: &'static str, emb: Vec<f32>) -> PetDetection {
    PetDetection {
        species,
        confidence: 0.9,
        bbox: BoundingBox {
            x: 0.1,
            y: 0.1,
            w: 0.3,
            h: 0.4,
        },
        embedding: emb,
    }
}

/// Mix of two axes: cosine with `axis(a)` is `cos`.
pub(crate) fn near(a: usize, b: usize, cos: f32) -> Vec<f32> {
    let mut v = axis(a);
    v[b] = (1.0 - cos * cos).sqrt();
    v[a] = cos;
    v
}

#[tokio::test]
async fn store_writes_one_row_per_animal_a_scan_row_and_tags_and_is_idempotent() {
    let pool = memory_pool().await;
    photo(&pool, "p1").await;
    let pets = [
        found("dog", axis(0)),
        found("dog", axis(1)),
        found("cat", axis(2)),
    ];

    assert_eq!(store_pets(&pool, U, "p1", &pets).await.unwrap(), 3);
    // Re-running the pipeline on the same photo must not duplicate pets.
    assert_eq!(store_pets(&pool, U, "p1", &pets).await.unwrap(), 3);

    let rows: Vec<(String, String, Option<i64>, f64)> =
        sqlx::query_as("SELECT species, model, cluster_id, bbox_w FROM pet_detections ORDER BY id")
            .fetch_all(&pool)
            .await
            .unwrap();
    assert_eq!(
        rows.len(),
        3,
        "two dogs in one photo are two rows: {rows:?}"
    );
    assert!(rows.iter().all(|r| r.1 == animal::MODEL && r.2.is_none()));
    assert!((rows[0].3 - 0.3).abs() < 1e-6);
    let scan: (i64, String) =
        sqlx::query_as("SELECT found, model FROM pet_scans WHERE photo_id = 'p1'")
            .fetch_one(&pool)
            .await
            .unwrap();
    assert_eq!(scan, (3, animal::MODEL.to_string()));
    let tags: Vec<String> =
        sqlx::query_scalar("SELECT tag FROM photo_tags WHERE photo_id = 'p1' ORDER BY tag")
            .fetch_all(&pool)
            .await
            .unwrap();
    assert_eq!(tags, ["pet:cat", "pet:dog"]);

    // A photo with no pets is still recorded as scanned (never re-scanned).
    photo(&pool, "p2").await;
    assert_eq!(store_pets(&pool, U, "p2", &[]).await.unwrap(), 0);
    let n: i64 = sqlx::query_scalar("SELECT found FROM pet_scans WHERE photo_id = 'p2'")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(n, 0);
}

#[tokio::test]
async fn backfill_picks_processed_unscanned_photos_of_ai_users_only() {
    let pool = memory_pool().await;
    for p in ["done", "todo", "failed", "unprocessed"] {
        photo(&pool, p).await;
    }
    for p in ["done", "todo", "failed"] {
        sqlx::query("INSERT INTO ai_processed_photos (photo_id, user_id, processed_at) VALUES (?1, ?2, 'x')")
            .bind(p)
            .bind(U)
            .execute(&pool)
            .await
            .unwrap();
    }
    store_pets(&pool, U, "done", &[]).await.unwrap();
    record_scan(&pool, U, "failed", SCAN_FAILED).await.unwrap();

    // A processed row whose photo is gone (no FK) can never be scanned.
    exec(&pool, "INSERT INTO ai_processed_photos (photo_id, user_id, processed_at) VALUES ('gone', 'u1', 'x')").await;
    let got = backfill_candidates(&pool, 10, true).await.unwrap();
    assert_eq!(got, vec![("todo".to_string(), U.to_string())]);
    assert_eq!(backfill_remaining(&pool).await.unwrap(), 1);

    // AI off by default and not enabled by the user ⇒ nothing.
    assert!(backfill_candidates(&pool, 10, false)
        .await
        .unwrap()
        .is_empty());
    exec(&pool, "INSERT INTO user_settings (user_id, key, value, updated_at) VALUES ('u1', 'ai_enabled', 'false', 'x')").await;
    assert!(backfill_candidates(&pool, 10, true)
        .await
        .unwrap()
        .is_empty());
}

#[tokio::test]
async fn a_library_with_old_pets_waits_and_is_left_exactly_as_it_is() {
    // The pre-O3 remap re-clustered every row on every pass; the old pets
    // must now stay byte-identical until the owner approves a rebuild.
    let pool = memory_pool().await;
    pet_cluster(&pool, 1, "dog", Some("Henry")).await;
    pet_row(&pool, "o1", Some(1), "dog", "mnv2", &axis(0)).await;
    pet_row(&pool, "o2", Some(1), "dog", "mnv2", &axis(0)).await;
    let new_a = pet_row(&pool, "n1", None, "dog", animal::MODEL, &axis(3)).await;
    pet_row(&pool, "n2", None, "dog", animal::MODEL, &axis(3)).await;
    let before = snapshot(&pool).await;

    assert_eq!(active_link(&pool, U).await.unwrap(), None);
    let r = assign_new_pets(&pool, U).await.unwrap();
    assert!(r.waiting_for_rebuild);
    assert_eq!(snapshot(&pool).await, before);
    assert_eq!(cluster_of(&pool, new_a).await, None);
}

#[tokio::test]
async fn the_link_comes_from_the_latest_live_rebuild_or_the_default_for_a_fresh_library() {
    let pool = memory_pool().await;
    assert_eq!(active_link(&pool, U).await.unwrap(), Some(DEFAULT_LINK));

    pet_cluster(&pool, 1, "dog", None).await;
    pet_row(&pool, "o1", Some(1), "dog", "mnv2", &axis(0)).await;
    assert_eq!(active_link(&pool, U).await.unwrap(), None);

    exec(&pool, "INSERT INTO pet_rebuild_batches VALUES ('b1', 'u1', 'yolox-dinov2s', 0.55, '2026-12-08 10:00:00', '{}', NULL)").await;
    exec(&pool, "INSERT INTO pet_rebuild_batches VALUES ('b2', 'u1', 'yolox-dinov2s', 0.65, '2026-12-08 11:00:00', '{}', '2026-12-08 12:00:00')").await;
    // b2 was undone ⇒ b1 is the live one.
    assert_eq!(active_link(&pool, U).await.unwrap(), Some(0.55));
}

#[tokio::test]
async fn switched_library_places_new_pets_and_never_moves_existing_ones() {
    let pool = memory_pool().await;
    pet_cluster(&pool, 7, "dog", Some("Henry")).await;
    let h1 = pet_row(&pool, "h1", Some(7), "dog", animal::MODEL, &axis(0)).await;
    let h2 = pet_row(&pool, "h2", Some(7), "dog", animal::MODEL, &axis(0)).await;
    // A row someone merged into Henry although it looks like another dog:
    // an anchor, so it must stay.
    let odd = pet_row(&pool, "h3", Some(7), "dog", animal::MODEL, &axis(5)).await;

    let joins = pet_row(&pool, "n1", None, "dog", animal::MODEL, &near(0, 1, 0.9)).await;
    let other_a = pet_row(&pool, "n2", None, "dog", animal::MODEL, &axis(2)).await;
    let other_b = pet_row(&pool, "n3", None, "dog", animal::MODEL, &near(2, 3, 0.95)).await;
    // Same vector as Henry but a cat: species never mix.
    let cat = pet_row(&pool, "n4", None, "cat", animal::MODEL, &axis(0)).await;

    let r = assign_new_pets(&pool, U).await.unwrap();
    assert!(!r.waiting_for_rebuild);
    assert_eq!(
        (r.placed, r.joined_existing, r.new_pets),
        (4, 1, 2),
        "{r:?}"
    );

    for d in [h1, h2, odd, joins] {
        assert_eq!(cluster_of(&pool, d).await, Some(7));
    }
    let other = cluster_of(&pool, other_a).await.unwrap();
    assert_ne!(other, 7);
    assert_eq!(cluster_of(&pool, other_b).await, Some(other));
    let cat_pet = cluster_of(&pool, cat).await.unwrap();
    assert!(cat_pet != 7 && cat_pet != other);
    let species: String = sqlx::query_scalar("SELECT species FROM pet_clusters WHERE id = ?1")
        .bind(cat_pet)
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(species, "cat");

    let henry: (Option<String>, i64) =
        sqlx::query_as("SELECT label, photo_count FROM pet_clusters WHERE id = 7")
            .fetch_one(&pool)
            .await
            .unwrap();
    assert_eq!(henry, (Some("Henry".into()), 4));
    let tags: Vec<String> = sqlx::query_scalar("SELECT tag FROM photo_tags WHERE photo_id = 'n1'")
        .fetch_all(&pool)
        .await
        .unwrap();
    assert_eq!(tags, ["pet:Henry"]);

    // Nothing left unplaced ⇒ a second pass changes nothing.
    let before = snapshot(&pool).await;
    assert_eq!(assign_new_pets(&pool, U).await.unwrap().placed, 0);
    assert_eq!(snapshot(&pool).await, before);
}

#[tokio::test]
async fn two_dogs_in_one_photo_are_two_pets() {
    let pool = memory_pool().await;
    // Similar (0.85 ≥ link) but in the same photo ⇒ cannot-link.
    let a = pet_row(&pool, "p", None, "dog", animal::MODEL, &axis(0)).await;
    let b = pet_row(&pool, "p", None, "dog", animal::MODEL, &near(0, 1, 0.85)).await;
    // Each also appears alone elsewhere, so both are linkable.
    let a2 = pet_row(&pool, "q", None, "dog", animal::MODEL, &axis(0)).await;
    let b2 = pet_row(&pool, "r", None, "dog", animal::MODEL, &near(0, 1, 0.85)).await;
    assign_new_pets(&pool, U).await.unwrap();
    let (ca, cb) = (
        cluster_of(&pool, a).await.unwrap(),
        cluster_of(&pool, b).await.unwrap(),
    );
    assert_ne!(ca, cb);
    assert_eq!(cluster_of(&pool, a2).await, Some(ca));
    assert_eq!(cluster_of(&pool, b2).await, Some(cb));
}

#[tokio::test]
async fn migration_052_documented_reverse_runs() {
    let pool = memory_pool().await;
    pet_row(&pool, "old", None, "dog", "mnv2", &axis(0)).await;
    pet_row(&pool, "new", None, "dog", animal::MODEL, &axis(0)).await;
    let sql = include_str!("../../migrations/052_pet_rescan.sql");
    let reverse: Vec<&str> = sql
        .lines()
        .skip_while(|l| !l.starts_with("-- Reverse"))
        .skip(1)
        .take_while(|l| l.starts_with("--   "))
        .map(|l| l.trim_start_matches("--   "))
        .collect();
    assert_eq!(reverse.len(), 7, "{reverse:?}");
    for stmt in reverse {
        exec(&pool, stmt).await;
    }
    let left: Vec<String> = sqlx::query_scalar("SELECT photo_id FROM pet_detections")
        .fetch_all(&pool)
        .await
        .unwrap();
    assert_eq!(left, ["old"]);
    let tables: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM sqlite_master WHERE name IN ('pet_scans', 'pet_rebuild_batches', \
         'pet_rebuild_prev_detections', 'pet_rebuild_prev_pets')",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(tables, 0);
}
