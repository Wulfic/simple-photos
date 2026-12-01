//! HTTP handlers for geolocation & timeline endpoints.

use axum::extract::{Path, State};
use axum::http::StatusCode;
use axum::Json;
use serde::{Deserialize, Serialize};
use sqlx::SqlitePool;

use crate::auth::middleware::AuthUser;
use crate::error::AppError;
use crate::gallery::eligibility::ELIGIBLE_PREDICATE;
use crate::state::AppState;

// ── Response types ───────────────────────────────────────────────────

#[derive(Serialize)]
pub struct GeoStatusResponse {
    pub enabled: bool,
    pub scrub_on_upload: bool,
    /// Opt-in: resolve street-level addresses via an external geocoder.
    /// Off by default — when on, this user's coordinates are sent to a third
    /// party (Nominatim/Photon).  See `geo::precise`.
    pub precise_enabled: bool,
    pub photos_with_location: i64,
    pub photos_without_location: i64,
    pub unique_countries: i64,
    pub unique_cities: i64,
}

#[derive(Serialize)]
pub struct LocationEntry {
    pub city: String,
    pub state: Option<String>,
    pub country: String,
    pub country_code: String,
    pub photo_count: i64,
}

#[derive(Serialize)]
pub struct CountryEntry {
    pub country: String,
    pub country_code: String,
    pub photo_count: i64,
}

#[derive(Serialize)]
pub struct TimelineYearEntry {
    pub year: i64,
    pub photo_count: i64,
}

#[derive(Serialize)]
pub struct TimelineMonthEntry {
    pub year: i64,
    pub month: i64,
    pub photo_count: i64,
}

#[derive(Serialize)]
pub struct PhotoSummary {
    pub id: String,
    pub filename: String,
    pub thumb_path: Option<String>,
    pub taken_at: Option<String>,
    pub latitude: Option<f64>,
    pub longitude: Option<f64>,
}

#[derive(Deserialize)]
pub struct GeoSettingsRequest {
    pub enabled: Option<bool>,
    pub scrub_on_upload: Option<bool>,
    pub precise_enabled: Option<bool>,
}

#[derive(Deserialize)]
pub struct ScrubConfirmRequest {
    pub confirm: bool,
}

// ── Settings ─────────────────────────────────────────────────────────

