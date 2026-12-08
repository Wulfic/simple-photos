//! Auto-tagging: applies AI-detected faces and objects as tags on photos.
//!
//! Face clusters get tags with the prefix `person:` (e.g., `person:John`).
//! Object detections get tags with the prefix `object:` (e.g., `object:cat`).
//!
//! Uses the existing `photo_tags` table so AI tags seamlessly integrate
//! with manual tags and the tag search system.

use sqlx::{SqliteConnection, SqlitePool};

use tracing;

/// Apply a face cluster label as a tag to a photo.
///
/// Creates a tag with the `person:` prefix. If the cluster has no label
/// yet, uses `person:Unknown Face #<cluster_id>`.
pub async fn apply_face_tag(
    pool: &SqlitePool,
    user_id: &str,
    photo_id: &str,
    cluster_id: i64,
    label: Option<&str>,
) -> anyhow::Result<()> {
    let tag_name = match label {
        Some(name) if !name.is_empty() => format!("person:{name}"),
        _ => format!("person:Unknown Face #{cluster_id}"),
    };

    // Use INSERT OR IGNORE to avoid duplicates
    sqlx::query(
        "INSERT OR IGNORE INTO photo_tags (photo_id, user_id, tag, created_at) VALUES (?1, ?2, ?3, datetime('now'))"
    )
    .bind(photo_id)
    .bind(user_id)
    .bind(&tag_name)
    .execute(pool)
    .await?;

    tracing::debug!(
        photo_id = %photo_id,
        tag = %tag_name,
        cluster_id = cluster_id,
        "AI tagging: applied face tag"
    );

    Ok(())
}

/// Apply an object detection as a tag to a photo.
///
/// Creates a tag with the `object:` prefix.
pub async fn apply_object_tag(
    pool: &SqlitePool,
    user_id: &str,
    photo_id: &str,
    class_name: &str,
) -> anyhow::Result<()> {
    let tag_name = format!("object:{class_name}");

    sqlx::query(
        "INSERT OR IGNORE INTO photo_tags (photo_id, user_id, tag, created_at) VALUES (?1, ?2, ?3, datetime('now'))"
    )
    .bind(photo_id)
    .bind(user_id)
    .bind(&tag_name)
    .execute(pool)
    .await?;

    tracing::debug!(
        photo_id = %photo_id,
        class = %class_name,
        tag = %tag_name,
        "AI tagging: applied object tag"
    );

    Ok(())
}

/// Remove all AI-generated tags (person:, object:, and pet:) for a photo.
///
/// Called before re-processing to avoid stale tags.
pub async fn clear_ai_tags(pool: &SqlitePool, user_id: &str, photo_id: &str) -> anyhow::Result<()> {
    sqlx::query(
        "DELETE FROM photo_tags WHERE photo_id = ?1 AND user_id = ?2 \
         AND (tag LIKE 'person:%' OR tag LIKE 'object:%' OR tag LIKE 'pet:%')",
    )
    .bind(photo_id)
    .bind(user_id)
    .execute(pool)
    .await?;

    tracing::debug!(
        photo_id = %photo_id,
        "AI tagging: cleared existing AI tags before re-processing"
    );

    Ok(())
}

