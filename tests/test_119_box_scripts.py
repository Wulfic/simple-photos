"""
Test 119: the committed CT132 box scripts (scripts/box/, TODO.md §2).

- census.sh must count WARN/ERROR in `docker logs` output, whose level words are
  wrapped in ANSI colour codes. The 12-07 census grep counted 0 on such lines;
  `test_census_counts_coloured_levels` was watched failing (0/0) with the
  colour-stripping `sed` removed.
- backup-db.sh must refuse a missing or unsafe NAME before it touches anything
  (it exits before `cd /opt/simple-photos`, so this runs anywhere).

No server needed; skipped where bash is missing.
"""

import os
import shutil
import subprocess

import pytest

BOX = os.path.join(os.path.dirname(__file__), "..", "scripts", "box")
BASH = shutil.which("bash")
pytestmark = pytest.mark.skipif(BASH is None, reason="bash not on PATH")

E = "\x1b["
LOG = "\n".join([
    f"2026-12-08T17:24:34.341208Z {E}32m INFO{E}0m simple_photos_server::ai: start user_id=u1",
    f"2026-12-08T17:24:35.000000Z {E}33m WARN{E}0m simple_photos_server::conv: retiring video rendition photo_id=p1",
    f"2026-12-08T17:24:36.000000Z {E}33m WARN{E}0m simple_photos_server::conv: retiring video rendition photo_id=p2",
    f"2026-12-08T17:24:37.000000Z {E}31mERROR{E}0m simple_photos_server::db: Database error: locked",
    "",
])


def _run(script, env_extra, tmp_path):
    env = {k: v for k, v in os.environ.items() if k not in ("NAME", "ROLLBACK_TAG", "LOG_FILE")}
    env.update(env_extra)
    return subprocess.run(
        [BASH, os.path.join(BOX, script)], env=env, cwd=tmp_path,
        capture_output=True, text=True, timeout=60,
    )


def test_census_counts_coloured_levels(tmp_path):
    log = tmp_path / "docker.log"
    log.write_bytes(LOG.encode())
    r = _run("census.sh", {"LOG_FILE": str(log)}, tmp_path)
    assert r.returncode == 0, r.stderr
    assert "ERROR: 1  WARN: 2" in r.stdout, r.stdout
    # The two WARNs differ only by id ⇒ grouped as one message.
    assert "2 WARN simple_photos_server::conv: retiring video rendition photo_id=*" in r.stdout, r.stdout


def test_census_clean_log_is_zero_and_succeeds(tmp_path):
    log = tmp_path / "docker.log"
    log.write_bytes(LOG.splitlines()[0].encode() + b"\n")
    r = _run("census.sh", {"LOG_FILE": str(log)}, tmp_path)
    assert r.returncode == 0, r.stderr
    assert "ERROR: 0  WARN: 0" in r.stdout, r.stdout


@pytest.mark.parametrize("env", [{}, {"NAME": ""}, {"NAME": "../../etc"}, {"NAME": "a b"}])
def test_backup_refuses_missing_or_unsafe_name(tmp_path, env):
    r = _run("backup-db.sh", env, tmp_path)
    assert r.returncode != 0
    assert "B=" not in r.stdout  # never reached the mkdir
    assert list(tmp_path.iterdir()) == []
