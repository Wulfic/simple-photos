"""
Shared helpers for E2E tests: API client wrapper, test data generators, assertions.
"""

import hashlib
import io
import json
import os
import random
import string
import time
from typing import Optional

import requests


# The E2E servers' `[auth] jwt_secret` (conftest writes it into every config).
# The server derives its SQLCipher key from it, so tests that must read or
# seed the database directly open it with `open_server_db`.
E2E_JWT_SECRET = "e2e_test_jwt_secret_must_be_at_least_32_characters_long_for_security"


def open_server_db(db_path: str, *, read_only: bool = False):
    """Open an E2E server's database the way the server does.

    The database is SQLCipher-encrypted (server/src/db.rs `derive_db_key`:
    passphrase = sha256("simple-photos-db-encryption:" + jwt_secret) as hex), so
    Python's built-in `sqlite3` reports "file is not a database". Returns a
    DB-API connection with `sqlite3`-compatible `Row` support via
    `row_factory = sqlcipher3.Row`.
    """
    import sqlcipher3  # tests/requirements.txt: sqlcipher3-wheels

    key = hashlib.sha256(f"simple-photos-db-encryption:{E2E_JWT_SECRET}".encode()).hexdigest()
    target = f"file:{db_path}?mode=ro" if read_only else f"file:{db_path}"
    db = sqlcipher3.connect(target, uri=True)
    db.execute(f"PRAGMA key = '{key}'")
    db.execute("SELECT count(*) FROM sqlite_master").fetchone()  # fail here, not mid-test
    return db


_client_counter = 0


