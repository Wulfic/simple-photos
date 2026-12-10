"""Seed the local test rig (scripts/rig/rig.ps1 seed) — fake users + Lorem Picsum photos.

THIS PC ONLY: refuses any primary that is not on 127.0.0.1 / localhost, so the
fake accounts can never land on a real server (CT132).

Idempotent: re-running creates only what is missing (users that don't exist
yet, photos up to --per-user per user).
"""
import argparse
import os
import secrets
import sys
from urllib.parse import urlparse

import requests

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "tests"))
from helpers import APIClient  # noqa: E402  (path set above)

ADMIN = "rigadmin"
USERS = ["alice", "bob", "carol"]
# Portrait, landscape, square, panorama-ish — so the justified grid has work.
SIZES = [(1200, 800), (800, 1200), (1000, 1000), (1600, 600), (900, 1350)]


def read_env(path: str) -> dict:
    out = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if line and "=" in line:
                k, v = line.split("=", 1)
                out[k] = v
    return out


def login_or_setup(base: str, password: str) -> APIClient:
    admin = APIClient(base)
    r = admin.post("/api/setup/init", json_data={"username": ADMIN, "password": password})
    if r.status_code not in (200, 201):
        print(f"[seed] setup/init answered {r.status_code}: {r.text} - trying to log in (already initialised?)")
    admin.login(ADMIN, password)
    return admin


def ensure_user(admin: APIClient, name: str, password: str) -> None:
    existing = {u["username"] for u in admin.admin_list_users()}
    if name in existing:
        return
    admin.admin_create_user(name, password, role="user")
    print(f"[seed] created user {name}")


def picsum(seed: str, w: int, h: int) -> bytes:
    url = f"https://picsum.photos/seed/{seed}/{w}/{h}.jpg"
    r = requests.get(url, timeout=30, headers={"User-Agent": "sp-rig-seed"})
    r.raise_for_status()
    if not r.headers.get("content-type", "").startswith("image/"):
        raise RuntimeError(f"{url} returned {r.headers.get('content-type')}, not an image")
    return r.content


def seed_photos(client: APIClient, user: str, per_user: int) -> int:
    have = client.list_photos(limit=500).get("photos", [])
    names = {p.get("filename") for p in have}
    added = 0
    for i in range(per_user):
        filename = f"{user}-{i:02d}.jpg"
        if filename in names:
            continue
        w, h = SIZES[i % len(SIZES)]
        data = picsum(f"sp-rig-{user}-{i}", w, h)
        client.upload_photo(filename, content=data, mime_type="image/jpeg")
        added += 1
    return added


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--primary", required=True)
    ap.add_argument("--env", required=True)
    ap.add_argument("--per-user", type=int, default=20)
    args = ap.parse_args()

    host = urlparse(args.primary).hostname
    if host not in ("127.0.0.1", "localhost"):
        print(f"[seed] REFUSING: {args.primary} is not a local rig (fake accounts never go to a real server)")
        return 2

    env = read_env(args.env)
    password = env["RIG_PASSWORD"]
    admin = login_or_setup(args.primary, password)
    # The instance key the server encrypts library photos with. A real install
    # gets it from the admin's first WEB login (derived from the password); the
    # rig stores its own, like the E2E harness. Don't log into the web UI as
    # rigadmin: that would replace it with the password-derived key.
    key = env.get("ENCRYPTION_KEY")
    if not key:
        key = secrets.token_hex(32)
        with open(args.env, "a", encoding="utf-8") as f:
            f.write(f"ENCRYPTION_KEY={key}\n")
    admin.admin_store_encryption_key(key)
    print("[seed] instance encryption key stored")
    for u in USERS:
        ensure_user(admin, u, password)

    for u in USERS:
        c = APIClient(args.primary)
        c.login(u, password)
        n = seed_photos(c, u, args.per_user)
        print(f"[seed] {u}: uploaded {n} new photo(s)")
    print(f"[seed] done - users {ADMIN}, {', '.join(USERS)}; password in {args.env}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
