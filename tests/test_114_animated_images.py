"""
Test 114: animated images are classified from their content (TODO.md §1 O1).

Why this exists (measured on CT132, 2026-12-03)
-----------------------------------------------
Rows tagged `photo` included ≈807 animated WebPs and 5 GIFs saved as `.jpeg`.
The phone takes its MIME from MediaStore (the file extension) and
`register-encrypted` trusted it, so none of them reached the GIF album, the
badge or grid autoplay. `media_type = 'gif'` now means "animated image": the
server decrypts the head of every uploaded `photo` blob and re-classifies it.
An animated WebP keeps `mime_type = image/webp` — only GIF bytes are `image/gif`.

The backfill for stored rows (`/admin/maintenance/animated-retag`) is
unit-tested against the real schema in `maintenance/animated_retag_tests.rs`;
this file pins the upload path and the endpoint wiring.
"""

from helpers import encrypt_blob_payload, generate_random_bytes, generate_test_jpeg

# Must match conftest.py TEST_ENCRYPTION_KEY (stored on the server by the fixture).
_KEY_HEX = "a" * 64
RETAG = "/api/admin/maintenance/animated-retag"

# A complete 1x1 GIF.
GIF_1PX = (
    b"GIF89a\x01\x00\x01\x00\x80\x00\x00\xff\xff\xff\x00\x00\x00"
    b"!\xf9\x04\x01\x00\x00\x00\x00,\x00\x00\x00\x00\x01\x00\x01\x00\x00\x02\x02D\x01\x00;"
)


def _webp(animated: bool) -> bytes:
    """A WebP container head (VP8X) — what the sniff reads — plus filler."""
    flags = 0x02 if animated else 0x10
    head = b"RIFF\x00\x10\x00\x00WEBPVP8X\x0a\x00\x00\x00" + bytes([flags]) + b"\x00" * 11
    return head + generate_random_bytes(256)


def _register_upload(client, media: bytes, filename: str, mime: str) -> dict:
    """The phone's call order: thumb blob, media blob, register with ITS mime."""
    thumb = client.upload_blob("thumbnail", generate_random_bytes(512))["blob_id"]
    blob = client.upload_blob(
        "photo", encrypt_blob_payload(media, _KEY_HEX, filename=filename, mime_type=mime)
    )["blob_id"]
    r = client.post("/api/photos/register-encrypted", json_data={
        "filename": filename,
        "mime_type": mime,
        "media_type": "photo",
        "width": 1,
        "height": 1,
        "taken_at": "2026-12-03T10:00:00Z",
        "encrypted_blob_id": blob,
        "encrypted_thumb_blob_id": thumb,
        "photo_hash": generate_random_bytes(6).hex(),
    })
    assert r.status_code == 201, r.text
    photo_id = r.json()["photo_id"]
    rows = [p for p in client.encrypted_sync_all() if p["id"] == photo_id]
    assert len(rows) == 1, photo_id
    return rows[0]


class TestUploadIsClassifiedFromContent:

    def test_a_gif_named_jpeg_is_a_gif(self, user_client):
        row = _register_upload(user_client, GIF_1PX, "koxh9545xdgc1.jpeg", "image/jpeg")
        assert row["media_type"] == "gif"
        assert row["mime_type"] == "image/gif"

    def test_an_animated_webp_is_a_gif_that_keeps_its_mime(self, user_client):
        row = _register_upload(user_client, _webp(True), "clip.webp", "image/webp")
        assert row["media_type"] == "gif"
        assert row["mime_type"] == "image/webp"

    def test_a_still_webp_and_a_jpeg_stay_photos(self, user_client):
        still = _register_upload(user_client, _webp(False), "still.webp", "image/webp")
        assert (still["media_type"], still["mime_type"]) == ("photo", "image/webp")
        jpeg = _register_upload(user_client, generate_test_jpeg(), "a.jpg", "image/jpeg")
        assert (jpeg["media_type"], jpeg["mime_type"]) == ("photo", "image/jpeg")


def test_retag_is_admin_only(user_client):
    for path in ("", "/undo"):
        r = user_client.post(RETAG + path, json_data={"run_id": "00000000-0000-4000-8000-000000000000"})
        assert r.status_code == 403, (path, r.status_code, r.text)


def test_retag_is_a_dry_run_by_default_and_apply_needs_the_count(primary_admin):
    r = primary_admin.post(RETAG, json_data={})
    assert r.status_code == 200, r.text
    report = r.json()
    assert report["dry_run"] is True
    assert report["run_id"] is None
    assert report["retagged"] == 0
    for key in ("scanned", "found", "found_gif", "found_webp", "unreadable", "sample"):
        assert key in report, key

    r = primary_admin.post(RETAG, json_data={"apply": True})
    assert r.status_code == 400, (r.status_code, r.text)
    r = primary_admin.post(RETAG, json_data={"apply": True, "confirm_count": report["found"] + 1})
    assert r.status_code == 409, (r.status_code, r.text)


def test_undo_refuses_a_bad_run_id_and_an_unknown_run_is_empty(primary_admin):
    r = primary_admin.post(RETAG + "/undo", json_data={"run_id": "", "apply": True})
    assert r.status_code == 400, r.text
    r = primary_admin.post(RETAG + "/undo", json_data={
        "run_id": "00000000-0000-4000-8000-000000000000", "apply": True,
    })
    assert r.status_code == 200, r.text
    assert r.json()["pending"] == 0