class APIClient:
    """Thin wrapper around requests for the Simple Photos API."""

    def __init__(self, base_url: str, api_key: Optional[str] = None):
        global _client_counter
        _client_counter += 1
        self.base_url = base_url.rstrip("/")
        self.session = requests.Session()
        self.access_token: Optional[str] = None
        self.refresh_token: Optional[str] = None
        self.api_key = api_key
        # Each client gets a unique fake IP so that rate-limiting (which keys
        # on the X-Forwarded-For header when trust_proxy=true) doesn't lump
        # every test together under 127.0.0.1.
        self._fake_ip = f"10.0.{(_client_counter >> 8) & 0xFF}.{_client_counter & 0xFF}"

    def _url(self, path: str) -> str:
        if not path.startswith("/"):
            path = "/" + path
        return f"{self.base_url}{path}"

    def _auth_headers(self) -> dict:
        h = {"X-Forwarded-For": self._fake_ip}
        if self.access_token:
            h["Authorization"] = f"Bearer {self.access_token}"
        if self.api_key:
            h["X-API-Key"] = self.api_key
        return h

    # ── Generic HTTP verbs ───────────────────────────────────────────

    def get(self, path: str, params=None, headers=None, **kwargs) -> requests.Response:
        h = {**self._auth_headers(), **(headers or {})}
        return self.session.get(self._url(path), params=params, headers=h, **kwargs)

    def post(self, path: str, json_data=None, data=None, headers=None, **kwargs) -> requests.Response:
        h = {**self._auth_headers(), **(headers or {})}
        return self.session.post(self._url(path), json=json_data, data=data, headers=h, **kwargs)

    def put(self, path: str, json_data=None, headers=None, **kwargs) -> requests.Response:
        h = {**self._auth_headers(), **(headers or {})}
        return self.session.put(self._url(path), json=json_data, headers=h, **kwargs)

    def delete(self, path: str, json_data=None, headers=None, **kwargs) -> requests.Response:
        h = {**self._auth_headers(), **(headers or {})}
        return self.session.delete(self._url(path), json=json_data, headers=h, **kwargs)

    def patch(self, path: str, json_data=None, headers=None, **kwargs) -> requests.Response:
        h = {**self._auth_headers(), **(headers or {})}
        return self.session.patch(self._url(path), json=json_data, headers=h, **kwargs)

    # ── Auth helpers ─────────────────────────────────────────────────

    def setup_init(self, username: str, password: str) -> dict:
        """Initialize a fresh server with the first admin user."""
        r = self.post("/api/setup/init", json_data={"username": username, "password": password})
        r.raise_for_status()
        return r.json()

    def setup_finalize(self) -> dict:
        """Mark the first-run setup wizard as fully complete.

        After ``setup_init`` creates the admin user, the server still gates
        every user-data endpoint behind ``wizard_completed = true``. Tests
        must call this once — with an authenticated admin token — before
        hitting `/photos`, `/blobs`, `/galleries/*`, etc.
        """
        r = self.post("/api/setup/finalize")
        r.raise_for_status()
        return r.json()

    def register(self, username: str, password: str) -> dict:
        r = self.post("/api/auth/register", json_data={"username": username, "password": password})
        r.raise_for_status()
        return r.json()

    def login(self, username: str, password: str) -> dict:
        r = self.post("/api/auth/login", json_data={"username": username, "password": password})
        r.raise_for_status()
        data = r.json()
        if "access_token" in data:
            self.access_token = data["access_token"]
            self.refresh_token = data.get("refresh_token")
            # Test-only convenience: the production wizard finalizes itself
            # by calling /setup/finalize from the final wizard step. Tests
            # don't go through the wizard UI; they call setup_init + login
            # and immediately start hitting user-data endpoints. Auto-finalize
            # here so existing tests keep working without manual finalize
            # calls. Idempotent on the server, and silently ignored if the
            # logged-in user isn't an admin (e.g. multi-user pipeline tests
            # logging in as a non-admin after the admin already finalized).
            try:
                status = self.session.get(self._url("/api/setup/status"), timeout=10).json()
                if not status.get("wizard_completed"):
                    self.session.post(
                        self._url("/api/setup/finalize"),
                        headers=self._auth_headers(),
                        timeout=10,
                    )
            except Exception:
                pass
        return data

    def refresh(self) -> dict:
        r = self.post("/api/auth/refresh", json_data={"refresh_token": self.refresh_token})
        r.raise_for_status()
        data = r.json()
        self.access_token = data["access_token"]
        self.refresh_token = data["refresh_token"]
        return data

    def logout(self) -> None:
        self.post("/api/auth/logout", json_data={"refresh_token": self.refresh_token})
        self.access_token = None
        self.refresh_token = None

    def change_password(self, current: str, new: str) -> requests.Response:
        return self.put("/api/auth/password", json_data={"current_password": current, "new_password": new})

    # ── Photo helpers ────────────────────────────────────────────────

    def upload_photo(self, filename: str = "test.jpg", content: bytes = None,
                     mime_type: str = "image/jpeg", extra_headers: dict = None) -> dict:
        """Upload a photo file via /api/photos/upload.

        `extra_headers` lets callers exercise optional upload headers such as
        `X-Defer-Conversion` or the sidecar metadata overrides.
        """
        if content is None:
            import random
            content = generate_test_jpeg(
                width=random.randint(2, 255),
                height=random.randint(2, 255),
            )
        h = {
            **self._auth_headers(),
            "X-Filename": filename,
            "X-Mime-Type": mime_type,
            "Content-Type": "application/octet-stream",
            **(extra_headers or {}),
        }
        r = self.session.post(self._url("/api/photos/upload"), data=content, headers=h)
        r.raise_for_status()
        return r.json()

    def register_photo(self, filename: str, file_path: str, mime_type: str = "image/jpeg",
                       size_bytes: int = 0, taken_at: str = None, **kwargs) -> dict:
        """Register an existing file on disk as a photo via /api/photos/register."""
        body = {
            "filename": filename,
            "file_path": file_path,
            "mime_type": mime_type,
            "size_bytes": size_bytes,
            **kwargs,
        }
        if taken_at is not None:
            body["taken_at"] = taken_at
        r = self.post("/api/photos/register", json_data=body)
        r.raise_for_status()
        return r.json()

    def list_photos(self, **params) -> dict:
        r = self.get("/api/photos", params=params)
        r.raise_for_status()
        return r.json()

    def get_photo_file(self, photo_id: str) -> requests.Response:
        return self.get(f"/api/photos/{photo_id}/file")

    def get_photo_thumb(self, photo_id: str) -> requests.Response:
        return self.get(f"/api/photos/{photo_id}/thumb")

    def favorite_photo(self, photo_id: str) -> dict:
        r = self.put(f"/api/photos/{photo_id}/favorite")
        r.raise_for_status()
        return r.json()

    def crop_photo(self, photo_id: str, crop_metadata: str) -> dict:
        r = self.put(f"/api/photos/{photo_id}/crop", json_data={"crop_metadata": crop_metadata})
        r.raise_for_status()
        return r.json()

    def duplicate_photo(self, photo_id: str, crop_metadata: str = None) -> dict:
        body = {}
        if crop_metadata:
            body["crop_metadata"] = crop_metadata
        r = self.post(f"/api/photos/{photo_id}/duplicate", json_data=body)
        r.raise_for_status()
        return r.json()

    def delete_photo(self, blob_id: str, filename: str = "test.jpg",
                     mime_type: str = "image/jpeg") -> requests.Response:
        """Soft-delete a photo/blob to trash via the encrypted blob trash endpoint.

        In this encrypted system, there is no DELETE /api/photos/{id}.
        Photos are deleted by trashing the underlying blob via
        POST /api/blobs/{id}/trash.  ``blob_id`` is the id returned by
        ``upload_blob()`` or the ``blob_id`` field from ``upload_blob_photo()``.
        """
        return self.post(f"/api/blobs/{blob_id}/trash", json_data={
            "filename": filename,
            "mime_type": mime_type,
        })

    def upload_blob_photo(self, filename: str = "test.jpg",
                          content: bytes = None,
                          blob_type: str = "photo") -> dict:
        """Upload content as a blob (the encrypted-client workflow).

        Returns a dict with ``blob_id`` (for trash/restore) and
        ``filename`` for convenience.  This is the workflow the web
        client uses — photos are uploaded as encrypted blobs.
        """
        if content is None:
            content = generate_test_jpeg()
        blob = self.upload_blob(blob_type, content)
        return {
            "blob_id": blob["blob_id"],
            "filename": filename,
            **blob,
        }

    def encrypted_sync(self, **params) -> dict:
        r = self.get("/api/photos/encrypted-sync", params=params)
        r.raise_for_status()
        return r.json()

    def photos_summary(self) -> dict:
        """Precomputed gallery counts — the authoritative badge source (#42)."""
        r = self.get("/api/photos/summary")
        r.raise_for_status()
        return r.json()

    def encrypted_sync_all(self, limit: int = 500) -> list:
        """Walk EVERY page of encrypted-sync the way a real client does.

        Returns the records in page order, including any duplicates, so callers
        can assert exact round-trip completeness rather than set membership.
        That distinction is the whole point: the #42 cursor off-by-one dropped
        exactly one row per page boundary, and a set-based check over a
        partially-returned library still looks self-consistent.

        Note this deliberately does NOT reuse the paginate-and-collect logic in
        `web_gallery_items` — that helper paginated the same way the buggy
        client did, and only ever checked the data it *did* receive.
        """
        records = []
        cursor = None
        # Safety valve: a cursor that fails to advance must fail the test rather
        # than hang the suite.
        for _ in range(1000):
            params = {"limit": limit}
            if cursor:
                params["after"] = cursor
            res = self.encrypted_sync(**params)
            records.extend(res.get("photos", []))
            cursor = res.get("next_cursor")
            if not cursor:
                return records
        raise AssertionError("encrypted-sync pagination did not terminate")

    # ── Edit copies ──────────────────────────────────────────────────

    def create_edit_copy(self, photo_id: str, name: str = None, edit_metadata: str = "{}") -> dict:
        body = {"edit_metadata": edit_metadata}
        if name:
            body["name"] = name
        r = self.post(f"/api/photos/{photo_id}/copies", json_data=body)
        r.raise_for_status()
        return r.json()

    def list_edit_copies(self, photo_id: str) -> dict:
        r = self.get(f"/api/photos/{photo_id}/copies")
        r.raise_for_status()
        return r.json()

    def delete_edit_copy(self, photo_id: str, copy_id: str) -> requests.Response:
        return self.delete(f"/api/photos/{photo_id}/copies/{copy_id}")

    # ── Blob helpers ─────────────────────────────────────────────────

    def upload_blob(self, blob_type: str = "photo", content: bytes = None,
                    client_hash: str = None, content_hash: str = None,
                    blob_format: int = None) -> dict:
        if content is None:
            content = generate_random_bytes(1024)
        if client_hash is None:
            client_hash = hashlib.sha256(content).hexdigest()
        h = {
            **self._auth_headers(),
            "x-blob-type": blob_type,
            "x-client-hash": client_hash,
            "Content-Type": "application/octet-stream",
        }
        if content_hash:
            h["x-content-hash"] = content_hash
        if blob_format is not None:
            h["x-blob-format"] = str(blob_format)
        r = self.session.post(self._url("/api/blobs"), data=content, headers=h)
        r.raise_for_status()
        return r.json()

    def list_blobs(self, **params) -> dict:
        r = self.get("/api/blobs", params=params)
        r.raise_for_status()
        return r.json()

    def download_blob(self, blob_id: str, gallery_token: str = None) -> requests.Response:
        """Download a blob. A blob that belongs to a secure gallery is gated:
        pass the unlock token, exactly as the clients do (`x-gallery-token`)."""
        headers = {"x-gallery-token": gallery_token} if gallery_token else None
        return self.get(f"/api/blobs/{blob_id}", headers=headers)

    def delete_blob(self, blob_id: str) -> requests.Response:
        return self.delete(f"/api/blobs/{blob_id}")

    # ── Trash helpers ────────────────────────────────────────────────

    def list_trash(self, **params) -> dict:
        r = self.get("/api/trash", params=params)
        r.raise_for_status()
        return r.json()

    def restore_trash(self, trash_id: str) -> requests.Response:
        return self.post(f"/api/trash/{trash_id}/restore")

    def permanent_delete_trash(self, trash_id: str) -> requests.Response:
        return self.delete(f"/api/trash/{trash_id}")

    def empty_trash(self) -> dict:
        r = self.delete("/api/trash")
        r.raise_for_status()
        return r.json()

    def soft_delete_blob(self, blob_id: str, filename: str = "test.jpg",
                         mime_type: str = "image/jpeg", size_bytes: int = None,
                         **kwargs) -> dict:
        body = {"filename": filename, "mime_type": mime_type, **kwargs}
        if size_bytes is not None:
            body["size_bytes"] = size_bytes
        r = self.post(f"/api/blobs/{blob_id}/trash", json_data=body)
        r.raise_for_status()
        return r.json()

    # ── Secure gallery helpers ───────────────────────────────────────

    def list_secure_galleries(self) -> dict:
        r = self.get("/api/galleries/secure")
        r.raise_for_status()
        return r.json()

    def create_secure_gallery(self, name: str) -> dict:
        r = self.post("/api/galleries/secure", json_data={"name": name})
        r.raise_for_status()
        return r.json()

    def unlock_secure_gallery(self, password: str) -> dict:
        r = self.post("/api/galleries/secure/unlock", json_data={"password": password})
        r.raise_for_status()
        return r.json()

    def get_secure_gallery_blob_ids(self) -> dict:
        r = self.get("/api/galleries/secure/blob-ids")
        r.raise_for_status()
        return r.json()

    def add_secure_gallery_item(self, gallery_id: str, blob_id: str,
                                gallery_token: str) -> dict:
        r = self.post(
            f"/api/galleries/secure/{gallery_id}/items",
            json_data={"blob_id": blob_id},
            headers={"x-gallery-token": gallery_token},
        )
        r.raise_for_status()
        return r.json()

    def list_secure_gallery_items(self, gallery_id: str, gallery_token: str) -> dict:
        r = self.get(
            f"/api/galleries/secure/{gallery_id}/items",
            headers={"x-gallery-token": gallery_token},
        )
        r.raise_for_status()
        return r.json()

    def delete_secure_gallery(self, gallery_id: str) -> requests.Response:
        return self.delete(f"/api/galleries/secure/{gallery_id}")

    def remove_secure_gallery_item(self, gallery_id: str, item_id: str) -> requests.Response:
        """Remove an item from a secure gallery (returns it to the regular gallery)."""
        return self.delete(f"/api/galleries/secure/{gallery_id}/items/{item_id}")

    def move_secure_gallery_item(
        self, source_gallery_id: str, item_id: str, target_gallery_id: str
    ) -> requests.Response:
        """Move an item from one secure gallery to another (#31/#43).

        Reassigns the membership row rather than re-cloning.  A photo may now
        live in SEVERAL secure albums (Z1), so this is no longer the only way to
        get it into a second one — ``add_secure_gallery_item`` on another album
        adds a membership while keeping the first.  Moving into an album that
        already holds the photo is refused with a 409: "at most once per album"
        is the half of the old one-secure-album invariant that survives.
        """
        return self.post(
            f"/api/galleries/secure/{source_gallery_id}/items/{item_id}/move",
            json_data={"target_gallery_id": target_gallery_id},
        )

    # ── Shared album helpers ─────────────────────────────────────────

    def list_shared_albums(self) -> list:
        r = self.get("/api/sharing/albums")
        r.raise_for_status()
        return r.json()

    def create_shared_album(self, name: str) -> dict:
        r = self.post("/api/sharing/albums", json_data={"name": name})
        r.raise_for_status()
        return r.json()

    def delete_shared_album(self, album_id: str) -> requests.Response:
        return self.delete(f"/api/sharing/albums/{album_id}")

    def list_album_members(self, album_id: str) -> list:
        r = self.get(f"/api/sharing/albums/{album_id}/members")
        r.raise_for_status()
        return r.json()

    def add_album_member(self, album_id: str, user_id: str) -> dict:
        r = self.post(f"/api/sharing/albums/{album_id}/members", json_data={"user_id": user_id})
        r.raise_for_status()
        return r.json()

    def remove_album_member(self, album_id: str, user_id: str) -> requests.Response:
        return self.delete(f"/api/sharing/albums/{album_id}/members/{user_id}")

    def list_album_photos(self, album_id: str) -> list:
        r = self.get(f"/api/sharing/albums/{album_id}/photos")
        r.raise_for_status()
        return r.json()

    def add_album_photo(self, album_id: str, photo_ref: str,
                        ref_type: str = "photo") -> dict:
        r = self.post(
            f"/api/sharing/albums/{album_id}/photos",
            json_data={"photo_ref": photo_ref, "ref_type": ref_type},
        )
        r.raise_for_status()
        return r.json()

    def remove_album_photo(self, album_id: str, photo_id: str) -> requests.Response:
        return self.delete(f"/api/sharing/albums/{album_id}/photos/{photo_id}")

    def list_sharing_users(self) -> list:
        r = self.get("/api/sharing/users")
        r.raise_for_status()
        return r.json()

    # ── Tags ─────────────────────────────────────────────────────────

    def list_tags(self) -> dict:
        r = self.get("/api/tags")
        r.raise_for_status()
        return r.json()

    def add_tag(self, photo_id: str, tag: str) -> requests.Response:
        return self.post(f"/api/photos/{photo_id}/tags", json_data={"tag": tag})

    def remove_tag(self, photo_id: str, tag: str) -> requests.Response:
        return self.delete(f"/api/photos/{photo_id}/tags", json_data={"tag": tag})

    def get_photo_tags(self, photo_id: str) -> dict:
        r = self.get(f"/api/photos/{photo_id}/tags")
        r.raise_for_status()
        return r.json()

    def search(self, query: str, limit: int = 50) -> dict:
        r = self.get("/api/search", params={"q": query, "limit": limit})
        r.raise_for_status()
        return r.json()

    # ── AI recognition helpers ───────────────────────────────────────

    def ai_status(self) -> dict:
        r = self.get("/api/ai/status")
        r.raise_for_status()
        return r.json()

    def ai_toggle(self, enabled: bool) -> requests.Response:
        return self.post("/api/ai/toggle", json_data={"enabled": enabled})

    def ai_reprocess(self, photo_ids: list = None) -> dict:
        body = {}
        if photo_ids is not None:
            body["photo_ids"] = photo_ids
        r = self.post("/api/ai/reprocess", json_data=body)
        r.raise_for_status()
        return r.json()

    def ai_list_face_clusters(self) -> list:
        r = self.get("/api/ai/faces")
        r.raise_for_status()
        return r.json()

    def ai_list_cluster_photos(self, cluster_id: int) -> list:
        r = self.get(f"/api/ai/faces/{cluster_id}/photos")
        r.raise_for_status()
        return r.json()

    def ai_list_photo_faces(self, photo_id: str) -> list:
        """Every face detected on one photo, with its person (cluster) id —
        independent of the People list's >= 2-photo rule."""
        r = self.get(f"/api/ai/photos/{photo_id}/faces")
        r.raise_for_status()
        return r.json()

    def ai_rename_face_cluster(self, cluster_id: int, name: str) -> requests.Response:
        return self.put(f"/api/ai/faces/{cluster_id}/name", json_data={"name": name})

    def ai_merge_face_clusters(self, cluster_ids: list) -> dict:
        r = self.post("/api/ai/faces/merge", json_data={"cluster_ids": cluster_ids})
        r.raise_for_status()
        return r.json()

    def ai_split_face_cluster(self, detection_ids: list) -> dict:
        r = self.post("/api/ai/faces/split", json_data={"detection_ids": detection_ids})
        r.raise_for_status()
        return r.json()

    def ai_list_object_classes(self) -> list:
        r = self.get("/api/ai/objects")
        r.raise_for_status()
        return r.json()

    def ai_list_object_photos(self, class_name: str) -> list:
        r = self.get(f"/api/ai/objects/{class_name}/photos")
        r.raise_for_status()
        return r.json()

    # ── Pet cluster helpers ──────────────────────────────────────────

    def ai_list_pet_clusters(self) -> list:
        r = self.get("/api/ai/pets")
        r.raise_for_status()
        return r.json()

    def ai_list_pet_cluster_photos(self, cluster_id: int) -> list:
        r = self.get(f"/api/ai/pets/{cluster_id}/photos")
        r.raise_for_status()
        return r.json()

    def ai_rename_pet_cluster(self, cluster_id: int, name: str) -> "requests.Response":
        return self.put(f"/api/ai/pets/{cluster_id}/name", json_data={"name": name})

    def ai_merge_pet_clusters(self, cluster_ids: list) -> dict:
        r = self.post("/api/ai/pets/merge", json_data={"cluster_ids": cluster_ids})
        r.raise_for_status()
        return r.json()

    # ── Geolocation helpers ──────────────────────────────────────────

    def geo_settings(self) -> dict:
        r = self.get("/api/settings/geo")
        r.raise_for_status()
        return r.json()

    def geo_update_settings(self, **kwargs) -> requests.Response:
        return self.post("/api/settings/geo", json_data=kwargs)

    def geo_locations(self) -> list:
        r = self.get("/api/geo/locations")
        r.raise_for_status()
        return r.json()

    def geo_location_photos(self, country_code: str, city: str) -> list:
        r = self.get(f"/api/geo/locations/{country_code}/{city}")
        r.raise_for_status()
        return r.json()

    def geo_countries(self) -> list:
        r = self.get("/api/geo/countries")
        r.raise_for_status()
        return r.json()

    def geo_map_photos(self) -> list:
        r = self.get("/api/geo/map")
        r.raise_for_status()
        return r.json()

    def geo_timeline(self) -> list:
        r = self.get("/api/geo/timeline")
        r.raise_for_status()
        return r.json()

    def geo_timeline_year(self, year: int) -> list:
        r = self.get(f"/api/geo/timeline/{year}")
        r.raise_for_status()
        return r.json()

    def geo_timeline_month_photos(self, year: int, month: int) -> list:
        r = self.get(f"/api/geo/timeline/{year}/{month}")
        r.raise_for_status()
        return r.json()

    def geo_scrub(self, confirm: bool = True) -> dict:
        r = self.post("/api/geo/scrub", json_data={"confirm": confirm})
        r.raise_for_status()
        return r.json()

    # ── Metadata editing helpers ─────────────────────────────────────

    def metadata_update(self, photo_id: str, **fields) -> dict:
        """PATCH /api/photos/{id}/metadata — update metadata fields."""
        r = self.patch(f"/api/photos/{photo_id}/metadata", json_data=fields)
        r.raise_for_status()
        return r.json()

    def metadata_update_raw(self, photo_id: str, **fields) -> 'requests.Response':
        """PATCH /api/photos/{id}/metadata — return raw response (for error testing)."""
        return self.patch(f"/api/photos/{photo_id}/metadata", json_data=fields)

    def metadata_get_full(self, photo_id: str) -> dict:
        """GET /api/photos/{id}/metadata/full — full metadata including EXIF."""
        r = self.get(f"/api/photos/{photo_id}/metadata/full")
        r.raise_for_status()
        return r.json()

    def metadata_write_exif(self, photo_id: str) -> dict:
        """POST /api/photos/{id}/metadata/write-exif — write DB metadata to file EXIF."""
        r = self.post(f"/api/photos/{photo_id}/metadata/write-exif")
        r.raise_for_status()
        return r.json()

    # ── Transcode helpers ──────────────────────────────────────────

    def transcode_status(self) -> dict:
        """GET /api/transcode/status — GPU transcode status."""
        r = self.get("/api/transcode/status")
        r.raise_for_status()
        return r.json()

    # ── Admin helpers ────────────────────────────────────────────────

    def admin_create_user(self, username: str, password: str, role: str = "user") -> dict:
        r = self.post("/api/admin/users", json_data={"username": username, "password": password, "role": role})
        r.raise_for_status()
        return r.json()

    def admin_list_users(self) -> list:
        r = self.get("/api/admin/users")
        r.raise_for_status()
        return r.json()

    def admin_delete_user(self, user_id: str) -> requests.Response:
        return self.delete(f"/api/admin/users/{user_id}")

    def admin_store_encryption_key(self, key_hex: str) -> dict:
        r = self.post("/api/admin/encryption/store-key", json_data={"key_hex": key_hex})
        r.raise_for_status()
        return r.json()

    # ── Backup admin helpers ─────────────────────────────────────────

    def admin_list_backup_servers(self) -> dict:
        r = self.get("/api/admin/backup/servers")
        r.raise_for_status()
        return r.json()

    def admin_add_backup_server(self, name: str, address: str,
                                api_key: str = None, sync_hours: int = 1) -> dict:
        body = {"name": name, "address": address, "sync_frequency_hours": sync_hours}
        if api_key:
            body["api_key"] = api_key
        r = self.post("/api/admin/backup/servers", json_data=body)
        r.raise_for_status()
        return r.json()

    def admin_trigger_sync(self, server_id: str) -> dict:
        r = self.post(f"/api/admin/backup/servers/{server_id}/sync")
        r.raise_for_status()
        return r.json()

    def admin_get_sync_logs(self, server_id: str) -> list:
        r = self.get(f"/api/admin/backup/servers/{server_id}/logs")
        r.raise_for_status()
        return r.json()

    def admin_backup_server_status(self, server_id: str) -> dict:
        r = self.get(f"/api/admin/backup/servers/{server_id}/status")
        r.raise_for_status()
        return r.json()

    def admin_recover_from_backup(self, server_id: str) -> dict:
        r = self.post(f"/api/admin/backup/servers/{server_id}/recover")
        r.raise_for_status()
        return r.json()

    def admin_get_backup_mode(self) -> dict:
        r = self.get("/api/admin/backup/mode")
        r.raise_for_status()
        return r.json()

    def admin_set_backup_mode(self, mode: str) -> dict:
        r = self.post("/api/admin/backup/mode", json_data={"mode": mode})
        r.raise_for_status()
        return r.json()

    def admin_get_backup_photos(self, server_id: str) -> list:
        r = self.get(f"/api/admin/backup/servers/{server_id}/photos")
        r.raise_for_status()
        return r.json()

    def admin_force_sync(self) -> dict:
        r = self.post("/api/admin/backup/force-sync")
        r.raise_for_status()
        return r.json()

    def admin_trigger_autoscan(self) -> dict:
        r = self.post("/api/admin/photos/auto-scan")
        r.raise_for_status()
        return r.json()

    def admin_trigger_scan(self) -> dict:
        """Trigger the user-scoped filesystem scan (POST /api/admin/photos/scan)."""
        r = self.post("/api/admin/photos/scan")
        r.raise_for_status()
        return r.json()

    def admin_conversion_status(self) -> dict:
        """GET /api/admin/conversion-status — poll conversion progress."""
        r = self.get("/api/admin/conversion-status")
        r.raise_for_status()
        return r.json()

    def wait_for_conversion(self, timeout: float = 60.0, poll_interval: float = 1.0):
        """Wait for the background conversion ingest engine to finish.

        After a scan, conversion happens asynchronously.  This helper polls
        the conversion status endpoint until:
        1. Conversion becomes active (or total > 0), then
        2. Conversion finishes (active=false).

        If conversion never starts within a grace period, we return anyway
        (there may be nothing to convert).

        LIMIT: this is a settling delay, not proof. `total` keeps the LAST
        pass's count until the next pass starts, so after any earlier
        conversion this reads "started" at once; and a pass shorter than the
        poll interval can be missed entirely. When a test needs a specific
        file converted, poll for that photo instead (test_18
        `_wait_for_converted`, test_85's retry loop).
        """
        import time

        deadline = time.time() + timeout
        seen_active = False
        # Grace period: wait at least this long for conversion to start
        grace_deadline = time.time() + 8.0

        while time.time() < deadline:
            try:
                status = self.admin_conversion_status()
                is_active = status.get("active", False)
                has_work = status.get("total", 0) > 0

                if is_active or has_work:
                    seen_active = True

                if seen_active and not is_active:
                    # Conversion started and finished
                    time.sleep(1.0)
                    return

                if not seen_active and time.time() > grace_deadline:
                    # Conversion never started — nothing to convert
                    return
            except Exception:
                pass
            time.sleep(poll_interval)
        # Timed out — return anyway, tests will catch assertion failures

    # ── Backup serve endpoints (X-API-Key auth) ─────────────────────

    def backup_list(self) -> list:
        r = self.get("/api/backup/list", headers={"X-API-Key": self.api_key})
        r.raise_for_status()
        return r.json()

    def backup_list_trash(self) -> list:
        r = self.get("/api/backup/list-trash", headers={"X-API-Key": self.api_key})
        r.raise_for_status()
        return r.json()

    def backup_list_users(self) -> list:
        r = self.get("/api/backup/list-users", headers={"X-API-Key": self.api_key})
        r.raise_for_status()
        return r.json()

    def backup_list_blobs(self) -> list:
        r = self.get("/api/backup/list-blobs", headers={"X-API-Key": self.api_key})
        r.raise_for_status()
        return r.json()

    # ── Settings / diagnostics ───────────────────────────────────────

    def storage_stats(self) -> dict:
        r = self.get("/api/settings/storage-stats")
        r.raise_for_status()
        return r.json()

    def health(self) -> dict:
        r = self.session.get(self._url("/health"))
        r.raise_for_status()
        return r.json()

    def setup_status(self) -> dict:
        r = self.get("/api/setup/status")
        r.raise_for_status()
        return r.json()


