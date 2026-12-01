"""
Test 106: the Secure Gallery (L1, TODO.md §4f; migration 048).

Owner, 2026-12-01: import from the regular gallery INTO an always-present
Secure Gallery; custom secure albums are subsets of it. Removing a photo from
an album, or deleting an album, must leave it secure. Only removing it from the
Secure Gallery ("Move out of Secure") returns it to the main gallery.

Drives the real handlers; the unit tests in ``gallery/secure_library.rs`` pin
the SQL primitives and the migration backfill.
"""

import pytest

from helpers import generate_random_bytes, secure_blob_id_set
from conftest import USER_PASSWORD


def _token(client) -> str:
    return client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]


def _galleries(client):
    return client.list_secure_galleries()["galleries"]


def _library(client) -> dict:
    libs = [g for g in _galleries(client) if g["kind"] == "library"]
    assert len(libs) == 1, f"exactly one Secure Gallery expected, got {libs}"
    return libs[0]


def _add(client, gallery_id, blob_id, token):
    return client.post(
        f"/api/galleries/secure/{gallery_id}/items",
        json_data={"blob_id": blob_id},
        headers={"x-gallery-token": token},
    )


def _items(client, gallery_id, token):
    return client.list_secure_gallery_items(gallery_id, token).get("items", [])


def _photo(client) -> str:
    # Byte-distinct per call: ingest dedups identical bytes into one row.
    return client.upload_blob("photo", content=generate_random_bytes(4096))["blob_id"]


@pytest.fixture
def lib(user_client):
    return {"token": _token(user_client), "library": _library(user_client)}


class TestSecureGalleryExists:
    def test_listed_first_even_with_nothing_secured(self, user_client, lib):
        galleries = _galleries(user_client)
        assert galleries[0]["kind"] == "library"
        assert galleries[0]["name"] == "Secure Gallery"
        assert all(g["kind"] == "album" for g in galleries[1:])

    def test_cannot_be_deleted(self, user_client, lib):
        r = user_client.delete_secure_gallery(lib["library"]["id"])
        assert r.status_code == 409, r.text
        assert _library(user_client)["id"] == lib["library"]["id"]


class TestImportAndAlbums:
    def test_import_into_the_secure_gallery_hides_from_main(self, user_client, lib):
        blob = _photo(user_client)
        r = _add(user_client, lib["library"]["id"], blob, lib["token"])
        assert r.status_code == 201, r.text
        assert blob in secure_blob_id_set(user_client)
        assert len(_items(user_client, lib["library"]["id"], lib["token"])) >= 1

    def test_adding_to_an_album_also_secures_it_in_the_secure_gallery(self, user_client, lib):
        album = user_client.create_secure_gallery("L1 direct")["gallery_id"]
        blob = _photo(user_client)
        r = _add(user_client, album, blob, lib["token"])
        assert r.status_code == 201, r.text
        published = r.json()["new_blob_id"]
        lib_ids = {i["blob_id"] for i in _items(user_client, lib["library"]["id"], lib["token"])}
        assert published in lib_ids, "an album add must also put the photo in the Secure Gallery"

    def test_add_from_secure_gallery_to_album_adopts(self, user_client, lib):
        blob = _photo(user_client)
        first = _add(user_client, lib["library"]["id"], blob, lib["token"]).json()
        album = user_client.create_secure_gallery("L1 subset")["gallery_id"]
        # Clients hand back the id the feed published.
        r = _add(user_client, album, first["new_blob_id"], lib["token"])
        assert r.status_code == 201, r.text
        assert r.json().get("adopted") is True
        assert r.json()["new_blob_id"] == first["new_blob_id"]


class TestRemovalKeepsItSecure:
    @pytest.fixture
    def in_album(self, user_client, lib):
        album = user_client.create_secure_gallery("L1 remove")["gallery_id"]
        blob = _photo(user_client)
        added = _add(user_client, album, blob, lib["token"]).json()
        return {**lib, "album": album, "blob": blob, "item": added["item_id"],
                "published": added["new_blob_id"]}

    def test_remove_from_album_keeps_it_in_the_secure_gallery(self, user_client, in_album):
        f = in_album
        r = user_client.remove_secure_gallery_item(f["album"], f["item"])
        assert r.status_code == 204, r.text
        assert _items(user_client, f["album"], f["token"]) == []
        lib_ids = {i["blob_id"] for i in _items(user_client, f["library"]["id"], f["token"])}
        assert f["published"] in lib_ids
        assert f["blob"] in secure_blob_id_set(user_client), "must stay hidden from the main gallery"

    def test_delete_album_keeps_its_photos_secure(self, user_client, in_album):
        f = in_album
        r = user_client.delete_secure_gallery(f["album"])
        assert r.status_code == 204, r.text
        assert f["album"] not in {g["id"] for g in _galleries(user_client)}
        lib_ids = {i["blob_id"] for i in _items(user_client, f["library"]["id"], f["token"])}
        assert f["published"] in lib_ids
        assert f["blob"] in secure_blob_id_set(user_client)

    def test_move_out_of_secure_removes_every_membership(self, user_client, in_album):
        f = in_album
        lib_item = next(
            i for i in _items(user_client, f["library"]["id"], f["token"])
            if i["blob_id"] == f["published"]
        )
        r = user_client.remove_secure_gallery_item(f["library"]["id"], lib_item["id"])
        assert r.status_code == 204, r.text
        assert _items(user_client, f["album"], f["token"]) == [], "album row must go too"
        assert f["blob"] not in secure_blob_id_set(user_client), "back in the main gallery"

    def test_move_into_or_out_of_the_secure_gallery_is_refused(self, user_client, in_album):
        f = in_album
        r = user_client.move_secure_gallery_item(f["album"], f["item"], f["library"]["id"])
        assert r.status_code == 409, r.text

    def test_crop_applies_to_every_membership(self, user_client, in_album):
        f = in_album
        crop = '{"x":0.1,"y":0.1,"width":0.5,"height":0.5}'
        r = user_client.put(
            f"/api/galleries/secure/{f['album']}/items/{f['item']}/crop",
            json_data={"crop_metadata": crop},
        )
        assert r.status_code == 200, r.text
        lib_item = next(
            i for i in _items(user_client, f["library"]["id"], f["token"])
            if i["blob_id"] == f["published"]
        )
        assert lib_item["crop_metadata"] == crop