/// GET /api/settings/geo — current geo settings for this user.
pub async fn get_geo_settings(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<GeoStatusResponse>, AppError> {
    let enabled = get_user_setting(&state.pool, &auth.user_id, "geo_enabled")
        .await
        .map(|v| v == "true")
        .unwrap_or(state.config.geo.enabled);

    let scrub = get_user_setting(&state.pool, &auth.user_id, "geo_scrub_on_upload")
        .await
        .map(|v| v == "true")
        .unwrap_or(false);

    // Precise (street-level) geocoding is strictly opt-in and never inherits a
    // config default — coordinates must not leave the server without an
    // explicit per-user 'true'.
    let precise_enabled = get_user_setting(&state.pool, &auth.user_id, "geo_precise_enabled")
        .await
        .map(|v| v == "true")
        .unwrap_or(false);

    let with_loc: (i64,) =
        sqlx::query_as(&format!("SELECT COUNT(*) FROM photos p WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND latitude IS NOT NULL"))
            .bind(&auth.user_id)
            .fetch_one(&state.pool)
            .await?;

    let without_loc: (i64,) =
        sqlx::query_as(&format!("SELECT COUNT(*) FROM photos p WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND latitude IS NULL"))
            .bind(&auth.user_id)
            .fetch_one(&state.pool)
            .await?;

    let countries: (i64,) = sqlx::query_as(&format!(
        "SELECT COUNT(DISTINCT geo_country) FROM photos p WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND geo_country IS NOT NULL"
    ))
    .bind(&auth.user_id)
    .fetch_one(&state.pool)
    .await?;

    // `geo_city = ''` is the "attempted but unresolved" sentinel written by
    // the backfill — it must never count as (or render as) a real place.
    let cities: (i64,) = sqlx::query_as(&format!(
        "SELECT COUNT(DISTINCT geo_city || ',' || geo_country_code) FROM photos p \
         WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND geo_city IS NOT NULL AND geo_city != ''",
    ))
    .bind(&auth.user_id)
    .fetch_one(&state.pool)
    .await?;

    Ok(Json(GeoStatusResponse {
        enabled,
        scrub_on_upload: scrub,
        precise_enabled,
        photos_with_location: with_loc.0,
        photos_without_location: without_loc.0,
        unique_countries: countries.0,
        unique_cities: cities.0,
    }))
}

/// POST /api/settings/geo — update geo settings for this user.
pub async fn update_geo_settings(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<GeoSettingsRequest>,
) -> Result<StatusCode, AppError> {
    if let Some(enabled) = body.enabled {
        upsert_user_setting(
            &state.pool,
            &auth.user_id,
            "geo_enabled",
            if enabled { "true" } else { "false" },
        )
        .await?;
    }
    if let Some(scrub) = body.scrub_on_upload {
        upsert_user_setting(
            &state.pool,
            &auth.user_id,
            "geo_scrub_on_upload",
            if scrub { "true" } else { "false" },
        )
        .await?;
    }
    if let Some(precise) = body.precise_enabled {
        upsert_user_setting(
            &state.pool,
            &auth.user_id,
            "geo_precise_enabled",
            if precise { "true" } else { "false" },
        )
        .await?;
    }

    // If the user just turned geolocation (or precise street addresses) ON,
    // kick the background processor so resolution starts within moments instead
    // of waiting up to `geo.poll_interval_secs` (5 min) for the next poll tick.
    // The wait was the root cause of "I enabled geo and nothing happened".
    if body.enabled == Some(true) || body.precise_enabled == Some(true) {
        tracing::debug!(user_id = %auth.user_id, "geo settings enabled — waking geo processor");
        state.geo_trigger.notify_one();
    }

    Ok(StatusCode::OK)
}

// ── Location endpoints ──────────────────────────────────────────────

/// GET /api/geo/locations — all unique locations with photo counts.
pub async fn list_locations(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<LocationEntry>>, AppError> {
    let rows: Vec<(String, Option<String>, String, String, i64)> = sqlx::query_as(&format!(
        "SELECT geo_city, geo_state, geo_country, geo_country_code, COUNT(*) as cnt \
         FROM photos p WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND geo_city IS NOT NULL AND geo_city != '' \
         GROUP BY geo_city, geo_state, geo_country, geo_country_code \
         ORDER BY cnt DESC",
    ))
    .bind(&auth.user_id)
    .fetch_all(&state.pool)
    .await?;

    let entries = rows
        .into_iter()
        .map(|(city, state, country, code, count)| LocationEntry {
            city,
            state,
            country,
            country_code: code,
            photo_count: count,
        })
        .collect();

    Ok(Json(entries))
}

/// GET /api/geo/locations/:country/:city — photos from a specific location.
pub async fn list_location_photos(
    State(state): State<AppState>,
    auth: AuthUser,
    Path((country, city)): Path<(String, String)>,
) -> Result<Json<Vec<PhotoSummary>>, AppError> {
    let rows: Vec<(
        String,
        String,
        Option<String>,
        Option<String>,
        Option<f64>,
        Option<f64>,
    )> = sqlx::query_as(&format!(
        "SELECT id, filename, thumb_path, taken_at, latitude, longitude \
         FROM photos p WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND geo_country_code = ?2 AND geo_city = ?3 \
         ORDER BY taken_at DESC",
    ))
    .bind(&auth.user_id)
    .bind(&country)
    .bind(&city)
    .fetch_all(&state.pool)
    .await?;

    let photos = rows
        .into_iter()
        .map(|(id, filename, thumb, taken, lat, lon)| PhotoSummary {
            id,
            filename,
            thumb_path: thumb,
            taken_at: taken,
            latitude: lat,
            longitude: lon,
        })
        .collect();

    Ok(Json(photos))
}

/// GET /api/geo/countries — countries with photo counts.
pub async fn list_countries(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<CountryEntry>>, AppError> {
    let rows: Vec<(String, String, i64)> = sqlx::query_as(&format!(
        "SELECT geo_country, geo_country_code, COUNT(*) as cnt \
         FROM photos p WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND geo_country IS NOT NULL \
         GROUP BY geo_country, geo_country_code \
         ORDER BY cnt DESC",
    ))
    .bind(&auth.user_id)
    .fetch_all(&state.pool)
    .await?;

    let entries = rows
        .into_iter()
        .map(|(country, code, count)| CountryEntry {
            country,
            country_code: code,
            photo_count: count,
        })
        .collect();

    Ok(Json(entries))
}

/// GET /api/geo/map — photos with coordinates for map display.
pub async fn list_map_photos(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<PhotoSummary>>, AppError> {
    let rows: Vec<(
        String,
        String,
        Option<String>,
        Option<String>,
        Option<f64>,
        Option<f64>,
    )> = sqlx::query_as(&format!(
        "SELECT id, filename, thumb_path, taken_at, latitude, longitude \
         FROM photos p WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND latitude IS NOT NULL AND longitude IS NOT NULL \
         ORDER BY taken_at DESC",
    ))
    .bind(&auth.user_id)
    .fetch_all(&state.pool)
    .await?;

    let photos = rows
        .into_iter()
        .map(|(id, filename, thumb, taken, lat, lon)| PhotoSummary {
            id,
            filename,
            thumb_path: thumb,
            taken_at: taken,
            latitude: lat,
            longitude: lon,
        })
        .collect();

    Ok(Json(photos))
}

// ── Timeline endpoints ──────────────────────────────────────────────

/// GET /api/geo/timeline — photos grouped by year.
pub async fn list_timeline(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<TimelineYearEntry>>, AppError> {
    let rows: Vec<(i64, i64)> = sqlx::query_as(&format!(
        "SELECT photo_year, COUNT(*) FROM photos p \
         WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND photo_year IS NOT NULL \
         GROUP BY photo_year ORDER BY photo_year DESC",
    ))
    .bind(&auth.user_id)
    .fetch_all(&state.pool)
    .await?;

    let entries = rows
        .into_iter()
        .map(|(year, count)| TimelineYearEntry {
            year,
            photo_count: count,
        })
        .collect();

    Ok(Json(entries))
}

/// GET /api/geo/timeline/:year — months within a year with photo counts.
pub async fn list_timeline_year(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(year): Path<i64>,
) -> Result<Json<Vec<TimelineMonthEntry>>, AppError> {
    let rows: Vec<(i64, i64, i64)> = sqlx::query_as(&format!(
        "SELECT photo_year, photo_month, COUNT(*) FROM photos p \
         WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND photo_year = ?2 AND photo_month IS NOT NULL \
         GROUP BY photo_year, photo_month ORDER BY photo_month",
    ))
    .bind(&auth.user_id)
    .bind(year)
    .fetch_all(&state.pool)
    .await?;

    let entries = rows
        .into_iter()
        .map(|(y, m, count)| TimelineMonthEntry {
            year: y,
            month: m,
            photo_count: count,
        })
        .collect();

    Ok(Json(entries))
}

/// GET /api/geo/timeline/:year/:month — photos from a specific month.
pub async fn list_timeline_month_photos(
    State(state): State<AppState>,
    auth: AuthUser,
    Path((year, month)): Path<(i64, i64)>,
) -> Result<Json<Vec<PhotoSummary>>, AppError> {
    let rows: Vec<(
        String,
        String,
        Option<String>,
        Option<String>,
        Option<f64>,
        Option<f64>,
    )> = sqlx::query_as(&format!(
        "SELECT id, filename, thumb_path, taken_at, latitude, longitude \
         FROM photos p WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND photo_year = ?2 AND photo_month = ?3 \
         ORDER BY taken_at DESC",
    ))
    .bind(&auth.user_id)
    .bind(year)
    .bind(month)
    .fetch_all(&state.pool)
    .await?;

    let photos = rows
        .into_iter()
        .map(|(id, filename, thumb, taken, lat, lon)| PhotoSummary {
            id,
            filename,
            thumb_path: thumb,
            taken_at: taken,
            latitude: lat,
            longitude: lon,
        })
        .collect();

    Ok(Json(photos))
}

// ── Memories (auto-generated photo clusters by location + date) ──────

/// A Memory represents a group of photos taken at a specific location
/// during a contiguous period (same day or within a few days).
#[derive(Serialize)]
pub struct Memory {
    pub id: String,
    pub name: String,
    pub city: String,
    pub country: String,
    pub date_label: String,
    pub photo_count: i64,
    pub first_photo_id: Option<String>,
    pub first_thumb_path: Option<String>,
}

/// Memories: the newest 100 (city, country, day) groups with at least 3 photos,
/// each with a cover thumbnail and the day's most common street address.
///
/// D1 (TODO §4f): the cover and address used to be correlated subqueries over
/// `photos` matching `DATE(p2.taken_at) = DATE(photos.taken_at)` — a function on
/// the column, so no index applies and every group rescanned the city's photos.
/// 3.0 s live; this form (the user's geo rows materialized once, groups picked
/// first, the two lookups over only those rows) is 0.15 s with identical
/// groups, counts, first ids and addresses. The cover is now deterministic (the
/// lowest photo id with a thumbnail) — before it was whichever row SQLite met
/// first.
fn memories_sql() -> String {
    format!(
        "WITH base AS MATERIALIZED ( \
        SELECT id, geo_city, geo_country, geo_country_code, DATE(taken_at) AS d, \
               thumb_path, geo_address \
        FROM photos p \
        WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND geo_city IS NOT NULL AND geo_city != '' \
          AND taken_at IS NOT NULL), \
     g AS MATERIALIZED ( \
        SELECT geo_city, geo_country, geo_country_code, d, COUNT(*) AS cnt, MIN(id) AS first_id \
        FROM base \
        GROUP BY geo_city, geo_country, d \
        HAVING cnt >= 3 \
        ORDER BY d DESC \
        LIMIT 100) \
     SELECT g.geo_city, g.geo_country, g.geo_country_code, g.d, g.cnt, g.first_id, \
            (SELECT b.thumb_path FROM base b \
             WHERE b.geo_city = g.geo_city AND b.d = g.d AND b.thumb_path IS NOT NULL \
             ORDER BY b.id LIMIT 1) AS thumb, \
            (SELECT b.geo_address FROM base b \
             WHERE b.geo_city = g.geo_city AND b.d = g.d \
               AND b.geo_address IS NOT NULL AND b.geo_address != '' \
             GROUP BY b.geo_address ORDER BY COUNT(*) DESC LIMIT 1) AS rep_address \
     FROM g \
     ORDER BY g.d DESC"
    )
}

/// GET /api/geo/memories — auto-generated smart albums from location + date clusters.
///
/// Groups photos that share the same city and were taken on the same date.
/// Returns them sorted by most recent first with descriptive names.
pub async fn list_memories(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<Memory>>, AppError> {
    // Group photos by city + date, returning the count, first photo ID, and thumb path
    let rows: Vec<(
        String,
        String,
        String,
        String,
        i64,
        Option<String>,
        Option<String>,
        Option<String>,
    )> = sqlx::query_as(&memories_sql())
        .bind(&auth.user_id)
        .fetch_all(&state.read_pool)
        .await?;

    let memories = rows
        .into_iter()
        .map(
            |(city, country, _code, date_str, count, first_id, thumb, rep_address)| {
                // Format a human-readable date label
                let date_label = format_memory_date(&date_str);
                // Prefer the dominant street address for the day (e.g. "86 Nelson
                // Blvd on Mar 12, 2026") when precise geocoding has resolved one;
                // otherwise fall back to the city name.
                let place = rep_address
                    .as_deref()
                    .filter(|s| !s.is_empty())
                    .unwrap_or(&city);
                let name = format!("{place} on {date_label}");
                let id = format!("{}_{}", city.to_lowercase().replace(' ', "-"), date_str);

                Memory {
                    id,
                    name,
                    city,
                    country,
                    date_label,
                    photo_count: count,
                    first_photo_id: first_id,
                    first_thumb_path: thumb,
                }
            },
        )
        .collect();

    Ok(Json(memories))
}

/// GET /api/geo/memories/:id/photos — photos in a specific memory cluster.
pub async fn list_memory_photos(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(memory_id): Path<String>,
) -> Result<Json<Vec<PhotoSummary>>, AppError> {
    // Parse memory_id back into city + date components
    // Format: "city-name_YYYY-MM-DD"
    let parts: Vec<&str> = memory_id.rsplitn(2, '_').collect();
    if parts.len() != 2 {
        return Err(AppError::BadRequest("Invalid memory ID format".into()));
    }
    let date_str = parts[0];
    let city_slug = parts[1];

    // Look up the actual city name by matching the slug
    let city_row: Option<(String,)> = sqlx::query_as(&format!(
        "SELECT DISTINCT geo_city FROM photos p \
         WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND geo_city IS NOT NULL AND \
               LOWER(REPLACE(geo_city, ' ', '-')) = ?2 \
         LIMIT 1",
    ))
    .bind(&auth.user_id)
    .bind(city_slug)
    .fetch_optional(&state.pool)
    .await?;

    let city = city_row.map(|(c,)| c).ok_or_else(|| AppError::NotFound)?;

    let rows: Vec<(
        String,
        String,
        Option<String>,
        Option<String>,
        Option<f64>,
        Option<f64>,
    )> = sqlx::query_as(&format!(
        "SELECT id, filename, thumb_path, taken_at, latitude, longitude \
         FROM photos p WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND geo_city = ?2 AND DATE(taken_at) = ?3 \
         ORDER BY taken_at ASC",
    ))
    .bind(&auth.user_id)
    .bind(&city)
    .bind(date_str)
    .fetch_all(&state.pool)
    .await?;

    if rows.is_empty() {
        return Err(AppError::NotFound);
    }

    let photos = rows
        .into_iter()
        .map(|(id, filename, thumb, taken, lat, lon)| PhotoSummary {
            id,
            filename,
            thumb_path: thumb,
            taken_at: taken,
            latitude: lat,
            longitude: lon,
        })
        .collect();

    Ok(Json(photos))
}

/// Format a date string (YYYY-MM-DD) into a readable label like "Jun 6, 2025".
fn format_memory_date(date_str: &str) -> String {
    let parts: Vec<&str> = date_str.split('-').collect();
    if parts.len() != 3 {
        return date_str.to_string();
    }
    let month = match parts[1] {
        "01" => "Jan",
        "02" => "Feb",
        "03" => "Mar",
        "04" => "Apr",
        "05" => "May",
        "06" => "Jun",
        "07" => "Jul",
        "08" => "Aug",
        "09" => "Sep",
        "10" => "Oct",
        "11" => "Nov",
        "12" => "Dec",
        _ => parts[1],
    };
    let day = parts[2].trim_start_matches('0');
    format!("{} {}, {}", month, day, parts[0])
}

// ── Trips (multi-day smart location albums) ─────────────────────────────

#[derive(Serialize)]
pub struct Trip {
    pub id: String,
    pub name: String,
    pub city: String,
    pub state: Option<String>,
    pub country: String,
    pub country_code: String,
    pub start_date: String,
    pub end_date: String,
    pub date_label: String,
    pub photo_count: i64,
    pub day_count: i64,
    pub first_photo_id: Option<String>,
    pub first_thumb_path: Option<String>,
}

/// GET /api/geo/trips — multi-day smart location albums.
///
/// A trip is a run of photos taken in the same city where consecutive
/// photos are at most `MAX_GAP_DAYS` (default 3) days apart.  Trips with
/// fewer than `MIN_PHOTOS` (default 5) photos are filtered out unless
/// they span at least `MIN_DAYS` (default 1) day; very short bursts of
/// many photos (e.g. a single-day Yellowstone visit) qualify regardless.
///
/// Auth: required (caller's photos only).
pub async fn list_trips(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<Vec<Trip>>, AppError> {
    const MAX_GAP_DAYS: i64 = 3;
    const MIN_PHOTOS: i64 = 5;

    // Pull every photo with city + date, grouped by city/state/country
    // and ordered by date so we can run a one-pass clustering pass.
    #[derive(sqlx::FromRow)]
    struct Row {
        id: String,
        thumb_path: Option<String>,
        taken_date: String,
        city: String,
        state: Option<String>,
        country: String,
        country_code: String,
    }

    let rows: Vec<Row> = sqlx::query_as(&format!(
        "SELECT id, thumb_path, DATE(taken_at) AS taken_date, geo_city AS city, \
                geo_state AS state, geo_country AS country, geo_country_code AS country_code \
         FROM photos p \
         WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} \
           AND geo_city IS NOT NULL AND geo_city != '' \
           AND taken_at IS NOT NULL \
         ORDER BY geo_country_code, geo_city, taken_at ASC",
    ))
    .bind(&auth.user_id)
    .fetch_all(&state.read_pool)
    .await?;

    fn parse_date(s: &str) -> Option<chrono::NaiveDate> {
        chrono::NaiveDate::parse_from_str(&s[..10.min(s.len())], "%Y-%m-%d").ok()
    }

    struct Cluster {
        city: String,
        state: Option<String>,
        country: String,
        country_code: String,
        start: chrono::NaiveDate,
        end: chrono::NaiveDate,
        photo_ids: Vec<String>,
        cover_thumb: Option<String>,
    }

    // Exclude the user's home city so everyday local photos don't form "trips"
    // (issue #6). Manual override wins, else the most-photographed city.
    let home = resolve_home(&state.read_pool, &auth.user_id).await;

    let mut clusters: Vec<Cluster> = Vec::new();

    for row in rows {
        if let Some(ref h) = home {
            let same_city = h.city.eq_ignore_ascii_case(&row.city);
            let same_country =
                h.country_code.is_empty() || h.country_code.eq_ignore_ascii_case(&row.country_code);
            if same_city && same_country {
                continue;
            }
        }
        let date = match parse_date(&row.taken_date) {
            Some(d) => d,
            None => continue,
        };
        let last_matches = clusters
            .last()
            .map(|c| {
                c.country_code == row.country_code
                    && c.city == row.city
                    && (date - c.end).num_days() <= MAX_GAP_DAYS
                    && (date - c.end).num_days() >= 0
            })
            .unwrap_or(false);

        if last_matches {
            let last = clusters.last_mut().unwrap();
            last.end = date;
            last.photo_ids.push(row.id);
            if last.cover_thumb.is_none() {
                last.cover_thumb = row.thumb_path;
            }
        } else {
            clusters.push(Cluster {
                city: row.city,
                state: row.state,
                country: row.country,
                country_code: row.country_code,
                start: date,
                end: date,
                photo_ids: vec![row.id],
                cover_thumb: row.thumb_path,
            });
        }
    }

    let mut trips: Vec<Trip> = clusters
        .into_iter()
        .filter(|c| c.photo_ids.len() as i64 >= MIN_PHOTOS)
        .map(|c| {
            let day_count = (c.end - c.start).num_days() + 1;
            let date_label = if c.start == c.end {
                format_memory_date(&c.start.format("%Y-%m-%d").to_string())
            } else {
                format!(
                    "{} \u{2013} {}",
                    format_memory_date(&c.start.format("%Y-%m-%d").to_string()),
                    format_memory_date(&c.end.format("%Y-%m-%d").to_string())
                )
            };
            let name = format!("{} · {}", c.city, date_label);
            // Trip ID: city-slug + start..end so the same place visited
            // twice produces two distinct trips.
            let id = format!(
                "{}_{}_{}_{}",
                c.country_code.to_lowercase(),
                c.city.to_lowercase().replace(' ', "-"),
                c.start.format("%Y-%m-%d"),
                c.end.format("%Y-%m-%d")
            );
            let first_photo_id = c.photo_ids.first().cloned();
            let photo_count = c.photo_ids.len() as i64;
            Trip {
                id,
                name,
                city: c.city,
                state: c.state,
                country: c.country,
                country_code: c.country_code,
                start_date: c.start.format("%Y-%m-%d").to_string(),
                end_date: c.end.format("%Y-%m-%d").to_string(),
                date_label,
                photo_count,
                day_count,
                first_photo_id,
                first_thumb_path: c.cover_thumb,
            }
        })
        .collect();

    // Most recent trip first.
    trips.sort_by(|a, b| b.start_date.cmp(&a.start_date));

    Ok(Json(trips))
}

/// GET /api/geo/trips/:id/photos — photos belonging to a specific trip.
///
/// `id` format: `<country_code>_<city-slug>_<YYYY-MM-DD>_<YYYY-MM-DD>`.
pub async fn list_trip_photos(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(trip_id): Path<String>,
) -> Result<Json<Vec<PhotoSummary>>, AppError> {
    // Trip ID format: <cc>_<city-slug>_<start>_<end>
    // The trailing two segments are always the dates.
    let parts: Vec<&str> = trip_id.rsplitn(3, '_').collect();
    if parts.len() != 3 {
        return Err(AppError::BadRequest("Invalid trip ID format".into()));
    }
    let end_date = parts[0];
    let start_date = parts[1];
    let head = parts[2];
    let head_parts: Vec<&str> = head.splitn(2, '_').collect();
    if head_parts.len() != 2 {
        return Err(AppError::BadRequest("Invalid trip ID format".into()));
    }
    let country_code = head_parts[0].to_uppercase();
    let city_slug = head_parts[1];

    // Resolve city slug back to canonical name.
    let city_row: Option<(String,)> = sqlx::query_as(&format!(
        "SELECT DISTINCT geo_city FROM photos p \
         WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} \
           AND geo_country_code = ?2 \
           AND geo_city IS NOT NULL \
           AND LOWER(REPLACE(geo_city, ' ', '-')) = ?3 \
         LIMIT 1",
    ))
    .bind(&auth.user_id)
    .bind(&country_code)
    .bind(city_slug)
    .fetch_optional(&state.pool)
    .await?;

    let city = city_row.map(|(c,)| c).ok_or(AppError::NotFound)?;

    let rows: Vec<(
        String,
        String,
        Option<String>,
        Option<String>,
        Option<f64>,
        Option<f64>,
    )> = sqlx::query_as(&format!(
        "SELECT id, filename, thumb_path, taken_at, latitude, longitude \
             FROM photos p \
             WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} \
               AND geo_city = ?2 \
               AND geo_country_code = ?3 \
               AND DATE(taken_at) BETWEEN ?4 AND ?5 \
             ORDER BY taken_at ASC",
    ))
    .bind(&auth.user_id)
    .bind(&city)
    .bind(&country_code)
    .bind(start_date)
    .bind(end_date)
    .fetch_all(&state.pool)
    .await?;

    if rows.is_empty() {
        return Err(AppError::NotFound);
    }

    let photos = rows
        .into_iter()
        .map(|(id, filename, thumb, taken, lat, lon)| PhotoSummary {
            id,
            filename,
            thumb_path: thumb,
            taken_at: taken,
            latitude: lat,
            longitude: lon,
        })
        .collect();

    Ok(Json(photos))
}

// ── Scrub ────────────────────────────────────────────────────────────

/// POST /api/geo/scrub — scrub all geolocation data for this user.
pub async fn scrub_geo_data(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(body): Json<ScrubConfirmRequest>,
) -> Result<Json<serde_json::Value>, AppError> {
    if !body.confirm {
        return Err(AppError::BadRequest(
            "Must confirm scrub with {\"confirm\": true}".into(),
        ));
    }

    let count = super::scrub::scrub_geolocation_for_user(&state.pool, &auth.user_id)
        .await
        .map_err(|e| AppError::Internal(format!("Scrub failed: {e}")))?;

    Ok(Json(serde_json::json!({
        "scrubbed_photos": count,
    })))
}

// ── Home location ────────────────────────────────────────────────────
//
// "Home" is modelled as a city (the offline geocoder is reverse-only, so we
// can't forward-geocode an arbitrary street address). It is either an explicit
// manual override or inferred as the most-photographed city. Trip detection
// excludes the home city so everyday local photos don't form "trips" (issue #6).

const HOME_CITY_KEY: &str = "geo_home_city";
const HOME_STATE_KEY: &str = "geo_home_state";
const HOME_COUNTRY_KEY: &str = "geo_home_country_code";

#[derive(Clone, Serialize)]
pub struct HomeCity {
    pub city: String,
    pub state: Option<String>,
    pub country_code: String,
}

#[derive(Serialize)]
pub struct HomeResponse {
    /// Effective home: the manual override if set, otherwise the inferred city.
    pub home: Option<HomeCity>,
    /// "manual" | "inferred" | "none"
    pub source: String,
    /// The inferred home regardless of any manual override (lets the settings
    /// UI show "we think your home is X" next to the override field).
    pub inferred: Option<HomeCity>,
}

#[derive(Deserialize)]
pub struct SetHomeRequest {
    pub city: String,
    pub state: Option<String>,
    pub country_code: Option<String>,
}

/// Infer the home city as the most-photographed `(country_code, city)` pair.
/// A tie goes to the city photographed most recently (then by name), so the
/// answer — and which city is excluded from trips — never depends on row order.
async fn infer_home(pool: &SqlitePool, user_id: &str) -> Option<HomeCity> {
    let row: Option<(String, Option<String>, String)> = sqlx::query_as(&format!(
        "SELECT geo_city, geo_state, COALESCE(geo_country_code, '') \
         FROM photos p \
         WHERE p.user_id = ?1 AND {ELIGIBLE_PREDICATE} AND geo_city IS NOT NULL AND geo_city != '' \
         GROUP BY geo_country_code, geo_city \
         ORDER BY COUNT(*) DESC, MAX(COALESCE(taken_at, created_at)) DESC, \
                  geo_country_code, geo_city \
         LIMIT 1",
    ))
    .bind(user_id)
    .fetch_optional(pool)
    .await
    .unwrap_or_else(|e| {
        // Degrade to "no home" — but say so: without a home every city reads
        // as away, so trips come out wrong rather than missing.
        tracing::warn!(user_id, error = %e, "geo: could not infer home city");
        None
    });
    row.map(|(city, state, country_code)| HomeCity {
        city,
        state: state.filter(|s| !s.is_empty()),
        country_code,
    })
}

/// Read the explicit manual home override, if one is set.
async fn manual_home(pool: &SqlitePool, user_id: &str) -> Option<HomeCity> {
    let city = get_user_setting(pool, user_id, HOME_CITY_KEY)
        .await
        .filter(|s| !s.is_empty())?;
    Some(HomeCity {
        city,
        state: get_user_setting(pool, user_id, HOME_STATE_KEY)
            .await
            .filter(|s| !s.is_empty()),
        country_code: get_user_setting(pool, user_id, HOME_COUNTRY_KEY)
            .await
            .unwrap_or_default(),
    })
}

/// Resolve the effective home (manual override → inferred). Shared by trip
/// detection so it stays consistent with what the settings UI shows.
pub(crate) async fn resolve_home(pool: &SqlitePool, user_id: &str) -> Option<HomeCity> {
    if let Some(h) = manual_home(pool, user_id).await {
        return Some(h);
    }
    infer_home(pool, user_id).await
}

/// GET /api/geo/home — the effective home plus the inferred suggestion.
pub async fn get_home(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<HomeResponse>, AppError> {
    let inferred = infer_home(&state.pool, &auth.user_id).await;
    let (home, source) = if let Some(m) = manual_home(&state.pool, &auth.user_id).await {
        (Some(m), "manual")
    } else if let Some(inf) = inferred.clone() {
        (Some(inf), "inferred")
    } else {
        (None, "none")
    };
    Ok(Json(HomeResponse {
        home,
        source: source.to_string(),
        inferred,
    }))
}

/// PUT /api/geo/home — set a manual home city override.
pub async fn set_home(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<SetHomeRequest>,
) -> Result<Json<HomeResponse>, AppError> {
    let city = req.city.trim();
    if city.is_empty() {
        return Err(AppError::BadRequest("Home city must not be empty".into()));
    }
    upsert_user_setting(&state.pool, &auth.user_id, HOME_CITY_KEY, city).await?;
    upsert_user_setting(
        &state.pool,
        &auth.user_id,
        HOME_COUNTRY_KEY,
        req.country_code.as_deref().unwrap_or("").trim(),
    )
    .await?;
    upsert_user_setting(
        &state.pool,
        &auth.user_id,
        HOME_STATE_KEY,
        req.state.as_deref().unwrap_or("").trim(),
    )
    .await?;
    get_home(State(state), auth).await
}

/// DELETE /api/geo/home — clear the manual override (revert to inferred).
pub async fn clear_home(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<HomeResponse>, AppError> {
    for key in [HOME_CITY_KEY, HOME_STATE_KEY, HOME_COUNTRY_KEY] {
        sqlx::query("DELETE FROM user_settings WHERE user_id = ?1 AND key = ?2")
            .bind(&auth.user_id)
            .bind(key)
            .execute(&state.pool)
            .await?;
    }
    get_home(State(state), auth).await
}

// ── Helpers ──────────────────────────────────────────────────────────

async fn get_user_setting(pool: &SqlitePool, user_id: &str, key: &str) -> Option<String> {
    let row: Option<(String,)> =
        sqlx::query_as("SELECT value FROM user_settings WHERE user_id = ?1 AND key = ?2")
            .bind(user_id)
            .bind(key)
            .fetch_optional(pool)
            .await
            .unwrap_or_else(|e| {
                tracing::warn!(user_id, key, error = %e, "geo: could not read user setting");
                None
            });
    row.map(|(v,)| v)
}

async fn upsert_user_setting(
    pool: &SqlitePool,
    user_id: &str,
    key: &str,
    value: &str,
) -> Result<(), AppError> {
    sqlx::query(
        "INSERT INTO user_settings (user_id, key, value, updated_at) \
         VALUES (?1, ?2, ?3, datetime('now')) \
         ON CONFLICT(user_id, key) DO UPDATE SET value = ?3, updated_at = datetime('now')",
    )
    .bind(user_id)
    .bind(key)
    .bind(value)
    .execute(pool)
    .await?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::str::FromStr;

    /// The pre-D1 query, kept verbatim as the reference the rewrite must match.
    const MEMORIES_SQL_BEFORE_D1: &str =
        "SELECT geo_city, geo_country, geo_country_code, DATE(taken_at) as photo_date, \
                COUNT(*) as cnt, \
                MIN(id) as first_id, \
                (SELECT thumb_path FROM photos p2 WHERE p2.user_id = photos.user_id \
                 AND p2.geo_city = photos.geo_city AND DATE(p2.taken_at) = DATE(photos.taken_at) \
                 AND p2.thumb_path IS NOT NULL LIMIT 1) as thumb, \
                (SELECT p3.geo_address FROM photos p3 WHERE p3.user_id = photos.user_id \
                 AND p3.geo_city = photos.geo_city AND DATE(p3.taken_at) = DATE(photos.taken_at) \
                 AND p3.geo_address IS NOT NULL AND p3.geo_address != '' \
                 GROUP BY p3.geo_address ORDER BY COUNT(*) DESC LIMIT 1) as rep_address \
         FROM photos \
         WHERE user_id = ?1 AND geo_city IS NOT NULL AND geo_city != '' \
         AND taken_at IS NOT NULL \
         GROUP BY geo_city, geo_country, DATE(taken_at) \
         HAVING cnt >= 3 \
         ORDER BY photo_date DESC \
         LIMIT 100";

    type MemoryRow = (
        String,
        String,
        String,
        String,
        i64,
        Option<String>,
        Option<String>,
        Option<String>,
    );

    async fn memory_pool() -> sqlx::SqlitePool {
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

    #[allow(clippy::too_many_arguments)]
    async fn photo(
        pool: &sqlx::SqlitePool,
        id: &str,
        user: &str,
        taken_at: &str,
        city: &str,
        thumb: Option<&str>,
        address: Option<&str>,
    ) {
        sqlx::query(
            "INSERT INTO photos (id, user_id, filename, mime_type, created_at, taken_at, \
                                 geo_city, geo_country, geo_country_code, thumb_path, geo_address) \
             VALUES (?, ?, ?, 'image/jpeg', '2026-01-01T00:00:00Z', ?, ?, 'Canada', 'CA', ?, ?)",
        )
        .bind(id)
        .bind(user)
        .bind(format!("{id}.jpg"))
        .bind(taken_at)
        .bind(city)
        .bind(thumb)
        .bind(address)
        .execute(pool)
        .await
        .unwrap();
    }

    /// D1: the rewrite returns the same memories as the old query — groups,
    /// counts, first ids, addresses — and a deterministic cover.
    #[tokio::test]
    async fn memories_rewrite_matches_the_old_query() {
        let pool = memory_pool().await;
        let u = "u1";
        // Toronto, Mar 12: 4 photos, address "A" x2 beats "B" x1; thumbs on p3 and p2.
        photo(
            &pool,
            "p1",
            u,
            "2026-03-12T10:00:00Z",
            "Toronto",
            None,
            Some("A"),
        )
        .await;
        photo(
            &pool,
            "p2",
            u,
            "2026-03-12T11:00:00Z",
            "Toronto",
            Some("t2"),
            Some("A"),
        )
        .await;
        photo(
            &pool,
            "p3",
            u,
            "2026-03-12T12:00:00Z",
            "Toronto",
            Some("t3"),
            Some("B"),
        )
        .await;
        photo(
            &pool,
            "p4",
            u,
            "2026-03-12T13:00:00Z",
            "Toronto",
            None,
            None,
        )
        .await;
        // Ottawa, Mar 13: 3 photos, no address, one thumb.
        photo(
            &pool,
            "q1",
            u,
            "2026-03-13T10:00:00Z",
            "Ottawa",
            Some("tq"),
            None,
        )
        .await;
        photo(
            &pool,
            "q2",
            u,
            "2026-03-13T11:00:00Z",
            "Ottawa",
            None,
            Some(""),
        )
        .await;
        photo(&pool, "q3", u, "2026-03-13T12:00:00Z", "Ottawa", None, None).await;
        // Montreal: only 2 photos -> not a memory.
        photo(
            &pool,
            "m1",
            u,
            "2026-03-14T10:00:00Z",
            "Montreal",
            Some("tm"),
            None,
        )
        .await;
        photo(
            &pool,
            "m2",
            u,
            "2026-03-14T11:00:00Z",
            "Montreal",
            None,
            None,
        )
        .await;
        // Someone else's Toronto day must not leak in.
        photo(
            &pool,
            "x1",
            "u2",
            "2026-03-12T10:00:00Z",
            "Toronto",
            Some("tx"),
            Some("X"),
        )
        .await;

        let new: Vec<MemoryRow> = sqlx::query_as(&memories_sql())
            .bind(u)
            .fetch_all(&pool)
            .await
            .unwrap();
        let old: Vec<MemoryRow> = sqlx::query_as(MEMORIES_SQL_BEFORE_D1)
            .bind(u)
            .fetch_all(&pool)
            .await
            .unwrap();

        let strip_thumb = |rows: &[MemoryRow]| -> Vec<MemoryRow> {
            rows.iter()
                .map(|r| {
                    let mut r = r.clone();
                    r.6 = None;
                    r
                })
                .collect()
        };
        assert_eq!(strip_thumb(&new), strip_thumb(&old));
        assert_eq!(new.len(), 2, "Montreal (2 photos) is not a memory");
        assert_eq!(new[0].0, "Ottawa", "newest day first");
        assert_eq!(new[1].4, 4);
        assert_eq!(new[1].5.as_deref(), Some("p1"));
        assert_eq!(new[1].7.as_deref(), Some("A"), "most common address wins");
        // Deterministic cover: the lowest photo id that has a thumbnail.
        assert_eq!(new[1].6.as_deref(), Some("t2"));
        assert_eq!(new[0].6.as_deref(), Some("tq"));
        assert_eq!(new[0].7, None, "empty addresses are not addresses");
    }

    /// The inferred home is the most-photographed city. A tie used to be
    /// whatever row SQLite produced first (group order = alphabetical), so the
    /// "home" — and with it which city never forms a trip — was arbitrary. A tie
    /// now goes to the city photographed most recently.
    #[tokio::test]
    async fn inferred_home_breaks_a_tie_by_the_most_recent_city() {
        let pool = memory_pool().await;
        for (i, t) in ["2024-01-01", "2024-01-02"].iter().enumerate() {
            photo(
                &pool,
                &format!("a{i}"),
                "u",
                &format!("{t}T10:00:00Z"),
                "Aurora",
                None,
                None,
            )
            .await;
        }
        for (i, t) in ["2025-06-01", "2025-06-02"].iter().enumerate() {
            photo(
                &pool,
                &format!("z{i}"),
                "u",
                &format!("{t}T10:00:00Z"),
                "Zurich",
                None,
                None,
            )
            .await;
        }
        let home = infer_home(&pool, "u").await.expect("a home");
        assert_eq!(home.city, "Zurich");

        // A clear majority still wins regardless of recency.
        photo(
            &pool,
            "a9",
            "u",
            "2023-01-01T10:00:00Z",
            "Aurora",
            None,
            None,
        )
        .await;
        assert_eq!(infer_home(&pool, "u").await.expect("a home").city, "Aurora");
    }

    /// S7: a photo moved into the Secure Gallery keeps its `photos` row, geo
    /// columns included. Every geo read must therefore apply the gallery's own
    /// eligibility rule, or the photo shows in Places / Map / Timeline /
    /// Memories / Trips without an unlock (E2E: test_110). A new query written
    /// without it fails here, not in a user's Memories.
    #[test]
    fn every_geo_read_excludes_secured_photos() {
        let src = include_str!("handlers.rs");
        let body = &src[..src.find("#[cfg(test)]").expect("test module marker")];
        let mut unguarded = Vec::new();
        for (at, _) in body.match_indices("FROM photos") {
            let line = body[..at].matches('\n').count() + 1;
            // The query text up to its closing quote must alias `p` and apply
            // the predicate.
            let rest = &body[at..];
            let query_end = rest
                .find("\",")
                .or_else(|| rest.find("\"\n"))
                .unwrap_or(rest.len());
            let query = &rest[..query_end];
            if !query.starts_with("FROM photos p ") || !query.contains("{ELIGIBLE_PREDICATE}") {
                unguarded.push(line);
            }
        }
        assert!(
            unguarded.is_empty(),
            "geo queries reading `photos` without ELIGIBLE_PREDICATE at lines {unguarded:?}"
        );
        // Guard the guard: it must actually be looking at the queries.
        assert!(body.matches("FROM photos p ").count() >= 15);
    }
}