# ── Real-world sample library helper ───────────────────────────────────────

def sample_files_root() -> str:
    """Return the root directory for real-world sample files.

    Honours the ``SAMPLE_FILES_ROOT`` env var so CI and contributor machines
    can override the default (which assumes the dev box layout).
    """
    import os
    return os.environ.get(
        "SAMPLE_FILES_ROOT",
        os.path.expanduser("~/Desktop/Sample_files"),
    )


def load_sample(category: str, name: str) -> bytes:
    """Load a real sample file's raw bytes.

    ``category`` is a sub-folder under ``SAMPLE_FILES_ROOT`` (e.g. ``"image"``,
    ``"video"``, ``"AI/subtypes/panorama"``).  If the requested file is not
    present on the runner, ``pytest.skip`` is called so CI without the
    sample bundle stays green.
    """
    import os
    import pytest as _pytest

    root = sample_files_root()
    path = os.path.join(root, category, name)
    if not os.path.exists(path):
        _pytest.skip(
            f"Sample file not present: {path} "
            f"(set SAMPLE_FILES_ROOT to the directory containing the sample library)"
        )
    with open(path, "rb") as f:
        return f.read()


# ── Test data generators ─────────────────────────────────────────────

def generate_test_jpeg(width: int = 2, height: int = 2) -> bytes:
    """Generate a valid JPEG file for upload tests using PIL.

    The previous hand-crafted minimal JPEG was missing an AC Huffman table,
    causing the Rust ``image`` crate to reject it during thumbnail generation
    (falling back to a 512×512 placeholder and masking aspect-ratio bugs).
    """
    from PIL import Image as _PILImage
    import io as _io

    img = _PILImage.new("RGB", (width, height), color=(128, 64, 32))
    buf = _io.BytesIO()
    img.save(buf, format="JPEG", quality=85)
    return buf.getvalue()


