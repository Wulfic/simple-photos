//! Tests for [`super`] — "Same person?" suggestions (O2).

use super::*;
use crate::ai::people::tests::{face_row, memory_pool, person_row, U};

/// Unit vector with cosine `sim` to axis 0, the rest on axis `k` (k ≠ 0).
fn at(sim: f32, k: usize) -> Vec<f32> {
    let mut v = vec![0.0f32; 8];
    v[0] = sim;
    v[k] = (1.0 - sim * sim).sqrt();
    v
}

fn e(k: usize) -> Vec<f32> {
    let mut v = vec![0.0f32; 8];
    v[k] = 1.0;
    v
}

fn face(cluster: i64, photo: usize, embedding: Vec<f32>) -> SugFace {
    SugFace {
        cluster,
        photo,
        embedding,
    }
}

fn ids(pairs: &[Pair]) -> Vec<(i64, i64)> {
    pairs.iter().map(|p| (p.a, p.b)).collect()
}

/// Listed people pair at ≥ 0.30; a fragment needs ≥ 0.45; two fragments are
/// never paired; best first.
#[test]
fn floors_and_ranking() {
    let faces = vec![
        face(1, 0, e(0)),
        face(1, 1, e(0)),
        face(2, 2, at(0.40, 1)),
        face(2, 3, at(0.40, 1)),
        face(3, 4, e(4)),
        face(3, 5, e(4)),
        face(11, 6, at(0.50, 2)), // fragment, strong enough
        face(12, 7, at(0.40, 3)), // fragment, too weak
        face(13, 8, e(5)),        // two identical fragments: never paired
        face(14, 9, e(5)),
    ];
    let listed = HashSet::from([1, 2, 3]);
    let pairs = candidate_pairs(&faces, &listed, &HashSet::new(), &Params::default());
    assert_eq!(ids(&pairs), vec![(1, 11), (1, 2)]);
    assert!((pairs[0].similarity - 0.50).abs() < 1e-4);
    assert!((pairs[1].similarity - 0.40).abs() < 1e-4);
}

/// Two dissimilar faces on one photo are two people — even at centroid 0.9.
/// A duplicate detection (similar faces on one photo) does not block.
#[test]
fn cannot_link_drops_a_pair_but_a_duplicate_detection_does_not() {
    let near = at(0.9, 1);
    let faces = vec![
        face(1, 0, e(0)),
        face(1, 1, e(0)),
        face(2, 2, near.clone()),
        face(2, 3, near.clone()),
        // photo 9 holds a face of each, but they are different people:
        face(1, 9, at(0.9, 2)),
        face(2, 9, at(0.2, 3)),
    ];
    let listed = HashSet::from([1, 2]);
    assert!(candidate_pairs(&faces, &listed, &HashSet::new(), &Params::default()).is_empty());

    let dup = vec![
        face(1, 0, e(0)),
        face(1, 1, e(0)),
        face(2, 2, near.clone()),
        face(2, 3, near.clone()),
        face(1, 9, e(0)),
        face(2, 9, at(0.8, 1)),
    ];
    assert_eq!(
        ids(&candidate_pairs(
            &dup,
            &listed,
            &HashSet::new(),
            &Params::default()
        )),
        vec![(1, 2)]
    );
}

#[test]
fn a_dismissed_pair_is_not_suggested_again() {
    let faces = vec![
        face(5, 0, e(0)),
        face(5, 1, e(0)),
        face(3, 2, at(0.8, 1)),
        face(3, 3, at(0.8, 1)),
    ];
    let listed = HashSet::from([3, 5]);
    let p = Params::default();
    assert_eq!(
        ids(&candidate_pairs(&faces, &listed, &HashSet::new(), &p)),
        vec![(3, 5)]
    );
    assert!(candidate_pairs(&faces, &listed, &HashSet::from([(3, 5)]), &p).is_empty());
}

#[test]
fn foreign_dimension_and_zero_vectors_are_ignored() {
    let faces = vec![
        face(1, 0, e(0)),
        face(1, 1, e(0)),
        face(2, 2, e(0)),
        face(2, 3, e(0)),
        face(3, 4, vec![1.0, 0.0]), // legacy 2-d
        face(4, 5, vec![0.0; 8]),
    ];
    let listed = HashSet::from([1, 2, 3, 4]);
    assert_eq!(
        ids(&candidate_pairs(
            &faces,
            &listed,
            &HashSet::new(),
            &Params::default()
        )),
        vec![(1, 2)]
    );
}

fn summary(id: i64, label: Option<&str>, photos: i64) -> FaceClusterSummary {
    FaceClusterSummary {
        id,
        label: label.map(str::to_string),
        photo_count: photos,
        representative: None,
        rep_bbox_x: None,
        rep_bbox_y: None,
        rep_bbox_w: None,
        rep_bbox_h: None,
        created_at: String::new(),
        updated_at: String::new(),
    }
}

#[test]
fn target_is_named_then_bigger_then_older() {
    let t = |a: FaceClusterSummary, b: FaceClusterSummary| choose_target(a, b).0.id;
    assert_eq!(t(summary(1, None, 90), summary(2, Some("Ann"), 3)), 2);
    assert_eq!(t(summary(1, Some(" "), 3), summary(2, None, 9)), 2);
    assert_eq!(t(summary(1, None, 3), summary(2, None, 9)), 2);
    assert_eq!(t(summary(7, None, 4), summary(2, None, 4)), 2);
}

