"""
Test 109: what a Search result carries, and what Search must not return.

W1 (TODO.md §4g): a GIF result whose thumbnail is a still (phone uploads store
the first frame as JPEG) animates from its full file, and for a phone upload
that file only exists as the photo's encrypted blob — `photos.file_path` is ''
(F9). So every result carries `encrypted_blob_id`.

A photo moved into the Secure Gallery keeps its `photos` row (S: move, not
copy), so Search must hide it exactly as the gallery does — otherwise its name
and tile show in Search without unlocking.
"""
import pytest

from helpers import generate_test_jpeg, unique_filename, wait_for_encryption
from conftest import USER_PASSWORD


def _upload(client, stem: str, seed: int) -> tuple[str, str]:
    """A server-side photo with a searchable name, once encrypted at rest."""
    name = unique_filename(".jpg").replace(".jpg", f"_{stem}.jpg")
    photo_id = client.upload_photo(name, content=generate_test_jpeg(24 + seed, 24 + seed))["photo_id"]
    blob_id = wait_for_encryption(client, photo_id)
    assert blob_id, f"{name} was never encrypted at rest"
    return photo_id, blob_id


def _hits(client, term: str) -> dict:
    return {r["id"]: r for r in client.search(term)["results"]}


def test_results_carry_the_encrypted_blob(user_client):
    photo_id, blob_id = _upload(user_client, "wonesearchable", 1)
    hits = _hits(user_client, "wonesearchable")
    assert photo_id in hits, hits
    assert hits[photo_id]["encrypted_blob_id"] == blob_id


def test_a_secured_photo_is_not_a_search_result(user_client):
    photo_id, blob_id = _upload(user_client, "wtwosecured", 2)
    assert photo_id in _hits(user_client, "wtwosecured")

    token = user_client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
    library = next(g for g in user_client.list_secure_galleries()["galleries"] if g["kind"] == "library")
    r = user_client.post(
        f"/api/galleries/secure/{library['id']}/items",
        json_data={"blob_id": blob_id},
        headers={"x-gallery-token": token},
    )
    assert r.status_code == 201, r.text

    assert photo_id not in _hits(user_client, "wtwosecured"), (
        "a photo in the Secure Gallery must not surface in Search"
    )
