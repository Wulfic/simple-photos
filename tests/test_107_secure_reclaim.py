"""
Test 107: the legacy secure-clone reclaim endpoints (TODO.md §4d, S5).

The reclaim logic is unit-tested in `maintenance/secure_reclaim_tests.rs`
against the real schema: since S2 a secure add no longer produces a clone, so
legacy clone rows cannot be built through the API. This file pins the wiring:
admin-only, dry run by default, apply needs the dry run's count, bad run ids
refused.
"""

# ── S5: the legacy-clone reclaim endpoints (logic is unit-tested in
#    maintenance/secure_reclaim_tests.rs against the real schema; legacy clone
#    rows can no longer be produced through the API) ────────────────────────

RECLAIM = "/api/admin/maintenance/secure-clones"


def test_reclaim_is_admin_only(user_client):
    r = user_client.post(RECLAIM, json_data={})
    assert r.status_code == 403, (r.status_code, r.text)


def test_reclaim_is_a_dry_run_by_default_and_apply_needs_the_count(primary_admin):
    r = primary_admin.post(RECLAIM, json_data={})
    assert r.status_code == 200, r.text
    report = r.json()
    assert report["dry_run"] is True
    assert report["run_id"] is None
    for key in ("clones", "candidates", "candidate_bytes", "kept_hash_mismatch"):
        assert key in report, key

    r = primary_admin.post(RECLAIM, json_data={"apply": True})
    assert r.status_code == 400, (r.status_code, r.text)
    wrong = report["candidates"] + 1
    r = primary_admin.post(RECLAIM, json_data={"apply": True, "confirm_count": wrong})
    assert r.status_code == 409, (r.status_code, r.text)


def test_undo_and_purge_refuse_a_bad_run_id(primary_admin):
    for path in ("/undo", "/purge"):
        r = primary_admin.post(RECLAIM + path, json_data={"run_id": "", "apply": True})
        assert r.status_code == 400, (path, r.status_code, r.text)
    r = primary_admin.post(RECLAIM + "/purge", json_data={
        "run_id": "00000000-0000-4000-8000-000000000000", "apply": True, "confirm_count": 0,
    })
    assert r.status_code == 400, (r.status_code, r.text)
