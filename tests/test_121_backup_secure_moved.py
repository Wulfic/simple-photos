"""
Test 121: secured (moved) photos survive a backup and a restore (TODO.md §2, F14/F15).

Since S2 (migration 044) securing a photo MOVES it: the membership row points at the
user's own photo and nothing is copied. The backup sync was written for the clone era,
where the original was a redundant shadow of the secure copy, so it:

* never sent a secured photo's row (F14) — after a restore, "remove from secure album"
  has no photo to give back;
* on the backup, "retroactively purged" any photo that became secure after it was
  backed up — the 044 trigger kept the row, but the files were unlinked anyway;
* hid secure ids from its own delta lists, so the primary re-sent every secure item on
  every sync (F15);
* dropped `shared_album_photos.added_by_user_id` (migration 054), so after a restore
  only album owners could remove photos.
"""

import pytest

from conftest import USER_PASSWORD
from helpers import APIClient, generate_test_jpeg, trigger_and_wait, unique_filename
from test_100_backup_sync_encrypted_rows import (
    _recover_fresh_primary,
    _register_like_android,
)


def _sync_ok(primary_admin, server_id):
    log = trigger_and_wait(primary_admin, server_id)
    assert log["status"] == "success", f"sync ended {log['status']!r}: {log.get('error')}"
    return log


def _secure(client, name, ref):
    token = client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
    gid = client.create_secure_gallery(name)["gallery_id"]
    added = client.add_secure_gallery_item(gid, ref, token)
    return gid, added


def _upload_web(client):
    content = generate_test_jpeg(width=9, height=7)
    pid = client.upload_photo(unique_filename(), content=content)["photo_id"]
    served = client.get_photo_file(pid)
    assert served.status_code == 200, served.text
    return pid, served.content


def _backup_file(backup_client, photo_id):
    return backup_client.get(f"/api/backup/download/{photo_id}",
                             headers={"X-API-Key": backup_client.api_key})


def _backup_blob_ids(backup_client, scope=None):
    path = "/api/backup/list-blobs" + (f"?scope={scope}" if scope else "")
    r = backup_client.get(path, headers={"X-API-Key": backup_client.api_key})
    r.raise_for_status()
    return {b["id"] for b in r.json()}


def _sync_ids(client):
    return {p["id"] for p in client.encrypted_sync_all()}


class TestSecuredPhotosReachTheBackup:

    def test_photo_secured_before_its_first_sync_reaches_the_backup_hidden(
            self, primary_admin, user_client, backup_configured, backup_client,
            backup_server):
        pid, content = _upload_web(user_client)
        _secure(user_client, "F14 first sync", pid)

        _sync_ok(primary_admin, backup_configured)

        r = _backup_file(backup_client, pid)
        assert r.status_code == 200, f"secured photo never reached the backup: {r.status_code}"
        assert r.content == content, "backup holds different bytes"
        # …and the backup keeps it out of every library view.
        assert pid not in {p["id"] for p in backup_client.backup_list()}, \
            "backup browse lists a secured photo"
        on_backup = APIClient(backup_server.base_url)
        on_backup.login(user_client.username, USER_PASSWORD)
        assert pid not in _sync_ids(on_backup), "backup library shows a secured photo"

    def test_photo_secured_after_it_was_backed_up_keeps_its_bytes(
            self, primary_admin, user_client, backup_configured, backup_client):
        pid, content = _upload_web(user_client)
        _sync_ok(primary_admin, backup_configured)
        assert _backup_file(backup_client, pid).content == content

        _secure(user_client, "F14 presynced", pid)
        _sync_ok(primary_admin, backup_configured)

        r = _backup_file(backup_client, pid)
        assert r.status_code == 200, (
            f"backup lost the bytes of a photo secured after it was backed up: {r.status_code}"
        )
        assert r.content == content

    def test_an_unchanged_second_sync_sends_nothing(
            self, primary_admin, user_client, backup_configured, backup_client):
        reg = _register_like_android(user_client, "PXL_F15_resend.jpg")
        _secure(user_client, "F15 resend", reg["blob"])
        _sync_ok(primary_admin, backup_configured)
        assert reg["blob"] in _backup_blob_ids(backup_client, scope="delta")
        # Browse must keep hiding the secure blob.
        assert reg["blob"] not in _backup_blob_ids(backup_client)

        # An unchanged library reaches a fixed point: a sync that sends 0. One
        # re-sync is not enough on a shared session server — background work
        # from earlier tests (an encryption migration finishing) can land
        # between two syncs; S1 saw exactly 1 such item once, and the session-44
        # full run had 42 zero-item syncs, so no row is re-sent every time.
        # The F15 regression re-sends the secure item on EVERY run, so it
        # never reaches 0 within the bound and still fails here.
        sent = []
        for _ in range(4):
            sent.append(_sync_ok(primary_admin, backup_configured)["photos_synced"])
            if sent[-1] == 0:
                break
        assert sent[-1] == 0, (
            f"syncs never settled at 0 items: {sent} — something is re-sent every run (F15)"
        )


