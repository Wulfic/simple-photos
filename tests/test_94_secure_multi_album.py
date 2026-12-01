"""
Test 94: Multi-album secure membership (Z1).

A photo used to be allowed in **at most one** secure album — enforced server-side
in ``add_gallery_item`` with a 409, and the reason the cross-album ``/move``
endpoint exists at all.  Z1 relaxes that: a photo may now live in several secure
albums, sharing ONE clone blob.

Everything here drives the real HTTP handlers, because that is the only place the
three interesting arms live.  The unit tests in ``gallery/secure.rs`` pin the
primitives (``existing_memberships``, ``clone_is_shared``, ``collapse_by_clone``)
but cannot reach the handler wiring — the handlers need a full ``AppState``.

The three arms, and what breaks if each is wrong:

* **same-album add** must still 409.  "At most once per *album*" is the half of
  the old invariant that survives; losing it puts the photo in one album twice.
* **cross-album add** must ADOPT the existing clone, not make a second one.  A
  second clone doubles storage, spends another decrypt+encrypt pass, and — being
  physically a different file — leaves an edit in one album unable to reach the
  other.
* **removal** must drop only the membership row while another album still points
  at the clone.  The destruction path deletes the clone blob, the clone ``photos``
  row, its encrypted blobs and its thumbnails; running it early blanks the photo
  in every other album while leaving their rows intact.  That is silent data
  loss, and it reads as corruption rather than as a deletion the user asked for.
"""

import os

import pytest

from helpers import (
    APIClient,
    generate_random_bytes,
    generate_test_jpeg,
    unique_filename,
    wait_for_encryption,
)
from conftest import ADMIN_PASSWORD, USER_PASSWORD


def _unlock(client) -> str:
    return client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]


def _add(client, gallery_id: str, blob_id: str, token: str):
    """Raw add — returns the Response so a 409 can be asserted rather than raised."""
    return client.post(
        f"/api/galleries/secure/{gallery_id}/items",
        json_data={"blob_id": blob_id},
        headers={"x-gallery-token": token},
    )


def _items(client, gallery_id: str, token: str):
    return client.list_secure_gallery_items(gallery_id, token).get("items", [])


def _library_id(client) -> str:
    """The user's Secure Gallery (L1, migration 048)."""
    return next(
        g["id"] for g in client.list_secure_galleries()["galleries"] if g["kind"] == "library"
    )


def _all_items(client, token: str):
    """The aggregate feed the secure smart albums are derived from."""
    r = client.get("/api/galleries/secure/items", headers={"x-gallery-token": token})
    r.raise_for_status()
    return r.json().get("items", [])


@pytest.fixture
def two_albums_and_a_photo(user_client):
    """A photo secured into album A, plus an empty album B.

    Byte-distinct content: ingest deduplicates on content hash, so two uploads of
    identical bytes collapse into one row and the "two photos" in a test become
    one (the trap test_93's fixture hit).  ``generate_random_bytes`` is distinct
    per call, and the assertion below refuses to let that silently change.
    """
    token = _unlock(user_client)
    album_a = user_client.create_secure_gallery("Z1 Album A")["gallery_id"]
    album_b = user_client.create_secure_gallery("Z1 Album B")["gallery_id"]
    assert album_a != album_b

    blob = user_client.upload_blob("photo", content=generate_random_bytes(4096))
    blob_id = blob["blob_id"]

    r = _add(user_client, album_a, blob_id, token)
    assert r.status_code == 201, f"precondition: first add must succeed, got {r.status_code}"
    first = r.json()
    assert not first.get("adopted"), "the FIRST add cannot be an adoption"

    return {
        "token": token,
        "album_a": album_a,
        "album_b": album_b,
        "blob_id": blob_id,
        "clone_blob_id": first["new_blob_id"],
        "item_a": first["item_id"],
    }


