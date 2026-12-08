//! Tests for [`super`] — the pet rebuild: plan, guards, apply, undo (O3).

use super::*;
use crate::ai::people::tests::{axis, memory_pool, U};
use crate::ai::pet_pipeline::tests::{cluster_of, exec, pet_cluster, pet_row, snapshot};
use sqlx::SqlitePool;

const M: &str = animal::MODEL;

async fn processed_and_scanned(pool: &SqlitePool, photo: &str) {
    sqlx::query("INSERT OR IGNORE INTO ai_processed_photos (photo_id, user_id, processed_at) VALUES (?1, ?2, 'x')")
        .bind(photo)
        .bind(U)
        .execute(pool)
        .await
        .unwrap();
    sqlx::query(
        "INSERT OR IGNORE INTO pet_scans (photo_id, user_id, model, found, scanned_at) VALUES (?1, ?2, ?3, 1, 'x')",
    )
    .bind(photo)
    .bind(U)
    .bind(M)
    .execute(pool)
    .await
    .unwrap();
}

async fn tags(pool: &SqlitePool) -> Vec<(String, String)> {
    sqlx::query_as(
        "SELECT photo_id, tag FROM photo_tags WHERE tag LIKE 'pet:%' ORDER BY photo_id, tag",
    )
    .fetch_all(pool)
    .await
    .unwrap()
}

async fn pets(pool: &SqlitePool) -> Vec<(i64, Option<String>, String, Option<String>)> {
    sqlx::query_as("SELECT id, label, species, representative FROM pet_clusters ORDER BY id")
        .fetch_all(pool)
        .await
        .unwrap()
}

struct Lib {
    old_henry: Vec<i64>,
    new_henry: Vec<i64>,
    new_other_dog: Vec<i64>,
    new_cats: Vec<i64>,
}

/// Old pets: 1 "Henry" (dog: h1 h2 h3, cover h1), 2 "lilly" (cat: c1 c2),
/// 3 unnamed dog (x1). New rows (unplaced): Henry again on h1–h3, another
/// dog on d1 d2, a cat on c1 c2 c9. Backfill complete.
async fn library(pool: &SqlitePool) -> Lib {
    pet_cluster(pool, 1, "dog", Some("Henry")).await;
    pet_cluster(pool, 2, "cat", Some("lilly")).await;
    pet_cluster(pool, 3, "dog", None).await;
    exec(
        pool,
        "UPDATE pet_clusters SET representative = 'h1' WHERE id = 1",
    )
    .await;
    let mut old_henry = Vec::new();
    for p in ["h1", "h2", "h3"] {
        old_henry.push(pet_row(pool, p, Some(1), "dog", "mnv2", &axis(7)).await);
    }
    for p in ["c1", "c2"] {
        pet_row(pool, p, Some(2), "cat", "mnv2", &axis(7)).await;
    }
    pet_row(pool, "x1", Some(3), "dog", "mnv2", &axis(7)).await;
    let mut new_henry = Vec::new();
    for p in ["h1", "h2", "h3"] {
        new_henry.push(pet_row(pool, p, None, "dog", M, &axis(0)).await);
    }
    let mut new_other_dog = Vec::new();
    for p in ["d1", "d2"] {
        new_other_dog.push(pet_row(pool, p, None, "dog", M, &axis(2)).await);
    }
    let mut new_cats = Vec::new();
    for p in ["c1", "c2", "c9"] {
        new_cats.push(pet_row(pool, p, None, "cat", M, &axis(4)).await);
    }
    for p in ["h1", "h2", "h3", "c1", "c2", "x1", "d1", "d2", "c9"] {
        processed_and_scanned(pool, p).await;
    }
    for (p, t) in [
        ("h1", "pet:Henry"),
        ("h2", "pet:Henry"),
        ("h3", "pet:Henry"),
        ("c1", "pet:lilly"),
        ("c2", "pet:lilly"),
        ("x1", "pet:dog"),
    ] {
        sqlx::query(
            "INSERT INTO photo_tags (photo_id, user_id, tag, created_at) VALUES (?1, ?2, ?3, 'x')",
        )
        .bind(p)
        .bind(U)
        .bind(t)
        .execute(pool)
        .await
        .unwrap();
    }
    Lib {
        old_henry,
        new_henry,
        new_other_dog,
        new_cats,
    }
}

async fn dry(pool: &SqlitePool, t: f32) -> Summary {
    let mut conn = pool.acquire().await.unwrap();
    compute(&mut conn, U, t).await.unwrap().1.summary
}

