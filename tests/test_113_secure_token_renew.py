"""
Test 113: secure-gallery unlock token — renewal and the gallery-locked marker (O7).

The unlock token expires one hour after issue. Before O7 nothing renewed it, and
every refusal was a plain 401 — which both clients read as "access token expired",
so an hour into a Secure Gallery session each failing thumbnail triggered an
access-token refresh (30 refreshes in 28 s on the owner's phone) and the tiles
stayed broken until the user left and re-unlocked.

Contract pinned here:
  * every gallery-token refusal is 401 + `x-gallery-locked: 1` +
    `error_code: "gallery_locked"` — on the listings AND the media gate;
  * an unrelated 401 (no account session) does NOT carry the marker;
  * `POST /api/galleries/secure/renew` trades a valid token for a fresh one and
    refuses an expired or missing one with the marked 401 (so an unused gallery
    still locks).
"""

import base64
import hashlib
import json
import time

import pytest
import requests

from helpers import E2E_JWT_SECRET, generate_random_bytes
from conftest import USER_PASSWORD

TOKEN_TTL_SECS = 3600


def _user_id(client) -> str:
    """The `sub` claim of the client's access token."""
    payload = client.access_token.split(".")[1]
    payload += "=" * (-len(payload) % 4)
    return json.loads(base64.urlsafe_b64decode(payload))["sub"]


def _forge_token(user_id: str, issued_at: int) -> str:
    """A correctly-signed unlock token with a chosen issue time — mirrors
    `secure_token::tag` (sha256("secure:<user>:<issued>" || jwt_secret))."""
    tag = hashlib.sha256(
        f"secure:{user_id}:{issued_at}".encode() + E2E_JWT_SECRET.encode()
    ).hexdigest()
    return f"sec_{issued_at}_{tag}"


def _expired_token(client) -> str:
    return _forge_token(_user_id(client), int(time.time()) - TOKEN_TTL_SECS - 120)


def _assert_gallery_locked(r: requests.Response, what: str):
    assert r.status_code == 401, f"{what}: expected 401, got {r.status_code}: {r.text}"
    assert r.headers.get("x-gallery-locked") == "1", (
        f"{what}: a gallery-token refusal must carry x-gallery-locked — without it "
        f"clients refresh their access token instead of re-unlocking"
    )
    assert r.json().get("error_code") == "gallery_locked", f"{what}: {r.text}"


@pytest.fixture
def secured_blob(user_client):
    """(gallery_id, published blob id, content, fresh token) for one secured blob."""
    content = generate_random_bytes(2048)
    blob = user_client.upload_blob("photo", content)
    gallery = user_client.create_secure_gallery("O7 token gallery")
    token = user_client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
    added = user_client.add_secure_gallery_item(gallery["gallery_id"], blob["blob_id"], token)
    return gallery["gallery_id"], added["new_blob_id"], content, token


class TestGalleryLockedMarker:
    def test_list_items_expired_token_is_marked(self, user_client, secured_blob):
        gallery_id, _, _, _ = secured_blob
        r = user_client.get(
            f"/api/galleries/secure/{gallery_id}/items",
            headers={"x-gallery-token": _expired_token(user_client)},
        )
        _assert_gallery_locked(r, "per-album list, expired token")

    def test_list_items_missing_token_is_marked(self, user_client, secured_blob):
        gallery_id, _, _, _ = secured_blob
        r = user_client.get(f"/api/galleries/secure/{gallery_id}/items")
        _assert_gallery_locked(r, "per-album list, no token")

    def test_list_all_items_expired_token_is_marked(self, user_client, secured_blob):
        r = user_client.get(
            "/api/galleries/secure/items",
            headers={"x-gallery-token": _expired_token(user_client)},
        )
        _assert_gallery_locked(r, "aggregate list, expired token")

    def test_media_gate_expired_token_is_marked(self, user_client, secured_blob):
        """The case the owner hit: thumbnails/media an hour after unlock."""
        _, blob_id, _, _ = secured_blob
        r = user_client.download_blob(blob_id, gallery_token=_expired_token(user_client))
        _assert_gallery_locked(r, "media gate, expired token")

    def test_media_gate_missing_token_is_marked(self, user_client, secured_blob):
        _, blob_id, _, _ = secured_blob
        r = user_client.download_blob(blob_id)
        _assert_gallery_locked(r, "media gate, no token")

    def test_account_401_is_not_marked(self, primary_server):
        """No account session at all ⇒ a plain 401 the clients SHOULD refresh on."""
        r = requests.get(f"{primary_server.base_url}/api/galleries/secure/items", timeout=10)
        assert r.status_code == 401, r.text
        assert r.headers.get("x-gallery-locked") is None


class TestRenew:
    def test_renew_valid_token_returns_working_token(self, user_client, secured_blob):
        gallery_id, blob_id, content, token = secured_blob
        r = user_client.post(
            "/api/galleries/secure/renew", headers={"x-gallery-token": token}
        )
        assert r.status_code == 200, r.text
        body = r.json()
        assert body["expires_in"] == TOKEN_TTL_SECS
        renewed = body["gallery_token"]
        assert renewed.startswith("sec_")

        listed = user_client.list_secure_gallery_items(gallery_id, renewed)
        assert len(listed["items"]) == 1
        media = user_client.download_blob(blob_id, gallery_token=renewed)
        assert media.status_code == 200
        assert media.content == content

    def test_renew_extends_an_old_but_valid_token(self, user_client, secured_blob):
        """A token 50 min old renews into one issued now — the gallery stays open."""
        old = _forge_token(_user_id(user_client), int(time.time()) - 50 * 60)
        r = user_client.post("/api/galleries/secure/renew", headers={"x-gallery-token": old})
        assert r.status_code == 200, r.text
        issued = int(r.json()["gallery_token"].split("_")[1])
        assert abs(issued - time.time()) < 60

    def test_renew_expired_token_is_refused(self, user_client):
        """An unused gallery must still lock: an expired token cannot be renewed."""
        r = user_client.post(
            "/api/galleries/secure/renew",
            headers={"x-gallery-token": _expired_token(user_client)},
        )
        _assert_gallery_locked(r, "renew, expired token")

    def test_renew_missing_token_is_refused(self, user_client):
        r = user_client.post("/api/galleries/secure/renew")
        _assert_gallery_locked(r, "renew, no token")

    def test_renew_foreign_token_is_refused(self, user_client, second_user_client):
        theirs = second_user_client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
        r = user_client.post("/api/galleries/secure/renew", headers={"x-gallery-token": theirs})
        _assert_gallery_locked(r, "renew, another user's token")