def generate_unique_jpeg(width: int = 2, height: int = 2) -> bytes:
    """`generate_test_jpeg()` with a random COM (comment) segment after SOI, so
    every call has its own content hash.

    `generate_test_jpeg()` is byte-identical on every call, and the server
    dedups on (user_id, photo_hash): a scan or upload of it by a user who
    already has one registers nothing. test_18's native-scan test passed alone
    and registered 0 after test_06 (session 43, S2). Use this wherever a test
    needs a NEW photo, not a duplicate."""
    import struct as _struct
    import uuid as _uuid

    jpeg = generate_test_jpeg(width, height)
    comment = f"simple-photos-test {_uuid.uuid4().hex}".encode("ascii")
    com = b"\xff\xfe" + _struct.pack(">H", len(comment) + 2) + comment
    return jpeg[:2] + com + jpeg[2:]


def generate_test_png() -> bytes:
    """Generate a minimal valid 1x1 red PNG."""
    import struct
    import zlib

    def chunk(chunk_type: bytes, data: bytes) -> bytes:
        c = chunk_type + data
        crc = struct.pack(">I", zlib.crc32(c) & 0xFFFFFFFF)
        return struct.pack(">I", len(data)) + c + crc

    sig = b"\x89PNG\r\n\x1a\n"
    ihdr = chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
    raw = zlib.compress(b"\x00\xff\x00\x00")  # filter byte + RGB
    idat = chunk(b"IDAT", raw)
    iend = chunk(b"IEND", b"")
    return sig + ihdr + idat + iend


