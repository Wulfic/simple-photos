"""
Test 116: People / Pets merge, undo and "Same person?" suggestions (TODO.md §1 O2).

Faces need ONNX models to appear on their own, so each test seeds people,
pets and 8-d embeddings straight into the server's SQLCipher DB
(helpers.open_server_db) on top of photos uploaded through the API, then drives
the real HTTP endpoints:

  POST /api/ai/faces/merge            {cluster_ids, label?}  -> merge_id
  POST /api/ai/faces/merge/undo       {merge_id}
  GET  /api/ai/faces/suggestions
  POST /api/ai/faces/suggestions/dismiss {a, b}
  POST /api/ai/pets/merge(/undo)

`test_duplicate_ids_are_refused_and_nothing_is_lost` guards the pre-O2
handler's bug (read from its code, `dfc9717^`): `[A, A]` returned 200 after
moving A into A and deleting A. The unit test `ai::merge::tests::
refused_requests_change_nothing` was watched failing with the guard removed.
"""

import math
import struct

import pytest

from helpers import APIClient, generate_test_jpeg, open_server_db, random_username, unique_filename
from conftest import USER_PASSWORD


def _emb(sim_to_axis0: float, k: int) -> bytes:
    """Unit 8-d vector with cosine `sim_to_axis0` to axis 0, rest on axis k."""
    v = [0.0] * 8
    v[0] = sim_to_axis0
    if k:
        v[k] = math.sqrt(max(0.0, 1.0 - sim_to_axis0 ** 2))
    return struct.pack("<8f", *v)


@pytest.fixture
def seeded(primary_admin, primary_server):
    """A fresh user with: person A (unnamed, 2 photos), person B "Ann"
    (2 photos, centroid cosine 0.40 to A), fragment F (1 photo, 0.60 to A),
    and two unnamed dog clusters P1, P2 (1 photo each)."""
    username = random_username("o2_")
    user_id = primary_admin.admin_create_user(username, USER_PASSWORD)["user_id"]
    client = APIClient(primary_server.base_url)
    client.login(username, USER_PASSWORD)
    # A different size per photo: the server dedupes uploads by content, and
    # generate_test_jpeg is a solid colour — identical bytes would be ONE photo.
    photos = [
        client.upload_photo(unique_filename(), content=generate_test_jpeg(40 + i, 40))["photo_id"]
        for i in range(7)
    ]
    assert len(set(photos)) == 7, "uploads were deduplicated into fewer photos"

    db = open_server_db(primary_server.db_path)
    try:
        def person(label):
            cur = db.execute(
                "INSERT INTO face_clusters (user_id, label, photo_count, created_at, updated_at) "
                "VALUES (?, ?, 0, datetime('now'), datetime('now'))",
                (user_id, label),
            )
            return cur.lastrowid

        def face(photo, cluster, emb):
            db.execute(
                "INSERT INTO face_detections (photo_id, user_id, cluster_id, bbox_x, bbox_y, "
                "bbox_w, bbox_h, confidence, embedding) VALUES (?, ?, ?, 0.3, 0.3, 0.2, 0.25, 0.9, ?)",
                (photo, user_id, cluster, emb),
            )

        a, b, f = person(None), person("Ann"), person(None)
        face(photos[0], a, _emb(1.0, 0))
        face(photos[1], a, _emb(1.0, 0))
        face(photos[2], b, _emb(0.4, 1))
        face(photos[3], b, _emb(0.4, 1))
        face(photos[4], f, _emb(0.6, 2))
        for c in (a, b, f):
            db.execute(
                "UPDATE face_clusters SET photo_count = (SELECT COUNT(DISTINCT photo_id) "
                "FROM face_detections WHERE cluster_id = ?1) WHERE id = ?1",
                (c,),
            )
        for p, tag in ((photos[0], f"person:Unknown Face #{a}"), (photos[2], "person:Ann")):
            db.execute(
                "INSERT INTO photo_tags (photo_id, user_id, tag, created_at) VALUES (?, ?, ?, datetime('now'))",
                (p, user_id, tag),
            )

        pets = []
        for p in photos[5:7]:
            cur = db.execute(
                "INSERT INTO pet_clusters (user_id, species, photo_count, created_at, updated_at) "
                "VALUES (?, 'dog', 1, datetime('now'), datetime('now'))",
                (user_id,),
            )
            pets.append(cur.lastrowid)
            db.execute(
                "INSERT INTO pet_detections (photo_id, user_id, cluster_id, species, confidence) "
                "VALUES (?, ?, ?, 'dog', 0.9)",
                (p, user_id, cur.lastrowid),
            )
        db.commit()
    finally:
        db.close()
    return {"client": client, "a": a, "b": b, "f": f, "pets": pets, "photos": photos}


