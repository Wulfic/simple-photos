"""
E2E DDT: Panorama / 360° aspect-ratio fallback detection.

When XMP `GPano:ProjectionType` is missing or stripped, the server falls
back to image dimensions to assign `photo_subtype`:

* aspect ∈ [1.97, 2.03] **and** ``width >= 4000`` → ``equirectangular``
* aspect ``>= 2.5`` (horizontal) → ``panorama`` — the **Strict** threshold,
  the default for every user (only an explicit per-user ``ai_enabled =
  'false'`` drops to the Loose 2.0; ``pano_sensitivity_for_user``)
* long edge ``< 2048``, aspect ``< 2.5``, or any TALL image → no subtype

History: 1.8 / 1024 / 1500 over-matched ultra-wide landscapes; 2.0 still
tagged 2:1 wallpapers and 20:9 phone shots (Strict 2.5 since July, Q6 on
12-08); the tall-image rule tagged portraits and was dropped (#29, 7-18).
This file still asserted the 2.0 + tall rules until session 43.
"""

from __future__ import annotations

import time

import pytest

from helpers import APIClient, generate_test_jpeg, unique_filename


# ── helpers ────────────────────────────────────────────────────────────────


def _upload(client: APIClient, content: bytes) -> str:
    result = client.upload_photo(
        filename=unique_filename(),
        content=content,
        mime_type="image/jpeg",
    )
    return result["photo_id"]


def _wait_for_photo(client: APIClient, photo_id: str, timeout: float = 10.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        for p in client.list_photos()["photos"]:
            if p["id"] == photo_id:
                return p
        time.sleep(0.25)
    raise TimeoutError(f"Photo {photo_id} not visible after {timeout}s")


# ── DDT table ──────────────────────────────────────────────────────────────
# Each row: (width, height, expected_subtype)
#
# Boundary, min, max, and negative cases each appear as distinct rows per
# project rule (DDT must cover boundaries and invalid inputs).

ASPECT_FALLBACK_CASES = [
    # ── True 360° equirectangular: 2:1 aspect AND width >= 4000 ─────
    pytest.param(5760, 2880, "equirectangular", id="equirect_5760x2880_pixel_360"),
    pytest.param(7680, 3840, "equirectangular", id="equirect_7680x3840_high_res_360"),
    pytest.param(4000, 2000, "equirectangular", id="equirect_min_width_4000"),

    # ── Panorama (cylindrical / wide stitch) ────────────────────────
    pytest.param(7000, 1000, "panorama", id="panorama_7to1"),
    pytest.param(9000, 2000, "panorama", id="panorama_45to1_real_phone_pano"),
    pytest.param(3000, 1000, "panorama", id="panorama_3to1"),
    # Exactly the Strict threshold (2.5:1) is a panorama…
    pytest.param(2500, 1000, "panorama", id="panorama_strict_boundary_2_5"),
    # …just below it is not.
    pytest.param(2490, 1000, None, id="aspect_2_49_below_strict_threshold"),
    # 2:1 BELOW 4000 width: neither 360° (too narrow) nor a Strict panorama.
    pytest.param(3000, 1500, None, id="aspect_2to1_below_4000_untagged"),
    pytest.param(2200, 1100, None, id="aspect_2to1_min_long_edge_untagged"),
    # Tall images are never tagged from aspect alone (#29).
    pytest.param(1080, 4000, None, id="tall_3_7to1_not_tagged"),

    # ── Negatives: must NOT receive a subtype ───────────────────────
    pytest.param(800, 400, None, id="too_small_below_2048_long_edge"),
    pytest.param(1500, 1000, None, id="aspect_1_5_not_panorama"),
    pytest.param(4000, 3000, None, id="standard_4_3_photo"),
    pytest.param(1920, 1080, None, id="hd_16_9_not_panorama"),
    # Old 1.8:1 phone landscape — used to false-positive as panorama,
    # now correctly left untagged.
    pytest.param(5760, 3200, None, id="ultra_wide_18to1_landscape_no_longer_pano"),
    # 9:16 portrait video — must not be tagged vertical-panorama.
    pytest.param(2160, 3840, None, id="portrait_video_9_16_not_pano"),
    # Long-edge below 2048 (old 1024 threshold) must now be skipped.
    pytest.param(1024, 500, None, id="long_edge_1024_below_new_floor"),
]


@pytest.mark.parametrize("width,height,expected_subtype", ASPECT_FALLBACK_CASES)
def test_aspect_ratio_fallback_assigns_subtype(
    user_client: APIClient, width: int, height: int, expected_subtype
):
    """Upload a JPEG with no XMP and confirm aspect-ratio fallback."""
    content = generate_test_jpeg(width=width, height=height)
    photo_id = _upload(user_client, content)
    photo = _wait_for_photo(user_client, photo_id)
    assert photo.get("photo_subtype") == expected_subtype, (
        f"width={width} height={height} aspect={width/height:.3f} "
        f"expected={expected_subtype!r} got={photo.get('photo_subtype')!r}"
    )


def test_aspect_fallback_filter_returns_panorama(user_client: APIClient):
    """The /api/photos?subtype=panorama filter must include aspect-only panoramas."""
    pano_id = _upload(user_client, generate_test_jpeg(width=7000, height=1000))
    normal_id = _upload(user_client, generate_test_jpeg(width=800, height=600))
    _wait_for_photo(user_client, pano_id)
    _wait_for_photo(user_client, normal_id)

    data = user_client.list_photos(subtype="panorama")
    ids = [p["id"] for p in data["photos"]]
    assert pano_id in ids
    assert normal_id not in ids


def test_aspect_fallback_filter_returns_equirectangular(user_client: APIClient):
    """The equirectangular filter must include aspect-only 360° detections."""
    eq_id = _upload(user_client, generate_test_jpeg(width=4000, height=2000))
    pano_id = _upload(user_client, generate_test_jpeg(width=7000, height=1000))
    _wait_for_photo(user_client, eq_id)
    _wait_for_photo(user_client, pano_id)

    data = user_client.list_photos(subtype="equirectangular")
    ids = [p["id"] for p in data["photos"]]
    assert eq_id in ids
    assert pano_id not in ids