def generate_test_gif(width: int = 20, height: int = 20, frames: int = 3) -> bytes:
    """Generate a minimal animated GIF for upload tests using PIL."""
    from PIL import Image as _PILImage
    import io as _io

    colors = [(255, 0, 0), (0, 255, 0), (0, 0, 255)]
    img_frames = [
        _PILImage.new("RGB", (width, height), color=colors[i % len(colors)])
        for i in range(frames)
    ]
    buf = _io.BytesIO()
    img_frames[0].save(
        buf,
        format="GIF",
        save_all=True,
        append_images=img_frames[1:],
        loop=0,
        duration=100,
    )
    return buf.getvalue()


def generate_test_bmp(width: int = 8, height: int = 8) -> bytes:
    """Generate a valid BMP file for upload tests using PIL."""
    from PIL import Image as _PILImage
    import io as _io

    img = _PILImage.new("RGB", (width, height), color=(0, 128, 255))
    buf = _io.BytesIO()
    img.save(buf, format="BMP")
    return buf.getvalue()


def generate_random_bytes(size: int = 1024) -> bytes:
    """Generate random bytes for blob uploads."""
    return os.urandom(size)


def build_gps_exif_app1(lat: float, lon: float,
                        date_str: Optional[str] = "2024:07:15 10:30:00") -> bytes:
    """Build a JPEG APP1 (EXIF) marker segment carrying GPS coordinates and,
    when ``date_str`` is given, a DateTimeOriginal tag.

    Returns just the marker segment (``FF E1 <len> Exif\\0\\0 <TIFF...>``);
    splice it in right after the SOI marker: ``jpeg[:2] + app1 + jpeg[2:]``.

    Pass ``date_str=None`` to embed GPS WITHOUT a date — this exercises the
    "has location but no timestamp" edge case: such photos resolve a city
    (so they appear in the map / locations) but never form a trip or memory,
    both of which require ``taken_at IS NOT NULL``.

    The dated layout is byte-for-byte identical to the original generator the
    E2E suite already relies on; the no-date branch simply drops the Exif
    sub-IFD and its IFD0 pointer.
    """
    import struct

    def _dms_rationals(decimal_degrees: float):
        dd = abs(decimal_degrees)
        d = int(dd)
        m = int((dd - d) * 60)
        s = (dd - d - m / 60.0) * 3600.0
        return ((d, 1), (m, 1), (int(round(s * 100)), 100))

    lat_dms = _dms_rationals(lat)
    lon_dms = _dms_rationals(lon)
    lat_ref = b"S\x00" if lat < 0 else b"N\x00"
    lon_ref = b"W\x00" if lon < 0 else b"E\x00"

    include_date = date_str is not None

    # TIFF header (little-endian), IFD0 at offset 8.
    tiff_hdr = b"II" + struct.pack("<HI", 42, 8)

    # IFD0 always carries a GPSInfo pointer; when dated it also carries an
    # Exif sub-IFD pointer (for DateTimeOriginal).
    ifd0_count = 2 if include_date else 1
    ifd0_size = 2 + ifd0_count * 12 + 4

    cursor = 8 + ifd0_size
    if include_date:
        exif_ifd_offset = cursor
        cursor += 2 + 1 * 12 + 4
    gps_ifd_offset = cursor
    cursor += 2 + 4 * 12 + 4

    if include_date:
        dto_bytes = date_str.encode("ascii") + b"\x00"
        dto_offset = cursor
        cursor += len(dto_bytes)

    lat_data_offset = cursor
    lat_data = b"".join(struct.pack("<II", n, d) for n, d in lat_dms)
    cursor += len(lat_data)
    lon_data_offset = cursor
    lon_data = b"".join(struct.pack("<II", n, d) for n, d in lon_dms)

    # IFD0
    ifd0 = struct.pack("<H", ifd0_count)
    if include_date:
        ifd0 += struct.pack("<HHII", 0x8769, 4, 1, exif_ifd_offset)  # ExifIFD
    ifd0 += struct.pack("<HHII", 0x8825, 4, 1, gps_ifd_offset)       # GPSInfo
    ifd0 += struct.pack("<I", 0)

    body = tiff_hdr + ifd0

    if include_date:
        exif_ifd = struct.pack("<H", 1)
        exif_ifd += struct.pack("<HHII", 0x9003, 2, len(dto_bytes), dto_offset)
        exif_ifd += struct.pack("<I", 0)
        body += exif_ifd

    # GPS IFD: LatRef, Lat, LonRef, Lon
    gps_ifd = struct.pack("<H", 4)
    gps_ifd += struct.pack("<HHI", 1, 2, 2) + lat_ref + b"\x00\x00"  # LatRef
    gps_ifd += struct.pack("<HHII", 2, 5, 3, lat_data_offset)        # Lat
    gps_ifd += struct.pack("<HHI", 3, 2, 2) + lon_ref + b"\x00\x00"  # LonRef
    gps_ifd += struct.pack("<HHII", 4, 5, 3, lon_data_offset)        # Lon
    gps_ifd += struct.pack("<I", 0)
    body += gps_ifd

    if include_date:
        body += dto_bytes
    body += lat_data + lon_data

    app1_payload = b"Exif\x00\x00" + body
    return struct.pack(">HH", 0xFFE1, len(app1_payload) + 2) + app1_payload


