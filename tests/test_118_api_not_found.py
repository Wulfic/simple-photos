"""
Test 118: an unknown `/api/*` path answers a JSON 404 (TODO.md §2).

Before the fix the `/api` router had no fallback of its own: with the web
frontend configured the outer SPA fallback answered `200 text/html`
(index.html), and in this suite's config (`static_root = ""`) axum answered
an empty-bodied 404 — neither is something an API client can parse. The unit
test `http_utils::spa_fallback_tests` covers the SPA case and was watched
failing (200 html) with the fallback removed.
"""

import pytest
import requests


@pytest.mark.parametrize("method,path", [
    ("GET", "/api/no-such-endpoint"),
    ("GET", "/api/photos/xyz/no-such-child"),
    ("POST", "/api/ai/pets/no-such-action"),
    ("GET", "/api"),
])
def test_unknown_api_path_is_json_404(primary_server, primary_admin, method, path):
    r = primary_admin.session.request(
        method, primary_admin._url(path), headers=primary_admin._auth_headers(), json={},
    )
    assert r.status_code == 404, r.text
    assert r.headers.get("content-type", "").startswith("application/json"), r.headers
    assert r.json() == {"error": "Not found"}


def test_unknown_api_path_is_404_without_auth(primary_server):
    """No token: still 404, not 401 — the path does not exist for anyone."""
    r = requests.get(f"{primary_server.base_url}/api/no-such-endpoint", timeout=10)
    assert r.status_code == 404, r.text
    assert r.json() == {"error": "Not found"}


def test_api_health_alias_stays_healthy(primary_server):
    """Compose files written by install.sh / install.ps1 health-check `/api/health`.

    It was never a route — it passed only through the SPA fallback — so the JSON
    404 fallback turned the 12-08 deploy's health poll red. It is a real alias now.
    """
    r = requests.get(f"{primary_server.base_url}/api/health", timeout=10)
    assert r.status_code == 200, r.text
    assert r.json()["status"] == "ok"
    assert r.json() == requests.get(f"{primary_server.base_url}/health", timeout=10).json()


def test_known_routes_unaffected(primary_server, primary_admin):
    assert requests.get(f"{primary_server.base_url}/health", timeout=10).status_code == 200
    assert primary_admin.get("/api/ai/pets").status_code == 200
    # A known path without a token is still the handler's 401, not the fallback.
    assert requests.get(f"{primary_server.base_url}/api/ai/pets", timeout=10).status_code == 401
