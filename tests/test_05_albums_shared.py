"""
Test 05: Shared Albums — CRUD, membership, photo management, permissions.
"""

import time

import pytest
from conftest import USER_PASSWORD
from helpers import APIClient, unique_filename, generate_random_bytes, random_username


class TestSharedAlbumCRUD:
    """Create, list, and delete shared albums."""

    def test_create_album(self, user_client):
        data = user_client.create_shared_album("My Album")
        assert "id" in data
        assert data["name"] == "My Album"

    def test_list_albums(self, user_client):
        user_client.create_shared_album("List Test Album")
        albums = user_client.list_shared_albums()
        assert isinstance(albums, list)
        assert any(a["name"] == "List Test Album" for a in albums)

    def test_delete_album(self, user_client):
        album = user_client.create_shared_album("To Delete")
        r = user_client.delete_shared_album(album["id"])
        assert r.status_code == 204

        albums = user_client.list_shared_albums()
        assert not any(a["id"] == album["id"] for a in albums)

    def test_create_multiple_albums(self, user_client):
        a1 = user_client.create_shared_album("Album One")
        a2 = user_client.create_shared_album("Album Two")
        assert a1["id"] != a2["id"]

        albums = user_client.list_shared_albums()
        names = [a["name"] for a in albums]
        assert "Album One" in names
        assert "Album Two" in names


class TestSharedAlbumMembers:
    """Album membership management."""

    def test_add_member(self, user_client, second_user_client, primary_admin):
        album = user_client.create_shared_album("Shared Album")

        # Find second user by username in sharing users list
        sharing_users = user_client.list_sharing_users()
        second_user_id = None
        for u in sharing_users:
            if u["username"] == second_user_client.username:
                second_user_id = u["id"]
                break

        if not second_user_id:
            pytest.skip("Could not find second user")

        data = user_client.add_album_member(album["id"], second_user_id)
        assert "member_id" in data

    def test_list_members(self, user_client, second_user_client, primary_admin):
        album = user_client.create_shared_album("Member List Album")

        sharing_users = user_client.list_sharing_users()
        second_user_id = None
        for u in sharing_users:
            if u["username"] == second_user_client.username:
                second_user_id = u["id"]
                break

        if second_user_id:
            user_client.add_album_member(album["id"], second_user_id)

        members = user_client.list_album_members(album["id"])
        assert isinstance(members, list)
        assert len(members) >= 1

    def test_remove_member(self, user_client, second_user_client, primary_admin):
        album = user_client.create_shared_album("Remove Member Album")

        sharing_users = user_client.list_sharing_users()
        second_user_id = None
        for u in sharing_users:
            if u["username"] == second_user_client.username:
                second_user_id = u["id"]
                break

        if second_user_id:
            user_client.add_album_member(album["id"], second_user_id)
            r = user_client.remove_album_member(album["id"], second_user_id)
            assert r.status_code == 204

    def test_non_owner_cannot_add_member(self, user_client, second_user_client):
        album = user_client.create_shared_album("Owner Only Album")

        # Try to add members as non-owner
        sharing_users = second_user_client.list_sharing_users()
        if sharing_users:
            r = second_user_client.post(
                f"/api/sharing/albums/{album['id']}/members",
                json_data={"user_id": sharing_users[0]["id"]},
            )
            assert r.status_code in (403, 404)

    def test_non_owner_cannot_delete_album(self, user_client, second_user_client):
        album = user_client.create_shared_album("Undeletable Album")
        r = second_user_client.delete_shared_album(album["id"])
        assert r.status_code in (403, 404)


