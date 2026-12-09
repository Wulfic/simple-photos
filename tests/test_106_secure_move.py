"""
Test 106: secure albums hold the user's photo, not a copy of it (TODO.md §4d, S).

Measured on the live box (2026-11-30): 11,362 secure "clones" were byte-for-byte
copies of phone ciphertext that already existed — 36.9 GB of duplicates — and
every membership row had copied the ORIGINAL's thumbnail id onto itself, so
un-securing a phone photo deleted that photo's thumbnail.

S1 pins the removal: un-securing destroys only what the secure album owns.

L1 (migration 048): every secured photo also has a row in its owner's Secure Gallery
(`lib-<user_id>`), so removing it from an ALBUM keeps it secure; "Move out of Secure"
(removing the library row) drops every membership and returns it. These tests removed
only the album row and expected the photo back — red since L1 (TODO.md R2, session 42).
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


def _library_item(client, token, photo):
    """(library id, the photo's membership id in it)."""
    libs = [g for g in client.list_secure_galleries()["galleries"] if g["kind"] == "library"]
    assert len(libs) == 1, libs
    items = client.list_secure_gallery_items(libs[0]["id"], token)["items"]
    mine = [i["id"] for i in items if i["blob_id"] == photo["blob"]]
    assert len(mine) == 1, f"the photo must have exactly one Secure Gallery row: {items}"
    return libs[0]["id"], mine[0]


def _move_out_of_secure(client, token, photo):
    lib, item = _library_item(client, token, photo)
    r = client.remove_secure_gallery_item(lib, item)
    assert r.status_code == 204, r.text


def _assert_still_secure(client, photo):
    assert client.download_blob(photo["blob"]).status_code == 401, \
        "removed from an album only — the Secure Gallery must still hold it (L1)"
    assert photo["photo_id"] not in _encrypted_sync_ids(client)


def test_unsecuring_a_phone_photo_keeps_its_thumbnail_and_bytes(user_client):
    photo = _register(user_client, "s1.jpg")
    gid, token, added = _secure(user_client, "S1 remove", photo)

    r = user_client.remove_secure_gallery_item(gid, added["item_id"])
    assert r.status_code == 204, r.text
    _assert_still_secure(user_client, photo)
    _move_out_of_secure(user_client, token, photo)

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


# ── S2: a secure add MOVES the photo; nothing is copied ──────────────────────


def _encrypted_sync_ids(client):
    """Every id in the regular (encrypted-mode) gallery feed, all pages."""
    ids, cursor = set(), None
    while True:
        params = {"limit": 500}
        if cursor:
            params["after"] = cursor
        r = client.get("/api/photos/encrypted-sync", params=params)
        r.raise_for_status()
        body = r.json()
        ids.update(p["id"] for p in body["photos"])
        cursor = body.get("next_cursor")
        if not cursor:
            return ids


def test_securing_a_phone_photo_copies_nothing(user_client):
    photo = _register(user_client, "s2-move.jpg")
    gid, token, added = _secure(user_client, "S2 move", photo)

    assert added.get("moved") is True, added
    assert added["new_blob_id"] == photo["blob"], (
        "a moved item publishes the photo's OWN blob; a different id means the "
        f"add produced a copy: {added}"
    )

    # The bytes the album serves ARE the original's, behind the unlock token.
    gated = user_client.download_blob(photo["blob"])
    assert gated.status_code == 401, gated.status_code
    served = user_client.download_blob(photo["blob"], gallery_token=token)
    assert served.status_code == 200
    assert served.content == photo["media_bytes"]

    items = user_client.list_secure_gallery_items(gid, token)["items"]
    assert [i["blob_id"] for i in items] == [photo["blob"]]
    assert items[0]["encrypted_thumb_blob_id"] == photo["thumb"]

    assert photo["photo_id"] not in _encrypted_sync_ids(user_client), \
        "a secured photo must still leave the regular gallery"


def test_a_secured_photo_cannot_be_trashed_or_deleted_behind_the_album(user_client):
    photo = _register(user_client, "s2-guard.jpg")
    gid, token, added = _secure(user_client, "S2 guard", photo)

    trash = user_client.post(f"/api/blobs/{photo['blob']}/trash", json_data={
        "filename": "s2-guard.jpg", "mime_type": "image/jpeg",
        "thumbnail_blob_id": photo["thumb"],
    })
    assert trash.status_code == 409, (trash.status_code, trash.text)
    delete = user_client.delete_blob(photo["blob"])
    assert delete.status_code == 409, (delete.status_code, delete.text)
    delete_thumb = user_client.delete_blob(photo["thumb"])
    assert delete_thumb.status_code == 409, (delete_thumb.status_code, delete_thumb.text)

    # Nothing was destroyed: the album still serves the photo.
    served = user_client.download_blob(photo["blob"], gallery_token=token)
    assert served.status_code == 200 and served.content == photo["media_bytes"]

    # Out of the album it is still secure (L1), and the refusal says how to get it out.
    assert user_client.remove_secure_gallery_item(gid, added["item_id"]).status_code == 204
    trash = user_client.post(f"/api/blobs/{photo['blob']}/trash", json_data={
        "filename": "s2-guard.jpg", "mime_type": "image/jpeg",
        "thumbnail_blob_id": photo["thumb"],
    })
    assert trash.status_code == 409, (trash.status_code, trash.text)
    assert "Move out of Secure" in trash.json()["error"], trash.text

    # Moved out of Secure it is an ordinary photo again — trash works.
    _move_out_of_secure(user_client, token, photo)
    trash = user_client.post(f"/api/blobs/{photo['blob']}/trash", json_data={
        "filename": "s2-guard.jpg", "mime_type": "image/jpeg",
        "thumbnail_blob_id": photo["thumb"],
    })
    assert trash.status_code == 200, (trash.status_code, trash.text)


def test_removing_a_moved_photo_returns_it_intact(user_client):
    photo = _register(user_client, "s2-remove.jpg")
    gid, token, added = _secure(user_client, "S2 remove", photo)
    assert photo["photo_id"] not in _encrypted_sync_ids(user_client)

    assert user_client.remove_secure_gallery_item(gid, added["item_id"]).status_code == 204
    _assert_still_secure(user_client, photo)
    _move_out_of_secure(user_client, token, photo)

    assert photo["photo_id"] in _encrypted_sync_ids(user_client)
    media = user_client.download_blob(photo["blob"])
    assert media.status_code == 200 and media.content == photo["media_bytes"]
    thumb = user_client.download_blob(photo["thumb"])
    assert thumb.status_code == 200 and thumb.content == photo["thumb_bytes"]


def test_two_albums_share_the_moved_photo_and_the_library_outlives_both(user_client):
    photo = _register(user_client, "s2-two.jpg")
    gid_a, token, first = _secure(user_client, "S2 A", photo)
    gid_b = user_client.create_secure_gallery("S2 B")["gallery_id"]
    second = user_client.add_secure_gallery_item(gid_b, photo["blob"], token)
    assert second["new_blob_id"] == first["new_blob_id"] == photo["blob"]
    assert second.get("adopted") is True

    assert user_client.remove_secure_gallery_item(gid_a, first["item_id"]).status_code == 204
    assert photo["photo_id"] not in _encrypted_sync_ids(user_client), \
        "still in album B — must stay hidden"
    served = user_client.download_blob(photo["blob"], gallery_token=token)
    assert served.status_code == 200 and served.content == photo["media_bytes"]

    assert user_client.remove_secure_gallery_item(gid_b, second["item_id"]).status_code == 204
    _assert_still_secure(user_client, photo)
    served = user_client.download_blob(photo["blob"], gallery_token=token)
    assert served.status_code == 200 and served.content == photo["media_bytes"]

    _move_out_of_secure(user_client, token, photo)
    assert photo["photo_id"] in _encrypted_sync_ids(user_client)
    media = user_client.download_blob(photo["blob"])
    assert media.status_code == 200 and media.content == photo["media_bytes"]


def test_moving_out_of_secure_drops_every_album_membership(user_client):
    photo = _register(user_client, "l1-out.jpg")
    gid_a, token, _ = _secure(user_client, "L1 A", photo)
    gid_b = user_client.create_secure_gallery("L1 B")["gallery_id"]
    user_client.add_secure_gallery_item(gid_b, photo["blob"], token)

    _move_out_of_secure(user_client, token, photo)

    for gid in (gid_a, gid_b):
        assert user_client.list_secure_gallery_items(gid, token)["items"] == [], gid
    assert photo["photo_id"] in _encrypted_sync_ids(user_client)
    media = user_client.download_blob(photo["blob"])
    assert media.status_code == 200 and media.content == photo["media_bytes"]


# ── N3a: the album list carries each album's cover ───────────────────────────


def test_the_album_list_names_each_albums_cover(user_client):
    """Clients used to fetch an album's FULL item list just to draw its cover —
    6 MB for the live main album, on every open (TODO §4e). The cover now comes
    with the list, and it must be exactly the album's first tile."""
    a = _register(user_client, "n3a-a.jpg")
    b = _register(user_client, "n3a-b.jpg")
    gid, token, _ = _secure(user_client, "N3a covers", a)
    user_client.add_secure_gallery_item(gid, b["blob"], token)
    empty = user_client.create_secure_gallery("N3a empty")["gallery_id"]

    galleries = {g["id"]: g for g in user_client.list_secure_galleries()["galleries"]}
    first = user_client.list_secure_gallery_items(gid, token)["items"][0]
    g = galleries[gid]
    assert g["item_count"] == 2
    assert g["cover_blob_id"] == first["blob_id"], (g, first)
    assert g["cover_thumb_blob_id"] == first["encrypted_thumb_blob_id"], (g, first)
    assert g["cover_media_type"] == "photo"
    assert "cover_crop_metadata" in g

    e = galleries[empty]
    assert e["item_count"] == 0
    assert e["cover_blob_id"] is None and e["cover_thumb_blob_id"] is None

    # Naming the cover hands out ids, never bytes: they stay behind the token.
    assert user_client.download_blob(g["cover_thumb_blob_id"]).status_code == 401
