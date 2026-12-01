"""
E2E DDT: Smart location-based trip albums (`/api/geo/trips`).

A trip clusters photos taken in the same city where consecutive dates
differ by ≤ 3 days.  Trips with < 5 photos are filtered out.

Every photo goes through the real pipeline: a JPEG carrying GPS + a
DateTimeOriginal EXIF is uploaded, the server extracts the coordinates and the
date, and the background geocoder resolves the city from `cities500.txt`.
(This file used to write `geo_city`/`taken_at` straight into the primary's
database with Python's `sqlite3` — impossible since the database is SQLCipher,
so every case errored at setup.)  Each city sits in its own country, so cases
key on `country_code` and never on the geocoder's spelling of a city name.
"""

from __future__ import annotations

import os
import time

import pytest

from conftest import SERVER_DIR, USER_PASSWORD
from geo_fixtures import pin_home_away
from helpers import (
    APIClient,
    generate_test_jpeg_with_gps,
    random_username,
    unique_filename,
)

_DATASET = os.path.join(SERVER_DIR, "data", "cities500.txt")
pytestmark = pytest.mark.skipif(
    not os.path.isfile(_DATASET),
    reason="GeoNames cities500.txt not present — reverse geocoding unavailable",
)

# Coordinates of the dataset's own city points, so each resolves to one city.
YELLOWSTONE = (44.66215, -111.10411)   # West Yellowstone → US
PARIS = (48.8584, 2.2945)              # Eiffel Tower     → FR
TOKYO = (35.6595, 139.7006)            # Shibuya          → JP
ROME = (41.8902, 12.4922)              # Colosseum        → IT


def _exif_date(y: int, mo: int, d: int, h: int) -> str:
    return f"{y:04d}:{mo:02d}:{d:02d} {h:02d}:00:00"


@pytest.fixture(scope="module")
def trips_user(primary_admin, primary_server):
    """A fresh geo-enabled user with a synthetic trip dataset, resolved by the
    real geocoder.

    • Yellowstone — 7 photos across 5 days (multi-day trip)
    • Paris weekend — 6 photos across 2 days
    • One Paris photo 6 months later (gap > 3 days → its own 1-photo cluster,
      filtered out)
    • Tokyo same-day burst — 8 photos on one date
    • Rome — 3 photos over 2 days (filtered: < 5 photos)
    """
    username = random_username("trips_")
    primary_admin.admin_create_user(username, USER_PASSWORD)
    client = APIClient(primary_server.base_url)
    client.login(username, USER_PASSWORD)
    assert client.geo_update_settings(enabled=True).status_code == 200
    # Paris (7 photos) would otherwise be the inferred home and never a trip.
    pin_home_away(client)

    seq = 0

    def upload(place, dates) -> list[str]:
        nonlocal seq
        ids = []
        for date_str in dates:
            # A distinct size per photo so content-hash dedup keeps every row.
            content = generate_test_jpeg_with_gps(
                place[0], place[1], date_str=date_str, width=6 + seq, height=6 + seq,
            )
            seq += 1
            ids.append(client.upload_photo(filename=unique_filename(".jpg"), content=content)["photo_id"])
        return ids

    yellow_ids = upload(YELLOWSTONE, [
        _exif_date(2025, 7, 1, 10), _exif_date(2025, 7, 2, 9), _exif_date(2025, 7, 2, 14),
        _exif_date(2025, 7, 3, 11), _exif_date(2025, 7, 4, 13), _exif_date(2025, 7, 5, 8),
        _exif_date(2025, 7, 5, 17),
    ])
    paris_ids = upload(PARIS, [
        _exif_date(2025, 9, 13, 9), _exif_date(2025, 9, 13, 11), _exif_date(2025, 9, 13, 18),
        _exif_date(2025, 9, 14, 10), _exif_date(2025, 9, 14, 14), _exif_date(2025, 9, 14, 20),
    ])
    lone_paris_ids = upload(PARIS, [_exif_date(2026, 3, 1, 12)])
    tokyo_ids = upload(TOKYO, [_exif_date(2025, 11, 4, h) for h in range(8, 16)])
    rome_ids = upload(ROME, [
        _exif_date(2025, 8, 1, 10), _exif_date(2025, 8, 1, 14), _exif_date(2025, 8, 2, 9),
    ])

    # The backfill loop runs every 2 s in the harness; wait for all four cities.
    deadline = time.time() + 60
    locations: list = []
    while time.time() < deadline:
        locations = client.geo_locations()
        if {loc["country_code"] for loc in locations} >= {"US", "FR", "JP", "IT"}:
            break
        time.sleep(1.0)
    assert {loc["country_code"] for loc in locations} >= {"US", "FR", "JP", "IT"}, (
        f"geocoder never resolved the four cities: {locations}"
    )

    return {
        "client": client,
        "yellow_ids": yellow_ids,
        "paris_ids": paris_ids,
        "lone_paris_ids": lone_paris_ids,
        "tokyo_ids": tokyo_ids,
        "rome_ids": rome_ids,
    }


