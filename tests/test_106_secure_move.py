"""
Test 106: secure albums hold the user's photo, not a copy of it (TODO.md §4d, S).

Measured on the live box (2026-11-30): 11,362 secure "clones" were byte-for-byte
copies of phone ciphertext that already existed — 36.9 GB of duplicates — and
every membership row had copied the ORIGINAL's thumbnail id onto itself, so
un-securing a phone photo deleted that photo's thumbnail.

S1 pins the removal: un-securing destroys only what the secure album owns.
"""

from helpers import generate_random_bytes
from conftest import USER_PASSWORD


def _register(client, filename):
    """The phone's call order: thumb blob, media blob, register-encrypted."""
    thumb_bytes = generate_random_bytes(256)
    media_bytes = generate_random_bytes(2048)
    thumb = client.upload_blob("thumbnail", thumb_bytes)["blob_id"]
    media = client.upload_blob("photo", media_bytes)["blob_id"]
    r = client.post("/api/photos/register-encrypted", json_data={
        "filename": filename,
        "mime_type": "image/jpeg",
        "media_type": "photo",
        "width": 100,
        "height": 100,
        "taken_at": "2024-03-01T00:00:00.000Z",
        "encrypted_blob_id": media,
        "encrypted_thumb_blob_id": thumb,
    })
    assert r.status_code == 201, r.text
    return {
        "photo_id": r.json()["photo_id"],
        "blob": media,
        "thumb": thumb,
        "media_bytes": media_bytes,
        "thumb_bytes": thumb_bytes,
    }


def _secure(client, name, photo):
    token = client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
    gid = client.create_secure_gallery(name)["gallery_id"]
    added = client.add_secure_gallery_item(gid, photo["blob"], token)
    return gid, token, added


def test_unsecuring_a_phone_photo_keeps_its_thumbnail_and_bytes(user_client):
    photo = _register(user_client, "s1.jpg")
    gid, token, added = _secure(user_client, "S1 remove", photo)

    r = user_client.remove_secure_gallery_item(gid, added["item_id"])
    assert r.status_code == 204, r.text

    thumb = user_client.download_blob(photo["thumb"])
    assert thumb.status_code == 200, (
        f"the original's thumbnail must survive un-securing; got {thumb.status_code}. "
        "A 404 is the pre-S1 removal deleting gi.encrypted_thumb_blob_id, which "
        "is the ORIGINAL's thumbnail id."
    )
    assert thumb.content == photo["thumb_bytes"]

    media = user_client.download_blob(photo["blob"])
    assert media.status_code == 200, media.status_code
    assert media.content == photo["media_bytes"]
