//! Tests for [`super`] — merge + undo of people and pets (O2).

use super::*;
use crate::ai::people::tests::{axis, cluster_of, face_row, memory_pool, person_row, U};

async fn exec(pool: &SqlitePool, sql: &str) {
    sqlx::query(sql).execute(pool).await.unwrap();
}

async fn people(pool: &SqlitePool) -> Vec<(i64, Option<String>, i64)> {
    sqlx::query_as("SELECT id, label, photo_count FROM face_clusters ORDER BY id")
        .fetch_all(pool)
        .await
        .unwrap()
}

async fn tags(pool: &SqlitePool, photo: &str) -> Vec<String> {
    sqlx::query_scalar("SELECT tag FROM photo_tags WHERE photo_id = ?1 ORDER BY tag")
        .bind(photo)
        .fetch_all(pool)
        .await
        .unwrap()
}

async fn tag(pool: &SqlitePool, photo: &str, t: &str) {
    sqlx::query(
        "INSERT INTO photo_tags (photo_id, user_id, tag, created_at) VALUES (?1, ?2, ?3, 'x')",
    )
    .bind(photo)
    .bind(U)
    .bind(t)
    .execute(pool)
    .await
    .unwrap();
}

/// Person 10 (unnamed, photos a1 a2) and person 20 "Ann" (b1 b2), tagged the
/// way the AI pass tags them. Returns the face ids `[a1, a2, b1, b2]`.
async fn two_people(pool: &SqlitePool) -> [i64; 4] {
    person_row(pool, 10, None, "-1 day").await;
    person_row(pool, 20, Some("Ann"), "-1 day").await;
    let f = [
        face_row(pool, "a1", Some(10), &axis(0)).await,
        face_row(pool, "a2", Some(10), &axis(0)).await,
        face_row(pool, "b1", Some(20), &axis(1)).await,
        face_row(pool, "b2", Some(20), &axis(1)).await,
    ];
    exec(pool, "UPDATE face_clusters SET photo_count = 2").await;
    for p in ["a1", "a2"] {
        tag(pool, p, "person:Unknown Face #10").await;
    }
    for p in ["b1", "b2"] {
        tag(pool, p, "person:Ann").await;
    }
    f
}

fn bad_request(r: Result<impl std::fmt::Debug, AppError>) -> String {
    match r {
        Err(AppError::BadRequest(m)) => m,
        other => panic!("expected 400, got {other:?}"),
    }
}

/// `[5, 5]` used to move 5 into 5 and then DELETE 5, orphaning its faces.
/// Every refused shape must leave the people and faces exactly as they were.
#[tokio::test]
async fn refused_requests_change_nothing() {
    let pool = memory_pool().await;
    let f = two_people(&pool).await;
    sqlx::query("INSERT INTO face_clusters (id, user_id, photo_count, created_at, updated_at) VALUES (99, 'u2', 1, 'x', 'x')")
        .execute(&pool)
        .await
        .unwrap();
    let before = people(&pool).await;

    for (ids, why) in [
        (vec![10, 10], "duplicate"),
        (vec![10, 20, 10], "target among sources"),
        (vec![10], "one id"),
        (vec![], "empty"),
        (vec![10, 99], "other user's person"),
        (vec![10, 12345], "missing person"),
    ] {
        let m = bad_request(merge(&pool, U, Kind::Face, &ids, None).await);
        assert!(!m.is_empty(), "{why}");
        assert_eq!(people(&pool).await, before, "{why} changed people");
        assert_eq!(cluster_of(&pool, f[0]).await, Some(10), "{why}");
        assert_eq!(cluster_of(&pool, f[2]).await, Some(20), "{why}");
    }
    let too_many: Vec<i64> = (0..=MAX_MERGE_IDS as i64).collect();
    bad_request(merge(&pool, U, Kind::Face, &too_many, None).await);
    bad_request(merge(&pool, U, Kind::Face, &[10, 20], Some("  ")).await);
    bad_request(merge(&pool, U, Kind::Face, &[10, 20], Some(&"x".repeat(101))).await);
    assert_eq!(people(&pool).await, before);
    let logged: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM cluster_merges")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(logged, 0);
}

