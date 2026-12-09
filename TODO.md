# TODO — Open work

> Open items only. Finished sessions (§1–§4i: plans, measurements, deploys, rollbacks) were moved verbatim to `TODO-completed.md` on 2026-12-03 — read the
> matching section there before re-planning an area it covers. Older history:
> `git show f6c9ded^:todo.md` / `git show f6c9ded^:todo-completed.md`.

**Ground rules (unchanged):** one conventional commit per issue on `dev`; every fix
ships with a test that fails without it; never commit red — `cargo test --bin
simple-photos-server`, `npx vitest run` + `npx tsc -b` in `web/`,
`.\gradlew.bat :app:testDebugUnitTest` (+ `:app:lintDebug`, 0 errors since D1), and the
touched `tests/` E2E files.

**Box state (2026-12-09 09:43Z):** CT132 runs `b58349c` (migr 54; Q11 APK `e8ef5d53…` + web). Rollback image `rollback-f62d710`, backup `s38-q12a-20261209-093936`; older per-section rollbacks are listed with each Q item below. **O3 pets REBUILT** (batch `10d5ab30…`, undo in TODO-completed §4j O3; backup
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
- [x] **Unknown `/api/...` GET returns 200 `text/html`** — fixed `ee09c8f` (session 25): `/api` has its own JSON
      404 fallback; unit test + E2E `test_118` (both watched RED).
      **Deploy (session 25):** box `cb95f67` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets
      -SkipAndroid` (server + web rebuilt from git; no migration; served APK must stay `cb95f67`'s). Before:
      `scripts/box/backup-db.sh` NAME=s25-404 ROLLBACK_TAG=rollback-cb95f67. **Undo:** `docker tag
      simple-photos-server:rollback-cb95f67 simple-photos-server:latest` · `git reset --hard cb95f67` ·
      `tar -C web -xzf <B>/web-dist.tgz` · `docker compose up -d --force-recreate`. Verify: HEAD, health,
      `/api/nope` → 404 JSON, `/albums` → html, restarts 0, census.
      **Deploy #1 17:51Z ABORTED at the script's health poll** — `deploy-fresh.sh` polled `/api/health`, never a route
      (it passed via the SPA fallback; so did its `/downloads/android` APK check). The container was up and correct
      (verified: HEAD `bb6b9a1`, `/health` 200, `/api/nope` 404 JSON, `/albums` html, APK sha unchanged, restarts 0).
      The install.sh/ps1 compose healthchecks use `/api/health` too ⇒ **fix:** `/api/health` is a real alias of
      `/health` (E2E `test_118`), scripts poll `/health` + `/api/downloads/android`.
      **DEPLOYED 2026-12-08 18:01Z** box `b460592` (backup `s25-404-20261208-174737`, image `rollback-cb95f67` =
      `faed4c856559`). Verified: HEAD clean, restarts 0, docker health `healthy`, `/health` + `/api/health` 200,
      `/api/no-such-endpoint` 404 `{"error":"Not found"}`, `/api/photos` 401 JSON, `/albums/smart-pets` html, APK sha
      `f51848ea…` unchanged, census 0 ERROR / 0 WARN. (This run's box script was the pre-fix copy already in memory
      — its APK line still says `/downloads/android`; the next deploy runs the fixed one.)
- [x] **Log census grep was blind** — fixed `a368656`: box tooling committed in `scripts/box/` (`box.ps1`,
      `census.sh` strips ANSI, `backup-db.sh NAME=…`), `tests/test_119_box_scripts.py` (watched RED as 0/0).
      Live census 17:19Z boot: 0 ERROR, 1 WARN (sqlx slow statement on a blob-id SELECT) — watch.
- [x] **Box re-check (§4i e)** — all 26 failing rungs retired at attempt 3 (incl. the 2 undecodable
      videos, 12-03 10:22); no attempt since. Checked 12-08 on a live DB copy.

**Waiting on an event**
- [ ] **N2 Server stops answering until restarted** (browser spins then times out; process alive).
      N2a watchdog deployed 11-26 (`af5ffca`), diagnostics only. **On the next death:** grep
      "N2 watchdog" in `docker logs` and match the fingerprint to suspicions S1–S4 (archive §4,
      "N2 suspicions") before fixing anything.
- Watch only: one v1 monolithic-blob `OutOfMemoryError` (12-01) in `downloadAndDecryptBlobToFile`;
  not repeated.

**Owner's call**
- [ ] **N3g purge:** 15 GIF-thumb regen runs (1,015 blobs / 4.46 GB) sit in `.quarantine/`. After the owner
      looks at secure GIF tiles on both clients: purge one run at a time, endpoint dry run first,
      `confirm_count` = rows. Undo per run until then. Run ids: `SELECT DISTINCT run_id FROM gif_thumb_regens`.

**Parked — dormant (checked 12-08: no backup server has ever been paired, 0 rows in `backup_servers` /
`backup_sync_log`). Fix F14 + F15 BEFORE the first backup pairing; F5 only on evidence.**
- [x] **F14** Backups don't replicate moved originals' `photos` rows (parity with the clone era:
      membership + encrypted blob/thumb only) ⇒ a restore from a backup would lack secure items' rows.
- [x] **F15** `backup_list_blobs` hides secure blobs from the primary's delta ⇒ re-sent every sync
      (pre-existing for clones).
      **Measured (session 41, code read — to be proven RED in E2E):** worse than listed.
      (1) F14: `sync_photos` excludes every id in `original_blob_id`, which since S2 is EVERY secured photo
      (all 11,421 box memberships are `moved`) ⇒ a backup never gets their rows; after a restore, "remove from
      secure album" has no photo to return. (2) **Backup-side file loss:** the backup's secure-gallery receive
      "retroactive purge" treats a moved original as a stale clone: it queues the photo's file paths, tries
      `DELETE FROM photos` (the 044 trigger aborts it, error swallowed by `if let Ok`), commits, then UNLINKS the
      files ⇒ a photo backed up before it was secured keeps its row but loses its bytes on the backup.
      (3) F15 + its twin: `/backup/list` (photos) and `/backup/list-blobs` serve BOTH the browse UI (must hide
      secure) and the primary's delta (must not) ⇒ every secure item would be re-sent every sync (box: ~37 GB).
      (4) `added_by_user_id` (migr 054) is not replicated ⇒ after a restore only album owners can remove.
      **Plan — F14/F15 (server only, no migration, deploy alone):**
      - `/backup/list` + `/backup/list-blobs` take `?scope=delta` ⇒ every id the server holds (no secure
        filter). Default (browse, pair photo count) unchanged. Old backups ignore the param ⇒ today's behaviour
        (re-send, never loss). `sync_engine` asks with `?scope=delta`.
      - `sync_photos` / `sync_blobs` exclude only `storage_mode = 'clone'` memberships' ids; moved originals
        travel like any photo (file or row-only) and the receiver hides them through its own membership rows.
      - Run the secure-gallery metadata phase BEFORE photos, so a moved photo is hidden on the backup the
        moment its row lands (no window where the backup's library shows it).
      - Backup gallery receive: the retroactive purge targets only `clone` memberships' ids; a file path is
        queued for unlink only when its row's DELETE actually removed it; DELETE errors are logged, not swallowed.
      - Shared albums: `added_by_user_id` travels both ways; absent (old sender) ⇒ the photo's owner (054's
        backfill rule).
      - Tests (each watched RED first): E2E `test_121_backup_secure_moved.py` — secured-before-first-sync photo
        reaches the backup (row + bytes) and stays hidden from backup browse; pre-synced-then-secured photo keeps
        its bytes on the backup; restore to a fresh primary ⇒ removing it from the secure album returns the photo
        with identical bytes; phone row-only shape the same; an unchanged second sync transfers 0 items;
        member-added shared photo keeps `can_remove` after restore. Unit: purge target selection.
      **Not doing:** F5; changing secure encryption; Android/web (no client change); pairing a backup to CT132.
      **Rollback:** previous image; no schema change. A backup that received moved rows under the new code keeps
      them hidden through membership under the old code (old purge would then hit the trigger again = today).
      **F14/F15 done (session 41):** `test_121` 5/5, all RED on HEAD; the F14 RED re-watched with ONLY the sync_photos
      exclusion reverted (exactly its 2 tests fail). Unit 856/0 (+3 purge guards, each RED with its guard cut), clippy
      `-D warnings` 0, fmt clean. E2E backup + secure set (16 files): 266 passed, 4 failed = known baseline
      `test_106_secure_move` ×4 (those tests remove only the ALBUM row; since L1 the photo stays in the Secure
      Gallery — a test bug, not fixed here). test_72 can't run on Windows (`os.getuid`). test_67 ×29 failed ONCE in
      the first batch, then green in 3 runs incl. the identical sequence — unexplained, watch. Found + fixed:
      test_10 `decryptable_after_recovery` flaked (HEAD 1/3, F14 2/3) on a stale S2 assertion (add-time id) → now
      asserts "not the plaintext photo id", 4/4 green. **Rig live (Docker, F14 image):** paired primary→backup, alice
      secures one photo before the first sync and one after: both byte-identical on the backup (200, 128,193 B /
      166,757 B), hidden from backup browse, listed in the delta; unchanged 3rd sync sent 0. (The rig backup never ran
      its setup wizard ⇒ its user APIs 403; library hiding is proven by E2E instead.)
      **Deploy (session 41):** box `7b887c5` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets
      -SkipAndroid -Yes` (server rebuilt from git; NO migration; served APK `843c8a25…` stays). Before: `backup-db.sh`
      NAME=s41-f14 ROLLBACK_TAG=rollback-7b887c5. Blast radius: backup sync/receive code only — CT132 has 0 backup
      servers paired (owner: don't pair), so nothing runs it; `/api/backup/list*` are API-key routes nobody calls.
      **Undo:** `docker tag simple-photos-server:rollback-7b887c5 simple-photos-server:latest` · `git reset --hard
      7b887c5` · `tar -C web -xzf <B>/web-dist.tgz` · `docker compose up -d --force-recreate`. Verify: HEAD, `/health`,
      restarts 0, migr 54, `backup_servers` 0, `/api/backup/list?scope=delta` 401 without a key, served APK unchanged,
      census.
      **DEPLOYED 2026-12-09 22:31Z** box `2864905` (backup `s41-f14-20261209-222657`, image `rollback-7b887c5` =
      `c9ee8c0cc214`). Verified: HEAD clean, restarts 0, `healthy`, `/health` 200, `/api/backup/list?scope=delta` and
      `/api/backup/list-blobs` 403 without a key (validate_api_key's existing answer — not 401 as planned; unchanged
      code), `/api/no-such-endpoint` 404, `/api/sharing/albums` 401, migr 54, `backup_servers` 0 (DB copy), served APK
      `843c8a25…` unchanged, census 0 ERROR / 0 WARN. Nothing for the owner to look at: no backup is paired.
- [ ] **F5** Album manifests that reference a device row's *own* (orphan) blob id lose that member
      when the P3 twin-collapse moves the row onto the canonical blob. Rare (blob dedup missed — e.g.
      videos with no `content_hash`); remap ids in local manifests if it shows up. No loss seen.

## 2b. Owner report (2026-12-08, session 25) — work AFTER §2
Recorded as reported; each needs a measurement before a plan (same rule as §1). **Owner answers 12-08:** Q3 = keep the justified
layout but enforce a minimum tile size (a portrait moves to the next row instead of shrinking), **both clients**;
Q6 = BOTH directions (normal photos marked pano AND real panos missed); Q7 + Q9 = **phone and browser**;
Q4 ⋮ menu = Slideshow, Rename, Set cover, Delete. **Session 26 answers:** Q11 = screen off / lock only (app switch keeps
the O7 > 1 h rule); Q8 = phone AND browser; Q4 = both clients, Slideshow on every album (smart too), Rename/Set cover/
Delete only on user albums; Q6 = measure from the DB, show the owner examples before changing. Found: Q2 = Android
only (web already has the day circle); Q5 = Android only (item is disabled but labelled "(limit reached)"). Client named where the owner
named it; "both?" = check web too. Prior notes to read first are in brackets.
- [x] **Q1 Android: Back inside a secure album leaves the Secure Gallery.** Phone Back from a secure album goes
      to the normal gallery; it should return to the Secure Gallery screen. [L3 Secure screen, nav back stack]
      **Cause (session 26):** an open secure album, its pickers, its selection and the secure viewer are all
      in-screen STATE of the one `secure_gallery` route, and nothing in `securegallery/` registers a `BackHandler`
      — so system Back pops the whole route (from the viewer too, and mid-edit). The top-bar arrows were fine.
      **Plan:** pure `SecureBack.detailBackStep(...)` decides the order — picker's open album → close picker
      (add / add-from-library) → exit selection → close the album; `GalleryDetailView` runs it from a
      `BackHandler` (disabled while the viewer is up); `SecurePhotoViewer` gets its own: edit mode → leave edit,
      else close the viewer. Gallery list + password gate keep the normal pop (leaving Secure is right there).
      Tests: JVM unit test of the order; source-wiring test that both screens route Back through it (Compose
      with the Hilt VM can't run on the JVM — same pattern as SecureEditWiringTest). Android-only, no server.
      Rollback: revert the commit. Ships in the next APK.
      **Done `58623d9`** — 6 tests (4 order + 2 wiring, wiring watched RED: "must register a BackHandler");
      full JVM suite 689/0 failed, lint 0 errors.
      **Deploy (session 26):** box `b460592` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets`
      (APK built locally + staged; server/web rebuilt from git, no server change, no migration). Before:
      `backup-db.sh` NAME=s26-q1 ROLLBACK_TAG=rollback-b460592. **Undo:** `docker tag
      simple-photos-server:rollback-b460592 simple-photos-server:latest` · `git reset --hard b460592` ·
      `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk downloads/` · `docker compose up -d
      --force-recreate`. Verify: HEAD, `/health`, restarts 0, served APK sha = local build, census.
      **DEPLOYED 2026-12-08 21:57Z** box `8a8fe54` (backup `s26-q1-20261208-215543`, image `rollback-b460592` =
      `25e7bf927660`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, `/api/no-such-endpoint`
      404 JSON, served APK sha `5f3300a5…` = local build = downloaded, census 0 ERROR / 0 WARN.
- [x] **Q2 Android: per-day select is a "Select" label.** Should be a bubble (circle check) on the day header
      that selects every item of that day in one tap.
      **Cause (session 27):** `GalleryScreen.DayHeader` (the only Android day header) renders a "Select <day>" text chip,
      and only `if (isSelectionMode)` — so selecting a day needs a long-press first. The state machine is already right
      (`SelectionState.toggleGroup` enters selection mode, deselects a fully-selected day, exits when empty; tested).
      **Plan:** UI-only. `DayHeader` drops `isSelectionMode` and always shows a circle on the right (web parity:
      empty ring / green fill + check when the whole day is selected), `toggleable(role = Checkbox)` with a 40 dp
      touch target and content description "Select all on <day>" / "Deselect all on <day>" (web's aria-labels).
      `DayHeader` becomes `internal` so a Robolectric Compose test can drive it: outside selection mode the circle
      exists, is Off and a tap calls `onSelectDay`; all-selected ⇒ On + "Deselect…". Old chip ⇒ test RED (no node).
      Not doing: day-header counts, partial-selection state, album/secure screens (no day headers there).
      Rollback: revert the commit. Ships in the next APK.
      **Done `ea7a115`** — DayHeaderComposeTest 2 tests, watched RED with the circle hidden outside selection
      ("could not find any node"); full JVM suite 691/0 failed, lint 0 errors.
      **Deploy (session 27):** box `8a8fe54` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets`
      (APK built locally + staged; no server change, no migration). Before: `backup-db.sh` NAME=s27-q2
      ROLLBACK_TAG=rollback-8a8fe54. **Undo:** `docker tag simple-photos-server:rollback-8a8fe54
      simple-photos-server:latest` · `git reset --hard 8a8fe54` · `tar -C web -xzf <B>/web-dist.tgz` ·
      `cp <B>/simple-photos.apk downloads/` · `docker compose up -d --force-recreate`. Verify: HEAD, `/health`,
      restarts 0, served APK sha = local build, census.
      **DEPLOYED 2026-12-08 22:33Z** box `894f96a` (backup `s27-q2-20261208-223124`, image `rollback-8a8fe54` =
      `1e1932a5625c`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, `/api/no-such-endpoint`
      404 JSON, served APK sha `4e86d827…` = local build = downloaded, census 0 ERROR / 0 WARN.
- [x] **Q3 Justified grid makes portrait photos tiny.** Rows are built, columns aren't — a row with a pano or
      several landscapes shrinks portraits until they're hard to see. Grid needs reworking (both?).
      [justified-grid-pano-lookback 06-19, A3/#51 virtualization, N6 scroller]
      **Measured (session 28)** on the live library (6,181 gallery photos, 1,047 days, 3,930 portraits, only 8 wider
      than 2.5:1) by simulating each packer per day group (scratchpad `q3_sim.mjs`). Phone 411 dp, Normal 180: Android
      puts **304 rows (14.4 %) below 70 % of the target**, smallest 68 dp, 90 portraits shrunk; Large 240: 688 rows
      (34 %). Web at the same width: 45 rows (2.3 %); desktop 1400 px: 0 at Normal, unaffected. **Cause:** it is the
      "several landscapes" case, not panos — Android's `computeRows` always keeps the photo that overflows the row
      (P+L+L ⇒ 118 dp); the web has had a closest-to-target look-back since 06-19, Android never got it, and
      `JustifiedGridLayoutTest` tests a private COPY of the algorithm, so nothing noticed. Web's look-back still
      picks the crushed row when the alternative is a very tall one.
      **Plan:** one rule on both clients — a multi-photo row may never be fitted below `0.7 × target`
      (MIN_ROW_FRACTION; 0.8 doubled the mid-grid gap rows and +11 % scroll for little gain); when it would be, the
      overflowing photo starts the next row. Otherwise the existing closest-to-target look-back (now on Android too).
      A row left behind whose fitted height exceeds `2 × target` (a lone portrait) is not stretched to full width:
      it renders like the last row (natural widths, left-aligned, same 35 % / 2× rule) — 3 such rows in the whole
      library at Normal. Single-photo rows (a pano alone) stay exempt. Web: `computeRows` moves to a pure
      `justifiedLayout.ts` with an `isFull` flag per row (replaces "is last row"); Android: `computeRows` in
      JustifiedGrid.kt gets the same rule, and the mirror-copy test is replaced by tests of the real function.
      Same test vectors on both sides (P+L+L at 411/180, P+P+pano, lone portrait + pano ⇒ non-full row, and a
      property sweep: every multi-photo row ≥ 0.7 T, full rows fill the width, order preserved). Watch RED first.
      Not doing: a DP/optimal line-break layout (greedy + floor already reaches 0 small rows on real data),
      changing the 0.3–4 aspect clamp, per-screen tuning. Rollback: revert the commit(s); deploy = APK + web.
      **Done `23d0635` (web) + `e178361` (Android).** Also fixed on both: a non-full row is never taller than fits the
      width — a panorama last row rendered 720 px wide on a 411 px phone (found by the pano vector). Web 6 tests
      (3 RED on the old packer: squeezed rows + pano overflow), full vitest 581/0, `tsc -b` 0. Android: the mirror-copy
      test replaced by 9 tests of the real `computeRows` (6 RED on the old one), JVM 688/0 (691 − 12 old + 9), lint 0
      errors. Shipped web module over the live library: 0 squeezed, 0 overflowing rows at every size (phone + desktop);
      lone-portrait left-aligned rows: phone 3 / 17 / 41 at Normal / Large / Huge, desktop 0.
      **Deploy (session 28):** box `894f96a` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets`
      (APK built locally + staged; web rebuilt; no server change, no migration). Before: `backup-db.sh` NAME=s28-q3
      ROLLBACK_TAG=rollback-894f96a. **Undo:** `docker tag simple-photos-server:rollback-894f96a
      simple-photos-server:latest` · `git reset --hard 894f96a` · `tar -C web -xzf <B>/web-dist.tgz` ·
      `cp <B>/simple-photos.apk downloads/` · `docker compose up -d --force-recreate`. Verify: HEAD, `/health`,
      restarts 0, served APK sha = local build, census.
      **DEPLOYED 2026-12-08 22:52Z** box `bd47dee` (backup `s28-q3-20261208-225103`, image `rollback-894f96a` =
      `d7405a83a7b3`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, `/api/no-such-endpoint`
      404 JSON, served APK sha `2c04468a…` = local build, served `JustifiedGrid-CHv1-cgr.js` = local build (has
      `isFull`), census 0 ERROR / 0 WARN.
- [x] **Q4 Album ⋮ menu everywhere, with Slideshow.** Every opened album gets a top-right 3-dot menu with options
      such as Delete; **Slideshow is the big missing one** (both?). [burst-secure-search-slideshow 06-22]
      **Owner (session 29):** Secure albums too; Shared albums deferred to a new item (Q12) — box has 1 user, 0 shared albums.
      **Measured (session 29):** web — regular albums have a ⋮ (Rename · Share · Cast · Delete); regular + smart +
      People/Pets/Memories/Trips have inline slideshow icons; the viewer's ⋮ has "Start Slideshow" in an album. Secure
      album header has buttons (Select · Add · Delete album), no ⋮, no slideshow. Android — regular album ⋮ = Rename ·
      Delete; smart albums, People/Pets/Memories/Trips, Secure albums: no ⋮; **no slideshow anywhere on Android**.
      **Set cover exists nowhere:** the album manifest already syncs `cover_photo_blob_id`, but both album lists show the
      first member; secure covers are server-computed (first feed item, N3a) and the server has no secure rename either.
      **Plan (Tier 2, staged commits, one deploy):**
      1. *Server* — migration 053 `encrypted_galleries.cover_item_id TEXT NULL`; `PATCH /api/galleries/secure/{id}`
         `{name?, cover_item_id?}` behind `require_secure_access`, owner-scoped, refused on the library (kind) like
         delete; `cover_item_id` must be an item OF that gallery (400 otherwise), `null` clears. The list SQL publishes
         the chosen item as the cover while it is still a member, else the first feed item (no FK: removing the item
         just falls back). Reverse documented in the header + a test that runs it; the old binary ignores the column.
      2. *Web* — one `AlbumMenu` (⋮) on every album view: Slideshow (+ Shuffle) everywhere; Rename · Set cover ·
         Delete on user albums (regular: + Share · Cast, as now). Secure album header: the Delete button moves into the
         ⋮, Rename + Set cover added (PATCH). "Set cover" = pick mode ("Tap a photo to make it the cover"). Album list
         cards honour the cover while it is a visible member (pure `albumCoverId`, any of the three ids — O9). Secure
         slideshow must NOT write decrypted secure bytes to IndexedDB (`fullPhotos` cache) — O10 rule.
      3. *Android slideshow* — a viewer MODE, not a new screen (reuses paging, decrypt, GIFs, bursts): `PhotoViewer`
         route gets `slideshow`, `SecurePhotoViewer` a parameter. Pure `SlideshowPlan` (photos + GIFs only — web
         parity; loop; shuffle order) + a timer that advances the pager (manual swipe restarts it), chrome hidden, tap
         shows controls (pause/play · 3/5/8/10 s · shuffle · close), screen kept on; speed + shuffle remembered.
      4. *Android menus* — ⋮ on regular (Slideshow · Rename · Set cover · Delete), smart and People/Pets/Memories/Trips
         (Slideshow, existing actions kept), Secure albums (Slideshow; + Rename · Set cover · Delete on custom albums).
         Album list cards + Room/manifest honour the cover (`coverPhotoLocalId` already round-trips the manifest).
      Tests: server (PATCH auth/ownership/library refusal/foreign item → 400, list prefers the cover, falls back after
      removal, migration reverse runs); web vitest (albumCoverId, slideshow order, menu item sets per album kind, no IDB
      write for secure); Android JVM (SlideshowPlan order/skip/shuffle/loop, cover resolution, menu sets per kind,
      a Robolectric pager-advance test). Watch each RED first.
      **Not doing:** Shared albums (Q12), slideshow transitions on Android (pager slide only), videos in the slideshow
      (web skips them too), cover for smart albums, music.
      **Rollback:** image `rollback-<box HEAD>` + DB backup before deploy; the column is additive (reverse in 053's
      header, only needed if a pre-053 binary must also forget covers — it runs fine with the column).
      **Done:** server `b2e51e5` (PATCH + migr 053; 836 unit tests, cover test watched RED) · web `18ce48f` (AlbumMenu
      everywhere, Set cover, secure rename/slideshow with persist=false; vitest 596/0, tsc 0, wiring watched RED 4/5) ·
      Android `f33a26e` (slideshow mode in both viewers, ⋮ everywhere, cover; JVM 708/0, lint 0 errors, RED 6) ·
      E2E `e0bad73` test_120 6/6 + secure E2E files 74/0. Also fixed on the way: Android `renameAlbum` wrote the
      caller's possibly-stale entity back (could drop an add made since); web Slideshow's two silent catches now log.
      **Found, not fixed (pre-existing):** the web viewer's preload (`usePhotoPreload`) caches decrypted SECURE photos
      in IndexedDB `fullPhotos` until logout — the Q4 secure slideshow does not, the viewer still does. Owner call.
      **Deploy (session 29):** box `bd47dee` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets`
      (APK built locally + staged; server rebuilt — **migration 053** runs at start: one nullable column on
      `encrypted_galleries`, 7 rows). Before: `backup-db.sh` NAME=s29-q4 ROLLBACK_TAG=rollback-bd47dee.
      Blast radius: secure album list SQL (covers) + one new route; nothing deletes. **Undo:** `docker tag
      simple-photos-server:rollback-bd47dee simple-photos-server:latest` · `git reset --hard bd47dee` ·
      `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk downloads/` · `docker compose up -d
      --force-recreate` (the old binary runs with the 053 column; to also drop it: 053's documented reverse on the
      DB, or restore `<B>/simple-photos.db`). Verify: HEAD, `/health`, restarts 0, migr 53, served APK sha = local,
      census, PATCH on a non-existent id → 404 JSON (route mounted, owner-scoped).
      **DEPLOYED 2026-12-09 00:11Z** box `a2471c7` (backup `s29-q4-20261209-000632`, image `rollback-bd47dee` =
      `b8f613a65e9b`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, migr 53 with
      `cover_item_id` (7 albums, 0 covers set), `/api/no-such-endpoint` 404 JSON, unauthenticated PATCH 401, served APK
      sha `fda3f032…` = local build, census 0 ERROR / 0 WARN.
- [ ] **Q12 Shared albums are half-built** (found in Q4, session 29). A member cannot load the owner's photos — photo /
      blob serving never checks `shared_album_members`; Android's shared album detail lists photo ids as TEXT (no grid,
      no viewer); web shows only plain-photo thumbs. Needs: server member access (security review), Android grid +
      viewer, then the Q4 ⋮ + Slideshow. Box today: 1 user, 0 shared albums — low priority until a second user exists.
      **Owner (session 38):** finish it now. Members view + download + add their OWN photos; only the album owner or
      whoever added a photo removes it. Test on THIS PC only (Docker Desktop: throwaway primary + backup from `dev`,
      a handful of fake accounts, Lorem Picsum photos) — CT132 data is never touched. Then F14/F15 against that backup.
      **Measured (session 38, code read):** worse than "half": NO client can add a photo to a shared album (web
      `sharing.addPhoto` and Android `SharingRepository.addPhoto` have zero callers; web's default ref_type is
      `"blob"`). Server: `/photos/{id}/file|thumb|web` all bind `user_id = caller`, so a member gets 404;
      `remove_photo` lets ANY member remove ANY photo; `shared_album_photos` has no "added by" column; the list
      returns bare ids (no size/type ⇒ a client can't lay out a grid); a photo secured or trashed after sharing
      stays listed. Encryption is not a blocker: library media is server-decrypted with the instance key, so a
      member can be served it once access is proven. Secure Gallery items must never be shareable.
      **Plan — Q12a server (this section, deploy alone; migration 054):**
      - Migration 054: `shared_album_photos.added_by_user_id TEXT` (backfill = the photo/blob owner) + index on
        `photo_ref`. Documented reverse (DROP COLUMN / DROP INDEX), run by a unit test like 053's.
      - One access module `sharing/access.rs`: `viewable_photo_owner(pool, photo_id, caller)` → the owner's user id
        when the caller owns the photo OR owns/belongs to a shared album holding it (`ref_type='photo'`) AND the photo
        passes `ELIGIBLE_PREDICATE` (secured ⇒ no access; trashed ⇒ row gone ⇒ no access). Not shared ⇒ the SAME
        404 as a missing photo (no existence oracle).
      - Media handlers (`/photos/{id}/file`, thumb/thumbnail, web, motion-video) resolve the owner through it and
        bind THAT id in their photo/blob SELECTs. Every non-media photo route (metadata, edit, favorite, tags…)
        stays owner-only — untouched.
      - `add_photo`: `ref_type` must be `photo` (`blob` refused: no client renders it, a member can't decrypt a
        raw client blob); the photo must be the caller's AND eligible (secure ⇒ 400); stores `added_by_user_id`.
      - `remove_photo`: album owner, or `added_by_user_id = caller`; else 403. Logged with who/what.
      - `list_shared_photos`: only viewable photo refs, with what a grid needs (filename, mime, media_type, width,
        height, taken_at, duration, added_by + username, `can_remove`). `photo_count` in the album list counts the
        same set.
      - Tests: unit tests on the access module (owner, member, stranger, removed member, secured, trashed, blob ref);
        E2E `test_05` grows: member downloads the owner's file/thumb (200, bytes match), stranger 404, removed member
        404, secured photo 404 + gone from the list, member can't remove owner's photo (403), adder can, owner can,
        `blob` ref refused, secure photo refused. Watch each RED first.
      **Not doing in Q12a:** client UI (Q12b web, Q12c Android), leaving an album as a member, backup replication of
      `added_by_user_id` (with F14), deleting legacy `blob` rows (box has 0 shared rows; they're just not listed).
      **Rollback:** image `rollback-<prev>`; the old binary ignores the new column/index; 054's reverse only if
      wanted.
      **Later sections:** Q12b test rig on this PC + web add-to-shared + grid + viewer + ⋮ Slideshow; Q12c Android
      the same; then F14/F15 against the local backup server.
      **Q12a done (session 38):** `sharing/access.rs` 11 unit tests (3 watched RED with the ref_type / eligibility /
      contributor guards cut); E2E `test_05` +11 (4 watched RED on a mutated release build: owner-only access, no
      remove rule, no secure-add refusal). Unit 853/0, clippy `-D warnings` 0, fmt clean, test_05 28/0. The 28 E2E
      files touching media routes: 543 passed; test_58 (21 errors: its own rebuild hit a locked .exe) and test_10 (2
      sync failures in the batch) both green alone (21/0, 30/0).
      **Deploy (session 38):** box `f62d710` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets
      -SkipAndroid -Yes` (server rebuilt from git; **migration 054** runs at start: one nullable column + one index on
      `shared_album_photos`, 0 rows on the box; web rebuilt, unchanged; served APK `e8ef5d53…` stays). Before:
      `backup-db.sh` NAME=s38-q12a ROLLBACK_TAG=rollback-f62d710. Blast radius: who can fetch photo media (owners
      unchanged; members of shared albums gain read); shared-album add/remove rules; nothing deletes.
      **Undo:** `docker tag simple-photos-server:rollback-f62d710 simple-photos-server:latest` · `git reset --hard
      f62d710` · `tar -C web -xzf <B>/web-dist.tgz` · `docker compose up -d --force-recreate` (the old binary runs with
      054's column/index; its documented reverse only if wanted, or restore `<B>/simple-photos.db`). Verify: HEAD,
      `/health`, restarts 0, migr 54 with `added_by_user_id`, served APK sha unchanged, `/api/sharing/albums` 401
      unauthenticated, census.
      **DEPLOYED 2026-12-09 09:43Z** box `b58349c` (backup `s38-q12a-20261209-093936`, image `rollback-f62d710` =
      `9f4638528c47`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200,
      `/api/sharing/albums` 401 JSON, `/api/no-such-endpoint` 404 JSON, served APK sha `e8ef5d53…` unchanged, migr 54
      with `added_by_user_id` + `idx_shared_album_photos_ref` (0 shared rows), photos 17,615 = backup, census 0 ERROR /
      0 WARN. Nothing for the owner to look at yet (no client UI until Q12b/Q12c).
      **Owner (session 39):** album ⋮ Share on a regular album → REMOVE it (it made an empty shared album); members
      get Leave, and a leaver's photos are hidden exactly like a removed member's (Q12a rule 3, rows kept); shared
      grid = date taken, newest first (the list already orders so).
      **Measured (session 39, code read):** the web shared grid `<img>` has no `?token=` ⇒ every tile 401s; the
      main Viewer is keyed on IDB blob ids + owner-only actions (edit/favorite/tags/delete), a member's
      `db.photos.get(ref)` always misses; the Slideshow's server path needs an IDB row too; `AddToAlbumModal` is
      the one picker every selection uses (Gallery, Search, Viewer, album, SelectablePhotoGrid); shared album
      tiles have no cover (no field); Docker Desktop is stopped; Playwright browsers are installed, the package
      isn't.
      **Plan — Q12b (server + web + rig; deploy together):**
      - S1 Leave: `remove_member` also lets a member remove THEMSELF (owner can't leave their own album → 400).
        Audit `SharedAlbumRemoveMember` with `left: true`.
      - S2 Cover: `SharedAlbumInfo.cover_photo_ref` = the first photo `list_shared_photos` would list (same
        predicate + order), `null` when empty.
      - S3 Batch add: `POST /sharing/albums/{id}/photos/batch {photo_refs}` (1..=500, else 400) → `{added,
        already, refused:[{photo_ref, reason}]}`; same per-photo checks as `add_photo` (one shared fn), refusals
        logged. The single add stays (Android, E2E).
      - W1 `api/sharing.ts`: full photo DTO, `cover_photo_ref`, `addPhotos` batch, `leave`; the `"blob"` default goes.
      - W2 `AddToAlbumModal` gains a "Shared albums" section: burst-expand → IDB rows → `serverPhotoId` → batch
        in chunks of 500 → one toast with added / already there / can't share. Pure `gallery/sharedAdd.ts`.
      - W3 `SharedAlbumDetail`: JustifiedGrid, authed thumbs, video/GIF badges, ⋮ = Slideshow + Delete (owner) or
        Leave (member) via `albumMenuItems("shared-owner"|"shared-member")`; remove only where `can_remove`,
        confirmed; members panel unchanged.
      - W4 `SharedViewer` page (`/shared/:albumId/photo/:ref`), NOT the main Viewer: photo/GIF/video from
        `/photos/{ref}/file?token=`, swipe + arrows + keys, zoom (`useZoomPan`), Download, Remove (`can_remove`),
        "Added by". Pure `gallery/sharedViewer.ts` for neighbour/index logic.
      - W5 `Slideshow` takes an optional `remoteUrl(id)`: fetch that, never touch IDB.
      - W6 Regular album ⋮ loses Share (+ its handler/picker); W7 Albums page shared tiles show the cover.
      - R Rig `scripts/rig/`: `rig.ps1 up|seed|status|down` — compose project `sp-rig` (primary :13080, backup
        :13081, own named volumes, configs in gitignored `scripts/rig/.run/`), built from the working tree;
        `seed` = admin + 3 fake users + ~20 Lorem Picsum photos each via the API. `down` deletes ONLY `sp-rig`
        volumes: dry-run by default, `-Force` to act, refuses any other project name.
      - Tests: E2E `test_05` (leave: member 204 + their photos hidden, owner 400, stranger 403; cover = first
        listed / null; batch: added/already/refused-secure/refused-not-owned, empty 400, 501 refs 400) watched RED;
        vitest for `sharedAdd`, `sharedViewer`, `albumMenu` shared kinds (+ `share` gone); Playwright probe on the
        rig: owner shares → member adds own → both see grid + viewer + download → member can't remove owner's.
      **Not doing in Q12b:** Android (Q12c), backup replication (F14/F15), linking a regular album to a shared one,
      a shared album's own Rename / Set cover, comments/notifications.
      **Rollback:** image `rollback-253db37`; no migration; the old binary has no batch/leave route (web would 404
      on those two — redeploy the old web dist with it).
      **Q12b done (session 39):** server `90edd5f`, web `e15e958`, rig `75089b7`. Server unit 853/0, clippy `-D
      warnings` 0, fmt clean; test_05 37/0 (+9; a mutated build — member may remove anyone, secure refs shareable —
      failed 3, restored); 12 sharing-calling E2E files 330 passed: test_57 ×3 were Q12a breakage (blob refs) →
      rewritten to the current contract (13/0), test_99 ×4 load-flaky (green alone). Web vitest 654/0 (+21), tsc 0.
      Rig: `rig.ps1 up` + `seed` on Docker Desktop (rigadmin + alice/bob/carol, 20 Picsum photos each, rig-own
      instance key); `down` dry run listed exactly the 4 `sp-rig_*` volumes, removed nothing. Playwright probe on the
      rig 22/22: owner adds a day selection → shared album, cover on Albums, grid thumbs, viewer + ArrowRight,
      member sees + downloads the owner's photo (no Remove on it), member adds 20 own, removes 1 after confirm,
      ⋮ Slideshow/Leave vs Slideshow/Delete, slideshow renders a remote slide, Leave → album gone and the leaver's 20
      hidden from the owner (20 listed). Seen, not ours: a non-admin web session calls admin routes (backup
      mode/servers, store-key) → 403 noise; a reload within ~1 s of login lands on "Unlock Photos".
      **Deploy (session 39):** box `253db37` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets
      -SkipAndroid -Yes` (server + web rebuilt from git; NO migration; served APK `e8ef5d53…` stays). Before:
      `backup-db.sh` NAME=s39-q12b ROLLBACK_TAG=rollback-253db37. Blast radius: members can remove THEMSELVES from a
      shared album (a membership row; undo = re-add), new batch-add route, album list gains `cover_photo_ref`, web
      shared-album UI; box has 1 user and 0 shared albums, so nothing existing changes; nothing deletes photos.
      **Undo:** `docker tag simple-photos-server:rollback-253db37 simple-photos-server:latest` · `git reset --hard
      253db37` · `tar -C web -xzf <B>/web-dist.tgz` · `docker compose up -d --force-recreate`. Verify: HEAD,
      `/health`, restarts 0, migr 54, served APK sha unchanged, `/api/sharing/albums` 401 and
      `POST /api/sharing/albums/x/photos/batch` 401 (not 405) unauthenticated, census.
      **DEPLOYED 2026-12-09 10:54Z** box `03f431f` (backup `s39-q12b-20261209-105018`, image `rollback-253db37` =
      `23bd44df3c42`). Verified: HEAD clean, restarts 0, `healthy`, `/health` 200, `/api/sharing/albums` 401,
      batch POST 401, `/api/no-such-endpoint` 404 JSON, served APK `e8ef5d53…` unchanged, migr 54, photos 17,615 =
      backup, shared_albums 0, census 0 ERROR / 0 WARN. A second, accidental `backup-db.sh NAME=x` run left a
      duplicate verified backup `/root/sp-deploy-backups/x-20261209-*` (owner may delete; nothing else touched).
      **Owner can try it now on the web** (needs a second account to share with). Next: Q12c Android.
      **Measured (session 40, code read):** Android `SharedAlbumDetail` = an inline text list of ids inside
      `SharedAlbumsScreen`; DTOs predate Q12a (no grid fields, no `cover_photo_ref`, no batch); `SharingRepository
      .addPhoto` has no callers; Albums-tab shared cards all open the list screen, not the album; `AlbumMenu.kt` has
      no Share (nothing to remove). Coil + the API share one OkHttp client whose interceptor adds the host + bearer,
      so `${base}/api/photos/{ref}/thumb|file` load as a member. `/photos/{id}/file` serves Range ⇒ ExoPlayer can
      stream a shared video through `OkHttpDataSource` with that client. No emulator: JVM + Robolectric only.
      **Plan — Q12c (Android only; server unchanged; deploy = APK):**
      - A1 DTOs: `SharedAlbumInfo.coverPhotoRef`, full `SharedAlbumPhoto` (grid fields, `addedBy*`, `canRemove`),
        batch request/result; `ApiService.addSharedAlbumPhotosBatch`. Contract test parses JSON captured from the rig.
      - A2 Pure `data/sharing/SharedAlbums.kt` = `sharedAdd.ts` + `sharedViewer.ts` (resolve refs from local rows,
        chunk ≤500, fold totals, chunk-send with partial-failure error, one message line, neighbour / addedBy /
        my member id / aspect). JVM tests reuse the web vectors.
      - A3 `SharingRepository.addLocalPhotos(albumId, localIds)` (rows → refs → batch chunks) + `leave`.
      - A4 `AlbumMenu`: `SHARED_OWNER` (Slideshow, Delete) / `SHARED_MEMBER` (Slideshow, Leave) + `LEAVE` item.
      - A5 `AlbumPickerDialog` "Shared albums" section; Gallery selection, Album-detail selection and the Viewer ⋮
        pass it (burst-expanded like the local add); one Toast/line with `sharedAddMessage`.
      - A6 `SharedAlbumDetailScreen` (`shared_album/{albumId}`): JustifiedGrid of server thumbs + video/GIF
        overlays, members panel (owner adds/removes), ⋮ with confirmed Delete / Leave.
      - A7 `SharedViewerScreen` (`shared_album/{albumId}/photo/{ref}?slideshow=`): pager, Coil `/file` for
        photos/GIFs, own ExoPlayer for video (`PauseWhenHidden`, `PlayWhileActive`), zoom (`ViewerZoomState`),
        Download → Downloads, Remove only when `canRemove` (confirmed), "Added by", slideshow mode
        (`SlideshowDriver`/`SlideshowControls`). No edit / favorite / tags / info (owner-only on the server).
      - A8 `SharedAlbumsScreen` = list → detail; Albums-tab shared cards open the album and show the cover.
      - Tests: A2 + A4 JVM; DTO contract test; Robolectric for the picker's shared section + detail ⋮ items.
        Live: the rig (alice/bob) exercised through the same Retrofit stack from a JVM probe if feasible.
      **Not doing in Q12c:** server changes, tile long-press remove (remove lives in the viewer), Cast, rename /
      cover for a shared album, backup replication (F14/F15 next).
      **Rollback:** APK only — re-serve the previous APK (`e8ef5d53…`); server untouched.
      **Q12c done (session 40):** as planned, plus: the old `SharingRepository` DELETEs returned `Response<Unit>`
      and never threw ⇒ a refused remove/leave/delete reported "done" (now `requireOk`, logged); the dead
      single-photo `addPhoto` (blob default) is gone; `OnReturn` reloads the list / grid when the user comes back
      from a screen that removed, left or deleted. Tests: SharedAlbumsTest 12 (web vectors), SharingDtoContractTest
      3 (JSON captured from the rig), SharingRepositoryTest 6, AlbumPickerSharedTest 2, SharedAlbumsWiringTest 4
      (incl. a call allowlist: shared screens reach only sharing routes + `photoFile`), OnReturnTest 1, AlbumMenuTest
      +1. Watched RED on mutations: `requireOk` no-op ("remove photo: a 403 must throw"), picker section hidden,
      `OnReturn` firing on first show. JVM 795/0, lint 0 errors. **Not seen on a device** (no emulator here): the
      grid / viewer / video / download are compile- and JVM-checked only — owner's first look is the real check.
      **Deploy (session 40):** box `03f431f` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets -Yes`
      (APK built locally and staged; server + web code unchanged since `03f431f`, no migration). Before:
      `backup-db.sh` NAME=s40-q12c ROLLBACK_TAG=rollback-03f431f. Blast radius: the served APK only (Android shared
      albums); no server data. **Undo:** `docker tag simple-photos-server:rollback-03f431f
      simple-photos-server:latest` · `git reset --hard 03f431f` · `tar -C web -xzf <B>/web-dist.tgz` · `cp
      <B>/simple-photos.apk downloads/` · `docker compose up -d --force-recreate`. Verify: HEAD, `/health`, restarts
      0, migr 54, served APK sha = local build, census.
      **DEPLOYED 2026-12-09 11:59Z** box `7b887c5` (backup `s40-q12c-20261209-115655`, image `rollback-03f431f` =
      `1fefb43d4758`; server image rebuilt fully from cache = same binary). Verified: HEAD clean, restarts 0,
      `healthy`, `/health` 200, `/api/sharing/albums` 401 unauthenticated, served APK sha `843c8a25…` = local build =
      downloaded via `/api/downloads/android`, census 0 ERROR / 0 WARN. Next: F14/F15 against the rig's backup.
- [x] **Q13 Web viewer caches decrypted SECURE photos on disk** (found in Q4). `usePhotoPreload` writes decrypted
      secure neighbours into IndexedDB `fullPhotos` until logout. **Owner (session 30): memory only** — decrypted
      secure bytes never touch IndexedDB; a re-swipe may re-download. Also purge any secure entries already cached.
      **Measured (session 32):** THREE writers to `db.fullPhotos`, not one: `useViewerMedia` (the photo on screen —
      every secure photo opened lands on disk), `usePhotoPreload` (its neighbours), and the Viewer's own
      `<SlideshowHost slideshow={slideshow} />` (no `persist={false}`, unlike SecureGallery's — a slideshow started in a
      secure viewer caches too). Both hooks also READ the cache first, so a leftover entry is served without the
      unlock. Not leaking: thumbnails (secure ones are memory-only and dropped on lock, `secureMedia.ts`), full GIFs
      (`gifLoader` only reads `fullPhotos`), `cacheThumbnail` (no callers). Also found: `fullPhotos` has NO eviction
      (the v6 comment's "LRU 200" was never written) — grows until logout; not Q13, noted only.
      **Plan (web only, one deploy):** one module `gallery/cache/fullPhotoStore.ts` owns every `fullPhotos` read/write:
      `persistFullPhoto(entry, ctx)` writes only when `!ctx.secure && ctx.libraryRow` (the blob is a main-library
      `db.photos` row — secure items never are) and < 50 MB, logs a failed write; `readFullPhoto(key, ctx)` never reads
      in a secure context; `forgetFullPhotos(ids)`; `purgeUnownedFullPhotos()` deletes every entry whose key is not a
      `db.photos` primary key — that is exactly the secure items + photos deleted/secured since; it REFUSES on an empty
      `db.photos` (cold start / evicted mirror), logs scanned / purged counts. Wiring: Viewer passes `secure:
      secureGallery` to both hooks and `persist={!secureGallery}` to its SlideshowHost; Slideshow writes through the
      store; `addPhotosToSecureGallery` forgets the secured ids (+ their storage ids); `usePhotoSync` runs the purge
      after the first successful pass of a page load and after any pass that removed rows. The purge is a cache
      (re-downloadable), so no undo beyond "re-open the photo".
      Tests (watch RED): store tests on fake-indexeddb — secure ctx writes nothing / reads nothing, no library row
      writes nothing, library photo written, purge drops the unowned key and keeps the library one, **empty mirror ⇒
      nothing deleted**; wiring test — no `fullPhotos.put` outside the store, Viewer passes `secure`/`persist`.
      **Not doing:** `fullPhotos` eviction (separate finding), in-memory preload revoke on lock while the viewer stays
      open (viewer unmount already revokes), Android (its secure cache is a separate item if any).
      **Rollback:** revert the commit + redeploy web; the purge only removes cache entries.
      **Done `00720fe`** — store 12 tests + wiring 4 (wiring watched RED: 5 direct `fullPhotos` users, no secure flag);
      the empty-mirror guard test watched RED with the guard mutated out. Q4's wiring test now pins the store calls
      instead of Slideshow's old `if (persist && …)` text. Web 612/0, `tsc -b` 0, build 0.
      **Deploy (session 32):** web only. Box `943ec79` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe
      -SkipAssets -SkipAndroid -Yes` (server image rebuilt from git with the new web; no migration; `-SkipAssets` ⇒ the
      served APK `d705eb0e…` stays). Before: `backup-db.sh` NAME=s32-q13 ROLLBACK_TAG=rollback-943ec79. Blast radius:
      browser caches only (each browser purges its non-library `fullPhotos` entries on its next sync); no server data.
      **Undo:** `docker tag simple-photos-server:rollback-943ec79 simple-photos-server:latest` · `git reset --hard
      943ec79` · `tar -C web -xzf <B>/web-dist.tgz` · `docker compose up -d --force-recreate`. Verify: HEAD, `/health`,
      restarts 0, served APK sha unchanged, the served JS bundle contains `FULL_PHOTO_CACHE`, census.
      **DEPLOYED 2026-12-09 01:15Z** box `966662f` (backup `s32-q13-20261209-011323`, image `rollback-943ec79` =
      `3d203ce29f0e`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, `/api/no-such-endpoint`
      404 JSON, served APK sha `d705eb0e…` unchanged, served `fullPhotoStore-*.js` contains `FULL_PHOTO_CACHE`, 0 dist
      chunks write `fullPhotos.put` outside it, census 0 ERROR / 0 WARN. **Live purge proof owed:** it runs in the
      browser — after the owner's next browser visit, `client_logs` shows `Purge: purged N of M`.
- [x] **Q5 Multi-window: grey out "New window" at the limit** instead of saying "limit reached". [#21 todo2]
      **Measured (session 30):** Android only — the profile menu (`AppHeader.UserMenu`) is already `enabled = false` at
      the cap but relabels itself "New Window (limit reached)"; the viewers' "Open in new window" items already just grey
      out. Not a counter bug: MainActivity has two entry points only (launcher, New Window — no PendingIntents), and
      from fullscreen the 2nd window lands in Recents, so "1 visible window + limit reached" is the cap working.
      **Plan:** label is always "New Window"; `enabled` alone greys text + icon (M3 disabled colours). `UserMenu`
      becomes `internal`; Robolectric Compose test: at the cap the item exists, is not enabled, no "limit reached" text;
      below it, enabled. Watch RED on the old label. Not doing: changing the cap, explaining the cap in the menu.
      Rollback: revert the commit. Ships in the next APK.
      **Done `f2f7623`** — NewWindowMenuComposeTest 2 tests, watched RED at the cap ("could not find any node …
      'New Window' && OnClick"); full JVM suite 710/0 failed, lint 0 errors.
      **Deploy (session 30):** box `a2471c7` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets`
      (APK built locally + staged; no server change, no migration). Before: `backup-db.sh` NAME=s30-q5
      ROLLBACK_TAG=rollback-a2471c7. **Undo:** `docker tag simple-photos-server:rollback-a2471c7
      simple-photos-server:latest` · `git reset --hard a2471c7` · `tar -C web -xzf <B>/web-dist.tgz` ·
      `cp <B>/simple-photos.apk downloads/` · `docker compose up -d --force-recreate`. Verify: HEAD, `/health`,
      restarts 0, served APK sha = local build, census.
      **DEPLOYED 2026-12-09 00:27Z** box `57211e0` (backup `s30-q5-20261209-002504`, image `rollback-a2471c7` =
      `46ddd32b0160`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, `/api/no-such-endpoint`
      404 JSON, served APK sha `3cbe9473…` = local build = downloaded, census 0 ERROR / 0 WARN.
- [x] **Q6 Panoramic photos still misdetected** (both directions? measure). [item07 pano false positives 07-01]
      **Measured (session 31)** read-only on a DB snapshot + the files (scratchpad `q6_measure.sh`, `q6_probe.sh`):
      38 photos tagged (33 panorama, 5 equirectangular). **28 of the 33 panoramas are phone backups and all 28 are
      wrong:** 22 Samsung S21+ `4032x1816` (20:9 camera mode, ordinary photos) and 6 tall Tumblr images in the Secure
      Gallery (`~760x2048`). The SAME 20:9 photos imported via the server are untagged (33 of them) — so the same kind
      of photo shows PANO or not depending on how it arrived. **Cause:** Android's `MediaSubtypeDetector.aspectFallback`
      still has the pre-July rules (wide ≥ 2.0, tall ≥ 2.5 = pano); the server dropped both (item #7 Strict 2.5, #29 no
      tall rule) and `register-encrypted` stores the phone's subtype verbatim. **360° viewer on flat panos:** 3 Pixel
      `PANO_*.vr.jpg` files declare `ProjectionType=equirectangular` but cover only part of the sphere (cropped 660 of
      9266 px wide) — they open in the sphere viewer; 2 of them are vertical. The 2 full spheres (8192x4096,
      8704x4352) are right. **Missed panos: no evidence.** Server rows ≥ 2.5 left untagged are all < 2048 px (FB/web
      banners). Samsung panos carry a `Panorama_Shot_Info` trailer marker: 2 of 588 server-side Samsung photos have
      it, both already tagged — no Samsung pano is missed there. Odd one: HTC `IMAG0334.jpg` 3348x1590 (2015), no marker.
      Also: Android's chunked-upload path only scans a header prefix, so trailer markers (Samsung motion AND pano)
      are never seen on that path.
      **Owner (session 31, shown the examples):** un-tag all 28 (undoable); partial spheres → flat panorama viewer
      (360° only when the photo covers the full width); no known missed pano — IMAG0334 stays as is.
      **Plan (Tier 1+, server + Android, one deploy):**
      1. *Server detection* — `extract_xmp_subtype`: `ProjectionType=equirectangular` whose
         `CroppedAreaImageWidthPixels` < 98 % of `FullPanoWidthPixels` is a PARTIAL sphere ⇒ `panorama`. Fields missing ⇒
         `equirectangular` as now.
      2. *Server repair* — `repair_pano_subtypes_v2` at boot, latched `pano_repair_v2` (next to the #29 repair):
         (a) phone rows (`file_path=''`, bytes unreadable) tagged `panorama` with known dims are re-judged by the Strict
         dimension rule — `None` ⇒ un-tag; (b) server rows tagged `equirectangular` re-read their XMP — partial ⇒
         `panorama`. Never touches `none` (manual), unknown dims, or rows whose tag changed meanwhile (`WHERE subtype =
         old`). One `BEGIN IMMEDIATE` transaction: the updates + an undo record `pano_repair_v2_undo` (JSON id/old/new)
         + the latch; error ⇒ rollback, no latch, retry next boot. `PANO_REPAIR_V2_UNDO_SQL` restores it (tested).
         Clients pick it up through the `photos` UPDATE trigger → change log → delta sync (Android applies null too).
         Expected on the box: 28 un-tagged + 3 equirectangular → panorama (dry-run the SELECT on a snapshot first).
      3. *Android detection* — `MediaSubtypeDetector` gets the server's Strict rule (360° 2:1 ≥ 4000 first, then ≥ 2.5
         wide, never tall) and the partial-sphere rule. Same vectors as the server tests.
      Tests (watch RED first): server — partial/full sphere XMP, repair un-tags 4032x1816 + tall phone rows, keeps
      a ≥ 2.5 phone pano, `none`, unknown dims, server panorama rows; latch ⇒ second run no-op; undo SQL restores.
      Android — 4032x1816 / 762x2048 ⇒ null, 12096x3216 ⇒ panorama, 8192x4096 ⇒ 360°, partial XMP ⇒ panorama.
      **Not doing:** Samsung `Panorama_Shot_Info` marker detection (no missed pano found; revisit on a report); the
      chunked-upload trailer gap (separate item); changing the `ai_enabled=false` Loose mode; IMAG0334.
      **Rollback:** image `rollback-<box HEAD>` + DB backup before deploy; data: `PANO_REPAIR_V2_UNDO_SQL` (in subtype.rs)
      on the live DB, or per photo via the info panel's type override. Old binaries ignore the latch/undo keys.
      **Done:** server `83d4e4e` (partial-sphere rule + `pano_repair.rs`; 6 new tests, 3 watched RED on the partial
      sphere; full suite 842/0, clippy 0) · Android `ca4d779` (Strict + partial rule; 5 new tests, 3 RED: 20:9, tall,
      partial; JVM 715/0, lint 0 errors). **Dry-run on a fresh live snapshot:** owner has no `ai_enabled` override ⇒
      Strict; (a) selects exactly the 28 measured rows (0 phone panoramas kept); (b) 5 server 360° rows, the XMP probe
      says 3 partial (`.vr.jpg`) ⇒ panorama, 2 full spheres stay.
      **Deploy (session 31):** box `57211e0` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets -Yes`
      (APK built locally + staged; server rebuilt; no migration). The repair runs once at start. Before: `backup-db.sh`
      NAME=s31-q6 ROLLBACK_TAG=rollback-57211e0. Blast radius: `photo_subtype` on 31 rows (badge + which viewer opens);
      nothing deleted. **Undo:** data — `PANO_REPAIR_V2_UNDO_SQL` on the live DB (or restore `<B>/simple-photos.db`);
      code — `docker tag simple-photos-server:rollback-57211e0 simple-photos-server:latest` · `git reset --hard 57211e0`
      · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk downloads/` · `docker compose up -d
      --force-recreate` (the old binary ignores the latch; it would NOT re-tag). Verify: HEAD, `/health`, restarts 0,
      served APK sha = local, census, log line `[pano-repair] … committed` with untagged=28 to_flat_panorama=3, DB:
      0 phone panoramas below 2.5:1, 2 equirectangular, `pano_repair_v2_undo` has 31 entries.
      **DEPLOYED 2026-12-09 01:00Z** box `943ec79` (backup `s31-q6-20261209-005644`, image `rollback-57211e0` =
      `372ba9038a88`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, `/api/no-such-endpoint`
      404, served APK sha `d705eb0e…` = local build, census 0 ERROR / 0 WARN. Repair log: planned 31, committed
      untagged=28 to_flat_panorama=3, 0 unreadable. DB: 8 panorama + 2 equirectangular (the two full spheres), 0 phone
      panoramas below 2.5:1, latch set, undo 31 (28 panorama→NULL, 3 equirectangular→panorama), 31 change-log rows ⇒
      both clients refresh on their next delta sync.
- [x] **Q7 Viewer zoom-out drifts off screen forever.** Zooming out should stay snapped to the photo (min scale
      = fit, re-centre on release) (both?).
      **Measured (session 33, code read):** both clients, both viewers on each. *Android* `ViewerZoomState.pinch/pan`
      (shared by the regular + secure viewer, V4) never bound the offset: pinch-centroid motion and zoomed pans
      accumulate, and a pinch back to e.g. 1.3× keeps them — only an exact 1× re-centres. The zoom layer also sits
      INSIDE `editDisplay`'s crop-fit layer, so on a cropped photo the offset is re-scaled by the crop transform.
      *Web* (`useZoomPan` + `useSwipeNavigation`, one Viewer for library + secure): pan unbounded too, PLUS every wheel
      tick and every new pinch re-sets `transformOrigin` while already scaled — moving the origin by Δ at scale s moves
      the photo by (1−s)·Δ, which is the drift under the cursor. Also found: zooming a CROPPED photo on web drops
      `cropZoomStyle` entirely (the style is `cropData && zoomScale <= 1`), so the cropped-away area and the saved
      brightness reappear while zoomed.
      **Plan (web + Android, no server; one deploy):** one zoom model on both clients, pure + tested with shared vectors
      (like justifiedLayout): state = scale s ∈ [1, 5] + translation (x, y) in screen px, origin fixed at the centre.
      `zoomAbout(z, s', focal)` keeps the point under the fingers/cursor fixed (t' = f − (f − t)·s'/s); every step is
      clamped to |t| ≤ max(0, (s·box − container)/2) per axis, where box = the photo's VISIBLE 1× box (contain-fit of the
      saved crop's aspect, swapped on a quarter turn; whole image if uncropped). So the photo can never leave the
      screen, zooming out pulls it back in continuously, and at 1× it is exactly centred. Release below 1.05× snaps to 1×
      (web already did; Android gains it). Double-tap zooms 2× about the tap point (Android: was the centre).
      Web: `utils/zoomPan.ts` (pure) + hooks rewired; `transform = translate() scale()` + the crop style composed (zoom
      outermost), `zoomOrigin` state removed. Android: `ZoomMath.kt` (pure) + `ViewerZoomState.updateBounds(...)` fed
      by both viewers from the sizes they already have; unknown bounds ⇒ the gesture layer's own size (fail closed:
      bounded by the container, never unbounded); zoom layer moved OUTSIDE `editDisplay` in both viewers.
      Tests (watch RED): web vectors + a wiring test (no `transformOrigin` from state, handlers go through the pure
      steps); Android same vectors + Robolectric: zoom in, pan far, pinch part-way out ⇒ offset within bounds.
      **Not doing:** rubber-band / fling momentum, zoom on video, the pano/360 viewers (own pan code, already
      clamped), the passive-listener `preventDefault` warning on wheel.
      **Rollback:** revert the commits + redeploy (client-only; no data touched).
      **Done:** web `73c4ccc` (model 13 tests + wiring 4; wiring watched RED 4/4 on the old hooks; clamp mutated out ⇒
      7/13 RED incl. the zoom-out drift vector; web 629/0, `tsc -b` 0, build 0) · Android `a049666` (ZoomMath 11 + 4 Q7
      gesture tests incl. a real-pointer "pan far, pinch part way out" Robolectric test; clamp mutated out ⇒ 9 RED;
      wiring RED on the old viewers; JVM 730/0, lint 0 errors, release build 0).
      **Deploy (session 33):** box `966662f` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets -Yes`
      (web rebuilt + APK built locally and staged; server code unchanged, no migration). Before: `backup-db.sh`
      NAME=s33-q7 ROLLBACK_TAG=rollback-966662f. Blast radius: viewer zoom on both clients; no server data.
      **Undo:** `docker tag simple-photos-server:rollback-966662f simple-photos-server:latest` · `git reset --hard
      966662f` · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk downloads/` · `docker compose up -d
      --force-recreate`. Verify: HEAD, `/health`, restarts 0, served APK sha = local build, served JS has `zoomPan`
      clamp (no `transformOrigin` from state), census.
      **DEPLOYED 2026-12-09 01:45Z** box `eae3abe` (backup `s33-q7-20261209-014303`, image `rollback-966662f` =
      `60c4280aec97`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, `/api/no-such-endpoint`
      404, served APK sha `a5b6dd51…` = local build, served JS: 1 chunk with the centre-origin zoom, 0 with the old
      pointer-following origin, census 0 ERROR / 0 WARN.
- [x] **Q8 Secure Gallery: a "Recently added" section** like the main library.
      **Measured (session 34):** the main library's "Recently Added" is a smart album pinned FIRST on the Albums page
      (web `smart-recent`, Android `smart-recents`): the 100 newest TILES by add time (bursts collapsed before the cap),
      cover = newest added, a user-chosen sort only reorders those 100. The Secure Gallery list already shows secure
      smart albums (Photos / GIFs / Videos / Audio) from twin pure modules `secureSmartAlbums.ts` / `SecureSmartAlbums.kt`;
      both pages then do `filter(allItems, id)` → collapse bursts → `sortSecureItems` (null = keep order), and the grid,
      viewer pager and slideshow read that list. Both DTOs already carry `added_at`; on the Secure Gallery feed it is the
      photo's OLDEST membership = when it entered Secure (server `collapse_by_clone`; migr 048 copied the original times).
      Live DB snapshot (read-only): 11,434 secure photos, 11,434 distinct `added_at` (11-26 8,111 · 08-07 3,250 · 12-08 39
      · 12-01 27 · 12-03 7); the 100th newest has no tie. Formats: µs and ns fractions, all `+00:00`.
      **Plan (web + Android, no server; one deploy):** a `secure-smart-recent` "Recently Added" def, FIRST in both def
      lists. `filter`: stable sort by `added_at` DESC (text compare — the server's own `ORDER BY gi.added_at`; ties keep
      the feed's date order), then keep the first 100 TILES (tile = `burst_id` or the item) with every frame of a kept
      burst, so the page's collapse + burst badge still work. `compute`: count = tiles kept (≤ 100, like the main one),
      cover = newest added. Nothing else changes: title, deep link, ⋮/Slideshow, removal (= Move out of Secure, like any
      smart view) and sort already key off `isSmart`/the def list.
      Tests (watch RED): same vectors both clients — added order ≠ date order ⇒ recents ordered by added_at; 105 items ⇒
      100; a burst counts once and keeps all its frames; a burst past the cap is dropped whole; count/cover; def order.
      **Not doing:** a server endpoint (the full feed is already loaded), a "Recently Added" source in the add pickers,
      changing the raw counts of the other secure smart albums.
      **Rollback:** revert the commits + redeploy (client-only; no data touched).
      **Done:** web `df7cb3f` · Android `26c3039` — 8 new tests per client on shared vectors, watched RED (8 of 18 on
      each); web cap mutated out ⇒ 4 RED. Also: the smart albums are now memoised on the feed on both clients (web
      `useMemo`; Android `derivedStateOf` instead of a getter) — Recently Added sorts all 11k+ items and must not rerun on
      every render/recomposition. Web 637/0, `tsc -b` 0, build 0; JVM 738/0, lint 0 errors.
      **Deploy (session 34):** box `eae3abe` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets -Yes`
      (web rebuilt + APK built locally and staged; server code unchanged, no migration). Before: `backup-db.sh`
      NAME=s34-q8 ROLLBACK_TAG=rollback-eae3abe. Blast radius: the Secure Gallery album list + one new smart view on both
      clients; no server data. **Undo:** `docker tag simple-photos-server:rollback-eae3abe simple-photos-server:latest` ·
      `git reset --hard eae3abe` · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk downloads/` · `docker
      compose up -d --force-recreate`. Verify: HEAD, `/health`, restarts 0, served APK sha = local build, served JS has
      `secure-smart-recent`, census.
      **DEPLOYED 2026-12-09 06:47Z** box `a6af30b` (backup `s34-q8-20261209-064504`, image `rollback-eae3abe` =
      `bde376e745e5`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, `/api/no-such-endpoint`
      404, served APK sha `9e323312…` = local build, served web dist: 1 chunk with `secure-smart-recent`, census 0 ERROR /
      0 WARN.
- [x] **Q9 Smart albums (People, Memories, Trips): swiping in the viewer doesn't show the album's items.** Opening
      a photo then scrolling walks something else instead of that album's list. [E3/E3a viewer resolver]
      **Measured (session 35) — Android: E3a's handoff has NEVER reached the viewer.** People/Pets/Memories/Trips/Search
      hand their list over by writing it into `backStackEntry.savedStateHandle` (NavGraph copies it from the previous
      entry), and `PhotoViewerViewModel` reads its OWN injected `SavedStateHandle`. Those are two different objects:
      the entry's handle belongs to Navigation's private `NavBackStackEntry$SavedStateViewModel` (javap of
      navigation-common 2.7.7), Hilt builds the VM's with `SavedStateHandleSupport.createSavedStateHandle(extras)` keyed
      per ViewModel (javap of hilt-android 2.51.1); both are seeded only from the route args. So `handoffPhotoIds` is
      always null → `resolver.resolve(albumId = null)` = the GALLERY branch: the tapped photo opens (its local id is in
      the gallery) and swipes walk the whole library by date. Exactly the report. E3a's 12 tests are pure — none went
      through real Navigation, and it was never run on a device.
      **Web:** reads correct end to end (SmartAlbumDetail → SelectablePhotoGrid hands `photoIds` + global index in
      `location.state`; Viewer pages only that). Measuring in a real browser before deciding (seeded trip/memory).
      **Plan (Android):** replace the transport. `navigateToViewer` puts the list in a small in-process
      `ViewerHandoffStore` (bounded, take-once) and passes its nonce as a new optional `handoff` route arg — route args
      DO reach the VM's handle. The VM takes the list by nonce and writes it into its OWN handle, so config change (VM
      survives) and process death (VM handle restored) both keep it. NavGraph's composition-time copy goes away.
      Same shape as web V1's `?handoff=` nonce. Covers Search too (same transport).
      Tests: Robolectric + a REAL NavHost: production `navigateToViewer` from a grid destination, viewer destination
      builds a VM via `viewModel { … createSavedStateHandle() }` (Hilt's exact mechanism) and reads it with the
      production reader ⇒ must see the list (watch RED on the old transport first); store take-once + bound; nonce
      missing/expired ⇒ null (falls back to the resolver, logged).
      **Not doing:** changing the resolver, the grids, or the album/gallery paths (they don't hand over, by design).
      **Rollback:** revert the commit(s) + redeploy; client-only, no data.
      **Web measured (session 35):** release server seeded via the test_71 pipeline (7-photo Yellowstone trip, 8-photo
      Tokyo trip + memory, 3 unrelated photos in between; 18 in the library), Chromium on the real web app: open each
      album's 2nd tile, ← to the start, → to the end. Handed list = the album (7/8/8, index 1); the walk = exactly
      that list and stops at its end; 0 foreign photos. ⇒ **no web change.** (Pixels didn't render — the fixture user
      has no stored key / thumbnails; unrelated to which list is walked. People/Pets need AI models to seed, but share
      `SmartAlbumDetail` → `SelectablePhotoGrid` with Trips/Memories.)
      **Done `560e559`** (Android): nonce transport; `ViewerHandoffNavTest` (real NavHost, VM built with
      `createSavedStateHandle()` like Hilt) watched RED "expected [a, b, c] but was null" on the old transport; +6
      store/reader tests (take-once, eviction, unknown nonce, process-death restore, empty). Also fixes Q4's smart-album
      ⋮ → Slideshow, which used the same path (it slid through the gallery). JVM 746/0, lint 0 errors.
      **Deploy (session 35):** box `a6af30b` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets -Yes`
      (APK built locally and staged; web rebuilt, unchanged; server code unchanged, no migration). Before:
      `backup-db.sh` NAME=s35-q9 ROLLBACK_TAG=rollback-a6af30b. Blast radius: the Android viewer opened from People /
      Pets / Memories / Trips / Search; no server data. **Undo:** `docker tag simple-photos-server:rollback-a6af30b
      simple-photos-server:latest` · `git reset --hard a6af30b` · `tar -C web -xzf <B>/web-dist.tgz` · `cp
      <B>/simple-photos.apk downloads/` · `docker compose up -d --force-recreate`. Verify: HEAD, `/health`, restarts 0,
      served APK sha = local build, census.
      **DEPLOYED 2026-12-09 07:20Z** box `b535269` (backup `s35-q9-20261209-071753`, image `rollback-a6af30b` =
      `4c4c042141f4`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, `/api/no-such-endpoint`
      404 JSON, served APK sha `0929cc6a…` = local build, census 0 ERROR / 0 WARN.
- [ ] **Q10 Android: screen off ⇒ playing video must pause** (it keeps playing). [O5 autoplay]
      **Owner (session 36):** pause on ANY leave (screen off, lock, Home, app switch; split-screen with the app still
      visible keeps playing); on return the video STAYS paused (muted Live-photo loops resume by themselves).
      **Measured (session 36, code read):** four ExoPlayers, none observes the lifecycle — the main viewer's shared
      player (`PhotoViewerScreen`), each Secure Gallery video page's own (`SecureVideoPage`, O5 `PlayWhileActive` only
      reacts to page changes), and the two muted motion-photo loops (`MotionPhotoOverlay`, `SecureMotionOverlay`).
      Screen off stops the activity but keeps the composition, so playback simply continues.
      **Plan (Android only):** one composable `PauseWhenHidden(player, resumeOnReturn)` in `viewer/` on Compose UI's
      `LocalLifecycleOwner` + `LifecycleEventObserver` (lifecycle-compose crashes on this BOM, N12). Pure rule
      `pausesOn(event, screenInteractive)`: `ON_STOP` always; `ON_PAUSE` only when the screen is no longer interactive
      (screen-off pauses even on a device that delays `ON_STOP`; split-screen focus loss is `ON_PAUSE` with the screen
      on ⇒ keeps playing). It pauses only a player that was playing and remembers that; `ON_START` resumes only with
      `resumeOnReturn` (the two motion loops) — so a user's own pause is never undone. Logged (tag `PauseWhenHidden`).
      Wired into all four players.
      Tests (watch RED): pure rule table; Robolectric with a real ExoPlayer + a hand-driven LifecycleOwner — stop ⇒
      paused and stays paused on start; pause with screen on ⇒ plays; pause with screen off (ShadowPowerManager) ⇒
      paused; motion loop resumes on start, a user-paused one doesn't; wiring test — all four sites call it.
      **Not doing:** Q11 (next item), background audio/media session, the slideshow (skips videos).
      **Rollback:** revert the commit; ships in the next APK, client-only.
      **Done `b6f4b38`** — PauseWhenHiddenTest 7 tests, watched RED on a no-op stub (5 of 7: stop, screen-off pause,
      loop resume, rule table, wiring "expected 4 but was 0"); the 2 "must not act" cases (split screen, user pause)
      guard against an over-eager fix. JVM 753/0, lint 0 errors.
      **Deploy (session 36):** box `b535269` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets -Yes`
      (APK built locally and staged; web rebuilt, unchanged; server code unchanged, no migration). Before:
      `backup-db.sh` NAME=s36-q10 ROLLBACK_TAG=rollback-b535269. Blast radius: Android video playback when the app is
      hidden; no server data. **Undo:** `docker tag simple-photos-server:rollback-b535269 simple-photos-server:latest` ·
      `git reset --hard b535269` · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk downloads/` · `docker
      compose up -d --force-recreate`. Verify: HEAD, `/health`, restarts 0, served APK sha = local build, census.
      **DEPLOYED 2026-12-09 07:40Z** box `38ec3d6` (backup `s36-q10-20261209-073825`, image `rollback-b535269` =
      `868be0eef91c`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, `/api/no-such-endpoint`
      404 JSON, served APK sha `2750c8a2…` = local build = downloaded, census 0 ERROR / 0 WARN.
- [ ] **Q11 Android: unlocking the phone while in the Secure Gallery doesn't re-verify.** Expected: on screen
      off/lock, leave the secure section for the regular gallery; on return show the unlock option to re-open
      it. [O7 secure token renewal, web secure token, biometric item17]
      **Owner (session 36):** lock on ANY screen-off, immediately (not tied to the phone's own lock delay / Smart Lock).
      **Owner (session 37):** on return = the regular gallery with a short-lived "Secure Gallery locked · Unlock" bar.
      **Measured (session 37, code read):** nothing reacts to screen-off. `SecureGalleryScreen`'s O7 observer only stops
      token renewal at ON_STOP, so the gallery stays open and unlocked until the ~1 h token expiry. Leaving the route is
      the only lock (VM `onCleared`). The server has `unlock` + `renew`, no revoke; the token lives only in memory
      (`GalleryTokenHolder` + the VM), so forgetting it locks the phone. Two routes draw the screen: `secure_gallery`
      and V1's `secure_item/…` (new window). Hole found: an unlock still in flight when the screen goes off would
      land afterwards and re-open the gallery.
      **Plan (Android only):** `securegallery/LockOnScreenOff.kt`: pure rule `locksOn(event, screenInteractive)` =
      ON_PAUSE/ON_STOP with the screen off (app switch / split screen / rotation / biometric prompt = screen on ⇒ no
      lock, O7's 1 h rule stands), plus a context-registered `ACTION_SCREEN_OFF` receiver for the case where the app
      was already in the background when the screen went off. No PowerManager ⇒ treat as off (fail closed). VM
      `lockForScreenOff(): Boolean` = the lockExpired reset (token + holder, thumb/GIF caches, open album) with no error
      text, and an epoch bump so an in-flight unlock or renewal is dropped; returns whether anything was open or
      unlocking (repeats from receiver + pause + stop are no-ops). Screen: `onLocked` only on true ⇒ NavGraph
      `navigateHome()` + shows `SecureLockedBar` over the gallery (Unlock ⇒ Secure route, whose gate auto-prompts the
      fingerprint; ✕; hides by itself 8 s after the app is back on screen; cleared when the route leaves the gallery).
      Logged (tag `SecureScreenLock`).
      Tests (watch RED): rule table; Robolectric with a hand-driven LifecycleOwner + ShadowPowerManager + a real
      broadcast: screen-off broadcast ⇒ locks, ON_STOP screen on ⇒ not, ON_PAUSE/ON_STOP screen off ⇒ locks, disposed ⇒
      receiver gone; epoch helper; bar (compose): text + Unlock + ✕ + auto-hide only while resumed; wiring: both routes
      pass `onLocked`, the screen uses `LockOnScreenOff`, `unlock`/`renewToken` check the epoch.
      **Not doing:** a server revoke endpoint (forgetting the in-memory token is the lock), web (owner: Android),
      FLAG_SECURE / recents thumbnail, changing O7's app-switch rule.
      **Known limit:** Android 14+ queues broadcasts to a frozen cached app until it is brought back; the ON_PAUSE/
      ON_STOP check covers the in-front case synchronously, the queued broadcast covers the background case on return.
      **Rollback:** revert the commit; ships in the next APK, client-only, no data.
      **Done `e8d8285`** — LockOnScreenOffTest 6 (real broadcast + hand-driven lifecycle), SecureLockedBarTest 3,
      SecureScreenLockWiringTest 4; watched RED on no-op stubs (8 of 12: both screen-off paths, background broadcast,
      rule table, bar timeout, all wiring); the "must not act" cases (app switch, disposed receiver) guard against
      over-eager fixes. Bar timeout mutation-checked (countdown while stopped ⇒ RED "must not time out while nobody can
      see it"). Self-review found the outgoing route would draw the gate during the exit transition and auto-launch
      the fingerprint prompt over the gallery ⇒ `lockedForScreenOff` draws nothing (+1 wiring test). JVM 766/0, lint
      0 errors.
      **Deploy (session 37):** box `38ec3d6` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets -Yes`
      (APK built locally and staged; web rebuilt, unchanged; server code unchanged, no migration). Before:
      `backup-db.sh` NAME=s37-q11 ROLLBACK_TAG=rollback-38ec3d6. Blast radius: the Android Secure Gallery on screen-off;
      no server data. **Undo:** `docker tag simple-photos-server:rollback-38ec3d6 simple-photos-server:latest` ·
      `git reset --hard 38ec3d6` · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk downloads/` · `docker
      compose up -d --force-recreate`. Verify: HEAD, `/health`, restarts 0, served APK sha = local build, census.
      **DEPLOYED 2026-12-09 08:38Z** box `f62d710` (backup `s37-q11-20261209-083556`, image `rollback-38ec3d6` =
      `7f9fc0cbcde0`). Verified: HEAD clean, restarts 0, `healthy`, `/health` + `/api/health` 200, `/api/no-such-endpoint`
      404 JSON, served APK sha `e8ef5d53…` = local build = downloaded, census 0 ERROR / 0 WARN.

## 3. Owed checks (shipped + deployed; only the look is left)
**Q items (APK `e8ef5d53…` from the Q11 deploy, box `f62d710` — supersedes the Q1–Q10 / O3 APKs):**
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