def _listed(client):
    r = client.get("/api/ai/faces")
    assert r.status_code == 200, r.text
    return {c["id"]: c for c in r.json()}


def test_duplicate_ids_are_refused_and_nothing_is_lost(seeded):
    c, a = seeded["client"], seeded["a"]
    for ids in ([a, a], [a], [], [a, seeded["b"], a], [a, 987654321]):
        r = c.post("/api/ai/faces/merge", json_data={"cluster_ids": ids})
        assert r.status_code == 400, (ids, r.status_code, r.text)
    listed = _listed(c)
    assert listed[a]["photo_count"] == 2, "a refused merge changed person A"
    r = c.get(f"/api/ai/faces/{a}/photos")
    assert r.status_code == 200 and len(r.json()) == 2


def test_merge_then_undo_round_trip(seeded):
    c, a, b = seeded["client"], seeded["a"], seeded["b"]
    r = c.post("/api/ai/faces/merge", json_data={"cluster_ids": [b, a]})
    assert r.status_code == 200, r.text
    out = r.json()
    assert out["merged_into"] == b
    assert out["photo_count"] == 4
    assert out["label"] == "Ann"
    assert out["merge_id"]
    listed = _listed(c)
    assert a not in listed and listed[b]["photo_count"] == 4

    r = c.post("/api/ai/faces/merge/undo", json_data={"merge_id": out["merge_id"]})
    assert r.status_code == 200, r.text
    u = r.json()
    assert (u["restored_clusters"], u["restored_faces"], u["skipped_faces"]) == (1, 2, 0)
    listed = _listed(c)
    assert listed[a]["photo_count"] == 2 and listed[a]["label"] is None
    assert listed[b]["photo_count"] == 2 and listed[b]["label"] == "Ann"

    r = c.post("/api/ai/faces/merge/undo", json_data={"merge_id": out["merge_id"]})
    assert r.status_code == 409, r.text


def test_undo_of_someone_elses_merge_is_not_found(seeded, user_client):
    c, a, b = seeded["client"], seeded["a"], seeded["b"]
    merge_id = c.post("/api/ai/faces/merge", json_data={"cluster_ids": [b, a]}).json()["merge_id"]
    r = user_client.post("/api/ai/faces/merge/undo", json_data={"merge_id": merge_id})
    assert r.status_code == 404, r.text
    assert a not in _listed(c), "another user's undo must not have run"


def test_suggestions_rank_and_dismiss(seeded):
    c, a, b, f = seeded["client"], seeded["a"], seeded["b"], seeded["f"]
    r = c.get("/api/ai/faces/suggestions")
    assert r.status_code == 200, r.text
    got = [(s["target"]["id"], s["other"]["id"]) for s in r.json()]
    # F (hidden one-photo person, 0.60) first; then A with the named B (0.40).
    assert got == [(a, f), (b, a)], got
    first = r.json()[0]
    assert first["other"]["representative"] == seeded["photos"][4]
    assert first["other"]["rep_bbox_w"] is not None
    assert abs(first["similarity"] - 0.6) < 1e-3

    r = c.post("/api/ai/faces/suggestions/dismiss", json_data={"a": a, "b": b})
    assert r.status_code == 204, r.text
    got = [(s["target"]["id"], s["other"]["id"]) for s in c.get("/api/ai/faces/suggestions").json()]
    assert got == [(a, f)]

    assert c.post("/api/ai/faces/suggestions/dismiss", json_data={"a": a, "b": a}).status_code == 400
    assert c.post("/api/ai/faces/suggestions/dismiss",
                  json_data={"a": a, "b": 987654321}).status_code == 404


def test_pet_merge_and_undo(seeded):
    c, (p1, p2) = seeded["client"], seeded["pets"]
    r = c.post("/api/ai/pets/merge", json_data={"cluster_ids": [p1, p2], "label": "Rex"})
    assert r.status_code == 200, r.text
    out = r.json()
    assert (out["merged_into"], out["photo_count"], out["label"]) == (p1, 2, "Rex")
    pets = {p["id"]: p for p in c.get("/api/ai/pets").json()}
    assert pets[p1]["label"] == "Rex" and p2 not in pets

    r = c.post("/api/ai/pets/merge/undo", json_data={"merge_id": out["merge_id"]})
    assert r.status_code == 200, r.text
    assert r.json()["restored_faces"] == 1
    r = c.post("/api/ai/faces/merge/undo", json_data={"merge_id": out["merge_id"]})
    assert r.status_code == 404, "a pet merge must not be undoable as a face merge"
