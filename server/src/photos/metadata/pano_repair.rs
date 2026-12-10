//! Q6 one-time panorama repair (`pano_repair_v2`).
//!
//! Two kinds of wrong `photo_subtype` were measured on the live library
//! (TODO §2b Q6, session 31):
//!
//! * **Phone backups tagged by retired rules.** Android's on-device detector
//!   kept the pre-July aspect rules (wide ≥ 2.0 and tall ≥ 2.5 ⇒ panorama)
//!   after the server tightened them (item #7 Strict 2.5, item #29 no tall
//!   rule), and `register-encrypted` stores the phone's value verbatim. That
//!   tagged every 20:9 (4032x1816) camera photo and tall web images. The
//!   server cannot read those files (E2E ciphertext, `file_path = ''`), so
//!   they are re-judged by their dimensions with the same rule every server
//!   ingest site uses (per-user sensitivity).
//! * **Partial spheres shown as 360°.** Pixel `PANO_*.vr.jpg` panoramas say
//!   `ProjectionType=equirectangular` but cover part of the sphere;
//!   [`super::extract_xmp_subtype`] now calls those `panorama`. Server-side
//!   `equirectangular` rows re-read their XMP and move to `panorama` when it
//!   says so — never any other transition.
//!
//! Guards: never touches the manual `none` override, unknown dimensions, or a
//! row whose subtype changed since it was read (`WHERE photo_subtype = old`).
//! The updates, an undo record and the latch commit in ONE `BEGIN IMMEDIATE`
//! transaction — an error rolls everything back and the repair retries on the
//! next boot. [`PANO_REPAIR_V2_UNDO_SQL`] reverses it from the undo record.

use super::subtype::{
    apply_aspect_subtype_fallback_with, extract_xmp_subtype, pano_sensitivity_for_user,
    read_file_prefix, XMP_SCAN_PREFIX_BYTES,
};
use super::SubtypeInfo;
use std::collections::HashMap;
use std::path::Path;

/// `server_settings` latch: the repair has run (value `'true'`).
pub(crate) const PANO_REPAIR_V2_LATCH: &str = "pano_repair_v2";
/// `server_settings` key holding the undo record: a JSON array of
/// `{"id", "old", "new"}` (`new` is `null` for an un-tag).
pub(crate) const PANO_REPAIR_V2_UNDO_KEY: &str = "pano_repair_v2_undo";

/// Reverses the repair: every photo in the undo record that still carries the
/// value the repair gave it goes back to its old subtype. A photo edited since
/// (manual override, re-tag) is left alone. Run by hand on the live DB:
/// `sqlcipher … "PRAGMA key=…; <this>;"`, then `DELETE FROM server_settings
/// WHERE key = 'pano_repair_v2'` only if the repair should run again.
pub const PANO_REPAIR_V2_UNDO_SQL: &str = "UPDATE photos SET photo_subtype = ( \
       SELECT json_extract(u.value, '$.old') \
       FROM json_each((SELECT value FROM server_settings WHERE key = 'pano_repair_v2_undo')) u \
       WHERE json_extract(u.value, '$.id') = photos.id) \
     WHERE EXISTS ( \
       SELECT 1 FROM json_each((SELECT value FROM server_settings WHERE key = 'pano_repair_v2_undo')) u \
       WHERE json_extract(u.value, '$.id') = photos.id \
         AND photos.photo_subtype IS json_extract(u.value, '$.new'))";

/// One planned (and, after commit, applied) subtype change.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub(crate) struct SubtypeChange {
    pub id: String,
    pub old: String,
    pub new: Option<String>,
}

/// What a call did. `already_done` = the latch was set; nothing was read.
#[derive(Debug, Default, PartialEq, Eq)]
pub(crate) struct PanoRepairOutcome {
    pub already_done: bool,
    pub untagged: usize,
    pub retagged: usize,
    pub skipped_unreadable: usize,
}

async fn latched(pool: &sqlx::SqlitePool) -> Result<bool, sqlx::Error> {
    let v: Option<String> = sqlx::query_scalar("SELECT value FROM server_settings WHERE key = ?1")
        .bind(PANO_REPAIR_V2_LATCH)
        .fetch_optional(pool)
        .await?;
    Ok(v.as_deref() == Some("true"))
}