def _trips(client: APIClient, cc: str) -> list:
    r = client.get("/api/geo/trips")
    assert r.status_code == 200, r.text
    return [t for t in r.json() if t["country_code"] == cc]


# ── DDT cases — each row asserts one trip (or absence of one) ──────────────

# (country_code, expected_photo_count, expected_day_count); 0 photos = no trip.
TRIP_CASES = [
    pytest.param("US", 7, 5, id="yellowstone_week_long"),
    pytest.param("FR", 6, 2, id="paris_weekend"),
    pytest.param("JP", 8, 1, id="tokyo_single_day_burst"),
    pytest.param("IT", 0, 0, id="rome_filtered_too_few_photos"),
]


@pytest.mark.parametrize("cc,expected_count,expected_days", TRIP_CASES)
def test_trip_clustering(trips_user, cc, expected_count, expected_days):
    matching = _trips(trips_user["client"], cc)
    if expected_count == 0:
        assert not matching, f"Expected no {cc} trip, found: {matching}"
        return
    assert len(matching) == 1, f"Expected exactly one {cc} trip, found {len(matching)}: {matching}"
    assert matching[0]["photo_count"] == expected_count
    assert matching[0]["day_count"] == expected_days


def test_trip_isolated_lone_photo_filtered(trips_user):
    """A single photo in Paris months later must NOT spawn a trip."""
    paris_trips = _trips(trips_user["client"], "FR")
    assert len(paris_trips) == 1, paris_trips
    assert paris_trips[0]["start_date"].startswith("2025-09")


def test_trip_response_shape(trips_user):
    (yellow,) = _trips(trips_user["client"], "US")
    for key in (
        "id", "name", "city", "country", "country_code",
        "start_date", "end_date", "date_label",
        "photo_count", "day_count", "first_photo_id",
    ):
        assert key in yellow, f"Missing key {key!r} in trip response"
    assert yellow["city"], "the geocoder's city name must be carried through"
    assert yellow["start_date"] == "2025-07-01"
    assert yellow["end_date"] == "2025-07-05"
    # Date label includes the en-dash range.
    assert "–" in yellow["date_label"] or "-" in yellow["date_label"]


def test_trip_photos_endpoint(trips_user):
    client: APIClient = trips_user["client"]
    (yellow,) = _trips(client, "US")
    r = client.get(f"/api/geo/trips/{yellow['id']}/photos")
    assert r.status_code == 200, r.text
    photos = r.json()
    assert len(photos) == 7
    assert {p["id"] for p in photos} == set(trips_user["yellow_ids"])


def test_trip_photos_endpoint_unknown_id_404(trips_user):
    client: APIClient = trips_user["client"]
    r = client.get("/api/geo/trips/zz_unknown-city_2099-01-01_2099-01-02/photos")
    assert r.status_code == 404


def test_trips_require_auth(primary_server):
    """Unauthenticated request must be rejected."""
    anon = APIClient(primary_server.base_url)
    r = anon.get("/api/geo/trips")
    assert r.status_code in (401, 403)