#[tokio::test]
async fn the_dry_run_carries_names_by_shared_photos_and_writes_nothing() {
    let pool = memory_pool().await;
    library(&pool).await;
    let before = (snapshot(&pool).await, tags(&pool).await, pets(&pool).await);

    let s = dry(&pool, 0.6).await;
    assert_eq!(
        (s.new_detections, s.old_detections, s.changed),
        (8, 6, 14),
        "{s:?}"
    );
    assert_eq!(
        (s.pets_before, s.pets_after, s.new_pets, s.pets_removed),
        (2, 3, 1, 1)
    );
    assert_eq!(
        (s.photos_with_pets_before, s.photos_with_pets_after),
        (6, 8)
    );
    assert!(s.names_lost.is_empty());
    let henry = s.named.iter().find(|n| n.label == "Henry").unwrap();
    assert_eq!(
        (henry.photos_before, henry.photos_after, henry.shared_photos),
        (3, 3, 3)
    );
    let lilly = s.named.iter().find(|n| n.label == "lilly").unwrap();
    assert_eq!(
        (lilly.photos_before, lilly.photos_after, lilly.shared_photos),
        (2, 3, 2)
    );
    assert_eq!(s.top_groups[0].photos, 3);
    assert_eq!(s.backfill_remaining, 0);

    assert_eq!(
        (snapshot(&pool).await, tags(&pool).await, pets(&pool).await),
        before
    );
}

#[test]
fn a_name_never_crosses_species_and_named_pets_adopt_first() {
    use crate::ai::people::LoadedFace;
    let row = |id: i64, photo: &str, species: &str| LoadedPet {
        face: LoadedFace {
            id,
            cluster_id: None,
            photo_id: photo.into(),
            px: 200.0,
            embedding: vec![],
        },
        species: species.into(),
    };
    // Group 0 = a cat on p1 p2; group 1 = a dog on p3.
    let new = [
        row(1, "p1", "cat"),
        row(2, "p2", "cat"),
        row(3, "p3", "dog"),
    ];
    let old = [
        OldPet {
            id: 10,
            label: Some("Rex".into()),
            species: "dog".into(),
        },
        OldPet {
            id: 11,
            label: None,
            species: "cat".into(),
        },
        OldPet {
            id: 12,
            label: Some("Tom".into()),
            species: "cat".into(),
        },
    ];
    // Rex (dog) was on the cat's photos; unnamed 11 shares 2 photos with the
    // cat, Tom only 1 — Tom still wins, being named.
    let old_rows: Vec<(String, i64)> = vec![
        ("p1".into(), 10),
        ("p2".into(), 10),
        ("p1".into(), 11),
        ("p2".into(), 11),
        ("p2".into(), 12),
    ];
    let p = plan(&new, &[0, 0, 1], &old, &old_rows, 0.6);
    assert_eq!(
        p.target,
        [Target::Keep(12), Target::Keep(12), Target::Fresh(0)]
    );
    assert_eq!(p.fresh_species, ["dog"]);
    assert_eq!(p.summary.names_lost, ["Rex"]);
    assert_eq!(p.summary.pets_removed, 2);
}

#[tokio::test]
async fn refused_applies_change_nothing() {
    let pool = memory_pool().await;
    library(&pool).await;
    let changed = dry(&pool, 0.6).await.changed;
    let before = (snapshot(&pool).await, tags(&pool).await, pets(&pool).await);

    // Stale count.
    assert!(matches!(
        apply(&pool, U, 0.6, changed + 1).await,
        Err(AppError::Conflict(_))
    ));
    // Backfill unfinished.
    exec(&pool, "DELETE FROM pet_scans WHERE photo_id = 'c9'").await;
    assert!(matches!(
        apply(&pool, U, 0.6, changed).await,
        Err(AppError::Conflict(_))
    ));
    exec(
        &pool,
        "INSERT INTO pet_scans VALUES ('c9', 'u1', 'yolox-dinov2s', 1, 'x')",
    )
    .await;

    assert_eq!(
        (snapshot(&pool).await, tags(&pool).await, pets(&pool).await),
        before
    );
    let batches: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM pet_rebuild_batches")
        .fetch_one(&pool)
        .await
        .unwrap();
    assert_eq!(batches, 0);

    assert!(matches!(
        check_threshold(Some(0.1)),
        Err(AppError::BadRequest(_))
    ));
    assert!(matches!(
        check_threshold(Some(f32::NAN)),
        Err(AppError::BadRequest(_))
    ));
    assert_eq!(check_threshold(None).unwrap(), DEFAULT_LINK);
}