/// Read-only: the changes the repair would make, plus the count of server
/// rows whose file could not be read (left as they are).
pub(crate) async fn plan_pano_repair_v2(
    pool: &sqlx::SqlitePool,
    storage_root: &Path,
) -> Result<(Vec<SubtypeChange>, usize), sqlx::Error> {
    let mut changes = Vec::new();

    // (a) Phone rows: bytes unreadable here, so judge by dimensions alone.
    let phone: Vec<(String, String, i64, i64)> = sqlx::query_as(
        "SELECT id, user_id, width, height FROM photos \
         WHERE file_path = '' AND media_type = 'photo' AND photo_subtype = 'panorama' \
           AND width > 0 AND height > 0",
    )
    .fetch_all(pool)
    .await?;
    let mut sensitivity = HashMap::new();
    for (id, user_id, w, h) in phone {
        let s = match sensitivity.get(&user_id) {
            Some(s) => *s,
            None => {
                let s = pano_sensitivity_for_user(pool, &user_id).await;
                sensitivity.insert(user_id.clone(), s);
                s
            }
        };
        let mut info = SubtypeInfo::default();
        apply_aspect_subtype_fallback_with(&mut info, w, h, s);
        if info.photo_subtype.as_deref() != Some("panorama") {
            changes.push(SubtypeChange {
                id,
                old: "panorama".into(),
                new: info.photo_subtype,
            });
        }
    }

    // (b) Server rows tagged 360°: re-read the XMP; only "partial ⇒ panorama".
    let spheres: Vec<(String, String)> = sqlx::query_as(
        "SELECT id, file_path FROM photos \
         WHERE file_path != '' AND media_type = 'photo' AND photo_subtype = 'equirectangular'",
    )
    .fetch_all(pool)
    .await?;
    let mut unreadable = 0usize;
    for (id, rel) in spheres {
        let bytes = read_file_prefix(&storage_root.join(&rel), XMP_SCAN_PREFIX_BYTES).await;
        if bytes.is_empty() {
            unreadable += 1;
            tracing::warn!(photo_id = %id, path = %rel, "[pano-repair] file unreadable; 360° tag left as is");
            continue;
        }
        if extract_xmp_subtype(&bytes).photo_subtype.as_deref() == Some("panorama") {
            changes.push(SubtypeChange {
                id,
                old: "equirectangular".into(),
                new: Some("panorama".into()),
            });
        }
    }
    Ok((changes, unreadable))
}

/// Run the repair once per database (see the module docs). Errors are logged
/// and leave the latch unset so the next boot retries.
pub async fn repair_pano_subtypes_v2(pool: &sqlx::SqlitePool, storage_root: &Path) {
    match run_pano_repair_v2(pool, storage_root).await {
        Ok(o) if o.already_done => {}
        Ok(o) => tracing::info!(
            untagged = o.untagged,
            to_flat_panorama = o.retagged,
            skipped_unreadable = o.skipped_unreadable,
            undo_key = PANO_REPAIR_V2_UNDO_KEY,
            undo_sql = PANO_REPAIR_V2_UNDO_SQL,
            "[pano-repair] Q6 subtype repair committed"
        ),
        Err(e) => {
            tracing::error!(error = %e, "[pano-repair] failed; nothing changed, will retry next boot")
        }
    }
}

