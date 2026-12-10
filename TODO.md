# TODO — Open work

> Open items only. Finished sessions (§1–§4i: plans, measurements, deploys, rollbacks) were moved verbatim to `TODO-completed.md` on 2026-12-03 — read the
> matching section there before re-planning an area it covers. Older history:
> `git show f6c9ded^:todo.md` / `git show f6c9ded^:todo-completed.md`.

**Ground rules (unchanged):** one conventional commit per issue on `dev`; every fix
ships with a test that fails without it; never commit red — `cargo test --bin
simple-photos-server`, `npx vitest run` + `npx tsc -b` in `web/`,
`.\gradlew.bat :app:testDebugUnitTest` (+ `:app:lintDebug`, 0 errors since D1), and the
touched `tests/` E2E files.

**Box state (2026-12-09 22:31Z):** CT132 runs `2864905` (migr 54; served APK `843c8a25…` from Q12c + web). Rollback image `rollback-7b887c5`, backup `s41-f14-20261209-222657`; older per-section rollbacks are listed with each Q item in TODO-completed §4k. **O3 pets REBUILT** (batch `10d5ab30…`, undo in TODO-completed §4j O3; backup
`s25-o3apply-20261208-172354`). Rollback image `rollback-71b45aa` / `rollback-6d547a4` (pre-O3) — procedure in TODO-completed §4j O3.
GIF backfill run `aad0a54a-21b8-4484-acba-23ab04feed7b` applied (810 rows, undoable).

---

## 1. Done — owner report 2026-12-03 (O1–O11)
All eleven shipped and deployed (last: O3 pets rebuilt 12-08 17:24Z). Plans, measurements, deploys, backups
and every undo command are in `TODO-completed.md` §4j — read it before re-planning People, Pets, covers,
GIFs, video, Save Copy, scroll position, thumbnail sizes or the secure token. What the owner still has to
look at is in §3.
**Standing owner decisions (12-03 / 12-07):** deploy each finished section to CT132 myself (backup + rollback
image + verification); APK built for the owner; one O/Q item per section, stop and report after each.

---

## 2. Open engineering items (carried)
**Actionable**
- Done items (404 JSON fallback, census grep, box re-check) → `TODO-completed.md` §4k.
**Session 42 (2026-12-09) — owner picked R1 + R2 + R3 (N3g "Yes, purge"). Order: R1 → R2 → R3, stop after each.**
- [x] **R1 Deploy script guards.** `deploy-fresh.ps1 -DryRun` really `git push`es (gotchas 11-26/12-01/12-03 —
      worked around with `-SkipPush` ever since), still runs the local npm + gradle builds and may `Install-Module`.
      Found reading it: worse — the WIPE is the DEFAULT in both scripts (`$DoWipe = -not $NoWipe`, sh `DO_WIPE=true`),
      and every deploy passes `-Yes` ⇒ one forgotten `-NoWipe` deletes the live DB with no prompt.
      **Plan:** ps1 `-DryRun` = no side effects: push, builds, Posh-SSH/credential, SCP, remote all print
      "DRYRUN would …" instead. Wipe is opt-in: new `-Wipe` (ps1) / `--wipe` (sh); `-NoWipe`/`--no-wipe` stay as
      accepted no-ops (every documented command keeps working). ps1 sends `--no-wipe` explicitly when not wiping —
      the box runs its OLD sh on the next deploy (it resets itself after starting), which still defaults to wipe.
      Refuse `-Wipe -NoWipe` and `-WipeTakeout` without `-Wipe` (both scripts). Health poll: the empty `catch {}`
      keeps the last error and prints it on timeout.
      **Tests** `tests/test_122_deploy_guards.py` (each watched RED on HEAD): ps1 `-DryRun` in a temp repo with a
      bare origin ⇒ origin ref unchanged, exit 0, no build attempted; default ⇒ remote command has `--no-wipe`,
      "Fresh wipe : False"; `-Wipe` ⇒ `--wipe`; conflicting flags ⇒ exit 1. sh: the real "Defaults / CLI" block,
      cut out and run alone (the full sh does `git reset --hard` — never run it in a test) ⇒ default no wipe,
      `--wipe` ⇒ wipe, `--wipe-takeout` alone ⇒ exit 1.
      **Not doing:** the sh's SQLCipher-blind `sqlite3 .backup` (gotchas 11-26; `backup-db.sh` is what we use);
      `-DryRun` for the sh; no deploy — tooling only, the next box deploy uses it.
      **Rollback:** revert the commit (scripts only; nothing on the box changes until a deploy).
      **R1 done (session 42):** as planned. `test_122` 14/14; all 14 RED on HEAD for the named reasons (the dry
      run pushed to the temp origin; tried `Push-Location web`; default printed `Fresh wipe : True`; `-Wipe` unknown;
      sh default `DO_WIPE=true`, `--wipe` unknown). test_119 6/6, `bash -n` clean, BOM kept. Deploy commands are
      unchanged (`-NoWipe` still accepted); a fresh install now needs `-Wipe` (+ `-Yes` to skip the prompt).