class TestSharedAlbumPhotos:
    """Adding and removing photos from shared albums."""

    def test_add_photo_to_album(self, user_client):
        album = user_client.create_shared_album("Photo Album")
        photo = user_client.upload_photo(unique_filename())

        data = user_client.add_album_photo(album["id"], photo["photo_id"])
        assert "photo_id" in data

    def test_list_album_photos(self, user_client):
        album = user_client.create_shared_album("List Photos Album")
        # Use different content to avoid dedup giving the same photo_id
        p1 = user_client.upload_photo(unique_filename(), content=generate_random_bytes(256))
        p2 = user_client.upload_photo(unique_filename(), content=generate_random_bytes(256))

        user_client.add_album_photo(album["id"], p1["photo_id"])
        user_client.add_album_photo(album["id"], p2["photo_id"])

        photos = user_client.list_album_photos(album["id"])
        assert isinstance(photos, list)
        assert len(photos) >= 2

    def test_remove_photo_from_album(self, user_client):
        album = user_client.create_shared_album("Remove Photo Album")
        photo = user_client.upload_photo(unique_filename())

        added = user_client.add_album_photo(album["id"], photo["photo_id"])
        photo_entry_id = added["photo_id"]

        r = user_client.remove_album_photo(album["id"], photo_entry_id)
        assert r.status_code == 204

        photos = user_client.list_album_photos(album["id"])
        refs = [p["photo_ref"] for p in photos]
        assert photo["photo_id"] not in refs

    def test_add_duplicate_photo_is_idempotent(self, user_client):
        """Server uses INSERT OR IGNORE — duplicates are silently accepted."""
        album = user_client.create_shared_album("No Dup Album")
        photo = user_client.upload_photo(unique_filename())

        user_client.add_album_photo(album["id"], photo["photo_id"])
        r = user_client.post(
            f"/api/sharing/albums/{album['id']}/photos",
            json_data={"photo_ref": photo["photo_id"], "ref_type": "photo"},
        )
        assert r.status_code == 201

        # Should still only have one entry
        photos = user_client.list_album_photos(album["id"])
        refs = [p["photo_ref"] for p in photos]
        assert refs.count(photo["photo_id"]) == 1

    def test_member_can_add_photos(self, user_client, second_user_client, primary_admin):
        """Album members can add their own photos."""
        album = user_client.create_shared_album("Collaborative Album")

        # Find second user's ID from the sharing user list
        sharing_users = user_client.list_sharing_users()
        second_user_id = None
        for u in sharing_users:
            if u["username"] == second_user_client.username:
                second_user_id = u["id"]
                break

        if not second_user_id:
            pytest.skip("Could not find second user in sharing users list")

        user_client.add_album_member(album["id"], second_user_id)

        # Second user uploads and adds a photo
        photo = second_user_client.upload_photo(unique_filename())
        data = second_user_client.add_album_photo(album["id"], photo["photo_id"])
        assert "photo_id" in data

    def test_member_can_view_album(self, user_client, second_user_client, primary_admin):
        """Album members can list photos."""
        album = user_client.create_shared_album("Viewable Album")
        photo = user_client.upload_photo(unique_filename())
        user_client.add_album_photo(album["id"], photo["photo_id"])

        # Find second user's ID
        sharing_users = user_client.list_sharing_users()
        second_user_id = None
        for u in sharing_users:
            if u["username"] == second_user_client.username:
                second_user_id = u["id"]
                break

        if not second_user_id:
            pytest.skip("Could not find second user")

        user_client.add_album_member(album["id"], second_user_id)

        # Member should see the album in their list
        albums = second_user_client.list_shared_albums()
        album_ids = [a["id"] for a in albums]
        assert album["id"] in album_ids


class TestSharedAlbumEdgeCases:
    """Edge cases for shared albums."""

    def test_delete_album_with_photos(self, user_client):
        """Deleting an album should not delete the photos themselves."""
        album = user_client.create_shared_album("Delete With Photos")
        photo = user_client.upload_photo(unique_filename())
        user_client.add_album_photo(album["id"], photo["photo_id"])

        user_client.delete_shared_album(album["id"])

        # Photo should still exist
        photos = user_client.list_photos()
        ids = [p["id"] for p in photos["photos"]]
        assert photo["photo_id"] in ids

    def test_remove_photo_from_album(self, user_client):
        """Removing a photo from the album should work cleanly."""
        album = user_client.create_shared_album("Photo Remove Album")
        photo = user_client.upload_photo(unique_filename())
        added = user_client.add_album_photo(album["id"], photo["photo_id"])

        # Remove uses the album-internal photo entry ID, not the photo_ref
        entry_id = added["photo_id"]
        r = user_client.remove_album_photo(album["id"], entry_id)
        assert r.status_code in (200, 204)

        # Album photo list should no longer include the photo
        photos = user_client.list_album_photos(album["id"])
        ids = [p["id"] for p in photos]
        assert entry_id not in ids