class TestSecuredPhotosSurviveARestore:

    def test_restored_secured_photos_come_back_out_of_the_album_intact(
            self, server_binary, session_tmpdir, backup_server, primary_admin,
            user_client, backup_configured):
        if server_binary is None:
            pytest.skip("External servers: can't spin up a fresh instance")

        web_pid, web_content = _upload_web(user_client)
        phone = _register_like_android(user_client, "PXL_F14_restore.jpg")
        gid, _ = _secure(user_client, "F14 restore", web_pid)
        token = user_client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
        user_client.add_secure_gallery_item(gid, phone["blob"], token)
        _sync_ok(primary_admin, backup_configured)

        server = _recover_fresh_primary(server_binary, session_tmpdir, backup_server,
                                        "recovery-f14")
        try:
            user = APIClient(server.base_url)
            user.login(user_client.username, USER_PASSWORD)
            assert web_pid not in _sync_ids(user) and phone["photo_id"] not in _sync_ids(user)

            token = user.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
            items = user.list_secure_gallery_items(gid, token)["items"]
            assert len(items) == 2, f"restored album holds {len(items)} items: {items}"
            # Moving out of the Secure Gallery (L1) drops every membership.
            lib = next(g["id"] for g in items[0]["galleries"] if g["id"].startswith("lib-"))
            for item in user.list_secure_gallery_items(lib, token)["items"]:
                if item["blob_id"] in {i["blob_id"] for i in items}:
                    r = user.remove_secure_gallery_item(lib, item["id"])
                    assert r.status_code == 204, r.text

            back = _sync_ids(user)
            assert web_pid in back, "restored web photo did not return to the library"
            assert phone["photo_id"] in back, "restored phone photo did not return to the library"
            f = user.get_photo_file(web_pid)
            assert f.status_code == 200 and f.content == web_content
            media = user.download_blob(phone["blob"])
            assert media.status_code == 200 and media.content == phone["media_bytes"]
            thumb = user.download_blob(phone["thumb"])
            assert thumb.status_code == 200 and thumb.content == phone["thumb_bytes"]
        finally:
            server.stop()


class TestSharedAlbumContributorSurvivesBackup:

    def test_member_can_still_remove_their_own_photo_on_the_backup(
            self, primary_admin, user_client, second_user_client, backup_configured,
            backup_server):
        album = user_client.create_shared_album("F14 added_by")["id"]
        member_id = next(u["id"] for u in user_client.list_sharing_users()
                         if u["username"] == second_user_client.username)
        user_client.add_album_member(album, member_id)
        mine = second_user_client.upload_photo(unique_filename())["photo_id"]
        entry = second_user_client.add_album_photo(album, mine)["photo_id"]
        _sync_ok(primary_admin, backup_configured)

        on_backup = APIClient(backup_server.base_url)
        on_backup.login(second_user_client.username, USER_PASSWORD)
        listed = {p["id"]: p for p in on_backup.list_album_photos(album)}
        assert entry in listed, f"member's shared photo missing on the backup: {listed}"
        assert listed[entry]["can_remove"] is True, (
            "the contributor lost their remove right on the backup (added_by not replicated)"
        )