- [x] **R2 test_106 secure-move E2E reds ×4** — the tests remove only the album row; since L1 the photo stays in
      the Secure Gallery. Fix the assertions to L1 semantics (remove the `lib-…` membership); never delete a test.
      **Measured (session 42, HEAD `7051324`):** 4 failed / 2 passed, exactly the L1 change: after removing the
      ALBUM row the photo is still in `lib-<user>` ⇒ plain download 401, absent from `/photos/encrypted-sync`, trash
      409. Server right, tests stale. Also found: that 409 says "Remove it from the album first." — wrong since L1
      (it stays secure); the clients' action is "Move out of Secure".
      **Plan:** test_106 un-secures the L1 way — album removal ⇒ assert STILL secure (401, hidden, trash 409),
      then remove the library membership ⇒ returns intact. Two albums: removing both album rows still keeps it
      hidden. New test: moving out of the library while in two albums drops every membership. Server: 409 text ⇒
      "This photo is in your Secure Gallery. Use \"Move out of Secure\" first." (asserted; rides the next deploy).
      **Not doing:** test_06 `decryptable_primary` flake (sleep race, separate); any secure behaviour change.
      **Rollback:** revert the commit.
      **R2 done (session 42):** test_106 7/7 (was 4 red; +1 new test). RED watched with the server message stashed:
      exactly the "Move out of Secure" assertion failed, the 6 L1 assertions passed on the real server. Release rebuilt
      explicitly (the conftest 5-min reuse trap), secure E2E set test_106/94/111/121/06: 78 passed. Unit 856/0, clippy
      `-D warnings` 0, fmt clean. The new 409 text is NOT on the box until the next deploy (no deploy for a string).