/// When a face cluster is renamed, update all associated tags.
///
/// Changes `person:OldName` or `person:Unknown Face #N` to `person:NewName`
/// for all photos in the cluster: every `person:*` tag on those photos is
/// re-derived from every cluster with a detection on them.
///
/// R1 (TODO §4f): set-based, on the caller's connection, so the handler runs
/// the label update and this in ONE write transaction. It used to loop per
/// photo with 2+ autocommit writes each on the shared pool — on the live box
/// (largest person 1,140 photos) a rename queued behind AI writes for long
/// enough that the Android dialog looked dead.
pub async fn rename_cluster_tags(
    conn: &mut SqliteConnection,
    user_id: &str,
    cluster_id: i64,
    new_label: &str,
) -> anyhow::Result<u64> {
    let new_tag = format!("person:{new_label}");
    const CLUSTER_PHOTOS: &str =
        "SELECT photo_id FROM face_detections WHERE cluster_id = ?2 AND user_id = ?1";

    let photos: i64 = sqlx::query_scalar(&format!(
        "SELECT COUNT(DISTINCT photo_id) FROM ({CLUSTER_PHOTOS})"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .fetch_one(&mut *conn)
    .await?;

    sqlx::query(&format!(
        "DELETE FROM photo_tags \
         WHERE user_id = ?1 AND tag LIKE 'person:%' AND photo_id IN ({CLUSTER_PHOTOS})"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .execute(&mut *conn)
    .await?;

    sqlx::query(&format!(
        "INSERT OR IGNORE INTO photo_tags (photo_id, user_id, tag, created_at) \
         SELECT DISTINCT fd.photo_id, ?1, \
                CASE WHEN fc.id = ?2 THEN ?3 \
                     WHEN fc.label IS NOT NULL AND fc.label != '' THEN 'person:' || fc.label \
                     ELSE 'person:Unknown Face #' || fc.id END, \
                datetime('now') \
         FROM face_detections fd \
         JOIN face_clusters fc ON fc.id = fd.cluster_id \
         WHERE fd.user_id = ?1 AND fd.photo_id IN ({CLUSTER_PHOTOS})"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .bind(&new_tag)
    .execute(&mut *conn)
    .await?;

    Ok(photos as u64)
}

/// Re-derive every `person:*` tag on the photos of `cluster_id` from the
/// clusters that now hold detections on them. Set-based on the caller's
/// connection (R1), like [`rename_cluster_tags`] minus the forced new label.
///
/// O2: a merge or its undo moves detections between people; the photos they
/// sit on are exactly the photos of the target (merge) or of each restored
/// cluster (undo), so resyncing those clusters' photos covers every change.
pub async fn resync_cluster_face_tags(
    conn: &mut SqliteConnection,
    user_id: &str,
    cluster_id: i64,
) -> anyhow::Result<()> {
    const CLUSTER_PHOTOS: &str =
        "SELECT photo_id FROM face_detections WHERE cluster_id = ?2 AND user_id = ?1";
    sqlx::query(&format!(
        "DELETE FROM photo_tags \
         WHERE user_id = ?1 AND tag LIKE 'person:%' AND photo_id IN ({CLUSTER_PHOTOS})"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .execute(&mut *conn)
    .await?;
    sqlx::query(&format!(
        "INSERT OR IGNORE INTO photo_tags (photo_id, user_id, tag, created_at) \
         SELECT DISTINCT fd.photo_id, ?1, \
                CASE WHEN fc.label IS NOT NULL AND fc.label != '' THEN 'person:' || fc.label \
                     ELSE 'person:Unknown Face #' || fc.id END, \
                datetime('now') \
         FROM face_detections fd \
         JOIN face_clusters fc ON fc.id = fd.cluster_id \
         WHERE fd.user_id = ?1 AND fd.photo_id IN ({CLUSTER_PHOTOS})"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .execute(&mut *conn)
    .await?;
    Ok(())
}

/// Pet twin of [`resync_cluster_face_tags`]. An unnamed pet is tagged with its
/// species (`pet:dog`) — the convention `processor::run_pet_clustering` writes
/// (via [`apply_pet_tag`]) for nearly every pet tag in a library, so a merge
/// does not rewrite `pet:dog` into the rename path's `pet:Unknown dog #N`.
pub async fn resync_cluster_pet_tags(
    conn: &mut SqliteConnection,
    user_id: &str,
    cluster_id: i64,
) -> anyhow::Result<()> {
    const CLUSTER_PHOTOS: &str =
        "SELECT photo_id FROM pet_detections WHERE cluster_id = ?2 AND user_id = ?1";
    sqlx::query(&format!(
        "DELETE FROM photo_tags \
         WHERE user_id = ?1 AND tag LIKE 'pet:%' AND photo_id IN ({CLUSTER_PHOTOS})"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .execute(&mut *conn)
    .await?;
    sqlx::query(&format!(
        "INSERT OR IGNORE INTO photo_tags (photo_id, user_id, tag, created_at) \
         SELECT DISTINCT pd.photo_id, ?1, \
                CASE WHEN pc.label IS NOT NULL AND pc.label != '' THEN 'pet:' || pc.label \
                     ELSE 'pet:' || pc.species END, \
                datetime('now') \
         FROM pet_detections pd \
         JOIN pet_clusters pc ON pc.id = pd.cluster_id \
         WHERE pd.user_id = ?1 AND pd.photo_id IN ({CLUSTER_PHOTOS})"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .execute(&mut *conn)
    .await?;
    Ok(())
}

/// Recompute the `person:*` tags for a single photo from scratch.
///
/// Called after a manual face reassignment: the photo's person tags are
/// derived from *every* cluster that still has a detection in it, so the only
/// safe way to keep them correct is to wipe and re-apply. Mirrors the per-photo
/// re-tagging inner loop of [`rename_cluster_tags`].
pub async fn resync_photo_face_tags(
    pool: &SqlitePool,
    user_id: &str,
    photo_id: &str,
) -> anyhow::Result<()> {
    sqlx::query(
        "DELETE FROM photo_tags WHERE photo_id = ?1 AND user_id = ?2 AND tag LIKE 'person:%'",
    )
    .bind(photo_id)
    .bind(user_id)
    .execute(pool)
    .await?;

    let clusters: Vec<(i64, Option<String>)> = sqlx::query_as(
        "SELECT DISTINCT fc.id, fc.label FROM face_clusters fc \
         JOIN face_detections fd ON fd.cluster_id = fc.id \
         WHERE fd.photo_id = ?1 AND fd.user_id = ?2",
    )
    .bind(photo_id)
    .bind(user_id)
    .fetch_all(pool)
    .await?;

    for (cid, label) in &clusters {
        apply_face_tag(pool, user_id, photo_id, *cid, label.as_deref()).await?;
    }

    tracing::debug!(
        photo_id = %photo_id,
        clusters = clusters.len(),
        "AI tagging: resynced person tags after manual reassignment"
    );

    Ok(())
}

// ── Pet tags ─────────────────────────────────────────────────────────

/// Apply a pet cluster label as a tag to a photo.
///
/// When `cluster_id` and `label` are provided the tag becomes `pet:<label>`
/// (e.g. `pet:Bubs`).  When no label is set the tag becomes
/// `pet:Unknown <species> #<cluster_id>`.  When there is no cluster yet
/// (photo just processed, clustering not yet run) the tag uses the species
/// alone: `pet:<species>`.
pub async fn apply_pet_tag(
    pool: &SqlitePool,
    user_id: &str,
    photo_id: &str,
    cluster_id: Option<i64>,
    label_or_species: &str,
) -> anyhow::Result<()> {
    let tag_name = match cluster_id {
        Some(_) if !label_or_species.is_empty() => {
            format!("pet:{label_or_species}")
        }
        Some(cid) => format!("pet:Unknown Pet #{cid}"),
        None => format!("pet:{label_or_species}"),
    };

    sqlx::query(
        "INSERT OR IGNORE INTO photo_tags (photo_id, user_id, tag, created_at) \
         VALUES (?1, ?2, ?3, datetime('now'))",
    )
    .bind(photo_id)
    .bind(user_id)
    .bind(&tag_name)
    .execute(pool)
    .await?;

    tracing::debug!(
        photo_id = %photo_id,
        tag = %tag_name,
        "AI tagging: applied pet tag"
    );

    Ok(())
}

/// When a pet cluster is renamed, update all associated `pet:` tags on photos
/// that belong to that cluster. Set-based on the caller's connection, like
/// [`rename_cluster_tags`] (R1).
pub async fn rename_pet_cluster_tags(
    conn: &mut SqliteConnection,
    user_id: &str,
    cluster_id: i64,
    new_label: &str,
) -> anyhow::Result<u64> {
    let new_tag = format!("pet:{new_label}");
    const CLUSTER_PHOTOS: &str =
        "SELECT photo_id FROM pet_detections WHERE cluster_id = ?2 AND user_id = ?1";

    let photos: i64 = sqlx::query_scalar(&format!(
        "SELECT COUNT(DISTINCT photo_id) FROM ({CLUSTER_PHOTOS})"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .fetch_one(&mut *conn)
    .await?;

    sqlx::query(&format!(
        "DELETE FROM photo_tags \
         WHERE user_id = ?1 AND tag LIKE 'pet:%' AND photo_id IN ({CLUSTER_PHOTOS})"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .execute(&mut *conn)
    .await?;

    sqlx::query(&format!(
        "INSERT OR IGNORE INTO photo_tags (photo_id, user_id, tag, created_at) \
         SELECT DISTINCT pd.photo_id, ?1, \
                CASE WHEN pc.id = ?2 THEN ?3 \
                     WHEN pc.label IS NOT NULL AND pc.label != '' THEN 'pet:' || pc.label \
                     ELSE 'pet:Unknown ' || pc.species || ' #' || pc.id END, \
                datetime('now') \
         FROM pet_detections pd \
         JOIN pet_clusters pc ON pc.id = pd.cluster_id \
         WHERE pd.user_id = ?1 AND pd.photo_id IN ({CLUSTER_PHOTOS})"
    ))
    .bind(user_id)
    .bind(cluster_id)
    .bind(&new_tag)
    .execute(&mut *conn)
    .await?;

    Ok(photos as u64)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::str::FromStr;

    async fn memory_pool() -> SqlitePool {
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

    async fn exec(pool: &SqlitePool, sql: &str) {
        sqlx::query(sql).execute(pool).await.unwrap();
    }

    async fn tags(pool: &SqlitePool, photo: &str) -> Vec<String> {
        sqlx::query_scalar(
            "SELECT tag FROM photo_tags WHERE photo_id = ? AND user_id = 'u1' ORDER BY tag",
        )
        .bind(photo)
        .fetch_all(pool)
        .await
        .unwrap()
    }

    /// R1: same tags as the per-photo loop produced — the renamed cluster's
    /// photos get every person tag re-derived; other photos, other users and
    /// non-person tags are untouched.
    #[tokio::test]
    async fn face_rename_retags_set_based() {
        let pool = memory_pool().await;
        exec(&pool, "INSERT INTO face_clusters (id, user_id, label, photo_count, created_at, updated_at) VALUES \
            (1, 'u1', 'Rex', 2, 'x', 'x'), (2, 'u1', 'Bob', 2, 'x', 'x'), (3, 'u1', NULL, 1, 'x', 'x'), (9, 'u2', NULL, 1, 'x', 'x')").await;
        exec(&pool, "INSERT INTO face_detections (photo_id, user_id, cluster_id, bbox_x, bbox_y, bbox_w, bbox_h, confidence) VALUES \
            ('a', 'u1', 1, 0,0,0,0, 0.9), ('a', 'u1', 2, 0,0,0,0, 0.9), ('a', 'u1', 1, 0,0,0,0, 0.8), \
            ('b', 'u1', 1, 0,0,0,0, 0.9), ('b', 'u1', 3, 0,0,0,0, 0.9), \
            ('c', 'u1', 2, 0,0,0,0, 0.9), ('z', 'u2', 9, 0,0,0,0, 0.9)").await;
        exec(
            &pool,
            "INSERT INTO photo_tags (photo_id, user_id, tag, created_at) VALUES \
            ('a', 'u1', 'person:Unknown Face #1', 'x'), ('a', 'u1', 'object:dog', 'x'), \
            ('b', 'u1', 'person:stale', 'x'), ('c', 'u1', 'person:Old Bob', 'x'), \
            ('z', 'u2', 'person:Unknown Face #9', 'x')",
        )
        .await;

        let mut conn = pool.acquire().await.unwrap();
        let n = rename_cluster_tags(&mut conn, "u1", 1, "Rex")
            .await
            .unwrap();
        drop(conn);

        assert_eq!(n, 2);
        assert_eq!(
            tags(&pool, "a").await,
            ["object:dog", "person:Bob", "person:Rex"]
        );
        assert_eq!(
            tags(&pool, "b").await,
            ["person:Rex", "person:Unknown Face #3"]
        );
        assert_eq!(
            tags(&pool, "c").await,
            ["person:Old Bob"],
            "not in the renamed cluster"
        );
        let other: Vec<String> =
            sqlx::query_scalar("SELECT tag FROM photo_tags WHERE user_id = 'u2'")
                .fetch_all(&pool)
                .await
                .unwrap();
        assert_eq!(other, ["person:Unknown Face #9"]);
    }

    #[tokio::test]
    async fn pet_rename_retags_set_based() {
        let pool = memory_pool().await;
        exec(&pool, "INSERT INTO pet_clusters (id, user_id, label, species, photo_count, created_at, updated_at) VALUES \
            (1, 'u1', 'Bubs', 'dog', 2, 'x', 'x'), (2, 'u1', NULL, 'cat', 1, 'x', 'x')").await;
        exec(&pool, "INSERT INTO pet_detections (photo_id, user_id, cluster_id, species, confidence) VALUES \
            ('a', 'u1', 1, 'dog', 0.9), ('a', 'u1', 2, 'cat', 0.9), ('b', 'u1', 1, 'dog', 0.9)").await;
        exec(
            &pool,
            "INSERT INTO photo_tags (photo_id, user_id, tag, created_at) VALUES \
            ('a', 'u1', 'pet:dog', 'x'), ('a', 'u1', 'person:Bob', 'x')",
        )
        .await;

        let mut conn = pool.acquire().await.unwrap();
        let n = rename_pet_cluster_tags(&mut conn, "u1", 1, "Bubs")
            .await
            .unwrap();
        drop(conn);

        assert_eq!(n, 2);
        assert_eq!(
            tags(&pool, "a").await,
            ["person:Bob", "pet:Bubs", "pet:Unknown cat #2"]
        );
        assert_eq!(tags(&pool, "b").await, ["pet:Bubs"]);
    }
}