/// An unnamed target adopts the source's name; faces, count and tags follow.
#[tokio::test]
async fn merge_moves_faces_keeps_the_name_and_retags() {
    let pool = memory_pool().await;
    let f = two_people(&pool).await;

    let out = merge(&pool, U, Kind::Face, &[10, 20], None).await.unwrap();

    assert_eq!(out.merged_into, 10);
    assert_eq!(out.photo_count, 4);
    assert_eq!(out.faces_moved, 2);
    assert_eq!(out.label.as_deref(), Some("Ann"));
    assert_eq!(people(&pool).await, vec![(10, Some("Ann".into()), 4)]);
    for id in f {
        assert_eq!(cluster_of(&pool, id).await, Some(10));
    }
    for p in ["a1", "a2", "b1", "b2"] {
        assert_eq!(tags(&pool, p).await, ["person:Ann"], "photo {p}");
    }
}

#[tokio::test]
async fn named_target_keeps_its_name_unless_one_is_given() {
    let pool = memory_pool().await;
    two_people(&pool).await;
    person_row(&pool, 30, Some("Bea"), "-1 day").await;
    face_row(&pool, "c1", Some(30), &axis(2)).await;

    let out = merge(&pool, U, Kind::Face, &[20, 30], None).await.unwrap();
    assert_eq!(out.label.as_deref(), Some("Ann"));
    let out = merge(&pool, U, Kind::Face, &[20, 10], Some(" Anna "))
        .await
        .unwrap();
    assert_eq!(out.label.as_deref(), Some("Anna"));
    assert_eq!(tags(&pool, "c1").await, ["person:Anna"]);
    assert_eq!(tags(&pool, "a1").await, ["person:Anna"]);
}

/// Undo re-creates the source under its old id and name, moves its faces
/// back, restores the target's name and every tag.
#[tokio::test]
async fn undo_restores_rows_faces_names_and_tags() {
    let pool = memory_pool().await;
    let f = two_people(&pool).await;
    let created: String = sqlx::query_scalar("SELECT created_at FROM face_clusters WHERE id = 20")
        .fetch_one(&pool)
        .await
        .unwrap();
    let out = merge(&pool, U, Kind::Face, &[10, 20], None).await.unwrap();

    let u = undo(&pool, U, Kind::Face, &out.merge_id).await.unwrap();

    assert_eq!(u.restored_clusters, 1);
    assert_eq!(u.restored_faces, 2);
    assert_eq!(u.skipped_faces, 0);
    assert!(u.target_label_restored);
    assert_eq!(
        people(&pool).await,
        vec![(10, None, 2), (20, Some("Ann".into()), 2)]
    );
    let created_after: String =
        sqlx::query_scalar("SELECT created_at FROM face_clusters WHERE id = 20")
            .fetch_one(&pool)
            .await
            .unwrap();
    assert_eq!(created_after, created);
    assert_eq!(cluster_of(&pool, f[0]).await, Some(10));
    assert_eq!(cluster_of(&pool, f[2]).await, Some(20));
    assert_eq!(cluster_of(&pool, f[3]).await, Some(20));
    assert_eq!(tags(&pool, "a1").await, ["person:Unknown Face #10"]);
    assert_eq!(tags(&pool, "b2").await, ["person:Ann"]);

    match undo(&pool, U, Kind::Face, &out.merge_id).await {
        Err(AppError::Conflict(_)) => {}
        other => panic!("second undo must be 409, got {other:?}"),
    }
}

/// A face reassigned after the merge is a later decision: undo leaves it.
/// A rename after the merge wins over the restored name.
#[tokio::test]
async fn undo_respects_later_changes() {
    let pool = memory_pool().await;
    let f = two_people(&pool).await;
    person_row(&pool, 40, None, "-1 day").await;
    let out = merge(&pool, U, Kind::Face, &[10, 20], None).await.unwrap();
    exec(
        &pool,
        &format!(
            "UPDATE face_detections SET cluster_id = 40 WHERE id = {}",
            f[3]
        ),
    )
    .await;
    exec(
        &pool,
        "UPDATE face_clusters SET label = 'Annie' WHERE id = 10",
    )
    .await;

    let u = undo(&pool, U, Kind::Face, &out.merge_id).await.unwrap();

    assert_eq!(u.restored_faces, 1);
    assert_eq!(u.skipped_faces, 1);
    assert!(!u.target_label_restored);
    assert_eq!(cluster_of(&pool, f[2]).await, Some(20));
    assert_eq!(
        cluster_of(&pool, f[3]).await,
        Some(40),
        "moved after the merge"
    );
    let label: Option<String> = sqlx::query_scalar("SELECT label FROM face_clusters WHERE id = 10")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(label.as_deref(), Some("Annie"));
}

