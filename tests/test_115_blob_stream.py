"""
Test 115: `GET /api/blobs/{id}/stream` — decrypted, Range-capable media (O11).

Why this exists (measured on CT132, 2026-12-03)
-----------------------------------------------
The server reads the NAS at ~1 GB/s and decrypts AES-GCM at ~3.9 GB/s, yet
videos were "extremely slow": the web viewer downloaded the WHOLE encrypted
blob, decrypted it in JS, and only then handed it to `<video>` — every video,
Secure Gallery items and #49 rungs included (787 videos, up to 4.6 GB). The
stream route lets the player fetch just the ranges it needs, decrypted
server-side. It is addressed by blob id because that is the id the clients hold
for regular videos, secure items and rungs alike.

These tests pin: plaintext out (both blob formats), Range across a v2 frame
boundary, `?token=` auth for media elements, the secure-album gate, and that a
non-media blob is refused.
"""

import json
import os
import struct

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from conftest import TEST_ENCRYPTION_KEY, USER_PASSWORD
from helpers import encrypt_blob_payload, generate_random_bytes

CHUNK = 4 * 1024 * 1024  # server/src/blobs/chunked.rs CHUNK_SIZE


def _frame(key: bytes, plain: bytes) -> bytes:
    nonce = os.urandom(12)
    return nonce + AESGCM(key).encrypt(nonce, plain, None)


def _v2_blob(media: bytes, mime: str = "video/mp4") -> bytes:
    """A v2 chunked container, byte-for-byte the server's own layout."""
    key = bytes.fromhex(TEST_ENCRYPTION_KEY)
    meta = json.dumps({"v": 2, "filename": "clip.mp4", "mime_type": mime,
                       "chunk_size": CHUNK, "data_len": len(media)}).encode()
    out = bytearray(b"SPCHNKB2")
    mf = _frame(key, meta)
    out += struct.pack(">I", len(mf)) + mf
    for i in range(0, len(media), CHUNK):
        fr = _frame(key, media[i:i + CHUNK])
        out += struct.pack(">I", len(fr)) + fr
    return bytes(out)


def _register_video(client, blob_id: str, mime: str = "video/mp4") -> str:
    thumb = client.upload_blob("thumbnail", generate_random_bytes(256))["blob_id"]
    r = client.post("/api/photos/register-encrypted", json_data={
        "filename": "clip.mp4", "mime_type": mime, "media_type": "video",
        "width": 1920, "height": 1080, "duration_secs": 3.0,
        "taken_at": "2026-12-03T10:00:00Z",
        "encrypted_blob_id": blob_id, "encrypted_thumb_blob_id": thumb,
        "photo_hash": generate_random_bytes(6).hex(),
    })
    assert r.status_code == 201, r.text
    return r.json()["photo_id"]


def _stream(client, blob_id, *, rng=None, token=True, gallery_token=None):
    """GET the stream like a <video> element: auth in the query, no header."""
    params = {}
    if token:
        params["token"] = client.access_token
    if gallery_token:
        params["gallery_token"] = gallery_token
    headers = {"Range": rng} if rng else {}
    return client.session.get(client._url(f"/api/blobs/{blob_id}/stream"),
                              params=params, headers=headers)


class TestStreamServesPlaintext:

    def test_v2_range_across_a_frame_boundary(self, user_client):
        media = generate_random_bytes(CHUNK + 300_000)
        blob = user_client.upload_blob("video", _v2_blob(media), blob_format=2)["blob_id"]
        _register_video(user_client, blob)

        start, end = CHUNK - 100, CHUNK + 99
        r = _stream(user_client, blob, rng=f"bytes={start}-{end}")
        assert r.status_code == 206, r.text
        assert r.content == media[start:end + 1]
        assert r.headers["Content-Range"] == f"bytes {start}-{end}/{len(media)}"
        assert r.headers["Content-Type"] == "video/mp4"

        whole = _stream(user_client, blob)
        assert whole.status_code == 200
        assert whole.content == media

    def test_open_ended_range_streams_every_frame_to_the_end(self, user_client):
        # A player's first request is `bytes=0-` (the whole file); the server
        # streams that 206 frame by frame instead of collecting it in memory.
        media = generate_random_bytes(2 * CHUNK + 123_456)
        blob = user_client.upload_blob("video", _v2_blob(media), blob_format=2)["blob_id"]
        _register_video(user_client, blob)

        r = _stream(user_client, blob, rng="bytes=0-")
        assert r.status_code == 206, r.text
        assert r.headers["Content-Range"] == f"bytes 0-{len(media) - 1}/{len(media)}"
        assert int(r.headers["Content-Length"]) == len(media)
        assert r.content == media

        start = CHUNK + 7  # mid-frame start, open end: a seek
        tail = _stream(user_client, blob, rng=f"bytes={start}-")
        assert tail.status_code == 206, tail.text
        assert tail.content == media[start:]

    def test_v1_blob_is_served_decrypted(self, user_client):
        media = generate_random_bytes(50_000)
        enc = encrypt_blob_payload(media, TEST_ENCRYPTION_KEY, filename="a.mp4", mime_type="video/mp4")
        blob = user_client.upload_blob("video", enc)["blob_id"]
        _register_video(user_client, blob)
        r = _stream(user_client, blob, rng="bytes=10-19")
        assert r.status_code == 206, r.text
        assert r.content == media[10:20]


class TestStreamIsGated:

    def test_needs_a_session(self, user_client):
        blob = user_client.upload_blob("video", _v2_blob(generate_random_bytes(1000)), blob_format=2)["blob_id"]
        assert _stream(user_client, blob, token=False).status_code == 401

    def test_another_users_blob_is_not_found(self, user_client, second_user_client):
        blob = user_client.upload_blob("video", _v2_blob(generate_random_bytes(1000)), blob_format=2)["blob_id"]
        assert _stream(second_user_client, blob).status_code == 404

    def test_a_secure_video_needs_the_unlock_token(self, user_client):
        media = generate_random_bytes(2000)
        blob = user_client.upload_blob("video", _v2_blob(media), blob_format=2)["blob_id"]
        _register_video(user_client, blob)
        gallery = user_client.create_secure_gallery("Stream Gate")
        token = user_client.unlock_secure_gallery(USER_PASSWORD)["gallery_token"]
        user_client.add_secure_gallery_item(gallery["gallery_id"], blob, token)

        assert _stream(user_client, blob).status_code in (401, 403)
        r = _stream(user_client, blob, gallery_token=token)
        assert r.status_code == 200, r.text
        assert r.content == media
        assert "no-store" in r.headers.get("Cache-Control", "")

    def test_a_non_media_blob_is_refused(self, user_client):
        blob = user_client.upload_blob("thumbnail", generate_random_bytes(500))["blob_id"]
        assert _stream(user_client, blob).status_code == 400
