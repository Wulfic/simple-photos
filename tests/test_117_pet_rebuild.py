"""
Test 117: pets switched to the new detector — rebuild, undo, "Same pet?" (TODO.md §1 O3).

Pet detections need the YOLOX/DINOv2 models to appear on their own, so each
test seeds a library straight into the server's SQLCipher DB
(helpers.open_server_db): old ('mnv2') pets as the pre-O3 pipeline left them,
plus new-model ('yolox-dinov2s') detections waiting for a pet. Then it drives:

  POST /api/ai/pets/rebuild        {dry_run?, expect_changed?, threshold?}
  POST /api/ai/pets/rebuild/undo   {batch_id, dry_run?}
  GET  /api/ai/pets/suggestions
  POST /api/ai/pets/suggestions/dismiss {a, b}

The unit tests (`ai::pets_rebuild::tests`) hold the exact-restore and
guard-RED evidence; this file proves the HTTP contract and the admin gate.
"""

import math
import struct

import pytest

from helpers import APIClient, generate_test_jpeg, open_server_db, random_username, unique_filename
from conftest import USER_PASSWORD

NEW = "yolox-dinov2s"


def _emb(sim_to_axis0: float, k: int) -> bytes:
    """Unit 8-d vector with cosine `sim_to_axis0` to axis 0, rest on axis k."""
    v = [0.0] * 8
    v[0] = sim_to_axis0
    if k:
        v[k] = math.sqrt(max(0.0, 1.0 - sim_to_axis0 ** 2))
    return struct.pack("<8f", *v)


@pytest.fixture
def library(primary_admin, primary_server):
    """A fresh ADMIN (the rebuild acts on the caller's own library) with:
    old pets Henry (dog, photos 0-2) and lilly (cat, photo 3);
    new rows: a dog on photos 0-2, a cat on photos 3 and 5, and a one-photo
    dog on photo 4 that looks like Henry (0.58: below the 0.60 link, above
    the 0.55 fragment floor ⇒ suggested, not merged)."""
    username = random_username("o3_")
    user_id = primary_admin.admin_create_user(username, USER_PASSWORD, role="admin")["user_id"]
    client = APIClient(primary_server.base_url)
    client.login(username, USER_PASSWORD)
    # Distinct sizes (the server dedupes identical bytes) and ≥ 300 px so a
    # 0.5 box is ≥ 64 px and may link.
    photos = [
        client.upload_photo(unique_filename(), content=generate_test_jpeg(300 + i, 300))["photo_id"]
        for i in range(6)
    ]
    assert len(set(photos)) == 6

    db = open_server_db(primary_server.db_path)
    try:
        def pet(species, label, count):
            return db.execute(
                "INSERT INTO pet_clusters (user_id, label, species, photo_count, created_at, updated_at) "
                "VALUES (?, ?, ?, ?, datetime('now'), datetime('now'))",
                (user_id, label, species, count),
            ).lastrowid

        def row(photo, cluster, species, model, emb):
            db.execute(
                "INSERT INTO pet_detections (photo_id, user_id, cluster_id, species, confidence, embedding, "
                "bbox_x, bbox_y, bbox_w, bbox_h, model) VALUES (?, ?, ?, ?, 0.9, ?, 0.2, 0.2, 0.5, 0.5, ?)",
                (photo, user_id, cluster, species, emb, model),
            )

        henry, lilly = pet("dog", "Henry", 3), pet("cat", "lilly", 1)
        for p in photos[0:3]:
            row(p, henry, "dog", "mnv2", _emb(1.0, 0))
        row(photos[3], lilly, "cat", "mnv2", _emb(1.0, 0))
        for p in photos[0:3]:
            row(p, None, "dog", NEW, _emb(1.0, 0))
        row(photos[3], None, "cat", NEW, _emb(0.0, 3))
        row(photos[5], None, "cat", NEW, _emb(0.0, 3))
        row(photos[4], None, "dog", NEW, _emb(0.58, 1))
        db.commit()
    finally:
        db.close()
    return {"client": client, "henry": henry, "lilly": lilly, "photos": photos}