#[tokio::test]
async fn apply_switches_the_library_and_undo_puts_it_back_exactly() {
    let pool = memory_pool().await;
    let lib = library(&pool).await;
    let before = (snapshot(&pool).await, tags(&pool).await, pets(&pool).await);
    let changed = dry(&pool, 0.6).await.changed;

    let (batch, summary) = apply(&pool, U, 0.6, changed).await.unwrap();
    assert_eq!(summary.changed, changed);
    for d in &lib.old_henry {
        assert_eq!(cluster_of(&pool, *d).await, None);
    }
    for d in &lib.new_henry {
        assert_eq!(cluster_of(&pool, *d).await, Some(1), "Henry keeps id 1");
    }
    for d in &lib.new_cats {
        assert_eq!(cluster_of(&pool, *d).await, Some(2), "lilly keeps id 2");
    }
    let other = cluster_of(&pool, lib.new_other_dog[0]).await.unwrap();
    assert!(other > 3);
    let after = pets(&pool).await;
    assert_eq!(
        after
            .iter()
            .map(|p| (p.0, p.1.clone(), p.3.clone()))
            .collect::<Vec<_>>(),
        vec![
            (1, Some("Henry".into()), None),
            (2, Some("lilly".into()), None),
            (other, None, None)
        ],
        "unadopted pet 3 deleted; covers re-picked"
    );
    let t = tags(&pool).await;
    assert!(t.contains(&("c9".into(), "pet:lilly".into())));
    assert!(t.contains(&("d1".into(), "pet:dog".into())));
    assert!(
        !t.iter().any(|(p, _)| p == "x1"),
        "the old false positive lost its tag: {t:?}"
    );
    assert_eq!(
        crate::ai::pet_pipeline::active_link(&pool, U)
            .await
            .unwrap(),
        Some(0.6)
    );

    // Already switched ⇒ a second apply is refused.
    assert!(matches!(
        apply(&pool, U, 0.6, 0).await,
        Err(AppError::Conflict(_))
    ));

    let preview = undo(&pool, U, &batch, true).await.unwrap();
    assert_eq!(
        (preview.restored, preview.unplaced, preview.pets_restored),
        (6, 8, 1)
    );
    undo(&pool, U, &batch, false).await.unwrap();
    let mut now = (snapshot(&pool).await, tags(&pool).await, pets(&pool).await);
    let mut was = before.clone();
    // photo_count is recounted from the rows; the fixture left it 0.
    for p in now.0 .1.iter_mut().chain(was.0 .1.iter_mut()) {
        p.2 = 0;
    }
    now.1.retain(|(_, t)| t != "pet:dog" && t != "pet:cat");
    was.1.retain(|(_, t)| t != "pet:dog" && t != "pet:cat");
    assert_eq!(now, was);
    assert_eq!(
        crate::ai::pet_pipeline::active_link(&pool, U)
            .await
            .unwrap(),
        None
    );
    assert!(matches!(
        undo(&pool, U, &batch, false).await,
        Err(AppError::NotFound)
    ));
}

#[tokio::test]
async fn undo_is_refused_while_a_later_pet_merge_is_live() {
    let pool = memory_pool().await;
    library(&pool).await;
    let changed = dry(&pool, 0.6).await.changed;
    let (batch, _) = apply(&pool, U, 0.6, changed).await.unwrap();
    exec(
        &pool,
        "INSERT INTO cluster_merges (merge_id, user_id, kind, target_id, merged_at) \
         VALUES ('m1', 'u1', 'pet', 1, datetime('now', '+1 minute'))",
    )
    .await;
    let before = (snapshot(&pool).await, pets(&pool).await);
    assert!(matches!(
        undo(&pool, U, &batch, false).await,
        Err(AppError::Conflict(_))
    ));
    assert_eq!((snapshot(&pool).await, pets(&pool).await), before);
}

/// Live 12-08: 33 `ai_processed_photos` rows outlived their photos (the table
/// has no FK). They can never be scanned, so they must not count as "backfill
/// left" — otherwise apply is refused forever.
#[tokio::test]
async fn an_orphaned_processed_row_does_not_block_apply() {
    let pool = memory_pool().await;
    library(&pool).await;
    exec(&pool, "INSERT INTO ai_processed_photos (photo_id, user_id, processed_at) VALUES ('gone', 'u1', 'x')").await;
    let s = dry(&pool, 0.6).await;
    assert_eq!(s.backfill_remaining, 0);
    apply(&pool, U, 0.6, s.changed).await.unwrap();
}