def build_datetime_exif_app1(date_str: str = "2020:06:15 10:30:00") -> bytes:
    """Build a JPEG APP1 (EXIF) segment carrying only DateTimeOriginal (no GPS).

    Splice after the SOI marker like :func:`build_gps_exif_app1`.  Used for the
    "has a date but no location" edge case (timeline only — no location album).
    """
    import struct

    dto_bytes = date_str.encode("ascii") + b"\x00"
    tiff_hdr = b"II" + struct.pack("<HI", 42, 8)
    exif_ifd_off = 8 + 2 + 12 + 4
    ifd0 = struct.pack("<H", 1)
    ifd0 += struct.pack("<HHII", 0x8769, 4, 1, exif_ifd_off)
    ifd0 += struct.pack("<I", 0)
    dto_off = exif_ifd_off + 2 + 12 + 4
    exif_ifd = struct.pack("<H", 1)
    exif_ifd += struct.pack("<HHII", 0x9003, 2, len(dto_bytes), dto_off)
    exif_ifd += struct.pack("<I", 0)
    body = tiff_hdr + ifd0 + exif_ifd + dto_bytes
    app1_payload = b"Exif\x00\x00" + body
    return struct.pack(">HH", 0xFFE1, len(app1_payload) + 2) + app1_payload


def generate_test_jpeg_with_gps(lat: float, lon: float,
                                date_str: str = "2024:07:15 10:30:00",
                                width: int = 4, height: int = 4) -> bytes:
    """Generate a JPEG with EXIF GPS coordinates and DateTimeOriginal.

    Thin wrapper: render a solid JPEG, then splice in the GPS EXIF segment
    built by :func:`build_gps_exif_app1`.
    """
    from PIL import Image as _PILImage
    import io as _io

    img = _PILImage.new("RGB", (width, height), (64, 128, 32))
    jpeg_buf = _io.BytesIO()
    img.save(jpeg_buf, format="JPEG", quality=95)
    jpeg_data = jpeg_buf.getvalue()
    app1 = build_gps_exif_app1(lat, lon, date_str)
    return jpeg_data[:2] + app1 + jpeg_data[2:]


def encrypt_blob_payload(raw_data: bytes, key_hex: str,
                         filename: str = "test.jpg",
                         mime_type: str = "image/jpeg") -> bytes:
    """Create an encrypted blob matching the client wire format.

    Builds the JSON envelope (``{"v":1, "data":"<base64>", ...}``),
    encrypts it with AES-256-GCM, and returns ``nonce || ciphertext+tag``.
    """
    import base64
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM

    envelope = json.dumps({
        "v": 1,
        "filename": filename,
        "mime_type": mime_type,
        "data": base64.b64encode(raw_data).decode("ascii"),
    })
    key = bytes.fromhex(key_hex)
    nonce = os.urandom(12)
    aesgcm = AESGCM(key)
    ciphertext = aesgcm.encrypt(nonce, envelope.encode("utf-8"), None)
    return nonce + ciphertext


def random_username(prefix: str = "testuser") -> str:
    suffix = "".join(random.choices(string.ascii_lowercase + string.digits, k=8))
    return f"{prefix}{suffix}"


def random_password() -> str:
    """Generate a password that meets complexity requirements (8+ chars)."""
    return "Test" + "".join(random.choices(string.ascii_letters + string.digits, k=12)) + "!1"


def unique_filename(ext: str = "jpg") -> str:
    # Accept both "jpg" and ".jpg" forms — strip a single leading dot
    # so callers don't accidentally produce "name..jpg" which the server
    # rejects as an unsupported file format.
    ext = ext.lstrip(".") or "jpg"
    return f"test_{int(time.time() * 1000)}_{random.randint(1000, 9999)}.{ext}"


# ── Conversion test media generators ────────────────────────────────

def _ffmpeg_available() -> bool:
    """Check if ffmpeg is installed."""
    import subprocess
    try:
        subprocess.run(["ffmpeg", "-version"], capture_output=True, timeout=5)
        return True
    except (FileNotFoundError, subprocess.TimeoutExpired):
        return False


