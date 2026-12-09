"""
Test 120: rename a secure album and choose its cover (Q4).

`PATCH /api/galleries/secure/{id}` `{name?, cover_item_id?}`. The rules are
unit-tested on `update_secure_gallery` (server/src/gallery/secure.rs); this pins
the ROUTE: it is mounted, authenticated, owner-scoped, refuses the Secure Gallery
itself, and the album list publishes the chosen cover.
"""

import pytest

from helpers import generate_random_bytes
from conftest import USER_PASSWORD


@pytest.fixture
def two_item_album(user_client):
    """(gallery_id, token, items) — a custom secure album holding two photos."""
    gallery = user_client.create_secure_gallery("Q4 cover album")
    gid = gallery["gallery_id"]
    token = user_client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
    for _ in range(2):
        blob = user_client.upload_blob("photo", generate_random_bytes(1024))
        user_client.add_secure_gallery_item(gid, blob["blob_id"], token)
    items = user_client.list_secure_gallery_items(gid, token)["items"]
    assert len(items) == 2
    return gid, token, items


def _listed(client, gid):
    return next(g for g in client.list_secure_galleries()["galleries"] if g["id"] == gid)


class TestSecureAlbumUpdate:
    def test_cover_is_published_and_cleared(self, user_client, two_item_album):
        gid, _, items = two_item_album
        first = _listed(user_client, gid)["cover_blob_id"]
        other = next(i for i in items if i["blob_id"] != first)

        r = user_client.patch(f"/api/galleries/secure/{gid}", json_data={"cover_item_id": other["id"]})
        assert r.status_code == 200, r.text
        assert _listed(user_client, gid)["cover_blob_id"] == other["blob_id"]

        r = user_client.patch(f"/api/galleries/secure/{gid}", json_data={"cover_item_id": None})
        assert r.status_code == 200, r.text
        assert _listed(user_client, gid)["cover_blob_id"] == first

    def test_rename_keeps_the_cover(self, user_client, two_item_album):
        gid, _, items = two_item_album
        user_client.patch(f"/api/galleries/secure/{gid}", json_data={"cover_item_id": items[1]["id"]})
        r = user_client.patch(f"/api/galleries/secure/{gid}", json_data={"name": "  Renamed  "})
        assert r.status_code == 200, r.text
        listed = _listed(user_client, gid)
        assert listed["name"] == r.json()["name"] == "Renamed"
        assert listed["cover_blob_id"] == items[1]["blob_id"]

    def test_a_cover_from_another_album_is_refused(self, user_client, two_item_album):
        gid, token, _ = two_item_album
        other = user_client.create_secure_gallery("Q4 other")["gallery_id"]
        blob = user_client.upload_blob("photo", generate_random_bytes(1024))
        user_client.add_secure_gallery_item(other, blob["blob_id"], token)
        foreign = user_client.list_secure_gallery_items(other, token)["items"][0]["id"]
        r = user_client.patch(f"/api/galleries/secure/{gid}", json_data={"cover_item_id": foreign})
        assert r.status_code == 400, r.text

    def test_the_secure_gallery_itself_is_refused(self, user_client):
        library = next(
            g for g in user_client.list_secure_galleries()["galleries"] if g["kind"] == "library"
        )
        r = user_client.patch(f"/api/galleries/secure/{library['id']}", json_data={"name": "Nope"})
        assert r.status_code == 409, r.text

    def test_another_users_album_is_not_found(self, user_client, second_user_client, two_item_album):
        gid, _, _ = two_item_album
        r = second_user_client.patch(f"/api/galleries/secure/{gid}", json_data={"name": "Mine"})
        assert r.status_code == 404, r.text
        assert _listed(user_client, gid)["name"] == "Q4 cover album"

    def test_an_empty_body_is_refused(self, user_client, two_item_album):
        gid, _, _ = two_item_album
        r = user_client.patch(f"/api/galleries/secure/{gid}", json_data={})
        assert r.status_code == 400, r.text