def _pets(client):
    r = client.get("/api/ai/pets")
    assert r.status_code == 200, r.text
    return sorted((p["id"], p["label"], p["species"], p["photo_count"]) for p in r.json())


def _rebuild(client, **body):
    return client.post("/api/ai/pets/rebuild", json_data=body)


def test_dry_run_writes_nothing_and_apply_is_guarded(library, user_client):
    c = library["client"]
    before = _pets(c)
    assert before == [(library["henry"], "Henry", "dog", 3)], "lilly (1 photo) is not listed"

    r = _rebuild(c)
    assert r.status_code == 200, r.text
    s = r.json()
    assert r.json()["dry_run"] is True and r.json()["batch_id"] is None
    s = s["summary"]
    assert (s["new_detections"], s["old_detections"], s["changed"]) == (6, 4, 10), s
    assert s["names_lost"] == []
    henry = next(n for n in s["named"] if n["label"] == "Henry")
    assert (henry["photos_before"], henry["photos_after"], henry["shared_photos"]) == (3, 3, 3)
    assert _pets(c) == before

    assert _rebuild(c, dry_run=False).status_code == 400, "apply without expect_changed"
    assert _rebuild(c, dry_run=False, expect_changed=s["changed"] + 1).status_code == 409
    assert _rebuild(c, threshold=2.0).status_code == 400
    assert user_client.post("/api/ai/pets/rebuild", json_data={}).status_code == 403
    assert _pets(c) == before
    # Still on the old pets: no suggestions from incomparable embeddings.
    assert c.get("/api/ai/pets/suggestions").json() == []


def test_apply_suggest_dismiss_and_undo_round_trip(library):
    c, henry, lilly = library["client"], library["henry"], library["lilly"]
    before = _pets(c)
    changed = _rebuild(c).json()["summary"]["changed"]

    r = _rebuild(c, dry_run=False, expect_changed=changed)
    assert r.status_code == 200, r.text
    batch = r.json()["batch_id"]
    assert batch
    after = _pets(c)
    assert (henry, "Henry", "dog", 3) in after
    assert (lilly, "lilly", "cat", 2) in after, after
    assert _rebuild(c, dry_run=False, expect_changed=0).status_code == 409, "already switched"

    # The look-alike one-photo dog is offered against Henry; dismissing it sticks.
    sug = c.get("/api/ai/pets/suggestions")
    assert sug.status_code == 200, sug.text
    pairs = [(s["target"]["id"], s["other"]["species"], s["other"]["photo_count"]) for s in sug.json()]
    assert pairs == [(henry, "dog", 1)], sug.json()
    other = sug.json()[0]["other"]["id"]
    d = c.post("/api/ai/pets/suggestions/dismiss", json_data={"a": henry, "b": other})
    assert d.status_code == 204, d.text
    assert c.get("/api/ai/pets/suggestions").json() == []
    assert c.post("/api/ai/pets/suggestions/dismiss", json_data={"a": henry, "b": henry}).status_code == 400

    preview = c.post("/api/ai/pets/rebuild/undo", json_data={"batch_id": batch})
    assert preview.status_code == 200, preview.text
    assert preview.json()["dry_run"] is True
    assert (preview.json()["restored"], preview.json()["unplaced"]) == (4, 6)
    assert _pets(c) == after, "an undo dry run changes nothing"

    u = c.post("/api/ai/pets/rebuild/undo", json_data={"batch_id": batch, "dry_run": False})
    assert u.status_code == 200, u.text
    assert _pets(c) == before
    again = c.post("/api/ai/pets/rebuild/undo", json_data={"batch_id": batch, "dry_run": False})
    assert again.status_code == 404