# ── Q12: member media access + owner/adder removal (TODO.md §2b Q12) ────────


def _user_id(client: APIClient, username: str) -> str:
    for u in client.list_sharing_users():
        if u["username"] == username:
            return u["id"]
    raise AssertionError(f"user {username} not in /api/sharing/users")


def _wait_ok(client: APIClient, path: str, timeout: float = 30.0):
    """Thumbnails are generated in the background — wait for the OWNER's copy."""
    deadline = time.time() + timeout
    while True:
        r = client.get(path)
        if r.status_code == 200 or time.time() > deadline:
            return r
        time.sleep(0.5)


@pytest.fixture
def shared(user_client, second_user_client, primary_server, primary_admin):
    """Owner (user_client) shares one photo with a member; a stranger exists too."""
    stranger_name = random_username("stranger_")
    primary_admin.admin_create_user(stranger_name, USER_PASSWORD, role="user")
    stranger = APIClient(primary_server.base_url)
    stranger.login(stranger_name, USER_PASSWORD)
    stranger.username = stranger_name

    album = user_client.create_shared_album("Q12 Album")
    photo = user_client.upload_photo(unique_filename())
    entry = user_client.add_album_photo(album["id"], photo["photo_id"])
    member_id = _user_id(user_client, second_user_client.username)
    user_client.add_album_member(album["id"], member_id)
    return {
        "owner": user_client,
        "member": second_user_client,
        "member_id": member_id,
        "stranger": stranger,
        "album": album["id"],
        "photo": photo["photo_id"],
        "entry": entry["photo_id"],
    }


class TestSharedAlbumMemberAccess:
    def test_member_downloads_owners_file_and_thumb(self, shared):
        owner, member, pid = shared["owner"], shared["member"], shared["photo"]
        own_file = owner.get_photo_file(pid)
        assert own_file.status_code == 200
        r = member.get_photo_file(pid)
        assert r.status_code == 200, r.text
        assert r.content == own_file.content

        own_thumb = _wait_ok(owner, f"/api/photos/{pid}/thumb")
        assert own_thumb.status_code == 200
        r = member.get(f"/api/photos/{pid}/thumbnail")
        assert r.status_code == 200, r.text
        assert r.content == own_thumb.content

    def test_listing_carries_grid_fields_and_permissions(self, shared):
        listed = shared["member"].list_album_photos(shared["album"])
        assert [p["photo_ref"] for p in listed] == [shared["photo"]]
        row = listed[0]
        for key in ("filename", "mime_type", "media_type", "width", "height", "owner_user_id"):
            assert key in row, key
        assert row["added_by_username"] == shared["owner"].username
        assert row["can_remove"] is False  # member, not the adder
        assert shared["owner"].list_album_photos(shared["album"])[0]["can_remove"] is True

    def test_stranger_gets_404_not_403(self, shared):
        r = shared["stranger"].get_photo_file(shared["photo"])
        assert r.status_code == 404
        assert shared["stranger"].get(f"/api/photos/{shared['photo']}/thumb").status_code == 404

    def test_member_cannot_reach_owner_only_routes(self, shared):
        # View + download only: the original source file stays owner-only.
        r = shared["member"].get(f"/api/photos/{shared['photo']}/source-file")
        assert r.status_code == 404

    def test_removed_member_loses_access(self, shared):
        shared["owner"].remove_album_member(shared["album"], shared["member_id"])
        assert shared["member"].get_photo_file(shared["photo"]).status_code == 404

    def test_secured_photo_is_withdrawn(self, shared):
        owner = shared["owner"]
        gallery = owner.create_secure_gallery("Q12 Secure")
        token = owner.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
        owner.add_secure_gallery_item(gallery["gallery_id"], shared["photo"], token)

        assert shared["member"].get_photo_file(shared["photo"]).status_code == 404
        assert shared["member"].list_album_photos(shared["album"]) == []
        albums = {a["id"]: a for a in shared["member"].list_shared_albums()}
        assert albums[shared["album"]]["photo_count"] == 0

    def test_secure_photo_cannot_be_added(self, user_client):
        album = user_client.create_shared_album("Q12 No Secure")
        photo = user_client.upload_photo(unique_filename())
        gallery = user_client.create_secure_gallery("Q12 Secure 2")
        token = user_client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
        user_client.add_secure_gallery_item(gallery["gallery_id"], photo["photo_id"], token)
        r = user_client.post(
            f"/api/sharing/albums/{album['id']}/photos",
            json_data={"photo_ref": photo["photo_id"], "ref_type": "photo"},
        )
        assert r.status_code == 400, r.text
        assert user_client.list_album_photos(album["id"]) == []

    def test_blob_ref_is_refused(self, user_client):
        album = user_client.create_shared_album("Q12 No Blob")
        blob = user_client.upload_blob("photo")
        r = user_client.post(
            f"/api/sharing/albums/{album['id']}/photos",
            json_data={"photo_ref": blob["blob_id"], "ref_type": "blob"},
        )
        assert r.status_code == 400, r.text


