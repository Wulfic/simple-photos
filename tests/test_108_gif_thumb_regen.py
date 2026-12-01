"""
Test 108: the oversized GIF thumbnail regeneration endpoints (TODO.md §4e, N3f).

The regeneration itself — real ffmpeg, real envelope encryption, decrypted back
— is unit-tested in `maintenance/gif_thumbs_tests.rs` against the real schema.
Since N3b the server no longer makes oversized GIF thumbnails, so that state
cannot be built through the API. This file pins the wiring: admin-only, dry run
by default, apply needs the dry run's count, bad run ids refused.
"""

REGEN = "/api/admin/maintenance/gif-thumbnails"


def test_regeneration_is_admin_only(user_client):
    for path in ("", "/undo", "/purge"):
        r = user_client.post(REGEN + path, json_data={"run_id": "00000000-0000-4000-8000-000000000000"})
        assert r.status_code == 403, (path, r.status_code, r.text)


def test_regeneration_is_a_dry_run_by_default_and_apply_needs_the_count(primary_admin):
    r = primary_admin.post(REGEN, json_data={})
    assert r.status_code == 200, r.text
    report = r.json()
    assert report["dry_run"] is True
    assert report["run_id"] is None
    assert report["regenerated"] == 0
    assert report["min_bytes"] == 256 * 1024
    for key in ("gifs", "candidates", "candidate_bytes", "kept_referenced", "kept_done", "sample"):
        assert key in report, key

    r = primary_admin.post(REGEN, json_data={"apply": True})
    assert r.status_code == 400, (r.status_code, r.text)
    wrong = report["candidates"] + 1
    r = primary_admin.post(REGEN, json_data={"apply": True, "confirm_count": wrong})
    assert r.status_code == 409, (r.status_code, r.text)


def test_undo_and_purge_refuse_a_bad_run_id(primary_admin):
    for path in ("/undo", "/purge"):
        r = primary_admin.post(REGEN + path, json_data={"run_id": "", "apply": True})
        assert r.status_code == 400, (path, r.status_code, r.text)
    # A run id that holds nothing is not a GIF-thumbnail run: purge refuses.
    r = primary_admin.post(REGEN + "/purge", json_data={
        "run_id": "00000000-0000-4000-8000-000000000000", "apply": True, "confirm_count": 0,
    })
    assert r.status_code == 400, (r.status_code, r.text)
    # Undo of an unknown run is an empty report, not an error.
    r = primary_admin.post(REGEN + "/undo", json_data={
        "run_id": "00000000-0000-4000-8000-000000000000", "apply": True,
    })
    assert r.status_code == 200, (r.status_code, r.text)
    assert r.json()["photos"] == 0