- [x] **R3 N3g quarantine purge** (owner: yes) — five gates per run on CT132.
      **Gate 1+3 census (session 42, read-only, box `2864905`):** 15 `gif_thumb_regen` runs = 1,015 rows =
      4,676,131,099 B; on-disk bytes identical, 0 files missing, 0 paths outside `.quarantine/<run>/`; run-id sets of
      `gif_thumb_regens` and `quarantined_blobs` identical; 0 undone. **0 references** to any quarantined id in
      blobs / photos (id, blob, thumb) / encrypted_gallery_items (blob, enc blob, thumb) / trash_items (both thumbs) /
      trash_blob_snapshots / trash_photo_snapshots JSON. Replacements: 1,015/1,015 new thumbs live, in use, on disk;
      1,015 photos exist. (Vault 8.9 TB free — this is tidy-up, not a space emergency. 12 empty run dirs of older
      F1/S5 runs left alone.)
      **Gate 2:** the files are the OLD replaced GIF thumbnails = derived data; originals + verified replacements stay.
      `purge` unlinks only inside `.quarantine/<run>/`, skips any id live again, needs `confirm_count` = rows.
      Keyed DB backup `s42-n3g` first (holds the `quarantined_blobs` rows). No off-box copy of the 4.7 GB: CT132 root
      is 84 % full and the copy would protect nothing a user can see.
      **Gate 4:** one run per call: re-dry-run inside the call, refuse unless rows/bytes = this census, apply with
      `confirm_count`, then verify run rows 0 + dir empty. Canary = smallest run `ea2ed62b…` (32 rows / 19 MB), then
      a health + reference re-check, then the other 14 one call each. Admin token: HS256 10 min, shell variable only.
      **Gate 5 — undo:** before a run is purged, `POST /api/admin/maintenance/gif-thumbnails/undo {"run_id":…,
      "apply":true}`. AFTER a purge the old thumbnail bytes are gone for good (owner accepted); the photos are
      unaffected (they use the replacements); the DB rows come back only from the `s42-n3g` backup.
      Blast radius: `.quarantine/<15 run dirs>/` files + their `quarantined_blobs` rows; nothing a client reads.
      **R3 DONE 2026-12-09 23:1xZ** (backup `/root/sp-deploy-backups/s42-n3g-20261209-231041`, quick_check ok, counts
      = live). Canary `ea2ed62b…` 32/32, then re-census (14 runs intact, 0 refs, health 200, 0 ERROR) ⇒ the other 14,
      one call each, smallest first: every dry run = census, every apply purged = rows, skipped_live 0, failed 0, rows
      + files left 0. Total **1,015 files / 4,676,131,099 B purged**. Final census: 0 GIF quarantine rows/bytes,
      `gif_thumb_regens` 1,015 kept as history, 1,015 replacements live + in use + on disk, all photos exist. Log census
      0 ERROR, 30 WARN = the purge's own start/complete pair × 15. Container not restarted. The GIF undo endpoint now
      answers "purged" for these runs — by design.