async fn secure_photo(pool: &SqlitePool, photo_id: &str) {
    sqlx::query(
        "INSERT INTO encrypted_gallery_items (id, gallery_id, blob_id, added_at) \
         VALUES (?1, 'g1', ?2, '2026-01-01T00:00:00Z')",
    )
    .bind(format!("egi-{photo_id}"))
    .bind(photo_id)
    .execute(pool)
    .await
    .unwrap();
}

/// End to end on a DB: listed pair + an eligible fragment are offered (with
/// summaries the tiles can draw); a Secure-only fragment never is; a dismissed
/// pair disappears.
#[tokio::test]
async fn face_suggestions_end_to_end() {
    let pool = memory_pool().await;
    person_row(&pool, 10, Some("Ann"), "-1 day").await;
    person_row(&pool, 20, None, "-1 day").await;
    person_row(&pool, 30, None, "-1 day").await;
    person_row(&pool, 40, None, "-1 day").await;
    face_row(&pool, "a1", Some(10), &e(0)).await;
    face_row(&pool, "a2", Some(10), &e(0)).await;
    face_row(&pool, "b1", Some(20), &at(0.4, 1)).await;
    face_row(&pool, "b2", Some(20), &at(0.4, 1)).await;
    face_row(&pool, "f1", Some(30), &at(0.6, 2)).await;
    face_row(&pool, "s1", Some(40), &at(0.7, 3)).await;
    secure_photo(&pool, "s1").await;
    sqlx::query("UPDATE face_clusters SET photo_count = 2 WHERE id IN (10, 20)")
        .execute(&pool)
        .await
        .unwrap();
    sqlx::query("UPDATE face_clusters SET photo_count = 1 WHERE id IN (30, 40)")
        .execute(&pool)
        .await
        .unwrap();

    let got = face_suggestions(&pool, U).await.unwrap();
    let pairs: Vec<(i64, i64)> = got.iter().map(|s| (s.target.id, s.other.id)).collect();
    assert_eq!(pairs, vec![(10, 30), (10, 20)], "40 is Secure-only");
    assert_eq!(got[0].other.representative.as_deref(), Some("f1"));
    assert!(got[0].other.rep_bbox_w.is_some());

    dismiss_face_pair(&pool, U, 20, 10).await.unwrap();
    dismiss_face_pair(&pool, U, 10, 20).await.unwrap(); // idempotent
    let got = face_suggestions(&pool, U).await.unwrap();
    assert_eq!(got.len(), 1);
    assert_eq!(got[0].other.id, 30);

    assert!(matches!(
        dismiss_face_pair(&pool, U, 10, 10).await,
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        dismiss_face_pair(&pool, "u2", 10, 30).await,
        Err(AppError::NotFound)
    ));
    assert!(matches!(
        dismiss_face_pair(&pool, U, 10, 999).await,
        Err(AppError::NotFound)
    ));
}

/// O3: pets get the same queue, but only between pets of one species, only
/// from new-model detections, and a pet dismissal is kept apart from people.
#[tokio::test]
async fn pet_suggestions_end_to_end() {
    use crate::ai::pet_pipeline::tests::{exec, pet_cluster, pet_row};
    let m = crate::ai::animal::MODEL;
    let pool = memory_pool().await;
    pet_cluster(&pool, 1, "dog", Some("Henry")).await;
    pet_cluster(&pool, 2, "dog", None).await;
    pet_cluster(&pool, 3, "cat", None).await;
    pet_cluster(&pool, 4, "dog", None).await;
    pet_row(&pool, "h1", Some(1), "dog", m, &e(0)).await;
    pet_row(&pool, "h2", Some(1), "dog", m, &e(0)).await;
    pet_row(&pool, "d1", Some(2), "dog", m, &at(0.6, 1)).await;
    pet_row(&pool, "d2", Some(2), "dog", m, &at(0.6, 1)).await;
    // A cat that looks just like Henry: never "the same pet".
    pet_row(&pool, "c1", Some(3), "cat", m, &at(0.9, 2)).await;
    pet_row(&pool, "c2", Some(3), "cat", m, &at(0.9, 2)).await;
    // An old-model (logits) pet: not comparable, never suggested.
    pet_row(&pool, "o1", Some(4), "dog", "mnv2", &e(0)).await;
    pet_row(&pool, "o2", Some(4), "dog", "mnv2", &e(0)).await;
    exec(&pool, "UPDATE pet_clusters SET photo_count = 2").await;

    let got = pet_suggestions(&pool, U).await.unwrap();
    let pairs: Vec<(i64, i64)> = got.iter().map(|s| (s.target.id, s.other.id)).collect();
    assert_eq!(pairs, vec![(1, 2)]);
    assert_eq!(got[0].target.species, "dog");

    dismiss_pair(&pool, U, Kind::Pet, 2, 1).await.unwrap();
    assert!(pet_suggestions(&pool, U).await.unwrap().is_empty());
    let kinds: Vec<String> = sqlx::query_scalar("SELECT kind FROM cluster_pair_verdicts")
        .fetch_all(&pool)
        .await
        .unwrap();
    assert_eq!(kinds, ["pet"]);
    // Ids are checked against the pet table, not the people table.
    assert!(matches!(
        dismiss_pair(&pool, U, Kind::Pet, 1, 999).await,
        Err(AppError::NotFound)
    ));
}
