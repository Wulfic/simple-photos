"""
Test 122: deploy-fresh.ps1 / deploy-fresh.sh guards (TODO.md §2 R1, session 42).

- `deploy-fresh.ps1 -DryRun` must have no side effects: it used to `git push` for real
  (gotchas 11-26 / 12-01 / 12-03) and run the local npm + gradle builds.
- The fresh WIPE must be opt-in (`-Wipe` / `--wipe`). It used to be the default in both
  scripts, and every deploy passes `-Yes` — one forgotten `-NoWipe` deleted the live DB.
- Contradictory flags are refused.

Safety of the test itself: every ps1 run is forced to `-DryRun`, points PveHost/ServerHost
at 127.0.0.1, and runs a COPY of the script inside a throwaway git repo whose origin is a
local bare repo (the script pushes from its own folder). The sh is never run whole (it does
`git reset --hard`): only its "Defaults / CLI" block is cut out and run alone.
"""

import os
import shutil
import subprocess

import pytest

from test_119_box_scripts import _find_bash

ROOT = os.path.join(os.path.dirname(__file__), "..")
PS1 = os.path.join(ROOT, "deploy-fresh.ps1")
SH = os.path.join(ROOT, "deploy-fresh.sh")

POWERSHELL = shutil.which("powershell") or shutil.which("pwsh")
BASH = _find_bash()

needs_ps = pytest.mark.skipif(POWERSHELL is None, reason="no PowerShell")
needs_bash = pytest.mark.skipif(BASH is None, reason="no working bash")


def _git(cwd, *args):
    r = subprocess.run(
        ["git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "init.defaultBranch=dev", *args],
        cwd=cwd, capture_output=True, text=True, timeout=60,
    )
    assert r.returncode == 0, (args, r.stderr)
    return r.stdout.strip()


@pytest.fixture
def repo(tmp_path):
    """A work repo holding a copy of deploy-fresh.ps1, one commit AHEAD of its bare origin."""
    origin = tmp_path / "origin.git"
    work = tmp_path / "work"
    _git(tmp_path, "init", "--bare", str(origin))
    _git(tmp_path, "init", str(work))
    shutil.copy(PS1, work / "deploy-fresh.ps1")
    (work / ".gitignore").write_text(".env\n")
    _git(work, "add", ".")
    _git(work, "commit", "-m", "base")
    _git(work, "remote", "add", "origin", str(origin))
    _git(work, "push", "origin", "dev")
    (work / "new.txt").write_text("not pushed\n")
    _git(work, "add", "new.txt")
    _git(work, "commit", "-m", "ahead")
    # A dummy credential: if the script still loads one in a dry run, it must not abort
    # there — the tests below must fail on the push/wipe behaviour, not on a missing .env.
    (work / ".env").write_text("SUDO_PASSWORD=dummy-not-a-real-password\n")
    return work, origin


def _origin_head(origin):
    return _git(origin, "rev-parse", "refs/heads/dev")


def _ps(work, *args):
    assert "-DryRun" in args, "test_122 only ever runs the deploy script as a dry run"
    r = subprocess.run(
        [POWERSHELL, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
         "-File", str(work / "deploy-fresh.ps1"),
         "-PveHost", "127.0.0.1", "-ServerHost", "127.0.0.1", *args],
        cwd=work, capture_output=True, text=True, timeout=180,
    )
    return r.returncode, r.stdout + r.stderr


@needs_ps
def test_dryrun_does_not_push(repo):
    work, origin = repo
    before = _origin_head(origin)
    rc, out = _ps(work, "-DryRun", "-NoWipe", "-SkipWebBuild", "-SkipAndroid")
    assert _origin_head(origin) == before, "a -DryRun pushed to origin:\n" + out
    assert rc == 0, out
    assert "DRYRUN would run: git push origin dev" in out, out


@needs_ps
def test_dryrun_skips_local_builds(repo):
    work, origin = repo
    # No web/ or android/ in the temp repo: a real build attempt would fail the run.
    rc, out = _ps(work, "-DryRun", "-NoWipe")
    assert rc == 0, out
    assert "DRYRUN would build web" in out, out
    assert "DRYRUN would build the APK" in out, out
    assert not (work / "web").exists()


@needs_ps
def test_default_does_not_wipe(repo):
    work, origin = repo
    rc, out = _ps(work, "-DryRun", "-SkipWebBuild", "-SkipAndroid")
    assert rc == 0, out
    assert "Fresh wipe : False" in out, out
    assert "deploy-fresh.sh --branch 'dev' --instance 'simple-photos' --yes --no-wipe" in out, out


@needs_ps
def test_wipe_is_explicit(repo):
    work, origin = repo
    rc, out = _ps(work, "-DryRun", "-Wipe", "-SkipWebBuild", "-SkipAndroid")
    assert rc == 0, out
    assert "Fresh wipe : True" in out, out
    assert "--yes --wipe" in out and "--no-wipe" not in out, out


@needs_ps
@pytest.mark.parametrize("flags", [["-Wipe", "-NoWipe"], ["-WipeTakeout"], ["-NoWipe", "-WipeTakeout"]])
def test_contradictory_wipe_flags_refused(repo, flags):
    work, origin = repo
    before = _origin_head(origin)
    rc, out = _ps(work, "-DryRun", "-SkipWebBuild", "-SkipAndroid", *flags)
    assert rc == 1, out
    assert "FATAL" in out, out
    assert _origin_head(origin) == before


# ── deploy-fresh.sh: its CLI block only ──────────────────────────────────────

def _sh_cli(tmp_path, *args):
    lines = open(SH, encoding="utf-8").read().split("\n")
    start = next(i for i, x in enumerate(lines) if x.startswith("# ── Defaults / CLI"))
    marker = [i for i, x in enumerate(lines) if x.startswith("# ── end CLI")]
    end = marker[0] if marker else next(i for i in range(start, len(lines)) if lines[i] == "done")
    block = "\n".join(lines[start:end + 1])
    # Guard: the cut must be parsing only — never the reset / wipe below it.
    for bad in ("git reset", "rm -", "docker", "safe_purge"):
        assert bad not in block, f"CLI block contains '{bad}' — the cut is wrong"
    script = tmp_path / "cli.sh"
    script.write_bytes((block + '\necho "DO_WIPE=$DO_WIPE WIPE_TAKEOUT=$WIPE_TAKEOUT"\n').encode())
    r = subprocess.run([BASH, str(script), *args], capture_output=True, text=True, timeout=30)
    return r.returncode, r.stdout, r.stderr


@needs_bash
@pytest.mark.parametrize("args,want", [
    ([], "DO_WIPE=false WIPE_TAKEOUT=false"),
    (["--no-wipe"], "DO_WIPE=false WIPE_TAKEOUT=false"),
    (["--yes"], "DO_WIPE=false WIPE_TAKEOUT=false"),
    (["--wipe"], "DO_WIPE=true WIPE_TAKEOUT=false"),
    (["--wipe", "--wipe-takeout"], "DO_WIPE=true WIPE_TAKEOUT=true"),
])
def test_sh_wipe_is_opt_in(tmp_path, args, want):
    rc, out, err = _sh_cli(tmp_path, *args)
    assert rc == 0, err
    assert want in out, out


@needs_bash
@pytest.mark.parametrize("args", [["--wipe", "--no-wipe"], ["--wipe-takeout"]])
def test_sh_contradictory_flags_refused(tmp_path, args):
    rc, out, err = _sh_cli(tmp_path, *args)
    assert rc != 0, out
    assert "DO_WIPE=" not in out
