"""
Test 110: photos in the Secure Gallery stay out of every location album (S7).

A photo moved into the Secure Gallery keeps its `photos` row — geo columns
included (S: move, not copy). The gallery feed hides it through
`gallery::eligibility::ELIGIBLE_PREDICATE`; the geo module used to query
`photos` directly, so a secured photo still counted toward and appeared in
Places, the map, the timeline, Memories and Trips — without an unlock.

Seven photos in one city on one day, two of them secured: the five left still
form a trip (>= 5) and a memory (>= 3). Every geo list must omit the two, and
every count must read five.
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
    wait_for_encryption,
)

_DATASET = os.path.join(SERVER_DIR, "data", "cities500.txt")
pytestmark = pytest.mark.skipif(
    not os.path.isfile(_DATASET),
    reason="GeoNames cities500.txt not present — reverse geocoding unavailable",
)

TOKYO = (35.6595, 139.7006)
DAY = "2025-09-04"


@pytest.fixture(scope="module")
def geo_secure(primary_admin, primary_server):
    username = random_username("geosec_")
    primary_admin.admin_create_user(username, USER_PASSWORD)
    client = APIClient(primary_server.base_url)
    client.login(username, USER_PASSWORD)
    assert client.geo_update_settings(enabled=True).status_code == 200
    pin_home_away(client)

    ids = []
    for i in range(7):
        content = generate_test_jpeg_with_gps(
            TOKYO[0], TOKYO[1], date_str=f"2025:09:04 {9 + i:02d}:00:00", width=30 + i, height=30 + i,
        )
        ids.append(client.upload_photo(filename=unique_filename(".jpg"), content=content)["photo_id"])

    deadline = time.time() + 60
    while time.time() < deadline:
        locs = client.geo_locations()
        if any(loc["country_code"] == "JP" and loc["photo_count"] == 7 for loc in locs):
            break
        time.sleep(1.0)
    else:
        pytest.fail(f"geocoder never resolved the 7 Tokyo photos: {client.geo_locations()}")

    secured = ids[:2]
    token = client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
    library = next(g for g in client.list_secure_galleries()["galleries"] if g["kind"] == "library")
    for pid in secured:
        blob = wait_for_encryption(client, pid)
        assert blob, f"{pid} was never encrypted at rest"
        r = client.post(
            f"/api/galleries/secure/{library['id']}/items",
            json_data={"blob_id": blob},
            headers={"x-gallery-token": token},
        )
        assert r.status_code == 201, r.text
    (loc,) = [l for l in client.geo_locations() if l["country_code"] == "JP"]
    return {"client": client, "ids": ids, "secured": set(secured), "city": loc["city"]}


def _ids(rows) -> set:
    rows = rows.get("photos", rows) if isinstance(rows, dict) else rows
    return {r["id"] for r in rows}


def test_places_count_and_list_only_unsecured(geo_secure):
    c, secured = geo_secure["client"], geo_secure["secured"]
    (loc,) = [l for l in c.geo_locations() if l["country_code"] == "JP"]
    assert loc["photo_count"] == 5, loc
    listed = _ids(c.geo_location_photos("JP", geo_secure["city"]))
    assert listed and not (listed & secured), listed


def test_countries_count_only_unsecured(geo_secure):
    (jp,) = [x for x in geo_secure["client"].geo_countries() if x["country_code"] == "JP"]
    assert jp["photo_count"] == 5, jp


def test_map_omits_secured(geo_secure):
    on_map = _ids(geo_secure["client"].geo_map_photos())
    assert on_map and not (on_map & geo_secure["secured"]), on_map


def test_timeline_counts_and_lists_only_unsecured(geo_secure):
    c, secured = geo_secure["client"], geo_secure["secured"]
    (y,) = [t for t in c.geo_timeline() if t["year"] == 2025]
    assert y["photo_count"] == 5, y
    (m,) = [t for t in c.geo_timeline_year(2025) if t["month"] == 9]
    assert m["photo_count"] == 5, m
    month = _ids(c.geo_timeline_month_photos(2025, 9))
    assert month and not (month & secured), month


def test_memory_counts_and_lists_only_unsecured(geo_secure):
    c, secured = geo_secure["client"], geo_secure["secured"]
    (mem,) = [m for m in c.get("/api/geo/memories").json() if m["id"].endswith(DAY)]
    assert mem["photo_count"] == 5, mem
    photos = _ids(c.get(f"/api/geo/memories/{mem['id']}/photos").json())
    assert photos and not (photos & secured), photos


def test_trip_counts_and_lists_only_unsecured(geo_secure):
    c, secured = geo_secure["client"], geo_secure["secured"]
    (trip,) = [t for t in c.get("/api/geo/trips").json() if t["country_code"] == "JP"]
    assert trip["photo_count"] == 5, trip
    photos = _ids(c.get(f"/api/geo/trips/{trip['id']}/photos").json())
    assert photos == set(geo_secure["ids"]) - secured, photos
    assert trip["first_photo_id"] not in secured


def test_geo_status_counts_only_unsecured(geo_secure):
    status = geo_secure["client"].geo_settings()
    assert status["photos_with_location"] == 5, status
    assert status["unique_countries"] == 1, status
