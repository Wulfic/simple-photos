"""
Test 111: secure Save Copy (V5, TODO.md §4h).

Owner, 2026-12-02: a secure edit behaves exactly like a regular edit, except any
saved copy lands in the Secure Gallery + the original's secure albums, never the
regular library.

Drives the real `POST /api/galleries/secure/{id}/items/{item_id}/duplicate`. The
unit tests in ``gallery/secure_library.rs`` pin the membership SQL and the
"never eligible for the main feed" property against the shared predicate.
"""

import pytest

from conftest import USER_PASSWORD
from helpers import unique_filename


def _token(client) -> str:
    return client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]


def _library_id(client) -> str:
    libs = [g for g in client.list_secure_galleries()["galleries"] if g["kind"] == "library"]
    assert len(libs) == 1, libs
    return libs[0]["id"]


def _add(client, gallery_id, blob_id, token):
    r = client.post(
        f"/api/galleries/secure/{gallery_id}/items",
        json_data={"blob_id": blob_id},
        headers={"x-gallery-token": token},
    )
    assert r.status_code == 201, r.text
    return r.json()


def _copy(client, gallery_id, item_id, token, crop=None):
    body = {"crop_metadata": crop} if crop else {}
    headers = {"x-gallery-token": token} if token else {}
    return client.post(
        f"/api/galleries/secure/{gallery_id}/items/{item_id}/duplicate",
        json_data=body,
        headers=headers,
    )


def _item_blob_ids(client, gallery_id, token):
    return {i["blob_id"] for i in client.list_secure_gallery_items(gallery_id, token).get("items", [])}


def _membership_ids(client, gallery_id, token):
    # Membership ids, not published blob ids: the published id of a freshly
    # uploaded photo flips from its photo id to its encrypted blob id when the
    # background encryption pass reaches it, mid-test.
    return {i["id"] for i in client.list_secure_gallery_items(gallery_id, token).get("items", [])}


def _main_photo_ids(client):
    return {p["id"] for p in client.list_photos()["photos"]}


@pytest.fixture
def secured(user_client):
    """A real JPEG secured into one album (and so the Secure Gallery)."""
    token = _token(user_client)
    album = user_client.create_secure_gallery("V5 copy")["gallery_id"]
    other = user_client.create_secure_gallery("V5 not holding it")["gallery_id"]
    photo_id = user_client.upload_photo(unique_filename())["photo_id"]
    added = _add(user_client, album, photo_id, token)
    return {
        "token": token,
        "album": album,
        "other": other,
        "library": _library_id(user_client),
        "photo_id": photo_id,
        "item": added["item_id"],
    }


class TestSecureSaveCopy:
    def test_copy_lands_in_secure_gallery_and_the_originals_albums_only(self, user_client, secured):
        s = secured
        r = _copy(user_client, s["album"], s["item"], s["token"],
                  crop='{"x":0.1,"y":0.1,"width":0.5,"height":0.5}')
        assert r.status_code == 201, r.text
        body = r.json()
        assert body["photo_id"] != s["photo_id"]
        assert body["filename"].startswith("Copy of ")
        assert {g["gallery_id"] for g in body["galleries"]} == {s["album"], s["library"]}

        assert body["blob_id"] in _item_blob_ids(user_client, s["album"], s["token"])
        assert body["blob_id"] in _item_blob_ids(user_client, s["library"], s["token"])
        assert body["blob_id"] not in _item_blob_ids(user_client, s["other"], s["token"])

    def test_copy_never_appears_in_the_main_gallery(self, user_client, secured):
        s = secured
        r = _copy(user_client, s["album"], s["item"], s["token"])
        assert r.status_code == 201, r.text
        copy_id = r.json()["photo_id"]
        main = _main_photo_ids(user_client)
        assert copy_id not in main, "a secure copy leaked into the regular library"
        assert s["photo_id"] not in main

    def test_regular_duplicate_still_lands_in_the_main_gallery(self, user_client):
        photo_id = user_client.upload_photo(unique_filename())["photo_id"]
        dup = user_client.duplicate_photo(photo_id)
        assert dup["id"] in _main_photo_ids(user_client)


class TestSecureSaveCopyGuards:
    def test_no_token_is_refused_and_nothing_is_created(self, user_client, secured):
        s = secured
        before = _membership_ids(user_client, s["library"], s["token"])
        r = _copy(user_client, s["album"], s["item"], token=None)
        assert r.status_code == 401, r.text
        assert _membership_ids(user_client, s["library"], s["token"]) == before

    def test_garbage_token_is_refused(self, user_client, secured):
        s = secured
        r = _copy(user_client, s["album"], s["item"], token="sec_1_deadbeef")
        assert r.status_code == 401, r.text

    def test_another_users_item_is_not_found(self, user_client, second_user_client, secured):
        s = secured
        their_token = _token(second_user_client)
        r = _copy(second_user_client, s["album"], s["item"], their_token)
        assert r.status_code == 404, r.text

    def test_item_named_under_the_wrong_gallery_is_not_found(self, user_client, secured):
        s = secured
        r = _copy(user_client, s["other"], s["item"], s["token"])
        assert r.status_code == 404, r.text