def generate_test_tiff_with_exif(exif_date: str = "2020:06:15 10:30:00") -> bytes:
    """Generate image bytes with EXIF DateTimeOriginal for conversion testing.

    Creates a valid JPEG with an embedded APP1 EXIF segment containing
    DateTimeOriginal. The bytes are returned as-is; callers should upload
    with a .tiff filename to trigger conversion. The Rust EXIF parser
    detects container format by magic bytes (not extension) so it will
    correctly read the EXIF DateTimeOriginal from these JPEG bytes.
    """
    from PIL import Image
    import io

    # Step 1: Create a small JPEG
    img = Image.new("RGB", (4, 4), (255, 0, 0))
    jpeg_buf = io.BytesIO()
    img.save(jpeg_buf, format="JPEG", quality=95)
    jpeg_data = jpeg_buf.getvalue()

    # Step 2+3: splice in a DateTimeOriginal-only EXIF segment after the SOI.
    app1 = build_datetime_exif_app1(exif_date)
    return jpeg_data[:2] + app1 + jpeg_data[2:]


def generate_test_tiff() -> bytes:
    """Generate a minimal valid TIFF image: 2×2 RGB pixels, RANDOM per call.

    The pixels are random so every call has a distinct content hash. They used
    to be a fixed red, so every TIFF upload in a session deduplicated into the
    first one: in the full suite test_18's scan registered 0 files and
    test_93's red fixture never got its own row (session 43). The pixel strip
    is still the final 12 bytes (test_93's `_tiff` recolours it).
    """
    import struct
    # Minimal little-endian TIFF with a single 2×2 RGB strip.
    # IFD with required tags: ImageWidth, ImageLength, BitsPerSample,
    # Compression (none), PhotometricInterpretation, StripOffsets,
    # SamplesPerPixel, RowsPerStrip, StripByteCounts.
    width, height = 2, 2
    pixel_data = os.urandom(width * height * 3)
    strip_offset = 8 + 2 + (12 * 10) + 4 + 6  # header + IFD entries + next_ifd + bps_data
    bps_offset = 8 + 2 + (12 * 10) + 4  # After IFD, before pixel data

    def tag(tag_id, typ, count, value):
        return struct.pack("<HHII", tag_id, typ, count, value)

    ifd = struct.pack("<H", 10)  # 10 entries
    ifd += tag(0x0100, 3, 1, width)           # ImageWidth
    ifd += tag(0x0101, 3, 1, height)          # ImageLength
    ifd += tag(0x0102, 3, 3, bps_offset)      # BitsPerSample (pointer)
    ifd += tag(0x0103, 3, 1, 1)               # Compression = None
    ifd += tag(0x0106, 3, 1, 2)               # PhotometricInterpretation = RGB
    ifd += tag(0x0111, 4, 1, strip_offset)    # StripOffsets
    ifd += tag(0x0115, 3, 1, 3)               # SamplesPerPixel
    ifd += tag(0x0116, 4, 1, height)          # RowsPerStrip
    ifd += tag(0x0117, 4, 1, len(pixel_data)) # StripByteCounts
    ifd += tag(0x011C, 3, 1, 1)               # PlanarConfiguration = Chunky
    ifd += struct.pack("<I", 0)               # Next IFD = 0 (none)
    bps_data = struct.pack("<HHH", 8, 8, 8)  # 8 bits per sample × 3

    header = b"II" + struct.pack("<HI", 42, 8)  # Little-endian TIFF, IFD at offset 8
    return header + ifd + bps_data + pixel_data


def generate_test_video_mkv(duration: float = 0.5) -> bytes:
    """Generate a short test MKV video using ffmpeg."""
    import subprocess, tempfile
    fd, path = tempfile.mkstemp(suffix=".mkv")
    os.close(fd)
    try:
        subprocess.run([
            "ffmpeg", "-y", "-f", "lavfi", "-i",
            f"color=c=blue:s=64x64:d={duration}",
            "-f", "lavfi", "-i", f"sine=f=440:d={duration}",
            "-c:v", "libx264", "-preset", "ultrafast",
            "-c:a", "aac", "-b:a", "64k",
            path,
        ], capture_output=True, timeout=30, check=True)
        with open(path, "rb") as f:
            return f.read()
    finally:
        if os.path.exists(path):
            os.unlink(path)


def generate_test_video_avi(duration: float = 0.5) -> bytes:
    """Generate a short test AVI video using ffmpeg."""
    import subprocess, tempfile
    fd, path = tempfile.mkstemp(suffix=".avi")
    os.close(fd)
    try:
        subprocess.run([
            "ffmpeg", "-y", "-f", "lavfi", "-i",
            f"color=c=green:s=64x64:d={duration}",
            "-c:v", "mpeg4", "-q:v", "5",
            path,
        ], capture_output=True, timeout=30, check=True)
        with open(path, "rb") as f:
            return f.read()
    finally:
        if os.path.exists(path):
            os.unlink(path)


def generate_test_audio_aiff(duration: float = 0.5) -> bytes:
    """Generate a short test AIFF audio file using ffmpeg."""
    import subprocess, tempfile
    fd, path = tempfile.mkstemp(suffix=".aiff")
    os.close(fd)
    try:
        subprocess.run([
            "ffmpeg", "-y", "-f", "lavfi", "-i",
            f"sine=f=440:d={duration}",
            path,
        ], capture_output=True, timeout=30, check=True)
        with open(path, "rb") as f:
            return f.read()
    finally:
        if os.path.exists(path):
            os.unlink(path)


def generate_test_audio_m4a(duration: float = 0.5) -> bytes:
    """Generate a short test M4A (AAC) audio file using ffmpeg."""
    import subprocess, tempfile
    fd, path = tempfile.mkstemp(suffix=".m4a")
    os.close(fd)
    try:
        subprocess.run([
            "ffmpeg", "-y", "-f", "lavfi", "-i",
            f"sine=f=880:d={duration}",
            "-c:a", "aac", "-b:a", "64k",
            path,
        ], capture_output=True, timeout=30, check=True)
        with open(path, "rb") as f:
            return f.read()
    finally:
        if os.path.exists(path):
            os.unlink(path)


def generate_test_heic() -> bytes:
    """Generate a test HEIC image using ffmpeg (requires libx265).

    Returns empty bytes if the system ffmpeg cannot encode HEIC.
    """
    import subprocess, tempfile
    fd, path = tempfile.mkstemp(suffix=".heic")
    os.close(fd)
    try:
        result = subprocess.run([
            "ffmpeg", "-y", "-f", "lavfi", "-i",
            "color=c=red:s=64x64",
            "-frames:v", "1",
            "-c:v", "libx265", "-tag:v", "hvc1",
            path,
        ], capture_output=True, timeout=30)
        if result.returncode != 0:
            return b""
        with open(path, "rb") as f:
            return f.read()
    except (FileNotFoundError, subprocess.TimeoutExpired):
        return b""
    finally:
        if os.path.exists(path):
            os.unlink(path)


# ── Wait helpers ─────────────────────────────────────────────────────

