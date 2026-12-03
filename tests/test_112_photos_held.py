"""
Test 112: `POST /api/photos/held` — what the phone may delete to free up space (V6, TODO.md §4h).

The Android "Free up space" button deletes phone originals for every hash this
endpoint answers. It used to decide from `encrypted-sync`, which hides secured
photos, so a secured photo could never be freed (the owner's report). Owner,
2026-12-02: a secured photo whose bytes the server holds counts as backed up.

The unit tests in ``photos/held_tests.rs`` pin the on-disk checks (missing or
truncated blob file, blob of another user); this drives the real HTTP stack.
"""

import hashlib

from conftest import USER_PASSWORD
from helpers import APIClient, generate_random_bytes


def _short_hash(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()[:12]


def _registered_photo(client):
    """A photo exactly as the phone leaves it: thumb + media blob, registered."""
    original = generate_random_bytes(4096)
    photo_hash = _short_hash(original)
    thumb = client.upload_blob("thumbnail", generate_random_bytes(512))["blob_id"]
    media_bytes = generate_random_bytes(8192)
    media = client.upload_blob("photo", media_bytes, content_hash=photo_hash)["blob_id"]
    r = client.post("/api/photos/register-encrypted", json_data={
        "filename": "IMG_0001.jpg",
        "mime_type": "image/jpeg",
        "media_type": "photo",
        "taken_at": "2026-04-18T02:16:41.872Z",
        "encrypted_blob_id": media,
        "encrypted_thumb_blob_id": thumb,
        "photo_hash": photo_hash,
    })
    assert r.status_code == 201, r.text
    return {"photo_id": r.json()["photo_id"], "blob": media,
            "photo_hash": photo_hash, "size": len(media_bytes)}


def _held(client, hashes):
    return client.post("/api/photos/held", json_data={"hashes": hashes})


class TestPhotosHeld:

    def test_a_backed_up_photo_is_held_and_a_miss_is_absent(self, user_client):
        photo = _registered_photo(user_client)
        miss = _short_hash(generate_random_bytes(4096))

        r = _held(user_client, [photo["photo_hash"], miss])

        assert r.status_code == 200, r.text
        assert r.json()["held"] == {
            photo["photo_hash"]: {
                "photo_id": photo["photo_id"],
                "encrypted_blob_id": photo["blob"],
                "size_bytes": photo["size"],
                "secured": False,
            }
        }

    def test_a_secured_photo_is_held_and_flagged(self, user_client):
        photo = _registered_photo(user_client)
        token = user_client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
        album = user_client.create_secure_gallery("V6 held")["gallery_id"]
        r = user_client.post(
            f"/api/galleries/secure/{album}/items",
            json_data={"blob_id": photo["photo_id"]},
            headers={"x-gallery-token": token},
        )
        assert r.status_code == 201, r.text

        r = _held(user_client, [photo["photo_hash"]])

        assert r.status_code == 200, r.text
        held = r.json()["held"]
        assert photo["photo_hash"] in held, "secured photo not held — the V6 bug"
        assert held[photo["photo_hash"]]["secured"] is True

    def test_a_trashed_photo_is_not_held(self, user_client):
        photo = _registered_photo(user_client)
        r = user_client.delete(f"/api/photos/{photo['photo_id']}")
        assert r.status_code in (200, 204), r.text

        r = _held(user_client, [photo["photo_hash"]])

        assert r.status_code == 200, r.text
        assert r.json()["held"] == {}, "a trashed photo must not count as backed up"

    def test_another_users_photo_is_not_held(self, user_client, second_user_client):
        theirs = _registered_photo(second_user_client)

        r = _held(user_client, [theirs["photo_hash"]])

        assert r.status_code == 200, r.text
        assert r.json()["held"] == {}

    def test_more_than_500_hashes_is_rejected(self, user_client):
        r = _held(user_client, ["aaaaaaaaaaaa"] * 501)
        assert r.status_code == 400, r.text

    def test_requires_auth(self, primary_server):
        r = _held(APIClient(primary_server.base_url), ["aaaaaaaaaaaa"])
        assert r.status_code == 401, r.text