#[tokio::test]
async fn undo_refuses_unknown_foreign_and_vanished_targets() {
    let pool = memory_pool().await;
    two_people(&pool).await;
    person_row(&pool, 30, None, "-1 day").await;
    face_row(&pool, "c1", Some(30), &axis(2)).await;

    assert!(matches!(
        undo(&pool, U, Kind::Face, "nope").await,
        Err(AppError::NotFound)
    ));
    let first = merge(&pool, U, Kind::Face, &[10, 20], None).await.unwrap();
    assert!(matches!(
        undo(&pool, "u2", Kind::Face, &first.merge_id).await,
        Err(AppError::NotFound)
    ));
    assert!(matches!(
        undo(&pool, U, Kind::Pet, &first.merge_id).await,
        Err(AppError::NotFound)
    ));
    // 10 is then merged into 30: undoing the first merge has no target left.
    merge(&pool, U, Kind::Face, &[30, 10], None).await.unwrap();
    let before = people(&pool).await;
    assert!(matches!(
        undo(&pool, U, Kind::Face, &first.merge_id).await,
        Err(AppError::Conflict(_))
    ));
    assert_eq!(
        people(&pool).await,
        before,
        "a refused undo wrote something"
    );
}

#[tokio::test]
async fn pet_merge_and_undo_round_trip() {
    let pool = memory_pool().await;
    exec(
        &pool,
        "INSERT INTO photos (id, user_id, filename, mime_type, created_at) VALUES \
        ('p1', 'u1', 'p1', 'image/jpeg', 'x'), ('p2', 'u1', 'p2', 'image/jpeg', 'x')",
    )
    .await;
    exec(&pool, "INSERT INTO pet_clusters (id, user_id, label, species, photo_count, created_at, updated_at) VALUES \
        (1, 'u1', NULL, 'dog', 1, 'x', 'x'), (2, 'u1', 'Rex', 'dog', 1, 'y', 'y')").await;
    exec(&pool, "INSERT INTO pet_detections (id, photo_id, user_id, cluster_id, species, confidence) VALUES \
        (7, 'p1', 'u1', 1, 'dog', 0.9), (8, 'p2', 'u1', 2, 'dog', 0.9)").await;
    tag(&pool, "p1", "pet:dog").await;
    tag(&pool, "p2", "pet:Rex").await;

    let out = merge(&pool, U, Kind::Pet, &[1, 2], None).await.unwrap();
    assert_eq!((out.photo_count, out.label.as_deref()), (2, Some("Rex")));
    assert_eq!(tags(&pool, "p1").await, ["pet:Rex"]);

    undo(&pool, U, Kind::Pet, &out.merge_id).await.unwrap();
    let rows: Vec<(i64, Option<String>, String, i64)> =
        sqlx::query_as("SELECT id, label, species, photo_count FROM pet_clusters ORDER BY id")
            .fetch_all(&pool)
            .await
            .unwrap();
    assert_eq!(
        rows,
        vec![
            (1, None, "dog".into(), 1),
            (2, Some("Rex".into()), "dog".into(), 1)
        ]
    );
    assert_eq!(tags(&pool, "p1").await, ["pet:dog"]);
    assert_eq!(tags(&pool, "p2").await, ["pet:Rex"]);
}

#[tokio::test]
async fn migration_051_documented_reverse_runs() {
    let pool = memory_pool().await;
    for sql in [
        "DROP INDEX IF EXISTS idx_cluster_merges_user",
        "DROP TABLE IF EXISTS cluster_merge_faces",
        "DROP TABLE IF EXISTS cluster_merge_sources",
        "DROP TABLE IF EXISTS cluster_merges",
        "DROP TABLE IF EXISTS cluster_pair_verdicts",
    ] {
        exec(&pool, sql).await;
    }
    let left: i64 = sqlx::query_scalar(
        "SELECT COUNT(*) FROM sqlite_master WHERE name LIKE '%cluster_merge%' OR name = 'cluster_pair_verdicts'",
    )
    .fetch_one(&pool)
    .await
    .unwrap();
    assert_eq!(left, 0);
}