class TestSharedAlbumRemoveRule:
    def test_member_cannot_remove_owners_photo(self, shared):
        r = shared["member"].remove_album_photo(shared["album"], shared["entry"])
        assert r.status_code == 403
        assert len(shared["owner"].list_album_photos(shared["album"])) == 1

    def test_adder_removes_own_and_owner_removes_any(self, shared):
        member = shared["member"]
        mine = member.upload_photo(unique_filename())
        added = member.add_album_photo(shared["album"], mine["photo_id"])
        listed = {p["id"]: p for p in member.list_album_photos(shared["album"])}
        assert listed[added["photo_id"]]["can_remove"] is True
        # The owner sees (and can fetch) the member's contribution.
        assert shared["owner"].get_photo_file(mine["photo_id"]).status_code == 200

        assert member.remove_album_photo(shared["album"], added["photo_id"]).status_code == 204
        assert shared["owner"].remove_album_photo(shared["album"], shared["entry"]).status_code == 204
        assert shared["owner"].list_album_photos(shared["album"]) == []
        # Removing from the album never touches the photo itself.
        assert shared["owner"].get_photo_file(shared["photo"]).status_code == 200

    def test_remove_unknown_entry_is_404(self, shared):
        r = shared["owner"].remove_album_photo(shared["album"], "no-such-entry")
        assert r.status_code == 404


# ── Q12b: leave, cover, batch add (TODO.md §2b Q12b) ────────────────────────


def _batch(client: APIClient, album_id: str, refs: list):
    return client.post(
        f"/api/sharing/albums/{album_id}/photos/batch",
        json_data={"photo_refs": refs},
    )


class TestSharedAlbumLeave:
    def test_member_leaves_and_their_photos_are_hidden(self, shared):
        owner, member = shared["owner"], shared["member"]
        mine = member.upload_photo(unique_filename())
        member.add_album_photo(shared["album"], mine["photo_id"])
        assert len(owner.list_album_photos(shared["album"])) == 2

        r = member.remove_album_member(shared["album"], shared["member_id"])
        assert r.status_code == 204, r.text

        # Gone for the leaver...
        assert member.get(f"/api/sharing/albums/{shared['album']}/photos").status_code == 403
        assert shared["album"] not in {a["id"] for a in member.list_shared_albums()}
        assert member.get_photo_file(shared["photo"]).status_code == 404
        # ...and the leaver's photo is hidden from the album (rule 3), not deleted.
        assert [p["photo_ref"] for p in owner.list_album_photos(shared["album"])] == [shared["photo"]]
        assert owner.get_photo_file(mine["photo_id"]).status_code == 404
        assert member.get_photo_file(mine["photo_id"]).status_code == 200

    def test_owner_cannot_leave_own_album(self, shared):
        owner = shared["owner"]
        r = owner.remove_album_member(shared["album"], _user_id(shared["member"], owner.username))
        assert r.status_code == 400, r.text
        assert shared["album"] in {a["id"] for a in owner.list_shared_albums()}

    def test_member_cannot_remove_another_member(self, shared):
        stranger = shared["stranger"]
        stranger_id = _user_id(shared["owner"], stranger.username)
        shared["owner"].add_album_member(shared["album"], stranger_id)
        r = shared["member"].remove_album_member(shared["album"], stranger_id)
        assert r.status_code == 403, r.text
        assert stranger_id in {m["user_id"] for m in shared["owner"].list_album_members(shared["album"])}

    def test_non_member_cannot_leave(self, shared):
        stranger = shared["stranger"]
        stranger_id = _user_id(shared["owner"], stranger.username)
        r = stranger.remove_album_member(shared["album"], stranger_id)
        assert r.status_code == 403, r.text