class TestMultiAlbumMembership:
    """The core Z1 property: one photo, several secure albums."""

    def test_a_photo_can_be_added_to_two_secure_albums(self, user_client, two_albums_and_a_photo):
        f = two_albums_and_a_photo

        r = _add(user_client, f["album_b"], f["blob_id"], f["token"])
        assert r.status_code == 201, (
            f"second album add must succeed under Z1 — got {r.status_code} "
            f"{r.text!r}. A 409 here is the pre-Z1 one-secure-album invariant."
        )

        assert len(_items(user_client, f["album_a"], f["token"])) == 1
        assert len(_items(user_client, f["album_b"], f["token"])) == 1

    def test_the_second_add_adopts_the_clone_instead_of_making_another(
        self, user_client, two_albums_and_a_photo
    ):
        """The property that makes multi-album membership cheap.

        Asserted on the returned clone id rather than on a byte count, so it
        survives any refactor of how the clone is produced.
        """
        f = two_albums_and_a_photo

        r = _add(user_client, f["album_b"], f["blob_id"], f["token"])
        assert r.status_code == 201
        second = r.json()

        assert second["new_blob_id"] == f["clone_blob_id"], (
            "the second album must reuse the FIRST album's clone; a different "
            "id means a second clone was produced — double storage, and an edit "
            "in one album can never reach the other"
        )
        assert second.get("adopted") is True
        assert second["item_id"] != f["item_a"], "each album gets its own membership row"

    def test_adding_to_the_same_album_twice_is_still_refused(
        self, user_client, two_albums_and_a_photo
    ):
        """The surviving half of the old invariant.

        Without this, Z1 would have traded "one album only" for "the same album
        as many times as you like", which is strictly worse than either rule.
        """
        f = two_albums_and_a_photo

        r = _add(user_client, f["album_a"], f["blob_id"], f["token"])
        assert r.status_code == 409, f"expected 409 for a same-album re-add, got {r.status_code}"
        assert len(_items(user_client, f["album_a"], f["token"])) == 1

    def test_moving_into_an_album_that_already_holds_the_photo_is_refused(
        self, user_client, two_albums_and_a_photo
    ):
        """Multi-membership makes a same-album duplicate reachable via /move.

        Refused rather than merged: silently dropping the source row would be a
        destructive reading of a request the user made as a move.
        """
        f = two_albums_and_a_photo
        assert _add(user_client, f["album_b"], f["blob_id"], f["token"]).status_code == 201

        r = user_client.move_secure_gallery_item(f["album_a"], f["item_a"], f["album_b"])
        assert r.status_code == 409, f"expected 409 moving into an album that has it, got {r.status_code}"

        # Both memberships survive the refusal — a rejected move changes nothing.
        assert len(_items(user_client, f["album_a"], f["token"])) == 1
        assert len(_items(user_client, f["album_b"], f["token"])) == 1

    def test_a_move_to_an_album_without_the_photo_still_works(
        self, user_client, two_albums_and_a_photo
    ):
        """Vacuity guard for the test above: a /move that always 409s would
        satisfy it while breaking the #31 and #43 pickers outright."""
        f = two_albums_and_a_photo

        r = user_client.move_secure_gallery_item(f["album_a"], f["item_a"], f["album_b"])
        assert r.status_code in (200, 204), f"an ordinary move must still work, got {r.status_code}"

        assert len(_items(user_client, f["album_a"], f["token"])) == 0
        assert len(_items(user_client, f["album_b"], f["token"])) == 1