pub(crate) async fn run_pano_repair_v2(
    pool: &sqlx::SqlitePool,
    storage_root: &Path,
) -> Result<PanoRepairOutcome, sqlx::Error> {
    if latched(pool).await? {
        return Ok(PanoRepairOutcome {
            already_done: true,
            ..Default::default()
        });
    }
    // File reads happen before the write lock (db::begin_write contract).
    let (planned, unreadable) = plan_pano_repair_v2(pool, storage_root).await?;
    tracing::info!(
        planned = planned.len(),
        skipped_unreadable = unreadable,
        "[pano-repair] Q6 subtype repair starting"
    );

    let mut tx = crate::db::begin_write(pool).await?;
    let done: Option<String> =
        sqlx::query_scalar("SELECT value FROM server_settings WHERE key = ?1")
            .bind(PANO_REPAIR_V2_LATCH)
            .fetch_optional(&mut *tx)
            .await?;
    if done.as_deref() == Some("true") {
        return Ok(PanoRepairOutcome {
            already_done: true,
            ..Default::default()
        });
    }
    let mut applied = Vec::with_capacity(planned.len());
    for c in planned {
        let r = sqlx::query(
            "UPDATE photos SET photo_subtype = ?1 WHERE id = ?2 AND photo_subtype = ?3",
        )
        .bind(&c.new)
        .bind(&c.id)
        .bind(&c.old)
        .execute(&mut *tx)
        .await?;
        if r.rows_affected() == 1 {
            applied.push(c);
        }
    }
    let undo = serde_json::to_string(&applied).map_err(|e| sqlx::Error::Protocol(e.to_string()))?;
    for (key, value) in [
        (PANO_REPAIR_V2_UNDO_KEY, undo.as_str()),
        (PANO_REPAIR_V2_LATCH, "true"),
    ] {
        sqlx::query(
            "INSERT INTO server_settings (key, value) VALUES (?1, ?2) \
             ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        )
        .bind(key)
        .bind(value)
        .execute(&mut *tx)
        .await?;
    }
    tx.commit().await?;

    let untagged = applied.iter().filter(|c| c.new.is_none()).count();
    Ok(PanoRepairOutcome {
        already_done: false,
        untagged,
        retagged: applied.len() - untagged,
        skipped_unreadable: unreadable,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions};
    use sqlx::SqlitePool;
    use std::path::PathBuf;
    use std::str::FromStr;

    async fn pool(tag: &str) -> (SqlitePool, PathBuf) {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("sp_panorepair_{tag}_{nanos}"));
        std::fs::create_dir_all(&dir).unwrap();
        let opts = SqliteConnectOptions::from_str(dir.join("t.db").to_str().unwrap())
            .unwrap()
            .create_if_missing(true)
            .journal_mode(sqlx::sqlite::SqliteJournalMode::Wal)
            .busy_timeout(std::time::Duration::from_secs(10))
            .foreign_keys(false);
        let pool = SqlitePoolOptions::new()
            .max_connections(4)
            .connect_with(opts)
            .await
            .unwrap();
        sqlx::migrate!("./migrations").run(&pool).await.unwrap();
        (pool, dir)
    }

    async fn close(pool: SqlitePool, dir: PathBuf) {
        pool.close().await;
        if let Err(e) = std::fs::remove_dir_all(&dir) {
            eprintln!("test cleanup: could not remove {dir:?}: {e}");
        }
    }

    async fn insert(
        pool: &SqlitePool,
        id: &str,
        file_path: &str,
        w: i64,
        h: i64,
        st: Option<&str>,
    ) {
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, file_path, mime_type, media_type, \
             size_bytes, width, height, created_at, photo_subtype) \
             VALUES (?1, 'u1', ?1, ?2, 'image/jpeg', 'photo', 1, ?3, ?4, '2026-12-09T00:00:00.000Z', ?5)",
        )
        .bind(id)
        .bind(file_path)
        .bind(w)
        .bind(h)
        .bind(st)
        .execute(pool)
        .await
        .unwrap();
    }

    async fn subtype(pool: &SqlitePool, id: &str) -> Option<String> {
        sqlx::query_scalar("SELECT photo_subtype FROM photos WHERE id = ?1")
            .bind(id)
            .fetch_one(pool)
            .await
            .unwrap()
    }

    fn write_xmp_jpeg(dir: &Path, name: &str, xmp: &str) {
        let mut out = vec![0xFF, 0xD8];
        out.extend_from_slice(xmp.as_bytes());
        out.extend_from_slice(&[0xFF, 0xD9]);
        std::fs::write(dir.join(name), out).unwrap();
    }

    const PARTIAL: &str = r#"<x:xmpmeta GPano:ProjectionType="equirectangular" GPano:CroppedAreaImageWidthPixels="2202" GPano:FullPanoWidthPixels="9448" />"#;
    const FULL: &str = r#"<x:xmpmeta GPano:ProjectionType="equirectangular" GPano:CroppedAreaImageWidthPixels="8192" GPano:FullPanoWidthPixels="8192" />"#;

    /// The live library's cases: wrong phone tags go, everything else stays.
    #[tokio::test]
    async fn repair_fixes_measured_mistags_and_keeps_the_rest() {
        let (pool, dir) = pool("main").await;
        // Wrong phone tags (Q6 measurement).
        insert(&pool, "phone_20by9", "", 4032, 1816, Some("panorama")).await;
        insert(&pool, "phone_tall", "", 762, 2048, Some("panorama")).await;
        // Must survive.
        insert(&pool, "phone_real_pano", "", 12096, 3216, Some("panorama")).await;
        insert(&pool, "phone_unknown_dims", "", 0, 0, Some("panorama")).await;
        insert(&pool, "phone_manual_none", "", 4032, 1816, Some("none")).await;
        insert(&pool, "phone_motion", "", 4032, 1816, Some("motion")).await;
        insert(
            &pool,
            "server_pano_narrow",
            "a.jpg",
            4032,
            1816,
            Some("panorama"),
        )
        .await;
        // Server spheres: partial ⇒ flat; full stays; missing file stays.
        write_xmp_jpeg(&dir, "partial.jpg", PARTIAL);
        write_xmp_jpeg(&dir, "full.jpg", FULL);
        insert(
            &pool,
            "sphere_partial",
            "partial.jpg",
            2202,
            1015,
            Some("equirectangular"),
        )
        .await;
        insert(
            &pool,
            "sphere_full",
            "full.jpg",
            8192,
            4096,
            Some("equirectangular"),
        )
        .await;
        insert(
            &pool,
            "sphere_missing",
            "gone.jpg",
            8192,
            4096,
            Some("equirectangular"),
        )
        .await;

        let o = run_pano_repair_v2(&pool, &dir).await.unwrap();
        assert_eq!(
            o,
            PanoRepairOutcome {
                already_done: false,
                untagged: 2,
                retagged: 1,
                skipped_unreadable: 1
            }
        );
        assert_eq!(subtype(&pool, "phone_20by9").await, None);
        assert_eq!(subtype(&pool, "phone_tall").await, None);
        assert_eq!(
            subtype(&pool, "sphere_partial").await.as_deref(),
            Some("panorama")
        );
        for (id, want) in [
            ("phone_real_pano", "panorama"),
            ("phone_unknown_dims", "panorama"),
            ("phone_manual_none", "none"),
            ("phone_motion", "motion"),
            ("server_pano_narrow", "panorama"),
            ("sphere_full", "equirectangular"),
            ("sphere_missing", "equirectangular"),
        ] {
            assert_eq!(
                subtype(&pool, id).await.as_deref(),
                Some(want),
                "{id} must be untouched"
            );
        }
        close(pool, dir).await;
    }

    /// Latched: a second run reads nothing and changes nothing, even if a
    /// matching row appears later (a user's own re-tag is never reverted).
    #[tokio::test]
    async fn second_run_is_a_no_op() {
        let (pool, dir) = pool("latch").await;
        insert(&pool, "a", "", 4032, 1816, Some("panorama")).await;
        assert_eq!(run_pano_repair_v2(&pool, &dir).await.unwrap().untagged, 1);
        insert(&pool, "b", "", 4032, 1816, Some("panorama")).await;
        let o = run_pano_repair_v2(&pool, &dir).await.unwrap();
        assert!(o.already_done);
        assert_eq!(subtype(&pool, "b").await.as_deref(), Some("panorama"));
        close(pool, dir).await;
    }

    /// The documented undo restores every changed row — except one the user
    /// re-tagged after the repair, which keeps the user's value.
    #[tokio::test]
    async fn undo_sql_restores_the_repair() {
        let (pool, dir) = pool("undo").await;
        insert(&pool, "p1", "", 4032, 1816, Some("panorama")).await;
        insert(&pool, "p2", "", 762, 2048, Some("panorama")).await;
        insert(&pool, "edited", "", 4032, 1816, Some("panorama")).await;
        write_xmp_jpeg(&dir, "partial.jpg", PARTIAL);
        insert(
            &pool,
            "s1",
            "partial.jpg",
            2202,
            1015,
            Some("equirectangular"),
        )
        .await;
        run_pano_repair_v2(&pool, &dir).await.unwrap();
        sqlx::query("UPDATE photos SET photo_subtype = 'none' WHERE id = 'edited'")
            .execute(&pool)
            .await
            .unwrap();

        let r = sqlx::query(PANO_REPAIR_V2_UNDO_SQL)
            .execute(&pool)
            .await
            .unwrap();
        assert_eq!(r.rows_affected(), 3);
        assert_eq!(subtype(&pool, "p1").await.as_deref(), Some("panorama"));
        assert_eq!(subtype(&pool, "p2").await.as_deref(), Some("panorama"));
        assert_eq!(
            subtype(&pool, "s1").await.as_deref(),
            Some("equirectangular")
        );
        assert_eq!(subtype(&pool, "edited").await.as_deref(), Some("none"));
        close(pool, dir).await;
    }

    /// A user who turned AI off keeps the Loose rule (≥ 2.0 wide) the server
    /// ingests with — but tall images are untagged under either rule.
    #[tokio::test]
    async fn loose_user_keeps_2to1_but_not_tall() {
        let (pool, dir) = pool("loose").await;
        sqlx::query("INSERT INTO user_settings (user_id, key, value, updated_at) VALUES ('u1', 'ai_enabled', 'false', '2026-12-09T00:00:00Z')")
            .execute(&pool)
            .await
            .unwrap();
        insert(&pool, "wide", "", 4032, 1816, Some("panorama")).await;
        insert(&pool, "tall", "", 762, 2048, Some("panorama")).await;
        let o = run_pano_repair_v2(&pool, &dir).await.unwrap();
        assert_eq!(o.untagged, 1);
        assert_eq!(subtype(&pool, "wide").await.as_deref(), Some("panorama"));
        assert_eq!(subtype(&pool, "tall").await, None);
        close(pool, dir).await;
    }
}