**Session 43 (2026-12-09) — owner picked "Full E2E health pass". Stop after each section.**
Last full run was 11-25 (F8): 54 failed / 59 errors, all pre-existing (44 errors = tests opening the SQLCipher DB
with plain `sqlite3`); every section since ran only its touched files. Box is clean (census 0 ERROR; no client
crash since 12-02). Goal: a full suite whose reds are all explained, and the stale ones fixed.
- [ ] **S1 Measure (no code change).** Explicit `cargo build --release` in PowerShell; verify the exe is HEAD's
      (mtime + contains the R2 string "Move out of Secure" — the conftest 5-min reuse / worktree-exe traps). Full
      `pytest tests -rA` streamed to a scratchpad log (no `--maxfail`, no `Select-Object` buffering). Every failure
      re-run alone ×2 ⇒ classify: **stale test** (asserts pre-change behaviour / harness bug, e.g. plain sqlite3 on
      SQLCipher), **flake** (passes alone / intermittent), **env** (needs SMB creds, GPU…), **server bug**. Result =
      a table here (file, count, class, cause, planned fix). Then STOP and report.
      **S1 DONE (session 43).** Full run on `95c9c46`: **1650 passed / 24 failed / 20 errors / 31 skipped, 55 min**
      (11-25: 54 failed / 59 errors). Each failing file re-run alone. Fixed while measuring (needed real data):
      | File | n | Class | Cause | Status |
      |---|---|---|---|---|
      | test_20 TIFF date ×2 | 2 | **server bug (Windows)** | `\\?\` canonical path ⇒ FFmpeg decodes by extension; JPEG-as-.tiff 500 | **fixed `8e30b58`** |
      | test_93 cache headers | 15 E | stale fixture | its red TIFF = `generate_test_tiff()` bytes ⇒ dedup into test_18's row | **fixed `e6a8c8f`** |
      | test_68 pano aspect | 4 | stale test | asserted 2.0 + tall rules; server Strict 2.5 since July/#29/Q6 | **fixed `e6a8c8f`** |
      | test_06 decryptable_primary | 1 | stale test | compared vs `new_blob_id`, which IS the published id since Z1f | **fixed `e6a8c8f`** |
      | test_18 audio ×6 (alone only) | 6 | order-dependent | `audio_backup_enabled` default off; passed only after test_13 | **fixed `e6a8c8f`** |
      | test_18 scan ×2–3 | 3 | order-dependent | pass alone (4/4); fail after test_06…: admin list `[]` / registered 0 | **S2** |
      | test_10 recovery sync | 1 | order-dependent | 153 photos vs expected 135 — counts other files' photos; passes alone | **S2** |
      | test_121 unchanged 2nd sync | 1 | order-dependent | re-sent 1 item (F15 assert); passes alone — check it's not a real F15 hole | **S2** |
      | test_99 diag ×4 | 4 | order-dependent | `POST …/backup/servers/:id/sync` 400; passes alone | **S2** |
      | test_06 decryptable_on_backup | 1 | order-dependent | backup 404 for the item blob; passes alone | **S2** |
      | test_15 storage disconnect ×7 | 7 | env (Windows) | `chmod 0o000` on a dir is a no-op on Windows | **S3**: simulate by renaming the root away (portable), not a skip |
      | test_72 docker primary ×5 | 5 E | env (Windows) | `os.getuid()` + `--network host` are Linux-only | **S3**: port-map + host.docker.internal on Windows, or explicit skip if that can't work |
      Verified after the fixes: test_06/18/20/68/93 together 118 passed, 2 failed (= test_18 scan, S2); unit 860/0,
      clippy 0, fmt clean. **Open flake:** the new unit test `a_jpeg_named_tiff_converts_through_convert_file` failed
      3× in full `cargo test` right after the change, then 0/18 runs — its Err now carries FFmpeg's reason if it recurs.
- [x] **S2 Order-dependent reds — DONE `b29d396` (session 44)** (test_18 scan, test_10, test_121, test_99, test_06 backup): run each after the
      files that precede it in the full order, find the leaking state, fix the test (or the server, if test_121
      shows a real F15 gap). **S3 Windows env** (test_15, test_72) as in the table.
      **S2 findings (session 44)** — all test-side; no server change:
      | File | Leak | Fix |
      |---|---|---|
      | test_18 scan native | `generate_test_jpeg()` is byte-identical; test_06 left the admin a copy ⇒ scan dedups on (user, photo_hash), registered 0 (repro: test_06 + test_18 scan) | new `helpers.generate_unique_jpeg()` (random COM segment) |
      | test_10 full sync | asserted backup delta == +3, but a sync carries every unsynced row from earlier files (153 vs 135) | drain sync first, then snapshot; "+3 exactly" kept strict |
      | test_99 diag ×4 | `admin_trigger_sync` + `sleep(8)`: a full-suite sync outlasts 8 s ⇒ next trigger 400 "already in progress" | `_sync()` = `trigger_and_wait` + assert status success (12 sites) |
      | test_06 decryptable_on_backup | same trigger + `sleep(5)` ⇒ backup read before the sync landed (404) | same `_sync()` (9 sites) |
      | test_12 (latent) | bare trigger then `wait_for_sync` ⇒ 400 if a sync is running | `trigger_and_wait` (3 sites) |
      | test_121 unchanged 2nd sync | NOT an F15 hole: full run (kept server.log) had 42/145 syncs send 0, its 2nd sync 0/285 photos 0/708 blobs; S1's 1 item = background work between two syncs | assert syncs settle at 0 within 4; mutation (primary drops `?scope=delta`) ⇒ RED `[2, 2, 2, 2]` |
      | test_18 scan tiff/video (new in run 2) | `wait_for_conversion` read the last pass's `total` as "started", returned before the scan's ingest pass began (TIFF converted 1.4 s after the scan) | `_wait_for_converted` polls for the photo itself; helper docstring states its limit |
      **Full run 2 (session 44, before the last two fixes): 1682 passed / 9 failed / 5 errors / 31 skipped, 54.5 min**
      — 7 test_15 + 5 test_72 (S3, Windows env) + 2 test_18 scan (fixed after).
- [x] **S3 Windows env — DONE (session 45)** — test-side only; Linux behaviour of both files unchanged.
      - test_15: revoke access per platform. POSIX keeps `chmod 0o000`. Windows: `icacls <root> /deny <me>:(F)`
        on the root dir only (no (OI)(CI) ⇒ no tree walk), undo `icacls <root> /remove:d <me>` (owner keeps
        WRITE_DAC, so the undo can't lock itself out). **Not** the planned rename: background workers'
        `create_dir_all` could recreate a renamed-away root ⇒ probe passes, rename-back collides. Guards: root
        must resolve inside the session tmpdir; after revoking, the test itself must fail to create a file in the
        root (proves the simulation took, instead of a 25 s "never disconnected" timeout); restore in `finally`.
      - test_72: Docker Desktop (non-Linux) has no `--network host` / `os.getuid()`. There: publish
        `127.0.0.1:port:port`, register the backup as `host.docker.internal:<port>` (measured: container → host
        127.0.0.1 server = 200), container-managed anonymous volumes for /data (no SQLite over a Windows bind
        mount; image chowns /data to appuser; `--rm` deletes them). Linux path unchanged.
      - Verify: both files alone, then a full run (expect 0 F / 0 E besides known flakes).
      **Rollback:** one test-only commit; revert it.
      **Result:** alone 10/10 + 5/5; guards exercised on a scratch dir (wrong root refused, no-op revoke fails loudly,
      undo restores write). Found + fixed in passing: `docker rm -f` leaked the 2 anonymous volumes per run ⇒
      `rm --force --volumes` (re-run: 0 new; the 2 leaked removed by name). **Full run 3: 1696 passed / 0 failed /
      0 errors / 31 skipped (env: GPU, SMB, sample files), 49 min.** Suite fully explained ⇒ next Sz.
- [ ] **S2+ Fix by cluster** — one commit per cluster, decided from S1's table. Rules: never delete a test or
      weaken it to green; a stale test is rewritten to the current, deliberate behaviour (cite the decision); a
      server bug gets RED-first proof; env-gated tests skip with an explicit reason, never silently.
- [x] **Sz Deploy + release v1.8.0 — DONE (session 45, owner: "deploy and push to main as version 1.8.0").**
      "Push to main" = the existing tag pipeline (pipeline.yml): CodeQL → security → CI → **sync dev→main
      (release-clean, force-with-lease)** → .deb/.exe/.apk → GitHub release → `cleanup-releases` deletes every other
      release + v* tag (keeps v1.8.0 + assets-models). NOT a hand push to main (would skip the CodeQL/audit gate).
      1. `bump-version.ps1 -Version 1.8.0 -DryRun`, then files only; commit `chore(release): bump version to 1.8.0`.
      2. Local pre-gates (a red pipeline = a public tag with no release): fmt, clippy `-D warnings` `--no-default-features`,
         cargo test, web build, `cargo audit` with the pipeline allowlist, `cargo deny`.
      3. Box: `backup-db.sh` NAME=s45-v180 ROLLBACK_TAG=rollback-2864905. Deploy `deploy-fresh.ps1 -Branch dev -NoWipe
         -SkipAssets -Yes` (`-DryRun` first). Verify box HEAD, health, census, served APK hash.
      4. `git tag -a v1.8.0` on the bump commit, push the tag; watch the pipeline to sync + release.
      **Pre-gate finding (step 2):** fmt/clippy/860 unit green, but blocking `cargo audit` = 27 vulns + 5 warnings
      published since v1.7.1 (Aug) ⇒ the tag would have died at the security gate. Fixed in one deps commit:
      `cargo update -p` h2/quinn-proto/quinn-udp/rustls/rustls-webpki/serde_json/url(2.5.9 precise)/webpki-roots/
      webpki-root-certs/tokio(1.54.1)/rustix/der/pin-project-lite; zip 2 → 9 (resolver: 9.4.1, MSRV-aware, ≥ fix
      floor 9.0.5; no code change). rustls pinned **0.23.47** (0.23.48 deprecates `ring::default_provider`; ≥ 0.23.46
      floor of all 4 rustls advisories). Allowlisted with reasons (audit flags ×2 in security-audit.yml, audit.toml,
      deny.toml): **RUSTSEC-2026-0459** SQLite WAL — no patched bundled-sqlcipher exists (0.39 ships SQLite 3.53.4),
      needs an attacker-written DB+WAL; **RUSTSEC-2026-0543** chrono unmaintained, no fix. CI builds pin Rust **1.88** —
      0 crates declare a newer MSRV; our own code is checked with `cargo +1.88 clippy`.
      **Deployed (session 45) 10:03Z:** box `2864905` → `2b0b92c` (`deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets
      -Yes`, `-DryRun` first). Backup `s45-v180-20261210-095213` (quick_check ok, counts = live: 17,618 photos / 22,748
      secure / 54,301 blobs, migr 54), image `rollback-2864905` = `ab99eb84`. Verified: v1.8.0 in log + setup/status,
      new image `3198f2fc`, served APK `edcac5e9…` = local build, R2 string in binary, census 0 ERROR / 0 WARN, no new
      migration. Box disk 84% (6.6 GB free) — unchanged by the build. Docker's dep-cache stub stage now prints
      cargo "unused dependency" warnings for every crate (newer cargo in `rust:1`) — noise, not the real build.
      **Released:** tag `v1.8.0` on `656085f`, pipeline run 48521256444 all 31 jobs green (CodeQL ×4, security gate,
      gitleaks, CI incl. 1.88 + E2E smoke). main = `bf8d070` "sync: dev → main (release-clean)" (no tests/TODO/AGENTS).
      Release "Simple Photos 1.8.0" (Latest): .exe 91.8 MB, .apk 13.9 MB (release build ≠ box debug APK), .deb 80.7 MB,
      SHA256SUMS. cleanup-releases left only v1.8.0 + assets-models (v1.7.1 etc. gone by design; local copies dropped
      by my `fetch --prune-tags` — commits remain on dev, e.g. `git tag v1.7.1 992e8a8`).
      **Rollback:** box = `docker tag simple-photos-server:rollback-2864905 …:latest` + DB backup s45-v180; release = the
      pipeline is the only writer to main (previous main tip `e15bfaf` stays reachable via its sha / reflog on GitHub).
**Not doing:** new features; changing server behaviour to suit a stale test; CI wiring.
**Rollback:** S1 changes nothing; each fix commit reverts alone.

**Dependency follow-ups (found releasing v1.8.0, session 45) — not started, owner to prioritise**
- [ ] **D1 rustls provider → aws-lc-rs.** rustls 0.23.48 deprecates `ring::default_provider` (no post-quantum kx);
      we pinned 0.23.47. Next rustls advisory will force it. Needs its own TLS tests (listener + reqwest + ACME).
- [ ] **D2 chrono → jiff or time.** RUSTSEC-2026-0543 (unmaintained) is allowlisted; remove it from all three lists
      when done.
- [ ] **D3 sqlx 0.9 / SQLCipher on SQLite ≥ 3.54** — then drop the RUSTSEC-2026-0459 allowlist entry.

**Waiting on an event**
- [ ] **N2 Server stops answering until restarted** (browser spins then times out; process alive).
      N2a watchdog deployed 11-26 (`af5ffca`), diagnostics only. **On the next death:** grep
      "N2 watchdog" in `docker logs` and match the fingerprint to suspicions S1–S4 (archive §4,
      "N2 suspicions") before fixing anything.
- Watch only: one v1 monolithic-blob `OutOfMemoryError` (12-01) in `downloadAndDecryptBlobToFile`;
  not repeated.

**Owner's call — ANSWERED session 42 (2026-12-09): "Yes, purge"** ⇒ R3 below.
- [x] **N3g purge — DONE 12-09 (R3 below):** 15 GIF-thumb regen runs (1,015 blobs / 4.46 GB) sit in `.quarantine/`. After the owner
      looks at secure GIF tiles on both clients: purge one run at a time, endpoint dry run first,
      `confirm_count` = rows. Undo per run until then. Run ids: `SELECT DISTINCT run_id FROM gif_thumb_regens`.

**Parked — dormant (checked 12-08: no backup server has ever been paired, 0 rows in `backup_servers` /
`backup_sync_log`). F14 + F15 fixed (they had to be before the first pairing); F5 only on evidence.**
- [x] **F14/F15** done + DEPLOYED 2026-12-09 22:31Z (`2864905`) → `TODO-completed.md` §4k. Owner: do NOT pair a
      backup to CT132 yet (a separate, later decision).
- [ ] **F5** Album manifests that reference a device row's *own* (orphan) blob id lose that member
      when the P3 twin-collapse moves the row onto the canonical blob. Rare (blob dedup missed — e.g.
      videos with no `content_hash`); remap ids in local manifests if it shows up. No loss seen.

## 2b. Owner report Q1–Q13 (2026-12-08) — DONE
All thirteen shipped and deployed (last: Q12c 12-09 11:59Z). Causes, plans, tests, deploys and every undo are in
`TODO-completed.md` §4k — read it before re-planning secure Back, day select, grid min tile, album ⋮ / slideshow,
New Window, pano tags, web secure cache, viewer zoom, secure Recently Added, viewer handoff, pause-when-hidden,
screen-off lock or shared albums. What the owner still has to look at is in §3.
**Standing owner decisions:** Q12 = test multi-user ONLY on the local Docker rig (`scripts/rig/`), never fake
accounts on CT132; members view/download/add their own photos, only owner or adder removes; regular-album ⋮ has
no Share. Q13 = decrypted secure bytes are memory-only on the web. Q11 = lock on any screen-off.

## 3. Owed checks (shipped + deployed; only the look is left)
**Q items (APK `843c8a25…` from the Q12c deploy, box `7b887c5`+ — supersedes the Q1–Q11 / O3 APKs):**
- Q12 phone + browser (needs a SECOND account — the owner's own; never fake accounts on CT132): share an album with
  them ⇒ they see the grid (date taken, newest first), open photos and videos, download, add their own photos;
  only you or the adder can remove a photo; ⋮ on a member's view has Leave. Albums page shows the shared cover.
- Q11 phone: unlock the Secure Gallery (also open a photo or an album in it), press the power button, turn the screen
  back on ⇒ the regular gallery with a dark "Secure Gallery locked · Unlock" bar at the bottom; it goes away by itself
  after ~8 s (✕ closes it at once). Unlock ⇒ the unlock screen (fingerprint prompt if on); no fingerprint prompt pops
  up by itself on the gallery. Also: in the Secure Gallery press Home, then let the screen go off ⇒ back in the app
  it is locked too. Without a screen-off, Home / switching app and coming back stays unlocked (1 h rule).
- Q10 phone: play a video (also one in the Secure Gallery), press the power button ⇒ sound stops at once; turn the
  screen on ⇒ the video sits paused, tap Play to go on. Same with Home / switching app. In split screen, tapping the
  other app keeps the video playing. A Live photo's moving loop stops while away and moves again on return.
- Q9 phone: open a Person (or a Pet, a Memory, a Trip, a Search result), tap the 2nd photo, swipe left/right ⇒ only
  that album's photos, in the grid's order; the last photo stops (no gallery photos after it). ⋮ → Slideshow there
  shows only that album. Browser: same check (measured OK already; tell me if you still see it — and where).
- Q8 phone + browser: unlock the Secure Gallery ⇒ the first smart tile is "Recently Added" (≤ 100 items, cover = the
  last photo you secured). Inside: the photos you secured most recently come first, even old shots; a burst shows once
  with its frame count; swiping in the viewer follows the same order; Date/Name sort only reorders those 100.
- Q7 phone (regular AND Secure Gallery viewer) + browser: zoom in, drag far to one side, pinch (or wheel) part way
  out ⇒ the photo slides back and never leaves the screen; at full zoom-out it sits centred. A landscape photo at 2×
  can't be dragged up/down. Browser: wheel-zoom while moving the mouse ⇒ the spot under the cursor stays put. A
  cropped photo stays cropped (and keeps its brightness) while zoomed.
- Q13 browser (hard-refresh once): open the Secure Gallery, view a few photos, then DevTools → Application →
  IndexedDB → simple-photos → fullPhotos: none of those blob ids appear (main-library photos you open still do).
  Box proof afterwards: `client_logs` tag `FULL_PHOTO_CACHE` "Purge: purged N of M" from that visit.
- Q6 phone + browser: 20261019_173733.jpg (Oct 19) and 20261201_225817.jpg (Dec 2) show no PANO badge and open in
  the normal viewer; PANO_20190504_172740.vr.jpg (May 4 2019) opens in the flat panorama viewer (pans, no sphere);
  PANO_20171219_212900.jpg (Dec 2017) still opens as 360°. A new 20:9 photo backed up from the phone stays untagged.
- Q5 phone: open a second window (profile menu → New Window), then in either window the profile menu shows
  "New Window" greyed out (no "limit reached"); close one window → it is tappable again.
- Q4 phone + browser: every album (yours, Favorites/Videos…, a Person, a Memory, a Trip, the Secure Gallery, a
  secure album, a secure smart album) has a ⋮ with Slideshow. Phone slideshow: advances every 5 s, skips videos,
  tap shows ✕ / pause / speed / shuffle, screen stays on, Back or ✕ returns to the album. Your own album and a
  secure album: Rename, Set cover (tap a photo → the album list shows it, on the OTHER client too), Delete.
- Q1 open a secure album → phone Back = Secure Gallery list (still unlocked); in the viewer Back = the album; in
  Edit Back = leave edit; picker / selection close first.
- Q2 gallery day headers show a circle while just browsing; one tap selects the whole day (enters selection),
  circle fills green; tap again clears the day. Check it looks right in light + dark.
- Q3 phone gallery at Normal and Large: no row of tiny portraits next to landscapes; a panorama sits on its own row
  and never runs off the right edge; rarely a lone portrait sits left-aligned with space beside it (by design).
  Browser (desktop + a narrow window): same — desktop should look unchanged.

**O items (install the Q2 APK above, then):**
- O2/O3 People + Pets: answer some "Same person?" / "Same pet?" pairs (Pets: dog #76 vs Henry first), try
  Select → Merge → Undo on both clients, name the big unnamed cat. Android pet review not device-checked.
- O4 covers: People/Pets pages, Albums-page rows, web face chip — faces not stretched, crop on the face.
- O10 log out + back in: no secured photos, no duplicate tiles, banner at most once.
- O5 viewer: swipe between videos both ways, pause → swipe away → back; Secure Gallery video swap stops sound.
- O6 Settings → Display → Thumbnail Size keeps your old choice; each size changes grid/album/Secure rows.
- O7 stay > 1 h in the Secure Gallery: tiles keep loading, no 401; > 1 h in background ⇒ asks to unlock.
- O8 scroll position kept after add / delete / viewer back / pickers (phone; browser checked on scratch only).
- O9 Save Copy in an album (phone + browser, also a secure album): copy beside the original everywhere.
- O1/O11 animated WebPs show as GIFs and animate; big videos start in seconds, scrubbing works.
- Box proof afterwards: `client_logs` "Video playback summary", no `[DIAG:SECURE_TOKEN]` WARN.

**Phone (S21+) — APK from `2ac4d8d` installed (owner, 12-03):**
- People pages open without crashing (§4i d1). ~~People looks right after the N8 repair~~ — owner:
  it doesn't ⇒ O2/O4.
- V1 Open in new window · V2 Add to album · V3 secure video orientation · V4 secure gestures ·
  V5 secure Edit/Save/Save Copy (copy NOT in main gallery) · V6 Free Up Space secure count ·
  §4i (a) secure trimmed video starts/ends at the trim.
- N3 scroll/covers/GIFs · N5 toggle off ⇒ no secure prompt · N6 fast-scroller thumb · N9 secure
  sort · N10 secure GIF tiles animate · N12 Settings opens · L3 Secure screen · G grid GIFs.
- ~~N4 no re-encrypt on re-login~~ — confirmed by owner 12-03. Side effects found ⇒ O10.
- N11: Settings → Backup → "Allow"; next big batch logs no "Could not run backup as foreground
  service".
- F7: Room ≈ the phone's own eligible count (box 17,569 incl. secured; Room was 11,359 on 12-02).
- A1/#42 album badge counts look right (a client-side look, not a box query).
- Older: B4 quality swap, E1/#43, F1/#41, D2/#50, E3, E3a, Z1e, B5.

**Browser:** V1/V2/V5 · N3 · N9 · B4 web quality swap · D2 iOS safe-area · A3/#51 virtualization ·
E3 web · Z1d.

**Server-side proof:** N7 — during the next processing pass the discover sections stay up; any
failure shows in `client_logs` as "<section> list failed".