class TestRemovalDoesNotDestroySharedBytes:
    """The data-loss guard — the reason this feature needed a refcount."""

    def test_removing_from_one_album_leaves_the_photo_intact_in_the_other(
        self, user_client, two_albums_and_a_photo
    ):
        f = two_albums_and_a_photo
        r = _add(user_client, f["album_b"], f["blob_id"], f["token"])
        assert r.status_code == 201
        item_b = r.json()["item_id"]

        # Precondition: the bytes are actually fetchable before the removal, or
        # the post-removal fetch below proves nothing.
        before = user_client.get(
            f"/api/blobs/{f['clone_blob_id']}", headers={"x-gallery-token": f["token"]}
        )
        assert before.status_code == 200, (
            f"precondition: the clone must be servable first, got {before.status_code}"
        )

        rm = user_client.remove_secure_gallery_item(f["album_a"], f["item_a"])
        assert rm.status_code in (200, 204)

        assert len(_items(user_client, f["album_a"], f["token"])) == 0, "removed from A"
        items_b = _items(user_client, f["album_b"], f["token"])
        assert len(items_b) == 1, "album B must still hold the photo"
        assert items_b[0]["id"] == item_b

        after = user_client.get(
            f"/api/blobs/{f['clone_blob_id']}", headers={"x-gallery-token": f["token"]}
        )
        assert after.status_code == 200, (
            "the shared clone must survive a removal from one album — a 404 here "
            "is the data-loss bug: album B still lists the item, but its bytes "
            "are gone, so the tile renders blank"
        )
        assert len(after.content) == len(before.content)

    def test_the_photo_stays_hidden_from_the_main_gallery_while_any_membership_remains(
        self, user_client, two_albums_and_a_photo
    ):
        """Un-hiding on the first removal would surface a photo the user still
        has in a secure album — the privacy-shaped half of the same bug."""
        f = two_albums_and_a_photo
        assert _add(user_client, f["album_b"], f["blob_id"], f["token"]).status_code == 201

        user_client.remove_secure_gallery_item(f["album_a"], f["item_a"])

        hidden = set(user_client.get_secure_gallery_blob_ids().get("blob_ids", []))
        assert f["clone_blob_id"] in hidden, (
            "still secured in album B, so the main gallery must keep hiding it"
        )

    def test_removing_the_last_membership_returns_the_photo_to_the_gallery(
        self, user_client, two_albums_and_a_photo
    ):
        """Vacuity guard for both tests above.

        A refcount that reads "shared" unconditionally satisfies every assertion
        in this class while never letting the photo leave the secure domain.

        S2 (TODO §4d) changed what the last removal does: the album held the
        photo itself, not a clone, so the bytes must SURVIVE and become an
        ordinary photo again — servable without the unlock token. (Legacy clone
        rows still reclaim their copy; that arm is unit-tested in
        `gallery/secure.rs`, `clone_destroy_plan`.)
        """
        f = two_albums_and_a_photo
        assert f["clone_blob_id"] == f["blob_id"], "S2: nothing is copied"

        rm = user_client.remove_secure_gallery_item(f["album_a"], f["item_a"])
        assert rm.status_code in (200, 204)
        # L1 (TODO §4f): the last ALBUM membership is not the last membership —
        # the Secure Gallery still holds it.
        hidden = set(user_client.get_secure_gallery_blob_ids().get("blob_ids", []))
        assert f["blob_id"] in hidden, "removing from an album must keep the photo secure"

        lib = _library_id(user_client)
        lib_item = next(i for i in _items(user_client, lib, f["token"]) if i["blob_id"] == f["blob_id"])
        rm = user_client.remove_secure_gallery_item(lib, lib_item["id"])
        assert rm.status_code in (200, 204)

        back = user_client.get(f"/api/blobs/{f['blob_id']}")
        assert back.status_code == 200, (
            f"the last removal must return the photo, servable without a token; "
            f"got {back.status_code}"
        )

        hidden = set(user_client.get_secure_gallery_blob_ids().get("blob_ids", []))
        assert f["blob_id"] not in hidden, "and the original returns to the gallery"


class TestAggregateFeedCollapsesMemberships:
    """The aggregate feed is not just a listing — the secure smart albums are
    derived from it, so a duplicated row becomes a double-counted tile."""

    def test_a_photo_in_two_albums_is_one_tile_carrying_both(
        self, user_client, two_albums_and_a_photo
    ):
        f = two_albums_and_a_photo
        assert _add(user_client, f["album_b"], f["blob_id"], f["token"]).status_code == 201

        tiles = _all_items(user_client, f["token"])
        mine = [t for t in tiles if t.get("blob_id") == f["clone_blob_id"]]

        assert len(mine) == 1, (
            f"one photo in two albums must be ONE tile in the aggregate feed, "
            f"got {len(mine)} — duplicates here double-count every secure smart album"
        )

        gallery_ids = {g["id"] for g in mine[0].get("galleries", [])}
        # L1: and the Secure Gallery, which holds every secured photo.
        assert gallery_ids == {f["album_a"], f["album_b"], _library_id(user_client)}, (
            "the tile must carry every album it is in, so a client can route a "
            "'remove' — with N memberships, 'which album' is a real question"
        )
        assert mine[0]["gallery_id"] == f["album_a"], (
            "the representative is the OLDEST membership, so the tile's added_at "
            "is when the photo was secured, not when it was filed into album B"
        )

    def test_a_photo_in_one_album_is_unchanged(self, user_client, two_albums_and_a_photo):
        """The no-op property: before anyone uses multi-album membership the feed
        must be exactly what it was.  Without this, collapsing everything to a
        single tile passes the test above while destroying the feed."""
        f = two_albums_and_a_photo

        tiles = _all_items(user_client, f["token"])
        mine = [t for t in tiles if t.get("blob_id") == f["clone_blob_id"]]

        assert len(mine) == 1
        # L1: the album and its Secure Gallery twin; the album stays the
        # representative so a pre-L1 client filtering by album still finds it.
        assert [g["id"] for g in mine[0].get("galleries", [])] == [
            f["album_a"], _library_id(user_client)
        ]
        assert mine[0]["gallery_id"] == f["album_a"]
        assert mine[0]["gallery_name"] == "Z1 Album A"