class TestSharedAlbumCover:
    def test_cover_is_first_listed_photo(self, shared):
        owner, member = shared["owner"], shared["member"]
        mine = member.upload_photo(unique_filename())
        member.add_album_photo(shared["album"], mine["photo_id"])
        first = owner.list_album_photos(shared["album"])[0]["photo_ref"]
        for client in (owner, member):
            albums = {a["id"]: a for a in client.list_shared_albums()}
            assert albums[shared["album"]]["cover_photo_ref"] == first

    def test_empty_album_has_no_cover(self, user_client):
        album = user_client.create_shared_album("Q12b Empty")
        albums = {a["id"]: a for a in user_client.list_shared_albums()}
        assert "cover_photo_ref" in albums[album["id"]]
        assert albums[album["id"]]["cover_photo_ref"] is None


class TestSharedAlbumBatchAdd:
    def test_counts_added_already_and_refused(self, shared):
        owner, member, album = shared["owner"], shared["member"], shared["album"]
        a = owner.upload_photo(unique_filename())["photo_id"]
        b = owner.upload_photo(unique_filename())["photo_id"]
        secured = owner.upload_photo(unique_filename())["photo_id"]
        gallery = owner.create_secure_gallery("Q12b Secure")
        token = owner.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
        owner.add_secure_gallery_item(gallery["gallery_id"], secured, token)
        theirs = member.upload_photo(unique_filename())["photo_id"]

        r = _batch(owner, album, [a, b, a, shared["photo"], secured, theirs, "no-such-photo"])
        assert r.status_code == 200, r.text
        body = r.json()
        assert body["added"] == 2
        assert body["already"] == 1  # shared["photo"] was in the album
        refused = {x["photo_ref"]: x["reason"] for x in body["refused"]}
        # A missing id and someone else's photo answer the same (no oracle).
        assert refused == {secured: "secure", theirs: "not_owned", "no-such-photo": "not_owned"}

        listed = {p["photo_ref"]: p for p in owner.list_album_photos(album)}
        assert set(listed) == {shared["photo"], a, b}
        assert listed[a]["added_by_username"] == owner.username

        # A member batch-adds their own; it lands as theirs.
        r = _batch(member, album, [theirs])
        assert r.status_code == 200 and r.json()["added"] == 1
        listed = {p["photo_ref"]: p for p in member.list_album_photos(album)}
        assert listed[theirs]["can_remove"] is True

    def test_refuses_empty_and_oversized(self, user_client):
        album = user_client.create_shared_album("Q12b Limits")
        assert _batch(user_client, album["id"], []).status_code == 400
        assert _batch(user_client, album["id"], [f"x{i}" for i in range(501)]).status_code == 400
        assert user_client.list_album_photos(album["id"]) == []

    def test_stranger_is_forbidden(self, shared):
        pid = shared["stranger"].upload_photo(unique_filename())["photo_id"]
        r = _batch(shared["stranger"], shared["album"], [pid])
        assert r.status_code == 403, r.text
        assert pid not in {p["photo_ref"] for p in shared["owner"].list_album_photos(shared["album"])}