def wait_for_server(base_url: str, timeout: float = 30.0, interval: float = 0.5):
    """Block until the server's /health endpoint responds 200."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            r = requests.get(f"{base_url}/health", timeout=2)
            if r.status_code == 200:
                return
        except requests.ConnectionError:
            pass
        time.sleep(interval)
    raise TimeoutError(f"Server at {base_url} did not become ready within {timeout}s")


def wait_for_sync(client: APIClient, server_id: str, timeout: float = 60.0,
                  interval: float = 2.0):
    """Wait for a sync operation to complete (status != 'running').

    `partial` (some transfers failed) is terminal too, and raises at once with the
    log's error: it used to fall through to the timeout, so one unsendable row
    cost 120 s per test and hid WHY (TODO.md F9).
    """
    deadline = time.time() + timeout
    while time.time() < deadline:
        logs = client.admin_get_sync_logs(server_id)
        if logs:
            latest = logs[0] if isinstance(logs, list) else logs
            status = latest.get("status", "")
            if status == "partial":
                raise AssertionError(
                    f"Sync ended 'partial': {latest.get('error') or latest}"
                )
            if status in ("success", "error", "completed"):
                return latest
        time.sleep(interval)
    raise TimeoutError(f"Sync did not complete within {timeout}s")


def assert_photo_in_list(photos: list, photo_id: str, msg: str = ""):
    """Assert that a photo ID exists in a list of photo records."""
    ids = [p["id"] for p in photos]
    assert photo_id in ids, f"Photo {photo_id} not found in list. {msg}\nIDs: {ids}"


def assert_photo_not_in_list(photos: list, photo_id: str, msg: str = ""):
    """Assert that a photo ID does NOT exist in a list of photo records."""
    ids = [p["id"] for p in photos]
    assert photo_id not in ids, f"Photo {photo_id} unexpectedly found in list. {msg}"


# ── Shared sync / backup helpers ─────────────────────────────────────

def trigger_and_wait(admin_client, server_id, timeout=120):
    """Trigger a backup sync and wait for completion.

    Retries the trigger if a sync/recovery is already in progress.
    """
    import requests as _requests
    deadline = time.time() + timeout
    triggered = False
    while time.time() < deadline:
        try:
            admin_client.admin_trigger_sync(server_id)
            triggered = True
            break
        except _requests.exceptions.HTTPError as exc:
            resp = getattr(exc, "response", None)
            if resp is not None and resp.status_code == 400 and (
                "already in progress" in resp.text or "in progress" in resp.text
            ):
                time.sleep(3)
            else:
                raise
    if not triggered:
        raise TimeoutError(
            f"Could not start sync for {server_id} within {timeout}s "
            "(another sync/recovery kept the lock)"
        )
    remaining = max(5, deadline - time.time())
    return wait_for_sync(admin_client, server_id, timeout=remaining)


def assert_no_duplicates(id_list, label):
    """Assert that no ID appears more than once in a list."""
    from collections import Counter
    counts = Counter(id_list)
    dupes = {k: v for k, v in counts.items() if v > 1}
    assert not dupes, f"DUPLICATE {label}: {dupes}"


def backup_photo_ids(backup_client) -> list:
    """Return ALL photo IDs on backup (raw list, duplicates preserved)."""
    return [p["id"] for p in backup_client.backup_list()]


def backup_blob_ids(backup_client) -> list:
    """Return ALL blob IDs on backup (raw list, duplicates preserved)."""
    return [b["id"] for b in backup_client.backup_list_blobs()]


def backup_trash_ids(backup_client) -> list:
    """Return ALL trash item IDs on backup (raw list, duplicates preserved)."""
    return [t["id"] for t in backup_client.backup_list_trash()]


def backup_user_ids(backup_client) -> list:
    """Return ALL user IDs on backup."""
    return [u["id"] for u in backup_client.backup_list_users()]


def aes_gcm_decrypt(key_hex, data):
    """Decrypt AES-256-GCM data: [12-byte nonce][ciphertext + 16-byte tag]."""
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    _NONCE_LENGTH = 12
    key = bytes.fromhex(key_hex)
    assert len(key) == 32, f"Key must be 32 bytes, got {len(key)}"
    if len(data) < _NONCE_LENGTH + 16:
        raise ValueError(
            f"aes/gcm: invalid nonce length — data too short "
            f"({len(data)} bytes, minimum {_NONCE_LENGTH + 16})"
        )
    nonce = data[:_NONCE_LENGTH]
    ciphertext = data[_NONCE_LENGTH:]
    try:
        return AESGCM(key).decrypt(nonce, ciphertext, None)
    except Exception as e:
        raise ValueError(f"AES/GCM decryption failed: {e}")


def login_on_server(base_url, username, password):
    """Login as a user on any server. Returns an APIClient or None."""
    client = APIClient(base_url)
    try:
        client.login(username, password)
        client.username = username
        return client
    except Exception as e:
        print(f"[WARN] Could not login as {username} on {base_url}: {e}")
        return None


def wait_for_encryption(client, photo_id, max_wait=30):
    """Poll encrypted-sync until the photo has encrypted_blob_id set."""
    start = time.time()
    while time.time() - start < max_wait:
        res = client.encrypted_sync(limit=500)
        for p in res.get("photos", []):
            if p["id"] == photo_id and p.get("encrypted_blob_id"):
                return p["encrypted_blob_id"]
        time.sleep(1)
    return None


def web_gallery_items(client, label=""):
    """Simulate the web client's useGalleryData combined gallery view.

    Returns (sync_photos, blob_items, combined_visible, synced_blob_ids).
    """
    # Phase 1: encrypted-sync (all pages)
    sync_photos = []
    cursor = None
    while True:
        params = {"limit": 500}
        if cursor:
            params["after"] = cursor
        res = client.encrypted_sync(**params)
        sync_photos.extend(res.get("photos", []))
        cursor = res.get("next_cursor")
        if not cursor:
            break

    # Phase 2: list_blobs for all media types
    blob_items = []
    for btype in ("photo", "gif", "video", "audio"):
        page_cursor = None
        while True:
            params = {"blob_type": btype, "limit": 200}
            if page_cursor:
                params["after"] = page_cursor
            res = client.list_blobs(**params)
            blobs = res.get("blobs", [])
            blob_items.extend(blobs)
            page_cursor = res.get("next_cursor")
            if not page_cursor:
                break

    # Phase 3+4 merge: synced encrypted_blob_ids used for dedup
    synced_blob_ids = {
        p["encrypted_blob_id"]
        for p in sync_photos
        if p.get("encrypted_blob_id")
    }
    unsynced_blobs = [b for b in blob_items if b["id"] not in synced_blob_ids]

    combined = {}
    for p in sync_photos:
        if not p.get("encrypted_blob_id"):
            continue
        combined[p["id"]] = {"source": "encrypted-sync", "type": "photo", "photo": p}
    for b in unsynced_blobs:
        combined[b["id"]] = {"source": "list_blobs", "type": b.get("blob_type", "?"), "blob": b}

    if label:
        print(f"\n[{label}] encrypted-sync: {len(sync_photos)} photos")
        print(f"[{label}] list_blobs: {len(blob_items)} blobs (all types)")
        print(f"[{label}] synced_blob_ids: {synced_blob_ids}")
        print(f"[{label}] unsynced_blobs: {len(unsynced_blobs)}")
        print(f"[{label}] combined visible: {len(combined)}")
        for k, v in combined.items():
            print(f"  {k} via {v['source']} ({v['type']})")

    return sync_photos, blob_items, combined, synced_blob_ids


def secure_blob_id_set(client):
    """Return the set of blob IDs from the secureBlobIds endpoint."""
    data = client.get_secure_gallery_blob_ids()
    return set(data.get("blob_ids", []))