# ── Z1f: the id the feed publishes must be addable ───────────────────────────


@pytest.fixture(scope="module")
def secured_autoscanned_photo(primary_admin: APIClient, primary_server) -> dict:
    """A **server-side (autoscanned)** photo secured into an album, whose clone
    has since been encrypted.

    This is the shape the rest of the file never reaches.  Every test above adds
    with the id returned by ``upload_blob`` — a *client-encrypted* blob, where
    ``add_gallery_item`` sets ``gi.encrypted_blob_id = gi.blob_id``.  The feed's
    ``COALESCE(gi.encrypted_blob_id, p.encrypted_blob_id, gi.blob_id)`` therefore
    collapses to the clone id, so the published id *is* the clone id and the
    correlation works trivially.  An autoscanned photo takes the other branch:
    ``gi.encrypted_blob_id`` stays NULL and the clone gets its own ``photos``
    row, so the published id comes from ``p.encrypted_blob_id`` instead.

    CT132 is ~13k autoscanned photos, i.e. entirely this shape and none of the
    tested one.
    """
    token = primary_admin.unlock_secure_gallery(ADMIN_PASSWORD)["gallery_token"]
    album_a = primary_admin.create_secure_gallery("Z1f Album A")["gallery_id"]
    album_b = primary_admin.create_secure_gallery("Z1f Album B")["gallery_id"]

    # Plant a real JPEG so it registers cleanly rather than failing conversion.
    name = unique_filename("jpg")
    with open(os.path.join(primary_server.storage_root, name), "wb") as fh:
        fh.write(generate_test_jpeg(64, 64))
    primary_admin.admin_trigger_autoscan()
    primary_admin.wait_for_conversion(timeout=90)

    rows = [
        p
        for p in primary_admin.get("/api/photos", params={"limit": 500}).json()["photos"]
        if p.get("filename") == name
    ]
    assert len(rows) == 1, (
        f"precondition: autoscan must register {name} exactly once, got {len(rows)}"
    )
    photo_id = rows[0]["id"]

    # The ORIGINAL's encrypted blob, captured BEFORE securing — securing hides
    # the row from encrypted-sync, so this is the only moment it is readable.
    # It is what the dedup assertion below compares against.
    original_encrypted_blob_id = wait_for_encryption(primary_admin, photo_id, max_wait=60)

    # Secure it BY PHOTO ID — the server-side branch.
    r = _add(primary_admin, album_a, photo_id, token)
    assert r.status_code == 201, (
        f"precondition: securing must succeed, got {r.status_code} {r.text!r}"
    )
    first = r.json()
    assert not first.get("adopted"), "the FIRST add cannot be an adoption"
    # S2 (TODO §4d): no clone is made any more; the add reports the id the feed
    # publishes. The key keeps its old name so the tests below read unchanged.
    clone_blob_id = first["new_blob_id"]

    # Keyed on what a client can actually observe: the feed.
    items = _items(primary_admin, album_a, token)
    published = items[0]["blob_id"] if items else None

    return {
        "token": token,
        "album_a": album_a,
        "album_b": album_b,
        "photo_id": photo_id,
        "clone_blob_id": clone_blob_id,
        "original_encrypted_blob_id": original_encrypted_blob_id,
        "published_blob_id": published,
        "item_a": first["item_id"],
    }


class TestThePublishedIdRoundTrips:
    """Z1f: the id the feed publishes must be addable — a **round-trip guard**.

    **These three tests pass on the pre-fix tree, and that is the finding, not a
    weakness.**  Measured 2026-08-05 by reverting ``SECURE_MEMBERSHIP_MATCH`` to
    ``(gi.original_blob_id = ?1 OR gi.blob_id = ?2)`` and rebuilding: all three
    still passed.  Z1f predicted a live double-clone here; there is not one, and
    the reason is the first test below.

    What actually happens: encryption dedups on plaintext content hash, and a
    secure clone is a byte-for-byte copy, so the clone is handed the
    **original's** encrypted blob rather than getting one of its own
    (``server_migrate_encrypt`` names this case in a comment).  The published id
    is therefore the *original's* encrypted blob, which
    ``resolve_canonical_original_id`` maps back to the *original's* photo id —
    the one value ``gi.original_blob_id = ?1`` already matched.

    The real defect is one level down and cannot be reached from here: because
    the original and the clone now **share** an ``encrypted_blob_id``, that
    resolver's ``SELECT id FROM photos WHERE encrypted_blob_id = ?`` matches two
    rows with no ``ORDER BY``.  It returns the original by insertion order, not
    by contract.  The clone-id answer is equally admissible and finds nothing on
    the old correlation.  That arm is pinned where it is reachable — the unit
    test ``the_published_id_correlates_whichever_row_resolution_returns`` in
    ``gallery/secure.rs``, which drives both answers and goes RED on exactly the
    clone one.

    So this class is kept as the guard the file did not have: it pins the id
    space end to end, and it will fail the day the dedup, the COALESCE or the
    resolver changes which row wins.  **Do not re-label it as the Z1f
    reproduction** — it is not one, and a previous version of this docstring
    claimed it was.
    """

    def test_the_published_id_is_the_originals_encrypted_blob(
        self, secured_autoscanned_photo
    ):
        """The measurement that disproved Z1f's stated mechanism.

        If this ever fails, the clone stopped sharing the original's blob — and
        at that moment the resolver's answer becomes the clone id and the two
        tests below start genuinely exercising the widened correlation.
        """
        f = secured_autoscanned_photo

        assert f["published_blob_id"], "the album feed published no item at all"
        assert f["published_blob_id"] == f["clone_blob_id"], (
            "the add response must report exactly the id the feed publishes "
            "(S2: a moved item has no clone of its own to report instead)"
        )
        assert f["original_encrypted_blob_id"], (
            "precondition: the original must be encrypted before securing, or "
            "there is no shared blob to compare against"
        )
        assert f["published_blob_id"] == f["original_encrypted_blob_id"], (
            "the clone must SHARE the original's encrypted blob (content-hash "
            "dedup). This equality is why the pre-fix correlation still worked: "
            "the published id resolves to the ORIGINAL's photo id, which "
            "`gi.original_blob_id = ?1` already matched."
        )

    def test_pushing_the_published_id_into_a_second_album_adopts_the_clone(
        self, primary_admin: APIClient, secured_autoscanned_photo
    ):
        """Driven exactly as the UI does — with the id the feed handed out."""
        f = secured_autoscanned_photo

        r = _add(primary_admin, f["album_b"], f["published_blob_id"], f["token"])
        assert r.status_code == 201, (
            f"pushing the published id must succeed — got {r.status_code} {r.text!r}"
        )
        second = r.json()

        assert second.get("adopted") is True, (
            "the add MUST adopt the existing clone. A non-adoption here means "
            "the correlation missed and a SECOND full clone was just minted — "
            "double storage, and an edit in one album can never reach the other."
        )
        assert second["new_blob_id"] == f["clone_blob_id"], (
            "and it must adopt THAT clone, not mint a fresh one"
        )

    def test_re_adding_the_published_id_to_the_same_album_is_still_refused(
        self, primary_admin: APIClient, secured_autoscanned_photo
    ):
        """The half of the old invariant Z1 kept, driven through the UI's id.

        A correlation that finds no membership cannot find a *duplicate* one, so
        the 409 would silently become a 201 and the user would get two tiles of
        one photo.
        """
        f = secured_autoscanned_photo

        r = _add(primary_admin, f["album_a"], f["published_blob_id"], f["token"])
        assert r.status_code == 409, (
            f"re-adding to the SAME album must still 409 — got {r.status_code} "
            f"{r.text!r}. A 201 here is the same-album duplicate Z1 kept banned."
        )
