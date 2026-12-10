# TODO — Completed (archive)

> Finished sessions moved out of `TODO.md` on 2026-12-03, verbatim. Open work lives in
> `TODO.md`. Older history: `git show f6c9ded^:todo.md` / `git show f6c9ded^:todo-completed.md`.

## 1. Session 2026-11-23 — Android duplicates + secure alignment (Tier 2)

### Baseline (measured at start, `f6c9ded`)
- All suites green: server 555, web 319 + clean `tsc`, Android unit tests pass.
  IDE Problems panel: 0 errors / 0 warnings. "Lots of errors" = behaviour, not build.
- CT132 runs `228b98b` (v1.7.0, image 2026-08-05). Only dep/version/gradle/agent-config
  commits since, so the box is effectively current.

### Findings — measured against the live server + the phone's own client logs
- **D1 Concurrent backup workers.** Periodic, reactive and "immediate" are three
  *differently named* unique works, so they overlap. 2026-11-17: workers found 9,470 /
  4,787 / 4,303 pending in overlapping windows; 5,327 registrations were a stale
  snapshot re-registering a row another worker had just synced (`donorId == localId`).
- **D2 Twin Room rows.** 7,540 local rows were registered as "copies" onto **4,283**
  server photos that another Room row already represented. Room holds 18,826 rows vs
  ~14.5k eligible server photos — the excess *is* the duplicate tiles. Cause:
  `register-encrypted` dedups by hash and returns the EXISTING photo id, the phone
  marks its row with it, and `deduplicateLocalEntities` only considers rows with
  **no** `serverPhotoId`, so the twins are never collapsed.
- **D3 Re-upload of what the server already has.** 4,565 of 5,078 uploaded filenames
  already existed server-side before 11-17. Bytes travel, then the server discards them.
- **D4 Stale whole-row writes revert synced rows** (found while implementing P3). The
  hash-dedup branch ran `update(photo.copy(photoHash = …))` from the pass-start
  snapshot right after `markSynced`, so the row went back to PENDING with no server
  ids. Logs: row `6bd7bd62` uploaded 10:50, re-registered 11:19, picked up *again* by a
  new pass at 14:38; 3,837 rows went register → full re-upload. The EXIF dimension fix
  did the same and wiped the just-saved thumbnail path; a failed copy registration was
  marked SYNCED with no server id (a permanent separate tile).
- **S1 Secure leak on Android main grid.** 158 of those registrations landed on photos
  hidden by secure albums. `excludeSecure` matches only `serverBlobId`; the server hides
  by `photos.id NOT IN (original_blob_id)` and `/galleries/secure/blob-ids` already
  carries those photo ids (158/158 verified). A row whose blob id is the phone's own
  upload is shown.
- **S2 Web secure removal strands burst frames.** The grid collapses a burst to one
  tile; the trash button removes only that item id. Android expands (`expandForRemoval`).
- **S3 Web has no multi-select removal**, and "Select" only appears when another secure
  album exists. Android: long-press select + remove, always.
- **S4 Android deletes a secure album on a second tap** of the trash icon — no dialog,
  no statement of outcome. Web: danger `ConfirmDialog` explaining it.
- **S5 Pull picker ("Move here") splits bursts on Android** — panel collapses bursts and
  moves only the cover id. Web shows every frame uncollapsed (inconsistent display).
- **S6 Web secure viewer has no "Remove from secure album"** (Android's does).

### Plan — one commit each, in this order
- [x] **P1 server** `register-encrypted` duplicate responses also return the existing
      photo's `encrypted_blob_id` / `encrypted_thumb_blob_id`. Additive; old clients
      ignore. `9c3a7a0` — test_95 RED on both duplicate arms, GREEN 3/3.
- [x] **P2 android (D1)** single-flight `BackupWorker`: process-wide gate, a skipped run
      still re-arms the reactive trigger; each row re-read before upload. `88fa1f1` —
      6 tests, RED = exactly the wiring guard.
- [x] **P2b android (D4)** column writes (`setPhotoHashIfMissing`, `updateDimensions`)
      instead of whole stale rows; a failed copy registration is FAILED (retried), not
      SYNCED. Source guard: RED 3/3 on the old worker.
- [x] **P3 android (D2)** one Room row per `serverPhotoId`: pure `planTwinCollapse`
      (keep the oldest device row, adopt the server-only twin's canonical blob ids and
      state, delete the rest + thumbs only they used; refuses rows of different photos).
      Runs after every duplicate register, after a backup batch, and once per process
      *before* the sync's SKIPPED shortcut; a heal forces that pass FULL so crop/favourite
      reconcile. `3b0c6be` — 16 tests, RED = exactly the 3 wiring guards.
- [x] **P4 android (S1)** `excludeSecure` also matches `serverPhotoId`. `0d45cb2`.
- [x] **P5 web (S2/S3)** burst-aware removal (`expandBurstStacks`) sharing one expansion
      with the prompt; selection bar Remove; list-form `secureRemovalPrompt` ported from
      Android + `secureRemovalToast` from the same counts; Select no longer needs a second
      album. `aac357e` — RED = exactly 4 wiring guards while 25 helper tests stay green.
- [x] **P6 android (S4)** secure-album delete asks first; `secureAlbumDeletePrompt` on both
      clients, strings asserted verbatim on both sides. `5e754c8`.
- [x] **P7 both (S5)** pull picker draws one tile per stack and moves whole stacks
      (web `resolveSecureMoves` over `expandBurstStacks`, Android `planPull`); both fixed a
      `picked - moved` failure count that went negative. `ea84a75`.
- [x] **P7b web (found in the browser)** the pull picker could not select ANYTHING: tile and
      wrapper both toggled, the click bubbled, select-then-deselect → "Move here (0)"
      forever. Browser: "(0)" before, "(1)" after. `b97b0aa`.
- [x] **P8 verify** — see "Verification" below. **Deploy to CT132 still needs approval.**

### Verification (2026-11-24)
- Unit: server 555/555, web 339/339 + clean `tsc`, Android 318/318 (`testDebugUnitTest`).
- E2E: `test_95` 3/3 (RED on the old server for both duplicate arms). `test_03`, `test_33`,
  `test_73`, `test_94`, `test_95`: all green. **`test_06` 46/46** — its "known red
  baseline" of 8 (since 2026-07-15) was stale tests omitting `x-gallery-token`; fixed in
  `e44ad10` with a guard that the gate still refuses token-less downloads.
- `assembleDebug` builds (`app-debug.apk`, 34 MB) — the APK to ship for F7.
- **Browser, real UI, disposable local server (never CT132): 12/12.** Album delete dialog
  + Cancel keeps it; burst trash removes all 3 frames ("Remove 3 photos…"); multi-select
  Remove (2) removes both; pull picker shows 2 tiles for 1 single + 1 burst and moving the
  burst tile moved 3 frames, the single stayed. Script + screenshots were session-scratch.
- **Not verified on a device** (none attached): P2/P2b/P3/P4/P6/P7-Android are JVM-tested
  only. The heal on the owner's phone should drop Room from ~18.8k rows to the server's
  ~14.5k on the first sync after the new APK — check "Local DB photo status" in
  `/api/admin/client-logs` after install.

### NOT doing this session (and why)
- **No cleanup of orphaned blobs on CT132.** The 11-17 run left orphan media/thumbnail
  blobs; `orphan_sweep.rs` only reclaims rendition blobs. Deleting needs a guarded
  dry-run-first tool and the owner's OK. → follow-up F1.
- **No pre-upload "does the server have this hash" check (D3).** New API surface; the
  correctness bugs (D1/D2/S1) come first. → follow-up F2.
- **No merging of server-side near-duplicates** (same filename, `taken_at` differing only
  in sub-second precision, different bytes — phone original vs Takeout copy; ~12 live).
  Different bytes means a product decision, not a dedup bug. → follow-up F3.
- **S6 web viewer removal** — needs the three-way prompt inside the viewer route. → F4.
- **No live deploy without explicit approval.**

### Rollback
Every phase is a single commit on `dev`: `git revert <sha>`. No migrations, no schema
change, nothing destructive run against shared state. P3 deletes only *Room mirror rows*
that duplicate another row's `serverPhotoId` (rebuildable by a full sync / rescan; the
device's media files are never touched).

---

## 2. Session 2026-11-25 — follow-ups F1/F2/F4/F6 (Tier 2)

### Measured at start (read-only against CT132 + the phone's client logs)
- CT132 runs `5286392` (image built 06:52Z today), `setup_complete:true`: **not wiped**, so
  the 11-17 orphans are still there.
- The S21+ got the new APK as a **fresh install** (~07:00Z): Room is rebuilding from empty
  (3,000 → 7,904 rows in 3 min, pending climbing to 3,118). The heal works: every
  hash-dedup registration logs `twinRowsCollapsed: 1`, plus "Collapsed 6 twin row(s)".
- **D3 is live, measured:** in the first ~4 min the phone did 278 full uploads (536.7 MB).
  The server reported **298/298 media uploads** as `Duplicate blob upload detected
  (content_hash match)` and kept none of them. Every one also uploaded a **thumbnail that
  WAS stored** (no hash match on encrypted thumbs), then `register-encrypted` answered
  "photo already exists for this blob". So **each re-upload leaves one orphan thumbnail
  blob**. Device holds ~5.3k media, so expect ~5k orphan thumbs from this install.

### Plan — one commit each, in this order
- [x] **F2a server** `POST /api/photos/lookup-hashes` — batch (≤500) of content hashes →
      `{matches: {hash: {photo_id, encrypted_blob_id, encrypted_thumb_blob_id}}}` for this
      user only. Unit 7 (RED by mutating the user/blob predicates: exactly the 2 scoping
      tests) + `test_96` 4/4 E2E. Server 562/562, clippy + fmt clean.
- [x] **F2b android** after hashing and the local-donor check, ask the server; a hit is
      adopted (`markSynced` with its ids + `collapseTwinsOf`) with **no bytes and no
      thumbnail**. Any failure → today's upload. A 404/405 (every server before `87927fd`,
      i.e. CT132 today) turns the lookup off for the rest of the pass: one wasted call per
      pass, not per photo. Pass summary logs `adoptedFromServer` + `hashLookupDisabled`.
      `ServerHashLookupTest` 8 + `BackupHashLookupWiringTest` 3 (RED 3/3 on the old worker).
      Android 329/329, `assembleDebug` builds. **Not device-verified** (no deploy).
- [x] **F6 server** — **re-diagnosed while testing F2a:** `idx_photos_user_hash` is a partial
      UNIQUE index, so two concurrent registrations can NOT both insert (Save Copy rows have
      a NULL hash and are exempt). The loser got a raw constraint error → **500** → phone
      marked FAILED → retry healed. Fix: `ON CONFLICT (user_id, photo_hash) WHERE photo_hash
      IS NOT NULL DO NOTHING` + re-read the winner → `200 duplicate`. Not `INSERT OR IGNORE`
      (would swallow PK/NOT NULL bugs as "duplicates"). `test_97` RED on the old server
      (4/12 concurrent → 500), GREEN ×4 runs; 5 unit tests, each mutation (no clause /
      `OR IGNORE`) turns exactly its one test red. Server 567/567, clippy + fmt clean;
      E2E 95/96/97/03/33 green.
- [x] **F1 server** guarded sweeper for orphan **thumbnails** (re-scoped, see "F1 design"
      below). 21 unit tests; 10 guard mutations each turn their own test red (scan + txn path
      guard, NULL filter, empty-reference refusal, confirm_count, backup mode, grace, txn id
      re-check, restore live-row check, path normalization). Server 588/588, clippy
      `-D warnings` + fmt clean; E2E 98/03/04/33/95/96/97 = 57/57 against a binary verified
      to contain the new routes. **Not run on CT132 — needs deploy + approval, dry-run first.**
- [x] **F4 web** "Remove from secure album" in the secure viewer, reusing the three-way
      prompt + `expandBurstStacks` from P5. See "F4 design" below. Shared pipeline
      `gallery/secureRemoval.ts` (23 tests; RED = exactly the 4 viewer wiring guards on the
      pre-F4 viewer, exactly the 3 burst tests with expansion mutated out). **Browser, real UI,
      disposable local server: 22/22** — single/burst/shared dialogs, Cancel + Escape + arrows
      keep the viewer, confirm closes to the grid with the right toast, Back/reload don't
      reopen or replay, server counts match, grid trash still works, main viewer has no item.
- [x] **F4a web (found in the browser)** Escape on ANY Modal also reached the viewer's
      `window` Escape and left the viewer. A guard in the viewer can't see it: React flushes the
      close between the `document` and `window` listeners. Fix: Modal `stopPropagation`s the
      Escape it acts on. RED in the browser on the old Modal; 3 unit tests. Also fixes the same
      shape on `LeavePrompt` / `DownloadChoiceModal` over the viewer (not browser-verified).
      Web 368/368 + clean `tsc`.
- [x] **F8 DONE** — see "F8 design". Full E2E (minus 09/10) diffed against the SAME command on
      pre-F8 `02521bd`: **0 new failures**; F8 fixes test_77 ×4 + test_17 trash-restore 500.
      Remaining 54 failed / 59 errors are identical on both binaries (pre-existing; 44 errors =
      tests opening the SQLCipher DB with plain `sqlite3`).
- [x] **F8 server (found 2026-11-25, PRE-EXISTING)** `DELETE /api/photos/:id` returns 500
      `database is locked` (SQLITE_BUSY 5 / BUSY_SNAPSHOT 517) when it races the `[SERVER_MIG]`
      background encrypt of the same photo. `soft_delete_photo` (`trash/operations.rs`) opens a
      DEFERRED txn, reads, then writes — a write committed in between makes the read→write
      upgrade fail instantly; `busy_timeout` does not retry 517. test_77 fails 1–4 of 4 params
      per run, **identically on `a5b9cbc` without F1**. Likely fix: `BEGIN IMMEDIATE` for
      read-then-write txns. Audit how many other handlers share the shape before fixing one.

### F8 design (decided 2026-11-25)
- **Audit:** 24 `pool.begin()` sites in 16 files. All are on the WRITE pool (no txn function
  is ever handed `read_pool`), none nested (no savepoints), and every one does its file I/O
  *before* `begin` (blob writes, encrypt) — orphan_thumbs' rename-in-txn is deliberate.
- **Choice: blanket.** `db::begin_write(&pool)` = `pool.begin_with("BEGIN IMMEDIATE")`; all 24
  sites call it. SQLite has one writer regardless, so DEFERRED buys nothing on the write pool
  and makes every read→write txn a latent 517 (`busy_timeout` retries a busy BEGIN IMMEDIATE,
  never a stale-snapshot upgrade). Rejected: fixing only `soft_delete_photo` — leaves 23
  latent copies and the next new txn defaults to DEFERRED again.
- **Guard:** a source-scan unit test fails on any bare `.begin()` under `src/` (same idea as
  F1's schema-enumeration test), so a new txn can't silently reintroduce DEFERRED.
- **Tests:** file-backed WAL DB, two connections, deterministic interleave: DEFERRED read →
  other conn commits a write → upgrade fails with extended code 517 (documents the trap);
  same interleave via `begin_write` → both commit. Reverting `begin_write` to `begin()` turns
  it red. E2E: test_77 ×4 runs green (was 1–4/4 params red per run).
- **Not doing:** touching autocommit single statements (no upgrade window); changing
  `busy_timeout`; moving work out of txns.
- Rollback: `git revert` — no schema or API change.
- Then (owner, 2026-11-25): **push dev + deploy CT132**, verify the deployed commit, run F1
  `orphan-thumbnails` with `apply:false` only.

- [x] **F9 server (found 2026-11-25 by F8's full E2E, PRE-EXISTING)** Backup sync never
      reaches `success` once an **encrypted Save Copy** exists. Such a copy is stored with
      `photos.file_path = ''` (bytes live only in its encrypted blob, `save_copy.rs`), but the
      photo phase of `sync_engine` reads `file_path` from disk → `read error … os error 3`
      every cycle → status `partial` forever. `wait_for_sync` (tests/helpers.py) only accepts
      `success|error|completed`, so a `partial` run hangs 120 s per test instead of failing fast.
      Repro: `pytest test_01..test_09 -x` → `test_sync_creates_user_on_backup` times out;
      test_09 alone is 42/42. **Identical on `02521bd` (pre-F8)** — 174 passed / 1 failed both.
      Full-suite cost today: 47 failed + 3 errors in test_09/test_10, 1h37m.

- [x] **F9 DONE** — see "F9 design". `test_100` RED 4/4 on the old binary ("os error 3"), GREEN
      4/4. Server 605/605, clippy `-D warnings` + fmt clean. E2E test_01–10 + test_100 on one
      session: **241 passed / 1 failed / 6 errors in 9m55s** (was 47 failed + 3 errors in
      test_09/10 alone, 1h37m). test_09 fully green. The 7 remaining reds → F12.
- [x] **F12 tests (found by F9's run, PRE-EXISTING, masked by the cascade)** test_10
      `TestRecoverySecureGallery` (6 setup errors) + `TestRecoveryPresyncedGallery::
      test_presynced_gallery_decryptable_after_recovery`: `download_blob` of a secure-gallery
      blob → **401 on the primary, before any sync/recovery** (`test_10:559`, `:1065`). Same
      shape as test_06 before `e44ad10`: no `x-gallery-token` since the B6 gate (`8a1d736`). Fix
      the tests to present the token + assert the gate still refuses without it — then see what
      the recovery assertions behind them say (they may be F10).
- [x] **F10 server (found 2026-11-25 reading for F9, PRE-EXISTING since `b5d722d` 2026-04-05) —
      UNVERIFIED until RED.** `recovery_engine.rs` ~L254: the recovery `INSERT … SELECT` string
      is spliced into itself (`…AND id != ?1sh, crop_metadata) SELECT …`) → SQLite parse error at
      runtime → every recovered photo is logged + skipped. Suspicions to prove/disprove:
      (a) recovery registers 0 photos (does test_10 show it, once F9 stops the cascade?);
      (b) the error and `rows_affected()==0` branches `remove_file(full_path)` on the path they
      just wrote — if a local row already owns that path (the autoscan case the comment
      describes), that deletes a live row's file; (c) recovery `download`s every missing row,
      so `file_path=''` rows (Android) can't be recovered by pull at all.
- **F10 re-diagnosed (2026-11-25, next session):** `run_recovery` + `recover_users` have **no
  callers** (`#[allow(dead_code)]`). The live recovery is push-based: `recover_from_backup` →
  the backup runs `run_sync(is_recovery=true)` against the new primary. So (a)/(b) can't
  happen; the spliced SQL never ran. **Choice:** delete the dead pair (~310 lines), keep
  `update_recovery_log`; module doc says what was there + `git show 4a8d15b:…` to recover it.
  Rejected: fixing the SQL — repairs code nothing runs, and its write-before-check +
  `remove_file` shape would come back with it. Suspicion (c) recast for the LIVE path: does a
  `file_path=''` row come back through recovery (backup → receive-photo-rows on the new
  primary)? Untested → `test_100::TestEncryptedOnlyRowsSurviveRecovery` (row + blob ids +
  byte-identical media/thumb on a fresh recovered primary).
- **F12 fix:** the 4 secure `download_blob` calls in test_10 pass the token; the 3 on the
  RECOVERED server also assert a token-less download is 401 (a recovery that lost gallery
  membership would silently un-gate the blob).
- **F12/F10 verified (2026-11-25):** test_10 **30/30** (was 7 red) + test_100 **5/5** on one
  binary, 35/35. RED: the recovery test fails alone ("did not come back") with recovery's row
  push mutated out; the 4 primary→backup tests stay green. Server 605/605, clippy + fmt clean.
  ⚠ First mutation ("drop rows when `backup_mode`='backup'") stayed GREEN — the E2E backup
  server never sets backup mode (API key only). A mutation that doesn't bite is a broken probe
  until shown otherwise.
- [x] **F11 — restore returns bytes, not the photo.** Design + verification below.

### F11 measured (2026-11-25, RED on `8b7701f`, `tests/test_101_trash_restore_registered.py`)
- **Filed mechanism was the minor half.** Both clients trash via `POST /blobs/:id/trash`
  (`soft_delete_blob`), which DELETEs the `photos` row; restore re-inserts only `blobs` rows.
  RED: a restored registered photo is **absent from `/photos/encrypted-sync`** — every client
  that syncs has lost it; web only looks right on the trashing device (Dexie trash copy).
- Filed path `DELETE /photos/:id` (`soft_delete_photo`, **no client caller**): row comes back
  with `encrypted_blob_id = NULL` (RED, exactly as filed).
- `foreign_keys` is ON ⇒ deleting the row CASCADEs `edit_copies`, `photo_source_albums`,
  face/object/pet detections, `video_renditions`. RED: edit copy gone after restore.
  `photo_tags` has no FK ⇒ survives (GREEN, kept as a guard).
- Rendition-row deletes queue their blobs to `orphaned_rendition_blobs` (sweeper deletes them)
  ⇒ renditions can't be snapshotted. `ai_processed_photos` has no FK ⇒ survives trash, so a
  restored row would read as "AI done" with its detections gone.
- `photo_change_log` is trigger-fed on INSERT ⇒ a restored row reaches delta sync for free.
- `(user_id, photo_hash)` and non-empty `file_path` are UNIQUE ⇒ a restore can collide.

### F11 design (decided 2026-11-25)
- **Choice: snapshot-and-restore.** New table `trash_photo_snapshots(trash_id → trash_items ON
  DELETE CASCADE, photo_id, photo_row JSON, children JSON, PK(trash_id, photo_id))`, migration
  `041`. Both trash paths capture every `photos` row they delete (blob path: all rows with that
  `encrypted_blob_id` — not unique) plus its user-authored children, in the SAME transaction,
  before the DELETE. Restore re-inserts them in the same transaction as the blobs.
- **Rejected: flag-in-place (`photos.trashed_at`).** Children survive for free, but 215
  `FROM/JOIN photos` sites in 54 files would each have to exclude trashed rows; one miss leaks
  a trashed photo into gallery/search/backup/pipelines. Rejected: hand-listing columns into
  `trash_items` — already drifted once (that IS the filed bug).
- **Generic, drift-proof encoding.** Rows are read with `SELECT *` and encoded by storage
  class (NULL/INTEGER/REAL/TEXT, BLOB as `{"$b64":…}`). Restore inserts only keys that are
  columns of the table NOW (`pragma_table_info`) — a later-added column takes its default,
  a dropped one is skipped. Identifiers come from the schema, are asserted `[a-z0-9_]`, quoted.
- **Children are classified, and a test enforces it.** `SNAPSHOT = edit_copies,
  photo_source_albums` (user-authored). `REGENERATED = face/object/pet_detections,
  video_renditions` (derived; restore deletes the `ai_processed_photos` row so AI re-runs; the
  rung backfill already re-queues videos with no renditions). Unit test: the set of tables with
  an FK to `photos` == SNAPSHOT ∪ REGENERATED — a new child table fails CI until classified.
- **Collision fails closed.** A UNIQUE violation on restore (same hash re-uploaded since) →
  409 Conflict, logged; the transaction rolls back, trash row + snapshot untouched.
- Restore now emits a `"photo"` sync event and invalidates the summary cache (it did neither).
- Legacy trash rows (no snapshot) restore exactly as before.
- **Widened mid-implementation (RED first):** the `blobs` rows had the same disease. Restore
  hand-built them with `size_bytes` = the client's trash-request size (phone sends the ORIGINAL
  file size), `0` for the thumbnail, and no `blob_format`; `size_bytes` IS the download's
  Content-Length. RED: restored v2 blob served 4096 of 8192 bytes; thumbnail served empty.
  → `trash_blob_snapshots` (same migration 041), captured owner-scoped (a client-named
  thumbnail id of ANOTHER user's blob must not be captured — restore would 409 forever).
  Registered with the orphan sweeper's `REFERENCE_COLUMNS`.
- test_77 asserted the legacy `created_at := taken_at` workaround; now asserts restored dates
  equal the pre-trash dates exactly (stricter; HEAD fails 3 of 4 — the 4th is correct on both).

### F11 verified (2026-11-25)
- Unit: 615/615 (10 in `trash::snapshot`), clippy + fmt clean. Mutations bite: drop a child
  classification → drift test red; skip `ai_processed_photos` clear → round-trip red; ignore the
  UNIQUE mapping → collision test red; drop the owner filter → foreign-blob test red.
- E2E on a verified binary (`grep -c trash_blob_snapshots` = 8): test_101 4/4 (RED on HEAD: 3/4,
  then 1/4 after the photos half), test_77 4/4, test_04/03/95–100/10 green (94/94).
- test_21 ×3 + test_41 ×1 fail identically on HEAD `8b7701f` — pre-existing, not F11.

### F11 NOT doing (and why)
- `DELETE /photos/:id` (no client caller) leaves the thumbnail's `blobs` row live, referenced
  only inside snapshot JSON the orphan sweeper can't read — same exposure as before F11, and
  the sweeper is admin-run, dry-run by default, and its quarantine is reversible.
- Reconstructing rows for legacy (pre-041) trash items: a blob with no snapshot may never have
  had a row (pure-E2E web upload) — inventing one could duplicate it. ≤30 days of exposure.
- Snapshots don't travel to the backup (F9 trash rows are row-only); restore ON a backup keeps
  today's behavior.
- `soft_delete_photo` on a registered row leaves its blobs in `blobs`, so permanent delete can't
  find them (leak). No client calls it; separate item if it ever gets one.
- Re-linking detections to clusters (cluster may be gone by restore) — re-detection instead.

### F11 rollback
- Code: `git revert <F11 commit>`. Binary rollback is safe after the migration ran
  (`set_ignore_missing(true)` in `db.rs`). Schema undo: `DROP TABLE IF EXISTS
  trash_photo_snapshots;` — loses only snapshots of currently-trashed items (= today's
  behavior). Not deployed; nothing on CT132 to undo.

### F9 design (decided 2026-11-25, late — re-scoped from "Save Copy" after reading the code)
- **Wider than filed.** `file_path = ''` is not a Save Copy quirk: `register-encrypted` (EVERY
  Android upload) and encrypted Save Copy both write it, and `soft_delete_photo` copies it into
  `trash_items`. So phase 1 (`sync_photos`) AND phase 5 (`sync_trash`) `send_file` the storage
  ROOT for every such row → failure → `partial` forever, and **no Android photo row has ever
  reached a backup** (only its blobs, via phase 3). No E2E covered it: test_09 uploads plaintext
  files and bare blobs, never `register-encrypted`.
- **Choice:** partition by `file_path`. Non-empty → unchanged `send_file`. Empty → new row-only
  endpoints on the backup, JSON batches ≤ 200: `POST /api/backup/receive-photo-rows` and
  `…/receive-trash-rows`. No body bytes, no file I/O, no thumbnail generation.
- **Rejected: letting `/backup/receive` accept an empty path.** It is file-centric, and its
  trash branch runs `DELETE FROM photos WHERE id = ? OR encrypted_blob_id = ? OR file_path = ?`
  — with `''` that matches every encrypted-only row on the backup. A new endpoint keyed ONLY
  on `id` cannot hit that.
- **Row endpoint rules:** upsert `ON CONFLICT(id)` with the same COALESCE semantics as
  `/backup/receive`; `file_path` is forced `''` server-side (never taken from the payload);
  owner mapping shared with `/backup/receive` (extract one helper); tags replicated; stale
  `trash_items` row with the same id removed (same as receive). Per-row result: one bad row
  fails alone, returned as `{id, error}` and counted as a failure by the primary. A hash
  conflict with a DIFFERENT id on the backup fails that row loudly — no delete-to-make-room.
  Trash rows: removing the backup's live `photos` row uses `id = ?` (+ `encrypted_blob_id = ?`)
  and refuses an empty id.
- Extended columns (subtype, burst, motion, EXIF, geo) are NOT in the payload: phase 4's
  `photo_states` already upserts them onto existing rows, and the row now exists.
- A backup older than F9 answers 404 → each row counts as a failure with "backup server lacks
  receive-photo-rows (upgrade it)" — stays `partial`, but says why.
- **Test harness:** `wait_for_sync` treats `partial` as terminal (no more 120 s hang), and
  `trigger_and_wait` raises on `partial` with the log's error — same strictness, fails fast.
- Tests: E2E `test_99` — registered photo reaches the backup with its blob ids and sync is
  `success`; trashed registered photo reaches backup trash and leaves the backup gallery;
  an empty-path row never deletes another backup row. Unit: partition, payload never carries
  a path, row upsert ignores a payload `file_path`, empty-id trash row refused.
- **Not doing:** the latent `''` match in `trash/operations.rs:617` permanent-delete refcount
  (benign: over-counts, so the file is kept) — noted, separate. Sending blobs differently.
- Rollback: `git revert` — additive endpoints, no schema change.

### Owner answers (2026-11-25, session start)
- **No deploy this session** — code + tests only. CT132 and the phone stay as they are.
- F1 quarantine: **kept until a manual purge** (separate call, dry-run default). Never auto-unlinked.
- F1 dry-run against CT132 is OK. With no deploy that means the same read-only query run
  on a *copy* of the live DB, not the endpoint.

### F2 design decisions
- Lookup keys on `photos.photo_hash` (what `register-encrypted` dedups on), not
  `blobs.content_hash`. Android sends the same 12-hex value as both.
- Only hits with a non-NULL `encrypted_blob_id` are returned: a client can only adopt a
  photo it can download. A parked/unencrypted photo is a miss → today's upload path.
- Android looks up **per photo**, right after it hashes (the hash needs the file read
  anyway, so there is nothing to batch ahead without a second full read). The endpoint
  still takes ≤500 for later callers.
- A hit is adopted directly (`markSynced` with the server's ids + `collapseTwinsOf`), with
  no `register-encrypted` call: that call would only answer the same ids from its first arm.

### F1 measured (read-only, DB copy on CT132, 2026-11-25, box `5286392`)
| type | rows | no DB reference |
|---|---|---|
| thumbnail | 34,959 | **18,067 (754 MB)** — clusters 08-05/06, 09-17, 09-27, 11-17, 11-25 |
| video_thumbnail | 691 | 30 |
| photo / gif | 16,326 / 3,636 | **53 / 4** (Aug 5–9) |
| video / motion_video | 1,031 / 276 | 0 / 0 |
| album_manifest | 19 | 19 (by design: manifests are referenced by nothing server-side) |
No `storage_path` is shared by two rows. Live schema columns holding blob ids: photos ×3 +
`photos.id`, `encrypted_gallery_items` ×4, `video_renditions.blob_id`, `trash_items` ×3 +
`photo_id`, `photo_metadata.blob_id`, `shared_album_photos.photo_ref`, `orphaned_rendition_blobs`.

### F1 design (decided 2026-11-25 — supersedes the original "photo/thumbnail/gif/video")
- **Thumbnails only** (`thumbnail`, `video_thumbnail`). Media is never a candidate: web's full
  sync renders an unregistered media blob as a photo (`syncDirectBlobs`), so "no `photos`
  row" ≠ orphan; and the D3 re-uploads left **0** media orphans (dedup kept none).
- **The 57 direct blobs' thumbnails are invisible to the server** (their id lives only in the
  encrypted payload). Protected by proximity: a thumbnail uploaded within **±1h** of an
  unreferenced media blob of the same user is kept and counted (`kept_near_direct_media`).
- **Reference set = every column above**, and a unit test enumerates every `*blob*`/`*ref*`
  column of the migrated schema and fails if the sweeper does not know it.
- **Path guard** (added at review): ids are not the only link — encrypted trash restore
  re-creates a thumbnail blob at `trash_items.thumb_path`. A thumbnail whose `storage_path` is
  named by any `*path*` column, or by a second `blobs` row, is kept (`kept_shared_path`); a
  schema test enumerates `*path*` columns the same way. Checked again inside the move txn.
- `unquarantine_row` must not drop the quarantine record when a live row blocks the re-insert.
- Grace **24h** (`julianday(upload_time)` NULL ⇒ kept). Android uploads+registers in one call
  and re-uploads on retry, so nothing legitimately references a thumb uploaded a day ago.
- **Refuses**: backup-mode servers (blobs arrive before their photo rows); a library with
  candidates but zero referenced blobs (an empty reference set ⇒ "everything is an orphan");
  `apply` whose `confirm_count` ≠ the current candidate count; a path that escapes the root.
- **Quarantine, never unlink**: migration `040` `quarantined_blobs` (the full `blobs` row +
  `quarantine_path` + `run_id`). Per blob: one txn re-checks the reference predicate, copies the
  row, deletes it from `blobs`; then the file is renamed to
  `<root>/.quarantine/<run_id>/<storage_path>`. Rename fails ⇒ the txn is reversed.
- Admin endpoints, all `apply:false` by default: `POST /api/admin/maintenance/orphan-thumbnails`
  (`{apply, confirm_count, limit≤5000}`), `…/restore` (`{run_id, apply}`), `…/purge`
  (`{run_id, apply, confirm_count}`; the only unlink; `run_id` required).
- Tests: referenced (each column) survives; young survives; near-direct-media survives; empty
  reference set refuses; dry-run moves nothing; wrong `confirm_count` refuses; quarantine →
  restore round-trips byte-identical; purge without `run_id` refuses; backup mode refuses.
- **Not doing:** sweeping media or manifests; registering the 57 direct blobs; a scheduler
  (manual only); running it on CT132 (needs deploy + approval).
- Rollback: `git revert`; migration 040 is additive (reverse = `DROP TABLE quarantined_blobs`).

### F4 design (decided 2026-11-25)
- **Parity target = Android `SecurePhotoViewer`**: overflow item "Remove from secure album";
  acts on the open item's whole burst stack; the three-way dialog renders OVER the viewer
  (Cancel keeps it open); Confirm removes, closes the viewer, toast shows on the grid.
- **One planner, two callers.** Extract `requestRemoval`/`confirmRemoval` from
  `SecureGallery.tsx` into pure `gallery/secureRemoval.ts`: `planSecureRemoval(pool, tiles,
  openAlbum)` → `{targets, otherAlbums, verdict}` and `executeSecureRemoval(plan, deps)` →
  `{removedCounts, failed}` + `secureRemovalOutcome` → `{success, error}`. SecureGallery and
  Viewer both call them. Rejected: a viewer-local copy — a separately derived second copy is
  how Z1d's false toast happened.
- Owning-album name: open album's name, else the item's own `galleries` membership (both
  feeds publish it), else `gallery_name`. No new nav state for the name.
- Viewer hides the item when there is no `secureAlbumId`, no matching secure item, or on a
  backup server. Back stack: removal navigates with `replace` so Back cannot reopen it.
- Toast crosses the route as `location.state.secureFlash`, read once on mount.
- Tests: planner/executor unit tests (stack expansion from a non-cover frame, smart-view
  owning id, name source, unknown ⇒ blocked, per-item failure isolation, cache-drop failure
  is not a removal failure); wiring guards on Viewer/ViewerTopBar/SecureGallery source.
- Not doing: advance-to-next-photo after removal (Android closes; parity wins).
- Rollback: `git revert` — web only, no server or schema change.

### NOT doing (and why)
- **F3 won't-fix** (owner, 2026-11-25): phone-vs-Takeout pairs have different bytes; both stay.
- **F5** waits for evidence: no member loss seen yet. Re-check after the reinstall settles.
- Not pausing the phone's backup: it's LAN traffic, it finishes on its own, and it is
  the F7 verification. Its orphans fall to F1.

### Rollback
F2a/F2b/F4 additive (`git revert`). F6 changes write semantics only. F1 never unlinks:
quarantine dir + restore = move back; the endpoint is inert unless called with `apply=true`.

## 3. Follow-ups (carried)
- [x] **F1** → §2 (done).
- [x] **F2** → §2 (done).
- [x] **F3** won't-fix (owner decision 2026-11-25).
- [x] **F4** "Remove from secure album" in the web viewer (§2, done).
- [ ] **F5** Album manifests that reference a device row's *own* (orphan) blob id lose that
      member when P3 moves the row onto the canonical blob. Rare (only where blob dedup
      missed — e.g. videos whose server blob has no `content_hash`); remap ids in local
      manifests if it shows up.
- [x] **F6** → §2 (the loser 500'd; it never double-inserted — the UNIQUE index exists).
- [ ] **F7** APK installed 2026-11-25 (fresh install). Heal confirmed in logs. Still owed
      once the initial scan drains: Room rows ≈ server count; no secured photo in the main
      grid; delete-album dialog; "Move here" pulls a whole burst.

- [ ] **Android lint is red on dev** (→ §4g D1) (found N1c, pre-existing): `NavGraph.kt`
      `navController.currentBackStack` is `RestrictedApi` (#37 back-history cap). 1 error,
      127 warnings. Replace with `currentBackStackEntryFlow` + own stack tracking, or the
      public `visibleEntries`; then gate lint.

## 4. New issues reported 2026-11-25 (owner) — investigate after F12/F10/F11

Owner answers (2026-11-25): CT132 logs + a DB **copy** may be read **read-only** for these
(no restart, no writes, no deploy). Order: oldest item first, so these queue behind §2.

- [x] **N1 Android must log out + back in after every server restart.** Android only (web is
      fine). JWT secret comes from `config.toml` (stable), so the access token itself should
      survive a restart — suspects to check, in order: refresh-token storage/rotation on the
      server (in-memory? rotated on restart?), Android's refresh path treating a connection
      error during the restart window as "logged out" (cf. memory "Android refresh rot":
      `RefreshResponse` lacks `refresh_token` ⇒ wipes sessions), and the beacon/discovery
      re-resolving the server URL. Evidence first: `/api/admin/client-logs` around a known
      restart time.
- [ ] **N2 Server stops answering until restarted; the VM is fine.** Shape (owner): the page
      **won't load at all** (connection refused/timeout — looks dead, not a hung API). So: does
      the process exit (container restart policy? OOM kill?), or does it stay up with a
      wedged listener (runtime threads all blocked on sync I/O / ffmpeg / a DB lock)? Evidence
      first: container state + exit code + restart count, `docker logs` tail before the last
      restart, kernel OOM messages, memory/FD counts of the live process.
- [x] **N3 Secure section loads slowly while scrolling — owner suspects double encryption.**
      Check: what a secure tile actually fetches (full blob vs thumbnail?), whether a secure
      item's blob is encrypted again on top of the per-photo encryption (blob header / size vs
      the source), per-tile request timing, and whether secure grids skip the virtualization
      / thumbnail cache the main grid has (#51). Measure before fixing.
- [ ] **N4 (→ §4g)** Android re-login + re-enabling backup folders re-encrypts everything. (owner
      2026-11-26) After logging back in and turning the backup folders back on, the app runs
      the whole encrypt+upload pass again. Likely mechanism (unverified): logout wipes Room
      (`photoDao`/`blobQueueDao`/`backupFolderDao`) and the key, so the phone has no record
      that a local file already has a server twin ⇒ encrypts it before asking the server.
      Check: whether the server-hash lookup (`ServerHashLookup`, `BackupHashLookupWiringTest`)
      runs BEFORE encryption on a fresh mirror; whether a dead session (N1c) can avoid the
      wipe altogether. Measure on a re-login: files encrypted vs files already on server.
- [x] **N5** DONE `ce8e737` (2026-12-01): gate never read the app toggle; logout cleared the
      toggle but not the stored account password. Device check owed. Was: **Android biometric prompt for the secure folder even with biometrics disabled.**
      (owner 2026-11-26) Setting off ⇒ secure-folder unlock still prompts for biometrics.
      Check: which pref the secure-unlock path reads vs. which one the settings toggle writes
      (cf. `UnlockSessionTest`, memory "Biometric landscape").
- [x] **N6 No draggable scrollbar on the photo grids — owner must swipe repeatedly to reach
      the bottom.** (owner 2026-11-26) Measured: Android `GalleryScreen.kt` has no scrollbar /
      fast-scroller at all (grep: zero hits); web has native overflow only
      (`scrollbar-gutter`, memory "Gallery scrollbars"). Wanted on EVERY grid (main, album,
      secure, search, smart albums). Likely shape: one shared draggable thumb + date bubble
      (year/month) driven by the grid's `LazyGridState`, reused by every grid screen.
      **Owner 2026-11-26: Android only.**
      **Measured (code read, 12-01):** every photo grid except two goes through
      `ui/components/JustifiedGrid` (a `LazyColumn` of rows): main, album, secure album + secure
      aggregate, secure add-picker, search, trash. The two others are `LazyVerticalGrid`s: the
      smart-album / face / place photo grid (`LibraryFeatureScreens.PhotoIdsGridScaffold`) and the
      regular album add-picker (`AlbumDetailScreen`). Main gallery has a bottom-end FAB (thumb must
      stop above it). No existing scroll indicator anywhere.
      **Plan (mine, Tier 1, one commit):**
      - `ui/components/FastScroller.kt`: pure `FastScrollMath` (thumb fraction from first-visible
        index + offset over `total − visible`; drag fraction → target index, 1.0 ⇒ last item;
        show only when `total > 2 × visible`) + `fastScrollLabel(sort, takenAt, name)` ("Nov 2026";
        first letter under a Name sort; null for no date). One `FastScrollTarget` interface with
        `LazyListState` and `LazyGridState` adapters; one composable: right-edge thumb, appears while
        scrolling, fades 1.5 s after, draggable only while visible (so hidden it never steals a
        tile tap), jumps with `scrollToItem` (no animation over 11k photos), bubble with the label
        while dragging.
      - `JustifiedGrid` gets it by default (`scrollLabel`, `scrollbarBottomInset` params) ⇒ all
        seven justified grids at once; the two `LazyVerticalGrid`s get it via the grid adapter.
        Labels: main / album / secure / pickers = date (sort-aware where a sort exists); search
        (relevance order) and trash = none.
      - Tests (JVM): the math (bounds, empty, short list, 1.0 ⇒ last), the label (zone/locale
        pinned, Name ⇒ letter, 0 ⇒ null), and a wiring test that every photo-grid screen gets a
        scroller (source read; `SecureRemovalWiringTest` precedent) — RED before wiring.
      NOT doing: web (owner: Android only); tap-on-track jump; year tick marks on the track;
      animated scroll.
      **DONE** (JVM 450/450: +17 math/label, +5 wiring, wiring RED before the call sites; lint =
      baseline 1 err/128 warn). Owed on the phone: drag the thumb on main / album / secure /
      smart-album grids; the main-grid thumb stops above the + button.
      **N6b — compose tests on the JVM (decided 12-01, after N12):** no emulator/device here, and N12
      proved compile + JVM-green can still crash on first composition. Added Robolectric 4.13 +
      Compose `ui-test-junit4` as test deps (`isIncludeAndroidResources`). `ComposeHarnessCanaryTest`
      reproduces the N12 crash (so the harness would have caught it). `FastScrollerComposeTest`
      composes the real grid: no thumb on a short list, drag → last photo, drag back → first, hidden
      thumb leaves taps alone — **which FAILED on `f89dfaa`**: `draggable(enabled = false)` still
      swallowed the tap on the top-right photo (control tap left of the thumb passed). Fixed: the
      drag modifier is attached only while shown/dragging. JVM suite ~5 min now (was ~1.5).
      **Deploy plan (written before it):** APK only, box `f5b196a` → `dev` HEAD (`-NoWipe -SkipAssets
      -SkipWebBuild`; server unchanged). Backup first `/root/sp-deploy-backups/n6-<ts>/` = live N12 APK
      (sha `de8fce95…`) + SHA256SUMS; image tag `rollback-f5b196a`. Rollback: copy that APK back to
      `/opt/simple-photos/downloads/simple-photos.apk` (= N12 build). Verify: HEAD, health, served APK
      sha = local, ERROR census with ANSI stripped (expect only the 2 known ladder-probe lines).
      **DEPLOYED 2026-12-01 09:35Z** box `99dd7e0` (backup `/root/sp-deploy-backups/n6-20261201-093428/`
      + `20261201-093445/`, image `rollback-f5b196a`). Verified: HEAD clean, health 200, restarts 0, served
      APK sha256 `3c7bc667…` = local build (carries N12 + N6), 0 ERROR/WARN (ANSI-stripped).
- [x] **N7 Smart albums don't show up while the server is processing photos.** (owner
      2026-11-26) Check: does the smart-album list endpoint block/skip while the
      conversion/AI/geo queues run (lock contention, a "pipeline busy" gate, an empty result on
      timeout), or does the client hide the section on a slow/failed fetch? Measure the
      endpoint's latency + response during an active pass before guessing.
      **Owner 2026-11-26: both Android and web** ⇒ suspect the server side first.
      **Measured 2026-12-01 (code + box, read-only):** "smart albums" that can vanish = the discover
      sections (People, Pets, Memories, Trips); the basic ones (Recent/Favorites/…) are always pinned.
      Both clients hide a section when its list is empty AND swallow fetch errors with an EMPTY catch
      (web `Albums.tsx` ×4, Android `AlbumViewModel.loadDiscoverSections` ×4) — loaded once, never
      retried, nothing logged. Neither client times out early (Android API client 120 s, web fetch none)
      ⇒ a vanished section = a server error. Server: all four list handlers (`/ai/faces`, `/ai/pets`,
      `/geo/memories`, `/geo/trips`) read through the WRITE pool (5 conns live, 15 s acquire timeout),
      while gallery listing moved to `read_pool` in `721dc8c` ("so gallery reads are never starved by
      concurrent uploads/backups writing" — `AppState` doc). F8's `begin_write` waits up to
      `busy_timeout` 10 s for the write lock WHILE HOLDING a write-pool connection (42 call sites) ⇒
      during processing the write pool can be empty ⇒ these GETs 500 after 15 s while the main grid
      (read pool) keeps working — matching the selective symptom. Also `infer_home` swallows errors
      (`.ok().flatten()`) ⇒ trips computed with NO home under contention. Ruled out: cluster wipes (only
      on explicit admin reprocess). **NOT live-proven** — server idle during measurement; `docker logs`
      wiped by today's recreates; owner's Loki (CT136) / Prometheus (CT135) unreachable from CT132 and
      the dev box, alloy DROPPING batches (owner should look).
      **Plan (mine), one commit each:**
      - **N7a server:** the four handlers (incl. `resolve_home`) read via `state.read_pool` (all pure
        SELECTs; read pool is `query_only`); `infer_home`/`manual_home` log their errors. RED: a source
        guard (the `begin_write_is_the_only_way_to_begin` precedent) that these handlers never touch
        `state.pool`.
      - **N7b web:** one tested helper `loadWithRetry(load, delays)` — on failure: diagnosticLogger
        warn + console.warn (endpoint, error), KEEP the last data, retry at 5 s / 20 s / 60 s. All four
        loaders use it.
      - **N7c android:** same shape (`retryWithBackoff`, injectable delay, JVM-tested);
        `loadDiscoverSections` logs each failure to DiagnosticLogger (→ `client_logs`) and retries.
      Evidence after deploy: client_logs warns name the endpoint + HTTP code if anything still fails.
      NOT doing: raising pool sizes / timeouts (hides the starvation, doesn't remove it); caching
      discover lists server-side; touching the per-cluster photo endpoints (not reported).
      **N7a DONE** (cargo 713/713, clippy -D warnings clean, fmt clean; guard RED first). E2E over the 6
      files that hit these endpoints: 73 pass; the reds are IDENTICAL on HEAD (stash-verified) ⇒
      pre-existing: `test_71` ×8 errors (fixture opens the SQLCipher DB with plain sqlite3 — "file is
      not a database"), `test_85` trips ×2 + `test_86::test_dated_trips` (trips missing; one fixture trip
      is labelled today, "Dec 1, 2026" ⇒ suspect a clock-dependent fixture) → follow-up, not N7.
      **N7b DONE** `46e5b30` (vitest 422/422 +11, tsc 0; wiring RED first). **N7c** Android: shared
      `data/SectionRetry.kt` (`loadWithRetry`, rethrows cancellation — N11b lesson), `AlbumViewModel`
      loads the four concurrently, each failure → `diag.warn` (client_logs), flush in `NonCancellable`.
      **N7 deploy plan (written before it):** FULL (`-NoWipe -SkipAssets`: server + web + APK), box
      `99dd7e0` → `dev` HEAD. No migration (stays 47), no data change. Backup FIRST
      `/root/sp-deploy-backups/n7-<ts>/` = live APK (`3c7bc667…`) + `web-dist.tgz` + SHA256SUMS; image
      tag `rollback-99dd7e0`; the script adds a DB snapshot. **Rollback:** `docker tag
      simple-photos-server:rollback-99dd7e0 simple-photos-server:latest` + `git reset --hard 99dd7e0` +
      restore web/dist from the tgz + APK copy + `docker compose up -d --force-recreate`. Verify: HEAD,
      health, migr 47, restarts 0, APK sha = local, ANSI-stripped ERROR census, and the four discover
      endpoints answer 200 (401 unauthenticated = routed) — no auth'd calls as the owner.
      **N7c DONE** `0dbc2ff` (JVM 463/463 +7, lint = baseline). **DEPLOYED 2026-12-01 10:02Z** box `0dbc2ff`
      (backup `/root/sp-deploy-backups/n7-20261201-095920/` + `20261201-095954/`, image `rollback-99dd7e0`).
      Verified: HEAD clean, health 200, restarts 0, migr max 47 (unchanged), served APK `04431098…` = local
      (carries N12 + N6 + N7c), four endpoints routed (401 unauth), census = the 2 known ladder-probe ERRORs.
      **Still owed (the proof):** during the next processing pass, discover sections stay up on both
      clients; if anything fails, `client_logs` now has "<section> list failed" with the HTTP error and
      the server logs `Database error: …`.
- [x] **N9 Secure albums have no sort options.** (owner 2026-11-30) The main gallery / albums
      offer sort choices; secure album views don't. Check both clients' secure album headers vs
      the regular album view's sort control; reuse that control, don't add a second one.
      **Measured (code read, 12-01):** both clients have the #52 Date/Name sort as pure, tested
      logic (web `gallery/albumSort.ts` + `useAlbumSort` + `AlbumSortControl`; Android
      `data/album/AlbumSort.kt` + the `AlbumDetailScreen` menu). Secure feeds publish `taken_at`
      but NO `filename` ⇒ Name can't be sorted today. **Plan (mine):**
      - **N9a server:** both secure feeds publish `filename` = `COALESCE(p.filename, op.filename)`
        (same publish rule as the other fields; feed is unlock-gated). E2E: a moved row's item
        carries the original's filename.
      - **N9b web:** `useAlbumSort("secure:<id>")` + `AlbumSortControl` in the secure header; sort
        AFTER burst collapse (the #52 rule); the viewer's `photoIds` follow the same order. No
        choice ⇒ server order (= date desc, unchanged). Comparator shared, not copied.
      - **N9c android:** same menu in `GalleryDetailView`, `sortAlbumItems` over the collapsed
        list, choice persisted like regular albums.
      **DONE:** N9a `d79d579` (E2E test_105 +1, slice 13/13), N9b `3dc84a0` (vitest 411, tsc 0),
      N9c `342d035` (JVM 412, lint = baseline). **Deploy plan (written before it):** box `0fae15f` →
      `342d035`, full (`-NoWipe -SkipAssets`: server + web + APK; carries N10a too). No migration
      (stays 47), no data change. Backup `n9-<ts>` (keyed DB export + APK + web-dist + rollback tag
      `rollback-0fae15f`). Rollback: that image + `git reset --hard 0fae15f` + web-dist/APK from the
      backup. Verify: HEAD, health, migr 47, counts unchanged, secure feed items carry `filename`,
      0 ERROR.
      **DEPLOYED 2026-12-01 08:18Z** `0fae15f` → `6b5a82c` (backup `/root/sp-deploy-backups/n9-20261201-081340/`,
      image `rollback-0fae15f`). Verified: HEAD clean, health 200, migr 47, counts unchanged, 0 ERROR/WARN;
      live aggregate feed 11,362/11,362 items carry `filename`. APK (N9c + N10a) staged at
      `/downloads/android`. **Owed: owner installs the APK; checks sort on both clients + Android
      secure GIF tiles animate.**
- [x] **N10 GIFs and videos don't autoplay in secure albums.** (owner 2026-11-30) They autoplay
      elsewhere (regular viewer/grid). Check which autoplay path the secure viewer/tiles skip —
      likely because secure media comes from decrypted blob bytes, not the server URL the
      regular autoplay path expects. Both clients unless measured otherwise.
- [x] **N11 Android backup only runs while the app is open — never in the background.** (owner
      2026-12-01) Measure first, from the phone's own client logs (`/api/admin/client-logs`):
      do backup workers run at all with the app closed (WorkManager periodic job scheduled?
      constraints such as unmetered/charging never met? cancelled on app exit / process death?),
      and does the FGS start from the background (Android 12+ forbids most background FGS starts
      — cf. memory "Android FGS (Jul 1)" WorkManager DATA_SYNC vs Doze, "Android crash loop":
      FGS lacked `foregroundServiceType`). Also check battery optimisation/"restricted" app state
      on the S21+ before blaming code.
      **Measured 2026-12-01 (read-only keyed attach, phone client logs 11-17..12-01):** background runs
      DO happen and DO upload — 11-30 had 0 app opens and 6 uploads, all from periodic runs
      (22:42 found 3/uploaded 3; 12-01 06:39 1/1). Gaps of up to ~13 h with no runs (11-30 09:10→22:42).
      EVERY background run logs `startForegroundService() not allowed … mAllowStartForeground false`
      (Android 12+ background-FGS ban) ⇒ runs are cut at ~10 min: 11-26 after the re-login, 9,743 →
      4,432 → 1,907 → 46 pending over runs killed at 13 / 6 min (they progressed — adoptions commit
      per row — but the kill is invisible: the loop never checks `isStopped`). A single item needing
      >10 min (large video) would restart forever. Code: `SyncScheduler.schedule()` is called with the
      default `wifiOnly = true` and `KEY_WIFI_ONLY_BACKUP` is NEVER WRITTEN (no toggle exists) ⇒
      background always waits for unmetered + battery-not-low; the app-open `triggerNow` uses ANY
      network; periodic uses `KEEP` so constraints could never change anyway.
      **Owner 2026-12-01:** symptom = "big batches stall"; automatic backup must FOLLOW the Wi-Fi-only
      setting (both background and app-open); manual "Back up now" may use any network.
      **Plan (mine), one commit each:**
      - **N11a** Settings "Backup" card: "Wi-Fi only" switch (default on = today). One pure
        `backupConstraints(wifiOnly, userInitiated)`; periodic + reactive + app-open use the pref,
        periodic enqueued with `UPDATE` so a toggle takes effect; the explicit folder-save trigger is
        user-initiated (any network). JVM tests on the pure function + wiring.
      - **N11b** worker: check `isStopped` between items and log "stopped by the system after X of Y
        (stopReason)"; the FGS-refused warning carries `ignoringBatteryOptimizations` + standby bucket.
      - **N11c** Settings "Background backup" row: shows whether battery optimisation is off; button
        asks for the exemption (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, manifest permission) —
        Android's documented exemption that lets a background worker start its FGS. Sideloaded APK,
        so the Play policy on that permission does not apply.
      NOT doing: UIDT jobs (API 34+, must start while visible — doesn't fit periodic backup);
      a persistent always-on service.
      **DONE:** N11a `d0277dd` (+7 JVM), N11b `0a169e2` (+5; also: per-item catches swallowed
      cancellation ⇒ a stop failed every remaining row), N11c `a4a45fc` (+3; lint +1 `BatteryLife`
      warning, left visible — decisions.md). JVM 427/427. **Deploy:** APK only (`-NoWipe -SkipAssets
      -SkipWebBuild`; server code unchanged since `6b5a82c`), backup `n11-<ts>` first (APK copy).
      **DEPLOYED 2026-12-01 08:41Z** box `0504cf3` (backup `/root/sp-deploy-backups/n11-20261201-083948/`,
      image `rollback-6b5a82c`); health 200, counts unchanged, 0 ERROR/WARN, APK staged.
      **Owed on the phone:** install; Settings → Backup → "Allow"; then the next big batch's logs
      should show NO "Could not run backup as foreground service" and, if cut, a "Backup pass
      stopped by the system" line with its reason.
      **Owner 2026-12-01: grid tiles, both clients.** Measured (code read, 12-01): regular grids on
      BOTH clients show videos as a still + ▶ badge — no grid video autoplay exists anywhere, so
      secure video tiles already match (decision: parity, no video-in-grid playback; flag to owner).
      GIFs: the phone makes a STILL JPEG first-frame thumb for every GIF it uploads
      (`BackupWorker.kt:494`) — ~1,300 of the 2,702 secure GIFs. Web secure tiles already load the
      full GIF when the thumb is a still (N3c, deployed). Android secure tiles only ever show the
      thumb (N3d removed the full-blob tier) ⇒ those GIFs never animate.
      **N10a fix(android) plan:** `needsFullGif(mediaType, thumbBytes)` (pure, JVM-tested); VM gets
      a second `SecureThumbCache` for full GIFs (2 in flight, ≤ heap/8 or 96 MB, in memory only,
      closed in `onCleared` = lock); the tile shows the still, then swaps to the full GIF; a failed
      full load logs and keeps the still. Wiring test (source read, `SecureRemovalWiringTest`
      precedent). Ship with the next APK.
- [x] **N12 Opening Settings crashes the app (REGRESSION from the N11 APK).** (owner 2026-12-01:
      "clicking settings closes the app" — so the N11c "Allow" step is unreachable.)
      **Measured (phone crash logs, `client_logs` tag `AndroidCrash`, 5 crashes 08:49–08:52Z, S21+
      Android 15):** `IllegalStateException: CompositionLocal LocalLifecycleOwner not present` at
      `LifecycleResumeEffect` ← `SettingsScreen.kt:331` — the N11c resume refresh. Every
      `androidx.lifecycle.compose.*` effect (lifecycle 2.8.0) reads lifecycle's OWN
      `LocalLifecycleOwner`, which only Compose UI ≥ 1.7 provides; our BOM 2024.05.00 is UI 1.6.
      Compiles, crashes on first composition. The N11c test asserted `LifecycleResumeEffect` was
      present — the suite pinned the crash.
      **Plan (mine, Tier 1, one commit):** resume refresh via the app's existing pattern
      (`androidx.compose.ui.platform.LocalLifecycleOwner` + `DisposableEffect` +
      `LifecycleEventObserver`, as `AlbumListScreen`/`FolderSelectionScreen`); fix the N11c test;
      add an app-wide guard test that fails on ANY `androidx.lifecycle.compose.` reference in main
      sources while the BOM is < 2024.09 (UI 1.7) — RED on `a4a45fc` first. NOT doing: a Compose BOM
      bump (whole-UI regression surface for one call site). Deploy: APK only, backup first.
      **DONE** `7be1418` (JVM 428/428, guard RED on `a4a45fc` first; lint = baseline 1 err/128 warn).
      **Deploy plan (written before it):** box `0504cf3` → `dev` HEAD via `deploy-fresh.ps1 -NoWipe
      -SkipAssets -SkipWebBuild` (server code unchanged since `6b5a82c`; brief restart). Backup FIRST
      `/root/sp-deploy-backups/n12-<ts>/` = live APK (34,718,618 B) + SHA256SUMS; image tag
      `rollback-0504cf3`; the script adds its own DB snapshot. Dry run first. **Rollback:** APK =
      `cp …/n12-<ts>/simple-photos.apk /opt/simple-photos/downloads/simple-photos.apk`; server =
      `docker tag simple-photos-server:rollback-0504cf3 simple-photos-server:latest` + `git reset
      --hard 0504cf3` + `docker compose up -d --force-recreate`. Verify: HEAD, health 200, APK sha =
      local build, counts unchanged, 0 ERROR.
      **DEPLOYED 2026-12-01 08:58Z** box `f5b196a` (backup `/root/sp-deploy-backups/n12-20261201-085659/`
      + script's `20261201-085726/`, image `rollback-0504cf3`). Verified: HEAD clean, health 200, served
      APK sha256 `de8fce95…` = local build. ~~0 ERROR/WARN~~ — that grep missed ANSI-coloured
      lines; stripped: 2 ERROR, both the known #46/#49 undecodable-video ladder-backfill probe at boot. **Owed on the phone:** install, open Settings,
      Backup → "Allow"; then the N11 checks above.
- [ ] **N8 (→ §4g)** Face groupings still weak. (owner 2026-11-26) Needs a measurement first: on the
      live library, count clusters, singleton rate, and a sample of mis-merges vs. splits
      (memory "8-issue triage": centroid linkage; "#48 face centering"). Decide split-vs-merge
      bias from the numbers, not from the complaint.

### N1/N2 measured (2026-11-26 ~03:20Z, read-only: `docker logs`/`inspect` + a /tmp DB copy on CT132, box `5286392`)
- **Server cannot invalidate a session on restart.** Access-token check is stateless (HS256
  sig + `exp`, `auth/middleware.rs`); refresh tokens are DB rows; `jwt_secret` is from the
  mounted `config.toml`. Android never logs itself out: Login is only the start route when no
  token is stored (`NavViewModel.init`). So "must log out + in" = the owner's workaround for
  a broken-but-logged-in app, OR the tokens really died server-side.
- **Tokens did NOT die server-side in the 30d audit window:** 0 `revoked_token_reuse`, 0
  `login_failure`. Android refreshed ~hourly 11-17 → 11-25 on ONE login (chain survived a
  4-day gap 11-19→11-24). Android logins: 11-17 10:22, **11-25 07:00:39** — 7 min after the
  06:53 deploy (container recreate). First post-login run logged "one-time EXIF dimension
  repair" + 45 photos to process ⇒ looks like a fresh APK install, not a dead session.
- ⚠ Blind spot: an hourly task DELETES revoked refresh tokens, so a replay >1h later answers
  "invalid" with **no audit row**; and client logs need auth to upload, so a phone stuck on
  401/unreachable leaves **no trace**. Absence of evidence here is weak.
- **16:52Z was a CT132 reboot** (box uptime 10:25 at 03:18Z; container exit=0, restarts=0,
  policy unless-stopped). Server logged normally until 16:49 (autoscan every 5 min, ingest,
  crypto, ladder) ⇒ if it was rebooted for N2, the shape is **HTTP dead, runtime alive**.
  No connection cap / timeout layer on the listener. `dmesg` OOM = Plex in LXC 888 (unrelated).
  Live process now: RSS 1.3 GB, 24 threads, 24 FDs.
- **Since the reboot: zero Android contact for 10h** (no refresh, no login, no client log)
  although the access token expired 14:31Z.
- Dead code found: `AuthRepository.refreshToken()` (no callers) drops the rotated refresh
  token — the "refresh rot" bug, latent. Delete it with the N1 fix.

### N1 owner answers (2026-11-26)
Symptom: after the server has run ~24h and died (N2), tapping a photo in the Android app
gives **401 Unauthorized**; restarting the server does NOT clear it; only logout + re-adding
the server does. Happens on plain restarts too (no APK). The 16:52Z reboot WAS an N2 death.
Owner approved one `docker restart` for a repro (not used yet — a restart can't reproduce a
~24h-onset fault; a live observation of the CURRENT phone state is the better probe).

### N1 suspicions — questions until a RED run separates them
- **S1 (lead): non-session 401s drive the session authenticator.** The secure gate answers an
  expired/missing gallery token with **401** (`gallery/access.rs` `require_secure_access`;
  token = stateless HMAC, 1h TTL ⇒ survives restarts). Android's OkHttp `Authenticator`
  treats ANY 401 as an expired session: refresh → retry once with the same stale
  `GalleryTokenHolder.token` → 401 → give up. Persistent across restarts, cleared only by
  logout (which nulls `GalleryTokenHolder`). Open question: which "photos from the server"
  are `is_secure_item` (secure originals leaking into the main grid? B5 filter?).
  Fingerprint: one `token_refresh` audit row PER TAP while the photo still fails.
- **S2: lost refresh response** (rotation committed, client timed out at 10s) ⇒ dead
  refresh token. Fingerprint: NO `token_refresh` rows on taps (refresh returns 401
  "invalid", unaudited).
- Side bug (certain, from code): logout `dataStore.clear()` also wipes `KEY_SERVER_URL` /
  `KEY_SERVER_CONFIGURED` — that's why "log out" also means "forget the server".
- Logging gap (certain): server emits NOTHING for a 401 (`AppError::Unauthorized` silent,
  `TraceLayer` at debug) — the failure is invisible in `docker logs`.

### N1 MEASURED — live repro 2026-11-26 04:09Z (owner tapped photos, no logout)
**S1 refuted, S2 confirmed.** Zero `token_refresh` rows; 55 `Rate limit exceeded
ip=192.168.86.28 limit=100` in 04:09:35–57 ⇒ ≥155 refresh calls in 22 s, the first 100
reached the handler and NONE succeeded ⇒ the phone's refresh token is not in the DB. The
DB's newest Android token (`d720fdd3`, issued by the 13:31:35 rotation) is valid/unrevoked
⇒ the phone never persisted the 13:31 rotation and still holds the 10:29 token, which the
13:31 rotation revoked and the 13:53 cleanup DELETED. 13:31 is the phone's last request to
reach the server (hourly client-log uploads stop at 11:29; nothing request-driven 13:31 →
16:52 reboot) ⇒ the rotation response was lost while the server went HTTP-dead (N2).
DTO mapping is correct (`@SerializedName("refresh_token")`).

Root causes (all certain from code + the run above):
1. **Rotation is not lost-response safe.** Server commits the rotation before the client
   has the new token; a lost response strands the client on a revoked token forever.
2. **Cleanup purges every revoked token within an hour** (`tasks.rs`: `revoked = 1 AND
   created_at < now` — always true). Destroys the chain needed to recover AND silently
   downgrades theft detection to "invalid" after 1 h.
3. **Android refresh storm.** A failed refresh leaves the access token unchanged, so every
   queued 401 runs its own refresh (`NetworkModule` authenticator) ⇒ 100+/min ⇒ 429.
4. **Android never treats a dead session as dead.** It stays on the gallery 401-ing instead
   of routing to Login; and logout's `dataStore.clear()` wipes the server URL ⇒ "forget
   server".
5. **Refresh "invalid" path is silent** (no log, no audit) — why this took a live repro.

### N1 plan (Tier 2 — server migration + Android; one commit per step, in order)
- **N1a server — lost-response-safe rotation (migr 042, additive).** `refresh_tokens.
  replaced_by TEXT NULL` (successor id). Rotation sets it. Presenting a revoked token whose
  successor is still unrevoked (= never presented) ⇒ lost response: revoke the successor,
  issue a fresh pair, chain it, audit `token_refresh {"recovered":"lost_rotation"}` + WARN.
  Successor already used/revoked ⇒ today's theft path. All inside one write txn (F8
  IMMEDIATE) so two concurrent replays can't both recover. Cleanup deletes only expired
  rows (revoked rows live to `expires_at`; ≤ ~720 rows/device/30 d). Log + audit the
  "invalid" path (`login_failure {"reason":"refresh_not_found"}`).
  Tests (E2E, `tests/test_01_auth.py` style, RED first): replay-after-lost-response
  succeeds; replay after the successor was used still revokes everything; two concurrent
  replays ⇒ exactly one succeeds-or-both-serialise with one live family; cleanup keeps
  revoked-unexpired rows. Rust unit test for the cleanup predicate.
- **N1b Android — no storm.** Authenticator remembers the refresh token that got a
  definitive 401 from `/auth/refresh`; later 401s with that same token return null without
  calling the server. 429/IO ⇒ no retry storm (fail this request, keep tokens). JVM test.
- **N1c Android — dead session routes to Login, server kept.** Definitive refresh 401 ⇒
  session-expired signal ⇒ NavGraph → Login (popUpTo 0). Logout keeps `KEY_SERVER_URL` +
  `KEY_SERVER_CONFIGURED`. Delete dead `AuthRepository.refreshToken()`. JVM tests.
- Device verification (owner, S21+): after deploy, a forced lost response can't be staged
  on the phone; verification = E2E for N1a + JVM for N1b/c + "no 401 after the next N2".

### N1a verified (2026-11-26)
- [x] Migr 042 `refresh_tokens.replaced_by`; `auth::refresh_chain::{redeem, purge_expired}` —
  decision + writes in one `begin_write` txn; handler logs/audits all three outcomes.
- RED on HEAD (`187f599` code): 4/5 of `tests/test_102_refresh_lost_rotation.py` failed —
  replay ⇒ `"Refresh token has been revoked"` (theft path), no `refresh_not_found` audit row.
  The 2 theft guards were green before and after.
- GREEN: test_102 5/5 + test_01 23/23; 8 `refresh_chain` unit tests; full unit suite 622/622
  (+1 since); clippy/fmt clean. Mutations bite: DEFERRED txn ⇒ concurrent replay fails BUSY;
  old purge predicate ⇒ purge test fails.
- Contract change: `test_01::test_refresh_token_rotation` now asserts "old token dead once
  the successor is USED" — "dead right after rotation" is exactly the N1 bug.
- test_15 (7 red) is environmental: `os.chmod(dir, 0o000)` is a no-op on Windows.
- Rollback: revert the N1a commit; migr 042 stays harmless (nullable, unread by old code).

### N1b design (2026-11-26)
Storm mechanism (from code): a failed refresh leaves `KEY_ACCESS_TOKEN` unchanged, so every
queued 401 passes the "another request already refreshed" check and calls `/auth/refresh`
itself. Fix: move the decision out of the `NetworkModule` lambda into a pure
`data/remote/SessionRefresher` (token I/O, refresh call, clock injected ⇒ JVM-testable):
1. Access token changed since this request was sent ⇒ retry with it (unchanged).
2. Refresh token == the one that got a **401** from `/auth/refresh` ⇒ `null`, no network.
   401 is the only definitive answer (server: NotFound/Theft both 401). Fires
   `onSessionDead` once per dead token (N1c hooks it).
3. Any other failure (429, 5xx, IO, parse) ⇒ tokens kept, cooldown (Retry-After if present,
   clamped 5..60 s, else 10 s); 401s inside the cooldown ⇒ `null`, no network. Also stops a
   refresh-timeout × N queued requests from blocking OkHttp threads serially.
- Tests (`SessionRefresherTest`, RED first against a copy of today's logic): 50 401s after
  a definitive 401 ⇒ exactly 1 refresh call; 429 ⇒ tokens unchanged + 1 call in cooldown,
  a 2nd call after it; success ⇒ both tokens saved; concurrent 401s ⇒ 1 call.
- Rollback: revert the commit (no data or schema).

### N1b verified (2026-11-26)
- [x] `data/remote/SessionRefresher` + `NetworkModule` wiring (refresh client built once).
- RED with today's logic moved verbatim into the class: 3/9 failed — 50 refresh calls for 50
  401s after a definitive 401 / a 429, 20 for 20 after an IOException (expected 1 each).
- GREEN: `SessionRefresherTest` 9/9; full Android unit suite 338/338.
- Dead-token memory is in-process only: an app restart costs one more refresh call (fine).
- `onSessionDead` fires under the lock ⇒ N1c must only post a signal from it.

### N1c design (decided 2026-11-26)
A dead session is an **expiry, not a logout**: the server refused the refresh token, nothing
about the device's library changed. So:
1. `SessionRefresher.onSessionDead(deadRefreshToken)` → `SessionEvents.report(token)`
   (`@Singleton`, a `StateFlow` — non-blocking under the lock, conflated, kept if no
   collector is attached yet, and never consumed: every window (#21) decides by step 2's
   compare, so a window opened after a re-login ignores the old dead token).
2. `NavViewModel` collects it → `AuthRepository.expireSession(dead)` → NavGraph navigates
   Login `popUpTo(0)`. `expireSession` removes ONLY the access + refresh token, and only if
   the stored refresh token still IS the dead one (compare-and-clear: a login that raced
   the signal must not be logged out). Room mirror, key, backup folders, server, username
   all kept ⇒ re-login does not re-encrypt (the dead-session half of N4).
3. Keeping the mirror across a re-login is only safe for the SAME account. New pref
   `session_owner = "<server url>|<username>"` written at login; `login` with a different
   owner ⇒ the full local wipe (today's logout minus the server call) BEFORE saving tokens.
   Legacy installs (no owner pref) fall back to `KEY_SERVER_URL|KEY_USERNAME`. Unknown ⇒
   wipe (fail closed).
4. Explicit logout keeps `KEY_SERVER_URL` + `KEY_SERVER_CONFIGURED` + theme (wipes the
   rest, as today; theme because a fresh device's first login runs the same wipe and Login
   has its own theme toggle). Login gains a "Change server" link → ServerSetup, since logout no longer
   forgets it. Login pre-fills the stored username.
5. Delete dead `AuthRepository.refreshToken()`; the logout `catch {}`s get a log line.
- Pure pref logic in `data/repository/SessionPrefs.kt` (MutablePreferences in, no Android)
  ⇒ JVM-tested: expire keeps everything but tokens; expire with a non-matching token
  changes nothing; logout keeps the server; owner match / mismatch / legacy / unknown.
  `SessionRefresherTest`: the dead signal carries the token.
- Rollback: revert the commit. One new pref key; old code ignores it.

### N1c verified (2026-11-26)
- [x] `SessionEvents` + `SessionPrefs` + `AuthRepository.expireSession/establishSession/
  wipeLocalAccount`; `NavViewModel` → conflated `Channel` → NavGraph Login `popUpTo(0)`
  (a SharedFlow drops the event when a worker reports before NavGraph collects);
  Login "Change server" + username pre-fill; dead `refreshToken()` deleted; logout
  `catch {}`s now log.
- RED: `SessionPrefsTest` against today's behaviour stubbed in (every exit = `clear()`,
  every login wipes) — 6/11 failed (expire keeps nothing, logout drops server, same-account
  re-login wipes). The 5 wipe / fail-closed guards pass both ways by design.
- GREEN: full Android unit suite 349/349 (+11). Lint: 0 hits in touched files; the 1 lint
  ERROR (`NavGraph` `currentBackStack` RestrictedApi, #37) predates this — see §3.
- Not device-verified: needs the next real dead session on the S21+ (expected: Login with
  username filled, server kept, re-login does NOT re-encrypt).

### Deploy 2026-11-26 (F2a..N1c, `5286392` → `a1e29c9`, `-NoWipe -SkipAssets`)
- Backup (verified: integrity ok, counts = live: 17,553 photos / 57,418 blobs / 6 refresh
  tokens / migr 39): CT132 `/root/sp-deploy-backups/n1-20261126-054303/` — keyed
  `sqlcipher_export` of the live DB (read-only attach), old APK, `SHA256SUMS`.
  Old image tagged `simple-photos-server:rollback-5286392` (`bdc0d563`).
- Rollback (inside CT132, instance dir): `git -C /opt/simple-photos reset --hard 5286392`;
  `docker tag simple-photos-server:rollback-5286392 simple-photos-server:latest`;
  `docker compose up -d --force-recreate --no-build`. Migr 040–042 additive ⇒ old binary
  runs on the new DB. DB restore only if corrupted: stop, move `data/db/simple-photos.db*`
  aside, copy the backup in. APK: copy `$BK/simple-photos.apk` back to `downloads/`.

### N1 NOT doing (and why)
- Not fixing N2 here — N1a makes the client survive N2; N2 is next.
- Not changing the secure-gate 401 → 403 (S1 was refuted; separate, cosmetic).
- Not logging every 401 server-wide (noisy; secure gate + expiry are normal) — only the
  refresh path, which is the one that strands clients.
- Not lengthening the Android refresh read timeout — N1a makes a timed-out refresh harmless.
- Not a "session expired" banner on Login (cosmetic; the pre-filled username is the cue).
- Not fixing N4 for EXPLICIT logout (that wipe is deliberate; N4 is its own item).
- Not pausing backup workers on a dead session: their 401s now cost no network (N1b) and
  they resume on re-login.

### N1 rollback
Migr 042 is one nullable column (old binary ignores it; `set_ignore_missing`). Revert the
N1a commit ⇒ old behaviour; revoked rows then purge at the next hourly cleanup. Android:
revert N1b/N1c commits. Owner's phone right now: just log in again (evidence captured).

### N1 device-verified (owner, 2026-11-26)
APK installed on the S21+; the stranded phone landed on Login with the username filled, and
re-login did NOT re-encrypt. N1 closed except "no 401 after the next N2".

### N2 owner answers (2026-11-26)
Browser **spins, then times out** (not an instant refusal) ⇒ the process is alive and the
kernel accepts or queues the TCP connection, but no HTTP response comes back. Owner approved
building + deploying a diagnostics-only build (N2a) so the next death records itself.

### N2 suspicions — questions until a measurement separates them
Facts (code): plain HTTP on CT132; `#[tokio::main]` with 4 workers; accept loop runs on the
main thread (`block_on`), connections on workers; no header-read / request timeout, no
connection cap; `/health` reads one atomic (no DB, no storage); storage is an SMB mount.
- **S1 blocking-pool exhaustion by stalled streams.** `photos/serve.rs` `chunked_decrypt_body`
  decrypts on `spawn_blocking` and `blocking_send`s into a 4-slot channel with no timeout. A
  client that keeps the socket open but stops reading (a paused `<video>`, a phone in Doze)
  parks that thread until the socket closes. 512 parked ⇒ every `spawn_blocking` / `tokio::fs`
  (incl. `ServeDir`) queues forever ⇒ page spins. Fingerprint: thread count climbs; the
  blocking-pool ping times out while the async ping is fine; many `futex` threads.
- **S2 all 4 workers blocked in sync I/O** (std::fs on a hung SMB, std Mutex, sync process
  wait). Fingerprint: async ping times out; worker threads in state `D` (SMB) or `futex`.
- **S3 a handler wedged on a lock/DB held across an await.** Fingerprint: async + blocking
  pings fine, `/health` self-probe fine, but in-flight requests stuck awaiting headers.
- **S4 outside the process** (docker-proxy / conntrack). Fingerprint: every in-process
  probe green while the browser times out.

### N2a plan — diagnostics only, no behaviour change (Tier 1; `diagnostics/watchdog.rs`)
1. **Request tracker layer** (outermost, also wraps the `ServeDir` fallback): registers each
   request (method, path WITHOUT query — queries can carry tokens, start time, phase
   `awaiting_headers` → `streaming_body`) in a registry; the guard lives inside a body
   wrapper that forwards `poll_frame` / `is_end_stream` / `size_hint` (must keep
   `Content-Length`, cf. B4), so a stuck body stays visible. WARN when headers took ≥10 s.
2. **Gauge** for live chunked-decrypt threads (S1's direct counter).
3. **Watchdog = a dedicated OS thread** (a tokio task dies with the wedge). Every 30 s:
   async ping (`Handle::spawn`, 5 s timeout), blocking-pool ping (`spawn_blocking`, 5 s),
   self-probe `GET /health` on 127.0.0.1:<port> (connect 5 s / response 10 s; plain HTTP
   only), `/proc/self` threads, RSS, FD count, tokio `num_alive_tasks` /
   `global_queue_depth`, in-flight counts + 5 oldest. INFO heartbeat every 10 min; WARN
   immediately on an anomaly, plus a thread table grouped by (name, state, wchan) at most
   once per 5 min while it lasts. Non-Linux: the /proc fields are absent, everything else runs.
- Tests (unit, RED first where there's a behaviour): /proc `status` + task `stat` parsing
  (comm with spaces/parens); anomaly classifier (pure); registry guard drop + oldest order +
  query stripped; body wrapper keeps `size_hint`; probe vs a listener that accepts and never
  answers ⇒ timeout, vs one that answers ⇒ ok; a 1-worker runtime whose worker is blocked ⇒
  async ping times out.
- Deploy: `-NoWipe -SkipAssets` after a verified DB backup (same procedure as 11-26).
- Rollback: revert the N2a commit + the 11-26 image-tag procedure (no schema, no data).

### N2a verified (2026-11-26, `af5ffca`)
- 18 new unit tests (full suite 640/640); clippy `-D warnings` + fmt clean. Mutations bite:
  dropping `size_hint` forwarding or the guard before the body ⇒ 2 inflight tests red.
- E2E `test_103_watchdog_heartbeat` (main.rs wiring) green; regression set test_01/02/03/09/
  12/23/91/93/102 = 202/202 with the tracker wrapping every body.

### Deploy 2026-11-26 #2 (N2a, `a1e29c9` → `af5ffca`, `-NoWipe -SkipAssets -SkipAndroid -SkipWebBuild`)
- Backup (verified: integrity ok, counts = live: 17,553 photos / 57,419 blobs / 8 refresh
  tokens / migr 42): CT132 `/root/sp-deploy-backups/n2a-20261126-062900/` (keyed
  `sqlcipher_export`, read-only attach; `SHA256SUMS`). Old image tagged
  `simple-photos-server:rollback-a1e29c9` (`daf0b90dc824`). APK + web unchanged.
- Rollback (inside CT132, instance dir): `git -C /opt/simple-photos reset --hard a1e29c9`;
  `docker tag simple-photos-server:rollback-a1e29c9 simple-photos-server:latest`;
  `docker compose up -d --force-recreate --no-build`. No schema change ⇒ no DB step.

### N2a NOT doing (and why)
- Not fixing S1 yet (e.g. a send timeout) — suspicion ≠ finding; the watchdog measures it.
- Not adding request/header timeouts or a connection cap — behaviour change before evidence.
- No admin endpoint for the watchdog — a wedged server can't serve it; logs are the channel.

## 4b. P1 — downloaded photos sort at the bottom (owner's top priority, 2026-11-26; Tier 2)

### Owner answers (2026-11-26)
- Rule: **everything outside the camera uses the date it landed on the phone**; camera
  photos keep their capture date.
- Existing wrong dates: **fix them too, dry-run first** (show which + how many, apply on OK).
- Read-only DB copy approved (taken, copy deleted afterwards).
- Deploy approved for this session once P1a–c are green (backup + rollback shown first);
  the repair is applied only after the owner OKs the dry-run counts.

### Measured (read-only keyed copy of the live DB, 2026-11-26 06:39Z, box `31429f5`)
- **5,003 of 5,146 Android-uploaded rows have `taken_at = 1970-01-01T00:00:00.000Z`**
  (4,934 with no camera make, e.g. `Tumblr_l_*.jpg`; 69 camera-named). Server-file rows
  (Takeout/scan, 12,407): 1 bad (`0000`).
- Mechanism (code): Android takes `MediaStore DATE_TAKEN` only (`SyncRepository.scanImages`
  / `scanVideos`); NULL for a downloaded file ⇒ `getLong` = 0 ⇒ epoch. Phone encrypts
  before upload, so the server never sees EXIF ⇒ the phone's value is final.
- Server `created_at` for those rows = upload time (e.g. 2026-08-05), NOT the phone date ⇒
  only the phone can supply the right date for existing rows.

### Decisions (mine, 2026-11-26)
- **Date rule (pure fn, `data/media/LibraryDate.kt`):** in the camera tree (`RELATIVE_PATH`
  under `DCIM/`) with `DATE_TAKEN > 0` ⇒ `DATE_TAKEN`. Everything else ⇒ the **earlier of
  `DATE_ADDED` and `DATE_MODIFIED`** (both seconds → ms): a fresh download has both ≈ the
  download time; a phone migration resets `DATE_ADDED` but keeps mtime; an edit bumps mtime
  but not `DATE_ADDED`. Non-positive values ignored; nothing usable ⇒ `DATE_TAKEN` if > 0,
  else now — never 0.
- **Repair is phone-driven** (only the phone knows folder + dates), server-guarded:
  `POST /api/photos/dates/repair` `{dry_run (default TRUE), items:[{photo_id, taken_at,
  expect_taken_at}]}`. Refuses an empty list; ≤500 items/call; own photos only;
  compare-and-set on `expect_taken_at` (a row someone changed since is skipped, counted);
  apply writes old→new into `taken_at_repairs` (migr 043, batch id) in ONE write txn, also
  recomputes `photo_year`/`photo_month`, emits change_log/sync so web + other devices
  re-sort, audit row with counts. `POST …/repair/undo {batch_id}` restores old values
  (compare-and-set on the new value). Dry-run answers per-item would-change/skip + counts.
- Android UI: Settings → "Fix photo dates" → dry run ⇒ "N photos will move (sample list)"
  ⇒ Apply. Room `takenAt` updated only for rows the server confirmed.
- Rows whose phone file is gone: counted and listed in the dry-run, NOT changed.

### Plan — one commit each
1. **P1a Android rule for new backups.** `LibraryDate` + `scanImages`/`scanVideos` query
   `DATE_ADDED`, `DATE_MODIFIED`, `RELATIVE_PATH`. JVM tests (RED first: today's rule gives
   0 for a dateless download).
   - [x] **P1a done (2026-11-26).** RED on a stub keeping today's rule: 12/14 failed (the 2
     passing = cases where `DATE_TAKEN` was already right). GREEN: 14/14; full JVM suite
     363/363; lint = pre-existing baseline only (1 `NavGraph` error, 127 warnings, unchanged).
     Extra rules decided while building: mtime < 2008-01-01 ignored (zip FAT 1980 stamps
     would win "earlier of"); `DATE_TAKEN` read via the per-type API-1 column (the
     `MediaColumns` one is API 29); API < 29 reads `DATA` and looks for a `/DCIM/` segment.
     **Risk until P1c is applied:** existing 1970 rows only change via the repair; a
     fresh-mirror rescan gives the new date while the server still says 1970, so the
     `filename + takenAt` merge fallback misses (hash path still matches). Gone once P1c
     writes the same `LibraryDate` value to the server.
2. **P1b server repair + undo endpoints + migr 043 (up/down, down actually run).** E2E
   `test_104`: dry-run changes nothing; empty list refused; other user's photo refused;
   stale `expect_taken_at` skipped; apply moves the row + year/month + change_log; undo
   restores exactly. Unit tests for the validation.
   **P1b design detail (decided 2026-11-26, before code):**
   - `server/src/photos/date_repair.rs`: pure `validate_items` + `repair(pool, user, items,
     dry_run)` / `undo(pool, user, batch, dry_run)` taking a pool, so unit tests drive the
     real SQL on a migrated temp DB; handlers are thin wrappers.
   - Per-item outcome: `change` / `unchanged` (already that instant) / `stale` (current ≠
     `expect_taken_at`) / `not_found` (missing OR another user's — same answer, no leak).
     Instants are compared as parsed ms, not strings (`.000Z` vs `Z` must not read stale);
     `expect_taken_at: null` matches a NULL column.
   - Validation (400, nothing touched): empty list, > 500, duplicate `photo_id`, unparseable
     date, new date ≤ 1970-01-01T00:00:00Z (the bug value itself), new date > now + 1 day.
     New value normalised to `YYYY-MM-DDTHH:MM:SS.mmmZ`.
   - Apply: ONE `begin_write` txn; each row re-read inside it (dry-run answer can be stale);
     `UPDATE … WHERE id AND user_id` sets taken_at, photo_year/month, `taken_at_offset =
     NULL` (a DATE_ADDED is a true UTC instant); old taken_at/year/month/offset → 
     `taken_at_repairs`. change_log rides the existing UPDATE trigger (033). After commit:
     `summary_cache.invalidate`, ONE `emit_sync("photo", batch_id)` (500 per-photo events
     would overflow the 256-slot channel), audit `photo_date_repair` with counts, info log
     naming the undo call.
   - Undo `{batch_id, dry_run (default TRUE)}`: empty id refused; unknown/other user's
     batch = 404; per row compare-and-set on `new_taken_at` (edited since ⇒ `stale`, kept);
     restores all four old columns exactly; marks `undone_at` (a second undo = 404).
   - **Found while exploring:** neither client adopts a changed `taken_at` on a row it
     already caches — web `syncReconcile` existing-row path and Android
     `syncFromServerEncrypted` update only crop/favorite/etc. So a server repair would be
     invisible on web. ⇒ **P1b-web** (own commit): reconcile adopts `taken_at` (server
     wins, like crop/favorite) + vitest. Android half goes into P1c.
   - Encrypted blob payloads still carry `taken_at: 1970` inside — server can't rewrite
     them. Only the legacy unregistered-blob path reads it; registered rows use the column.
   - [x] **P1b done (2026-11-26).** Unit 17/17 in `date_repair` (validation, classify, and
     dry-run/apply/undo/other-user/stale/reverse on a migrated temp DB); full unit suite
     657/657; clippy `-D warnings` clean. RED by mutation: stale check removed ⇒ the 2 stale
     tests fail; dry-run default flipped ⇒ `only_an_explicit_false_writes` fails; SELECT
     user-scope removed ⇒ `another_users_photo_is_not_found_and_untouched` fails (the
     UPDATE's own scope then refuses the batch). E2E `test_104` 5/5; neighbours
     test_95–97, 100–103: 24/24. Migration 043 reverse run by
     `the_documented_reverse_drops_the_table`. API_REFERENCE updated.
   - [x] **P1b-web done (2026-11-26).** `recordTakenAt` (= server `COALESCE(taken_at,
     created_at)`) shared by insert + existing-row paths; existing rows adopt it when the ms
     differ; unparseable server value never overwrites. RED first: the 2 adoption tests left
     `takenAt` = 0; GREEN 24/24 reconcile, full web 372/372, `npm run build` green (web has
     no lint config). Delta (`syncPass.ts:175`) and full walk (`:317`) both reach it.
   - [x] **P1b-guard (2026-11-26, found designing P1c).** `register-encrypted` returns the
     EXISTING row on a hash match, so a phone can hold the id of a Takeout/scan row whose
     date is right. Server now answers `protected` for any row with a non-empty `file_path`
     (the "not touching server-file rows" decision, enforced where the knowledge is). RED:
     check removed ⇒ both new unit tests fail; GREEN 659/659, clippy clean, test_104 6/6.
3. **P1c Android "Fix photo dates" screen** (dry run → apply), JVM tests for the candidate
   builder (camera keeps date, download gets date added, gone file excluded, unchanged rows
   excluded). Also: existing-row server merge adopts `taken_at` (server wins), and an
   "Undo last fix" action for the most recent batch.
   **P1c design detail (decided 2026-11-26, before code):**
   - Compare against the SERVER's value, not Room's: a hash-merged local row keeps its
     scan date while the server says 1970, so a Room compare would skip exactly the broken
     rows. ⇒ dry run walks `encrypted-sync` (metadata only, ~35 pages) for `taken_at`, and
     sends that exact string as `expect_taken_at`.
   - Only rows Room links to a phone file (`serverPhotoId` + `localPath`); no name/size
     guessing. Unlinked rows counted "not on this phone"; a URI MediaStore no longer
     resolves counted "file gone". Server additionally answers `protected` (P1b-guard).
   - Pure `data/media/DateRepairPlanner.kt` (JVM-tested): rule = `LibraryDate.forScanOrNull`
     (new — the scanner's "else now" fallback would re-date a photo to TODAY; repair skips
     it as "no usable date"); a date > now + 1 day is skipped too (server would 400 the
     whole chunk); equal ms ⇒ "already right".
   - `DateRepairRepository`: dry run = plan + server dry runs in chunks of 500 (counts +
     first 20 samples); apply = same chunks with `dry_run:false`, Room `takenAt` updated
     only for `change` outcomes, batch ids saved in prefs; undo-last = undo dry run →
     confirm → undo each batch, Room restored for `change` outcomes, prefs cleared.
   - UI: Settings card "Photo dates" (after Backup Folders): Check → dialog with counts
     and samples → Apply; "Undo last fix" when batches are saved. State machine in its own
     `FixDatesViewModel`.
   - Sync adoption: pure `ServerDate.adopt(existingMs, takenAt, createdAt)` used by the
     existing-row branch of `syncFromServerEncrypted` (JVM-tested; same rule as web).
   - **Found building:** the app's Retrofit Gson omits nulls ⇒ `expect_taken_at: null` would
     go out ABSENT ⇒ server 400s the whole chunk. `DateRepairItem` has its own TypeAdapter
     that writes that one null (`DateRepairWireTest`).
   - [x] **P1c done (2026-11-26).** JVM 17 new (planner 13, wire 4); full JVM 380/380; lint =
     baseline (1 `RestrictedApi` NavGraph error, 127 warnings; 0 hits in new files). RED by
     mutation: planner on `forScan` (else-now) ⇒ "never re-dated to today" fails; adapter
     removed ⇒ the explicit-null wire test fails. NOT device-tested yet — the dry run on the
     S21+ after deploy is the first real run.
4. Deploy (backup first) → owner runs the dry run on the S21+, sends the count → apply on OK.

### Deploy 2026-11-26 #3 (P1a..P1c, `31429f5` → `2d006dc`, `-NoWipe -SkipAssets`)
- Backup (verified: integrity ok, counts = live: 17,553 photos / 57,419 blobs / 10 refresh
  tokens / migr 42 / **5,003 rows at 1970**): CT132 `/root/sp-deploy-backups/p1-20261126-075249/`
  — keyed `sqlcipher_export` (read-only attach), old APK, `web-dist.tgz` (80 entries),
  `SHA256SUMS`. Old image tagged `simple-photos-server:rollback-31429f5` (`20c02f16b6e5`).
- Rollback (inside CT132): `git -C /opt/simple-photos reset --hard 31429f5`;
  `docker tag simple-photos-server:rollback-31429f5 simple-photos-server:latest`;
  in the instance dir `docker compose up -d --force-recreate --no-build`;
  web: `rm -rf /opt/simple-photos/web/dist && tar -C /opt/simple-photos/web -xzf $BK/web-dist.tgz`;
  APK: `cp $BK/simple-photos.apk /opt/simple-photos/downloads/`. Migr 043 is one new table
  ⇒ the old binary runs on the new DB. DB restore only if corrupted (stop, move
  `data/db/simple-photos.db*` aside, copy the backup in).
- **Verified 2026-11-26 07:57Z:** box HEAD `13b4e3c` clean, image `20ba0ba5671a` healthy,
  health 200, `/photos/dates/repair{,/undo}` = 401 unauthenticated (route + gate), migr 43,
  counts unchanged (17,553 / 57,419), 5,003 at 1970, 0 repairs, new APK (34,555,928 B),
  watchdog heartbeat probe=200. deploy-fresh's own backup: `/root/sp-deploy-backups/20261126-075440`.
- **Next (owner):** install the APK → Settings → Photo dates → Check → send the counts.
  Apply only on OK. Then web: hard-refresh and confirm the downloads moved off the bottom.
- Applied date repairs (after the owner's OK): Settings → Photo dates → Undo last fix, or
  `POST /api/photos/dates/repair/undo {batch_id, dry_run:false}` per batch (ids in the
  server log line "date repair: applied").

### P1 NOT doing (and why)
- No server-side guess (e.g. upload time) for rows the phone can't supply — a wrong date
  presented as right is worse than an obviously wrong one; owner can decide after the count.
- Not touching server-file rows (Takeout/scan resolver is correct; 1 bad row ≠ a pattern).
- Not reusing `metadata_edit` PUT for the repair — no dry-run, no undo, no batch.

### P1 rollback
P1a/P1c: revert (client-only). P1b: revert; migr 043 is one new table (down drops it).
Applied repairs: `…/repair/undo {batch_id}`, or restore the pre-deploy DB backup.

## 4c. P2 — secure gallery still wrong + make the date repair automatic (owner, 2026-11-26; Tier 2)

### Owner report (2026-11-26, after applying P1 on the S21+)
- "Fixed the issue with regular photos but not in the secure gallery."
- "We don't need a button to fix manually — this process worked, it should be automatic."

### Measured (read-only keyed attach of the live DB, box `13b4e3c`)
- Owner's Apply: 10 batches, **4,900 rows** re-dated 08:01Z, 0 undone.
- Still at 1970: **104 client rows, ALL secure** (the `original_blob_id` rows of secure
  items; 0 clone rows; filenames `tiktok_*.mp4`, `26638257.webp` …) + 1 regular.
- Why missed: the phone's Check walks `encrypted-sync`, which excludes secure photos by
  design (eligibility predicate) ⇒ they were never candidates.
- Why the secure grid looks wrong even with right dates: **neither secure feed returns a
  date and both `ORDER BY gi.added_at DESC`**; both clients keep server order. Items were
  bulk-added 2026-08-07 in the phone's (1970-sorted) order, so add order = the old wrong
  order. Repairing dates alone would not move them.
- Android keeps the Room row of a secured photo (hidden by `excludeSecure`) with its
  `serverPhotoId` and `localPath` ⇒ the phone CAN compute the landed date for them.

### Decisions (mine, 2026-11-26)
- **Secure feeds sort by the photo's date, newest first**, like the main gallery:
  `COALESCE(p.taken_at, op.taken_at, p.created_at, op.created_at, gi.added_at) DESC, gi.id`
  (`p` = server-side clone row, `op` = original). Both feeds also return that value as
  `taken_at`. Only consumer of the old order = smart-album cover ("first = newest"), which
  now means newest by date — same as the regular smart albums. Comments updated.
- **`GET /api/photos/dates/needs-repair`**: the caller's CLIENT rows (`file_path = ''`)
  with `taken_at LIKE '1970-01-01%'`, secure included (ids + dates only — the caller
  uploaded them; the repair dry run already returned dates for any own id). ≤ 2,000 per
  call; the next run takes the rest. Usually empty ⇒ one cheap request per run.
- **Automatic on the phone, no UI:** after each successful backup run, at most once per
  6 h: needs-repair → Room links → MediaStore → `DateRepairPlanner` → apply (chunks of 500,
  `dry_run:false`). Guards kept: server compare-and-set with `expect_taken_at` = the epoch
  string the server just listed (so an auto run can only ever replace a 1970 value — it can
  never fight a manual edit), `protected` server-file rows, undo log (batch ids logged +
  kept in prefs; undo via `POST …/repair/undo`). Phone drops any candidate whose expect is
  not 1970 before sending (second guard, tested). A failure is logged and never fails the
  backup.
- Settings card + `FixDatesViewModel` removed (owner: no button).

### Plan — one commit each
1. **P2a server:** secure feeds ordered by date + `taken_at` field; `needs-repair`
   endpoint. Unit tests + E2E `test_105` (secure order by date; needs-repair lists a secure
   1970 row, not server-file / other user / dated rows).
2. **P2b Android:** auto repair in the backup worker; remove the card; JVM tests (epoch-only
   filter, throttle decision).
3. Deploy (backup first). The first automatic run fixes the 104; verify count → 0 on box.

### P2 progress
- [x] **P2a server.** `SECURE_ITEM_DATE` / `SECURE_ITEM_ORDER` consts used by both feeds
  (+ `taken_at` in each item); `needs_repair` + `GET /api/photos/dates/needs-repair`. Unit
  663/663 (+4), clippy clean. RED: order const back to `gi.added_at DESC` ⇒
  `secure_items_sort_by_photo_date_not_by_when_they_were_secured` fails. E2E `test_105`
  3/3 + test_104 6/6 + test_94 13/13.
- [x] **P2b Android.** `AutoDateRepair` (6 h throttle, epoch-only guard) +
  `DateRepairRepository.autoRepairIfDue` called at the end of `BackupWorker` (try/catch,
  `diag` log ⇒ reaches `/api/admin/client-logs`). Settings card, `FixDatesViewModel`
  and the Android undo DTOs removed. JVM 383/383 (+3); lint = baseline. RED: guard
  weakened to `ms >= 0` ⇒ `only candidates replacing a 1970 value are kept` fails.
  Web: comment + `taken_at?` type only; 372/372, build green.
- Secure-related E2E sweep (13 files): 364 passed, 1 skipped, **8 failed — all pre-existing,
  none about order**: test_21 ×3 + test_41 ×1 already recorded failing on `8b7701f` (§2 F11);
  test_25 ×4 fetch a secure clone's file/thumb WITHOUT `x-gallery-token` ⇒ 401 from the B6
  secure-media gate (`8a1d736`) — same stale-test class as test_10 (fixed in `ae95a0f`). A HEAD
  worktree run was attempted and could not build (gotchas 2026-11-26). → follow-up F13 below.

### Deploy 2026-11-26 #4 (P2, `13b4e3c` → `19e9ac7`+, `-NoWipe -SkipAssets`)
- Backup (verified: integrity ok, counts = live: 17,553 photos / 57,419 blobs / 12 refresh /
  migr 43 / 105 at 1970 / 4,900 repairs): CT132 `/root/sp-deploy-backups/p2-20261126-084738/`
  — keyed `sqlcipher_export`, APK, `web-dist.tgz`, `SHA256SUMS`. Old image tagged
  `simple-photos-server:rollback-13b4e3c` (`20ba0ba5671a`).
- Rollback (inside CT132): `git -C /opt/simple-photos reset --hard 13b4e3c`;
  `docker tag simple-photos-server:rollback-13b4e3c simple-photos-server:latest`;
  instance dir `docker compose up -d --force-recreate --no-build`; web
  `rm -rf /opt/simple-photos/web/dist && tar -C /opt/simple-photos/web -xzf $BK/web-dist.tgz`;
  APK `cp $BK/simple-photos.apk /opt/simple-photos/downloads/`. No schema change.
- Automatic repairs it applies: `POST /api/photos/dates/repair/undo {batch_id, dry_run:false}`
  (batch ids in `taken_at_repairs`, the server log, and the phone's client log
  "Automatic date repair").

- **Verified 2026-11-26 08:51Z:** box HEAD `e6e111f` clean, image `e3fa7fb14668` healthy,
  health 200; repair / needs-repair / undo = 401 unauthenticated; counts unchanged
  (17,553 / 57,419 / migr 43 / 105 at 1970 / 4,900 repairs); **104 secure originals at 1970
  — expected until the new APK's first backup run**; APK 34,534,450 B. Log ERRORs seen are
  the known #46/#49 "no decodable video stream" rung retries, unrelated.
- **Next (owner):** install the APK, let one backup run. Then on the box: secure rows at 1970
  → ~0 (any left = file no longer on the phone), and the phone's client log carries an
  "Automatic date repair" line with the counts and batch ids.

### P2 NOT doing (and why)
- Not fixing test_25's missing gallery token here (F13, separate test-only commit).

### Follow-ups
- **F13** DONE in `6d16002` (token added while rewriting test_25 to the move contract). Was: test_25 ×4 download secure clones without `x-gallery-token` (stale since B6 `8a1d736`); add the token like `ae95a0f` did for test_10. Test-only.
- No server-side guess for secure rows whose phone file is gone (same reason as P1).
- No client-side re-sort of secure items — server order stays the single contract.
- Not touching the 1 regular 1970 row by hand; the automatic run will take it if linked.

## 4d. S — secure albums MOVE photos instead of copying them (owner, 2026-11-30; Tier 2)

### P2 verified on the box (2026-11-30 22:10Z, read-only)
Secure originals at 1970: 104 → **0** (automatic batch `dd1f0343…`, 104 rows, 11-26 08:51Z);
phone logs "Automatic date repair" every ~6 h through 11-30; regular rows at 1970: 1. N2: up 4
days, restarts 0, 656 heartbeats, **no ANOMALY**. One AndroidCrash 11-26 09:34Z (message
body empty — "Uncaught exception"); not investigated.

### Owner answers (2026-11-30)
- N3 slow secure scrolling: **both clients**. N5: the **app** biometric toggle is off.
- Deploys: **deploy when verified**, same backup/rollback procedure as P1/P2, report after.
- Secure copies: "secure albums shouldn't store a 2nd copy, they should just be moved there
  … let's fix this."

### Measured (read-only keyed attach, box `e6e111f`)
- 11-26 09:xx the owner secured 8,035 photos (main secure album now 11,246 items). That one
  batch wrote 8,092 blobs whose `client_hash` already existed (byte-identical ciphertext).
- Whole library: **11,362 clone blobs / 11,421 memberships / 36,913 MB of duplicate
  ciphertext.** 100% are phone byte-copies (clone `blobs` row, no clone `photos` row,
  `gi.encrypted_blob_id` = clone); **0 server-side clones**. For all 11,421: the original
  `photos` row exists, its `encrypted_blob_id` blob exists, and `client_hash` equals the
  clone's ⇒ every clone is *provably* redundant.
- **11,421/11,421 rows carry `gi.encrypted_thumb_blob_id` = the ORIGINAL's thumbnail blob**,
  and `remove_gallery_item` deletes that id ⇒ (suspicion, RED pending) removing any of them
  from the secure album deletes the original's thumbnail.
- Second suspicion: a server-side clone, once encrypted, dedups onto the original's
  `encrypted_blob_id` (Z1f docs); `remove_gallery_item` deletes the clone row's
  `encrypted_blob_id` ⇒ deletes the original's bytes. 0 such rows live; RED pending.
- No backup servers configured (0 rows). Disk: CT132 rootfs 68%; blobs on the SMB vault.

### Decisions (mine, 2026-11-30) — recorded in decisions.md
- A membership row gets `storage_mode` (`'clone'` legacy default | `'moved'`). A moved row
  points at the original: `blob_id = original_blob_id = <photo id>`, `encrypted_blob_id` and
  `encrypted_thumb_blob_id` NULL, so the published blob/thumbnail resolve LIVE through the
  photo row (`SECURE_ITEM_CLONE_JOIN` already joins `p` on `gi.blob_id`) and follow any later
  re-encrypt / heal that repoints the photo.
- Remove of a moved row = drop the membership, never touch bytes. Fail closed: the
  destructive (clone) branch never deletes a blob that any `photos` row other than the clone's
  own references.
- A secured original can no longer be destroyed behind the album's back: trash / blob delete
  of a secured id → 409; plus a DB trigger net (BEFORE DELETE ON photos when a moved
  membership names it → ABORT).
- Legacy clones are reclaimed by an admin job, dry-run by default; a clone's file is MOVED to
  a quarantine dir (not deleted) and its row/values go to an undo log; a separate purge
  empties the quarantine only after the owner has looked.

### Plan — one commit each, in order
- [x] **S1 fix(secure): removing from a secure album never deletes the original's bytes or
  thumbnail.** DONE: `clone_destroy_plan`; unit 666/666 (+3), RED by neutering = 2 fail
  (`["C","T"]`, `["C","E","T3"]`); E2E test_106 RED on HEAD binary (thumb **404**), green
  after; test_94 + test_73 green (21 passed). Extract the destroy-set computation into a pure-ish helper; exclude any blob a
  non-clone `photos` row references. RED: unit test with the live shape (gi thumb = original
  thumb) + the dedup'd server-side shape.
- [x] **S2 feat(secure): secure albums move photos instead of copying them.** Migr 044
  (`storage_mode`, trigger, reverse documented + tested). `add_gallery_item` writes moved rows,
  returns `new_blob_id` = the published id; adoption copies `storage_mode`; remove/move/listing
  honour it; 409 guards in `soft_delete_photo` / `soft_delete_blob` / `blobs::delete`.
  Unit + E2E (new `test_106_secure_move.py`; adapt clone-asserting sites in test_06/09/94 only
  where they assert the copy itself).
- [x] **S3 fix(backup): replicate moved secure items.** Primary sends originals' rows/blobs
  for moved memberships + `storage_mode`; backup receive skips the retroactive purge for moved
  rows and hides them like the primary. Gate: test_10 / test_13 secure cases.
- [x] **S4 web:** `secureAdd.ts` — no IDB "clone" entry when the id is unchanged; wording.
  Android ignores `new_blob_id` (verified: `SecureGalleryViewModel` only counts successes) ⇒
  no Android change expected; verify the secure viewer downloads the published id with token.
- [x] **S5 feat(admin): reclaim legacy secure clones.** `POST /api/admin/secure/reclaim-clones`
  `{dry_run:true}` default → counts + bytes; apply in batches, per clone: original row + blob
  exist, `client_hash` equal, original file present on disk — else skip (logged); txn repoints
  every membership of the clone, logs old values (migr 045 `secure_clone_reclaims`), deletes
  the clone row; file → `<storage>/.reclaimed/<batch>/`. Undo endpoint by batch. Purge
  endpoint (dry-run default) deletes quarantined files. Guard tests: empty/unknown batch
  refused; mismatched hash skipped; missing original skipped.
- [x] **S6 deploy** (backup + rollback written first) → dry-run on live → quote counts to the
  owner → apply → verify both clients show the secure albums → purge after owner OK.

### S progress (2026-11-30/12-01)
- [x] **S2+S3+S4 land as ONE commit** (S2 alone left the backup E2E red; never commit red).
  - Migr 044 had to REBUILD `encrypted_gallery_items`: `blob_id REFERENCES blobs(id) ON DELETE
    CASCADE` made a moved row (blob_id = photo id) an FK violation, and pinning blob_id to the
    original's blob instead would let a blob delete cascade the photo out of the album. Rebuild
    verified with python sqlite3 against 001..043: every index/trigger identical, rows kept.
  - Trigger user-exists clause: the cascade test passed WITHOUT it (SQLite cascades galleries
    before photos on this schema) — so a direct test (`the_trigger_stands_aside_once_the_owner_is_gone`)
    was added and went RED without the clause.
  - Adopt response returned `donor.blob_id` (a photo id) — caught by test_106; both paths now
    return the published id via `published_blob_id_of`.
  - S3: backup receiver's `gallery-placeholder` row under a real blob id made the backup claim the
    blob, so the primary never sent it (test_06 404). Placeholder removed (FK gone);
    `storage_mode` travels both ways (`normalize_storage_mode`: absent ⇒ clone, unknown ⇒ moved).
  - S4: web `secureCacheEntry` (pure, RED-checked: 2 fail without the moved branch). Android:
    no change — OkHttp interceptor adds `X-Gallery-Token` to every request once unlocked.
  - Stale clone-design asserts rewritten to the move contract: test_94 ×3, test_73 ×1,
    test_10 ×2 (now prove encryption by decrypting), test_25 ×4 (+ F13 token fix).
- [x] **S5** `maintenance/secure_reclaim.rs` + migr 045, reusing F1's quarantine (`quarantined_blobs`,
  reason `secure_clone`). Unit: classify ×16 cases, dry run, confirm refusals, apply, undo exact,
  short/missing original kept, backup-mode refusal, purge refuses non-secure runs.

### S6 deploy plan (written before the deploy)
- Backup (inside CT132): keyed `sqlcipher_export` of the live DB + integrity + counts incl.
  `encrypted_gallery_items` by storage_mode, APK, web-dist.tgz, SHA256SUMS; tag the running image
  `simple-photos-server:rollback-e6e111f`. Deploy `deploy-fresh.ps1 -NoWipe -SkipAssets`.
- Verify: box HEAD, migr 45, gi rows 11,421 all `clone`, trigger present, health 200, secure feed
  unchanged (spot: published ids = clone ids), reclaim DRY RUN only → expect 11,362 candidates.
- **Rollback A (while `SELECT COUNT(*) FROM encrypted_gallery_items WHERE storage_mode='moved'` = 0):**
  image `rollback-e6e111f` + `git reset --hard e6e111f`; schema 044/045 may stay (old binary never
  reads them; `set_ignore_missing`). **Rollback B (any moved row exists):** an old binary's removal
  deletes the original's files/blobs BEFORE the trigger stops its photos DELETE ⇒ old image + restore
  the keyed DB backup (secure adds made after the deploy revert to un-secured; uploads after the
  deploy lose their rows). Never run the old binary against moved rows.
- **Reclaim apply** only after: owner OK on the dry-run counts, and a second keyed DB backup.
  Undo = `POST /api/admin/maintenance/secure-clones/undo {run_id, apply:true}` until purge.
  Purge (the only unlink, 36.9 GB) only after the owner has looked at both clients.

### Deploys 2026-12-01 (S1..S5 + N5)
- **#1** `e6e111f` → `08eb265` (`-NoWipe -SkipAssets`, APK with N5). Backup
  `/root/sp-deploy-backups/s-20261201-001206/` (integrity ok, counts = live: 17,565 photos /
  65,556 blobs / migr 43 / gi 11,421 / 11,362 clones); image `rollback-e6e111f` (`e3fa7fb14668`).
- **#2** `08eb265` → `d568afc` (server only: reclaim dry-run query 300 s+ → 2 s). Backup
  `/root/sp-deploy-backups/s-20261201-003528/` (migr 45, counts = live); image `rollback-08eb265`.
- **Verified 00:39Z:** HEAD `d568afc` clean, image `30822c1dc46e` healthy, health 200, migr 45,
  gi 11,421 all `clone`, protect trigger present, egi triggers 3 / indexes 4, reclaim route 401
  unauthenticated, secure originals at 1970 = 0, counts unchanged.
- **Reclaim dry run, read-only SQL mirror of the endpoint on live:** 11,362 candidates /
  11,421 memberships / 36,827 MB; 0 kept for any reason. Apply-time file check (stat, read-only):
  11,362/11,362 originals present at exactly the clone's size; 0 clone files missing. Vault 51%.
- Rollback A valid while 0 `moved` rows: `docker tag simple-photos-server:rollback-e6e111f
  simple-photos-server:latest` + `git -C /opt/simple-photos reset --hard e6e111f` + compose
  `up -d --force-recreate --no-build`; web/APK from the backup dir. Rollback B otherwise (§S6 plan).
- **Reclaim APPLIED 2026-12-01 00:52–00:55Z** (owner OK). Backup first:
  `/root/sp-deploy-backups/s-20261201-004120/` (counts = live); endpoint dry run = SQL mirror
  (11,362 / 11,421 / 38,616,349,561 B). 12 batches, 0 skipped / 0 failed. Verified: gi 11,421 all
  `moved`; 11,421/11,421 publish the original's blob AND thumb; 0 originals missing; 0 clone rows
  left in `blobs` (65,556 → 54,194); quarantine 11,362 files / 37 GB; health 200; no ERROR.
  Run ids (undo each: `POST /api/admin/maintenance/secure-clones/undo {run_id, apply:true}`):
  c7d4bf50-198d-4aa2-a709-fb20fcef3983, 72fd178d-9850-4ac6-83bb-f01b860d87be,
  923150eb-84ce-4192-b633-0cbae50dba37, fdd175a2-bfdf-4a64-89a0-8a6524862b5f,
  7a386b82-644b-4150-888b-ed2d30c094b3, f7e154d8-b459-4f3c-98a7-4dcf7393d13a,
  05e86311-b7e7-40ea-9110-8fb1172efef1, b761ccd0-3792-4165-be91-cd7d1a21bb3e,
  aa1b231d-7123-4798-b585-6a697ba0d2d1, 818e9cdc-dbef-4e5c-8b58-1d40fe46f7ea,
  31d89200-86af-4412-9ecc-9e52fb4d2870, 8f37bf75-913a-4a83-a271-c9713fcbb4f8.
  **Rollback is now B only** (moved rows exist): undo runs first, or old image + DB restore.
- **Owed:** owner checks secure albums on phone + web → purge (per run, `confirm_count` = rows,
  the only unlink; frees 37 GB). Device: N5 (toggle off ⇒ no secure prompt).
- **Purge 2026-11-30 (owner: "checked, purge all 12").** Pre-purge proof (read-only, box
  `d568afc`): quarantine holds exactly the 12 runs above (11,362 rows / 38,616,349,561 B, all
  `secure_clone`); 11,362/11,362 originals on disk at the clone's exact size, each with ≥1
  `moved` membership; 0 quarantine files missing; 0 ids live again. Blast radius: unlinks the
  11,362 quarantined clone files + their `quarantined_blobs` rows; nothing in `blobs`/`photos`/
  `encrypted_gallery_items` changes. **Undo after purge: none for the copies** — recovery is the
  originals (identical bytes, same client_hash, verified at apply) + DB backup
  `/root/sp-deploy-backups/s-20261201-004120/`. Method: one run per call, endpoint dry run first
  (rows/bytes must equal the line above), then `apply` with `confirm_count`.
  **DONE 2026-12-01 01:02–01:10Z:** 12/12 runs, purged 11,362 / skipped_live 0 / failed 0;
  each run's endpoint dry run matched exactly before apply. Verified after (read-only):
  `quarantined_blobs` 0, quarantine files 0; gi 11,421 all `moved`; 11,362/11,362 moved
  originals + thumbs on disk; photos 17,565 / blobs 54,194 unchanged; health 200; no ERROR.
  S is closed. Run ids above are now dead (undo returns nothing).

### S NOT doing (and why)
- Not replicating moved originals' `photos` rows to a backup (the backup keeps parity with the
  clone era: membership + encrypted blob/thumb, no photo row). → F14.
- Not fixing `backup_list_blobs` hiding secure blobs from the primary's delta (they are re-sent
  each sync; pre-existing for clones). → F15.
- Not changing secure **encryption** (phone blobs are already client-encrypted; the clone was
  a byte copy, so moving changes no confidentiality property).
- Not N3 (slow secure scrolling) inside S — measured separately after S, since S changes the
  rows N3 reads.
- No Android change unless S4's check finds one.

### S blast radius / rollback
- Migr 044 adds a column (default `'clone'`) + trigger: reverse = `DROP TRIGGER`; column stays
  (harmless to the old binary, which never reads it). Binary rollback is safe ONLY before S5
  apply — after reclaim, an old binary's remove would treat a moved row as a clone and
  destroy the original. ⇒ S5 apply waits until S2 has run on the box without rollback.
- S5 apply touches 11,421 membership rows + 11,362 clone files (36.9 GB). Undo = undo endpoint
  (files back from quarantine + rows from the log) until purge; after purge, the keyed DB
  backup + the original blobs (which hold identical bytes) are the recovery path.

## 4e. N3 — secure albums load slowly while scrolling (owner, both clients; Tier 2)

### Measured 2026-11-30 (read-only: keyed `mode=ro` attach + live GETs with .env creds, box `d568afc`)
- **Not double encryption.** Every secure row (11,421, all `moved`) publishes the ORIGINAL's
  blob + thumb; 0 NULL thumbs, 0 thumb ids without a `blobs` row.
- **Server is fast:** thumb GET median TTFB 8 ms (photo) / 17 ms (gif); 60 tiles sequential
  1.1 s, ×6 parallel 0.64 s. All secure media is `no-store`.
- **Album open is heavy:** aggregate feed 6.3 MB JSON / 11,362 items (0.5 s); main album's own
  list 6.0 MB (0.5 s); clients ALSO fetch every album's full list just to draw its cover (N+1).
- **The secure section is GIF-heavy:** 2,702 GIFs (24%) vs 60 in the rest of the library.
  Web grid loads the FULL GIF for every GIF tile whose thumbnail is not animated — secure tiles
  never know the thumb mime (`thumbnailMimeType` came from the deleted IDB row) ⇒ ALL 2,702 do.
  Sample of 5 full GIFs: 12.8 MB, 0.4, 0.1, 24.0, 2.9 MB. Revoked on unmount ⇒ refetched on
  scroll-back.
- **Server-made GIF thumbnails are bloated:** secure 1,389 avg 4.2 MB (max 47 MB for a 29 MB
  350×196 source); regular 48 avg 1.2 MB; phone-made GIF thumbs 38 KB. Cause
  `photos/thumbnail.rs::generate_gif_thumbnail_ffmpeg`: `scale=512:512:…decrease` UPSCALES
  small GIFs, no palettegen, no size guard. Photo/video thumbs are normal (43 KB / 18 KB).
- **Clients (code read):** web — no download limiter, no in-flight dedup, a download that
  finishes after its tile unmounts is thrown away, failure fallback hits
  `/photos/{blobId}/thumbnail` (always 404). Android — NO cache at all (every scroll-back
  re-downloads + re-decrypts), no limiter, full-size `decodeByteArray`, and a tile whose thumb
  fetch fails falls through to downloading the FULL blob into the heap.

### Owner answers (2026-11-30)
- GIFs in secure grids **fully animate, no size cap** — "they work fine in regular albums".
- Regenerate the ~1,437 bloated existing GIF thumbs as a **later step**, guarded like S5.

### Decisions (mine, 2026-11-30)
- Make secure tiles cost what regular tiles cost; do not change secure encryption.
- **No plaintext secure bytes persisted on either device.** Caches are in-memory, bounded,
  and cleared on lock/logout. (A ciphertext disk cache is possible later; not needed to fix
  scroll-back within a session.)
- Animated-thumb detection is a client sniff of the decrypted thumb (`GIF8`), not a new
  server field: it is what the bytes ARE, and it needs no migration.
- Full-GIF loads are ordered, not capped: ≤2 in flight, kept in an LRU (not revoked on unmount).
- Covers come from `GET /galleries/secure` (one query), not N full item lists.

### Plan — one commit each, in order
- [x] **N3a feat(secure): `GET /galleries/secure` returns each album's cover.** DONE `29d6449`:
  unit 689/689 (+2, RED by `rn = 2`), E2E test_106 6/6; cover query 0.26 s on a live copy. `cover_blob_id`,
  `cover_thumb_blob_id`, `cover_media_type`, `cover_crop_metadata` via the same
  publish COALESCE as the item feeds (newest by `SECURE_ITEM_DATE`). Test: E2E list has the
  cover of a moved row = the original's thumb.
- [x] **N3b fix(thumbs): animated GIF thumbnails never upscale and never outgrow their source.**
  DONE. Experiment on copies of 13 live GIFs (container ffmpeg 7.1): re-encoding barely shrinks a
  GIF already small in pixels (31 s @ 25 fps stays 10–16 MB whatever the flags), so a STATIC
  fallback was rejected — it would stop Android's regular grid animating server GIFs (it plays the
  thumb). Shipped: `min(iw,512)` (never upscale), `fps=15` only when the source is faster (a
  blanket cap duplicated frames: 14.3 fps source grew 2.4×), palettegen/paletteuse, opaque frames
  (June loop-wrap void), and **if the re-encode is not strictly smaller, the source GIF IS the
  thumb**. Static image-crate fallback no longer upscales. Unit 695/695 (+6, real ffmpeg); RED on
  the old graph: 43 KB GIF → 1.4 MB thumb.
- [x] **N3c fix(web): secure tiles load like regular tiles.** DONE `0308e73`: FetchQueue(6) +
  dedup + keep-after-unmount; thumb sniff (`gifSniff.ts`); full GIFs FetchQueue(2) + byte-budget
  `fullGifCache`; covers from N3a; no 404 fallback; lock forgets secure thumbs + GIFs (lock
  generation stops in-flight results coming back). Vitest 404/404 (+43); RED by neutering
  secureMedia = 3 fail. **Browser check owed at N3e.**
- [x] **N3d fix(android): secure tiles cache, throttle, and never pull a full blob.** DONE:
  `SecureThumbCache` (decrypted BYTES LRU, ≤ heap/8 or 64 MB, 4 permits — OkHttp already caps 5/host,
  so the cache leaves one for the viewer; dedup; unstarted loads cancelled when every tile left;
  started ones cached) owned by the screen-scoped VM, closed in `onCleared` (= lock). Tier-3 full
  blob removed. Decode moved OFF the main thread (it ran in `LaunchedEffect` = UI thread) with
  `inSampleSize` ≤ 768 px. Covers from N3a. `loadItems` no longer logs one line per item (11k).
  JVM 399/399 (+13); RED: no cache-hit ⇒ 4 fail. Lint = baseline (1 NavGraph error, 127 warn).
- [x] **N3e deploy** (same backup/rollback as S), then re-measure on the box.
  **Plan (written before the deploy, 2026-12-01):** box `d568afc` → `c41659e`+docs. No migration,
  no data change: N3a adds response fields, N3b only affects NEWLY generated GIF thumbs, N3c/N3d
  are clients. Backup inside CT132 (`backup_s.sh` shape, dir `n3-<ts>`): keyed `sqlcipher_export`
  + integrity + counts, APK, web-dist.tgz, SHA256SUMS; tag `simple-photos-server:rollback-d568afc`.
  Deploy `deploy-fresh.ps1 -NoWipe -SkipAssets` (builds web + APK). Verify: box HEAD, health 200,
  migr 45 unchanged, counts unchanged, `GET /galleries/secure` has `cover_*` (main album cover =
  its first feed item), no new ERROR. Re-measure with `n3_timing.ps1`.
  **Rollback:** `docker tag simple-photos-server:rollback-d568afc simple-photos-server:latest` +
  `git -C /opt/simple-photos reset --hard d568afc` + compose `up -d --force-recreate --no-build`;
  web-dist + APK from the backup dir. Safe with `moved` rows: d568afc IS the post-S binary.
  Never older than d568afc.
  **DONE 2026-12-01 07:09Z** `d568afc` → `5232824`. Backup `/root/sp-deploy-backups/n3-20261201-070038/`
  (integrity ok, counts = live: 17,566 photos / 54,196 blobs / migr 45 / gi 11,421 all `moved`);
  image `rollback-d568afc` (`30822c1dc46e`). Verified: HEAD clean, image `7fcb17779718`, health 200,
  counts unchanged, 0 ERROR / 0 WARN. Re-measure: album list 1.6 KB / 138 ms carries covers, and
  all 6 covers = their album's first tile (was: 6+ MB of per-album lists per open); thumb GETs
  unchanged (8/17 ms). Pre-deploy E2E slice: 159/160, the 1 = test_41 known-red, fixed `5232824`.
  **Owed: owner checks both clients** (scroll, scroll-back, GIF autoplay, covers).
- [x] **N3f feat(admin): regenerate oversized GIF thumbs** — `POST /api/admin/maintenance/gif-thumbnails`
  (+ `/undo`, `/purge`), migr 046 `gif_thumb_regens`. Key = `crypto::load_wrapped_key` (same as the
  startup thumbnail repairs); envelope extracted to `encrypt_thumb_envelope` (one definition).
  Per photo: N3b generator from `file_path` → encrypt → only if STRICTLY smaller: new blob, one
  tx (re-prove, CAS repoint, F1 `referenced_by_any`/`path_used_elsewhere` on the old id, log,
  old row → `quarantined_blobs` reason `gif_thumb_regen`), old file → `.quarantine/<run>/`.
  The plaintext `.thumbnails/<id>.thumb.gif` cache is REPLACED, not quarantined (derived from the
  untouched source). Undo = old thumb back; new blob becomes an F1 orphan. Unit 707/707 (+12,
  real ffmpeg + decrypt; RED: no not-smaller guard ⇒ fail); E2E test_108 3/3.
  **Live dry-run mirror (read-only, 2026-12-01):** 1,412 candidates / 5,620 MB of thumbs / 3,564 MB
  of sources, 0 referenced elsewhere, 0 foreign, 1,412/1,412 sources on disk; scan 0.9 s.
  **N3f deploy plan (written before it):** server only (`-NoWipe -SkipAssets -SkipAndroid
  -SkipWebBuild`), box `5232824` → `abacf03`+docs. Migr 046 ADDS a table (no data change). Fresh
  backup `n3f-<ts>` + tag `rollback-5232824`. Rollback: that image + `git reset --hard 5232824`;
  046 may stay (`set_ignore_missing(true)`, `db.rs:138`; old binary never reads it). Verify: migr 46,
  counts unchanged, health, 0 ERROR; then the ENDPOINT dry run must equal the mirror (1,412).
  **Apply waits for the owner** (rewrites 1,412 photo rows' thumb ids; old blobs to quarantine).
  **Deployed 2026-12-01 07:19Z** `5232824` → `7212906`. Backup `/root/sp-deploy-backups/n3f-20261201-071651/`
  (counts = live, migr 45); image `rollback-5232824` (`7fcb17779718`). Verified: migr 46, counts
  unchanged, health 200, 0 ERROR/WARN. **Endpoint dry run = mirror: 1,412 / 5,620 MB, 179 ms.**
  Apply method (once OK'd): scratchpad `n3f_api.ps1 -Mode apply -ExpectCandidates 1412 -Limit 25
  -MaxBatches N` — each batch re-runs the dry run and confirms ITS count, stops on any
  failure/change. ~ffmpeg per GIF ⇒ run a first batch of 25, check both clients, then the rest.
  Undo per run: `POST .../gif-thumbnails/undo {run_id, apply:true}`; purge per run after the owner looks.

  **Apply 2026-12-01 (owner OK, this session):** fresh backup `/root/sp-deploy-backups/n3f-apply-20261201-072549/`
  (integrity ok, counts = live, regens 0). Batch 1 run `54cde101-696d-4a45-9b53-ab003af05bdb`: 20 regenerated
  (485.7 → 205.6 MB), 5 not smaller, 0 failed. Verified: 20 repointed, 20 new blob files = row size, 20 old in
  quarantine with files, 20/20 cache GIFs decode (ffprobe in the container: native size, 128–468 frames).
  **Batch 2 STOPPED by the script's own count guard** — dry run still 1,412 (not 1,387): see N3g.
- [x] **N3g fix(admin): GIF-thumb regeneration converges.** BUG (found live, nothing written): a
  candidate is any server GIF whose thumb is > 256 KB, ordered biggest first. A regenerated thumb
  (live avg 10 MB — full animation, owner's call) and a "not smaller" one stay candidates, so every
  later batch re-picks the same biggest photos, re-encodes them, reports `not_smaller`, and never
  reaches the rest; `remaining` (= candidates − batch) claims progress that isn't there. The unit
  test "a second pass finds nothing" passed only because its regenerated thumb was < 256 KB.
  **Fix:** migr 047 `gif_thumb_kept (thumb_blob_id PK, photo_id, size_bytes, reason, kept_at)`
  — additive; reason `not_smaller` | `source_missing`. A photo is not a candidate when its CURRENT
  thumb id is a non-undone `gif_thumb_regens.new_thumb_blob_id` or is in `gif_thumb_kept`. Keyed on
  the thumb id, so an edited/replaced thumb is eligible again, and an undone run's photos are
  eligible again. Dry run reports `kept_done`. Test (RED first): `min_bytes = 0` ⇒ after one apply,
  the dry run has 0 candidates for both a regenerated and a not-smaller photo.
  **Deploy:** server only, same procedure as N3f (fresh backup + `rollback-7212906` tag; migr 047
  stays harmless on rollback). Then dry run must = 1,412 − 25 = 1,387, and resume the apply.
  **DONE 2026-12-01.** `0fae15f` deployed 07:45Z (backup `/root/sp-deploy-backups/n3g-20261201-074140/`,
  image `rollback-7212906` = `535bf550d8ac`; migr 47, counts unchanged, 0 ERROR/WARN). Dry run 1,392
  (not 1,387: the old binary never recorded batch 1's 5 not-smaller). Apply: 14 batches of 100, 0 failed,
  0 changed, converged to **0 candidates**. **Totals (15 runs): 1,015 regenerated, 4,459 → 2,389 MB;
  397 kept not-smaller.** Verified on the box: 1,015 repointed, 1,015 new files = row size, 1,015 old
  rows+files in quarantine, 0 old ids live/referenced, 1,015/1,015 cache GIFs decode, health 200.
  Run ids: `SELECT DISTINCT run_id FROM gif_thumb_regens` (also scratchpad `n3f_apply_rest2.log`).
  **Owed:** owner looks at secure GIF tiles on both clients → then purge the 15 runs (4.46 GB in
  `.quarantine/`), one run at a time with its confirm count. Undo per run until then.

### N3 NOT doing (and why)
- Android `HttpLoggingInterceptor` at HEADERS for every request, release builds too — app-wide,
  not secure-specific; flagged, not changed here.
- No pagination of the secure feed: 0.5 s server-side; the cost was the N+1 covers + per-tile
  work. Revisit only if re-measure after N3e says otherwise.
- No plaintext thumbnail persistence (IDB / disk) for secure items — confidentiality.
- No change to `no-store` on secure media — same reason.

### N3 rollback
N3a adds response fields (old clients ignore them); N3b only affects newly generated thumbs;
N3c/N3d are client-only. Rollback = previous image + web bundle + APK (S rollback procedure).
N3f has its own undo (quarantine) — designed with it.

## 4f. Owner batch 2026-12-01 — secure library redesign + rename + GIFs + discover speed (Tier 2)

### Owner report (2026-12-01, verbatim intent)
1. **L** Secure section is confusing. Wanted: Google-Photos-Locked-Folder flow — import from the
   regular gallery/albums INTO "Secure Gallery" (always present), then add from Secure Gallery
   into custom secure albums.
2. **L** Secure smart albums can't add selected photos to another secure album.
3. **L** No trash icon on every secure album tile; open/select the album → Delete there.
4. **Q** Selecting media in secure albums lags before the item shows selected. (Android)
5. **G** GIFs autoplay by default everywhere — every grid + viewer, both clients.
6. **D** Pets/Memories/Trips take 5–10 s to appear on the Albums tab ("no cache, rescans").
7. **R** Android: renaming a person/pet — Save does nothing, the dialog stays up.

### Owner answers (2026-12-01, session start)
- Removing from a custom secure album, or deleting the album ⇒ photo **stays in Secure Gallery**.
  Only "Move out of Secure" returns it to the main gallery.
- GIFs: **grid + viewer**, everywhere (accepts the extra data).
- Selection lag + GIF complaints are on **Android**.
- Phone APK version unknown (may predate the 10:02Z N7/N10 APK) ⇒ D/G need a re-check on the
  current APK before blaming new code.

### Measured (code read, 2026-12-01)
- **R:** `rename_*_cluster` → `tagging::rename_cluster_tags` loops per photo with ≥2 autocommit
  writes each on the write pool (fsync each, queued behind AI writes) ⇒ a large cluster = many
  seconds to minutes. The dialog closes only in `onDone` AFTER the request and shows no progress ⇒
  "Save does nothing". Also `ApiService.rename*Cluster` return `Response<Unit>`, which does NOT throw
  on 4xx/5xx ⇒ a server error is reported as success.
- **L:** secure state today = "has any `encrypted_gallery_items` row"; "Secure Gallery" is a derived
  smart album (`secure-smart-all`), hidden when empty. Imports go into a custom album. Removing an
  item / deleting an album un-secures (unless another album holds it). Multi-album adoption
  (`add_gallery_item` "Adopted existing clone") already exists; all live rows are `moved`.

### Decisions (mine, 2026-12-01) — recorded in decisions.md
- **L: a real per-user library gallery** — `encrypted_galleries.kind` = `'album'|'library'`
  (migr 048), deterministic id `lib-<user_id>` (primary and backup agree; backup upsert can't
  collide) + unique partial index (one library per user). Invariant: **every secured photo has a
  library membership**; album memberships are extra rows (existing adoption path).
  - add to an album ⇒ also ensures the library row (same transaction).
  - remove from an album / delete an album ⇒ drops album rows only; photo stays secure.
  - remove from the library ("Move out of Secure") ⇒ removes every membership of that photo.
  - library can't be deleted/renamed (409); list endpoints always return it (created on demand).
  - Secure smart albums (Photos/GIFs/Videos/Audio) = filters over the LIBRARY (aggregate feed
    returns library rows, one per photo). Their "remove" = Move out of Secure.
  - Rejected: keeping Secure Gallery derived (deleting an album would still un-secure — the
    opposite of the owner's answer); a separate `secure_photos` table (second source of truth
    alongside memberships, every gate would need both).
- **R:** server rewrites tags set-based inside ONE `begin_write` transaction; Android checks
  `Response.isSuccessful`, shows "Saving…" with Save disabled, closes on success, keeps the dialog
  open with the error on failure.
- **D:** measure first (endpoint latency on the box + handler cost). Clients keep the last lists
  (stale-while-revalidate) so the tab paints instantly — whatever the server fix is.

### Plan — one commit each, in order
- [x] **R1 server:** `214b7d5`. set-based person/pet tag rename in one transaction. RED: E2E/unit — rename a
      cluster of N photos ⇒ tags correct, other clusters' tags untouched, single tx.
- [x] **R2 android:** `6e5f532`. rename checks the HTTP status; dialog has saving/error states. JVM +
      Robolectric test: failing response ⇒ dialog stays with error; success ⇒ closes.
- [x] **L1 server:** `f84c6c6`. migr 048 (`kind`, unique partial index, backfill library rows for every
      secured photo — one per canonical original, cloned verbatim from a donor row) + handlers
      (list/ensure, add-ensures-library, album remove = membership only, library remove =
      un-secure everywhere, library delete/rename refused, aggregate = library rows) + backup
      replication carries `kind` (old primary ⇒ default `album`). Migration reverse written and
      RUN in a test first. E2E: test_06/test_105 additions.
- [x] **L2 web:** `6e63d7a`. Secure tab = Secure Gallery tile pinned first (+ Import), smart albums, then
      albums (+ New). Secure Gallery/smart views: select ⇒ Add to album / Move out of Secure.
      Album view: Add photos picks FROM Secure Gallery; select ⇒ Remove from album / Add to
      album; album menu ⇒ Rename / Delete (confirm states count + "photos stay in Secure
      Gallery"). No per-tile trash icon.
- [x] **L3 android:** same shape as L2. Concretely (2026-12-01, session 2):
      - `data/SecureLibrary.kt` (pure, JVM-tested) = web `secureLibrary.ts`: `split`, `viewKind`,
        `addableToAlbum`, plus `removalVerdict` (library/smart ⇒ Move out of Secure, album ⇒
        un-file, no library ⇒ legacy Z1e count path).
      - VM: smart albums + "add from" pool read the LIBRARY feed when the server lists one
        (aggregate feed only on a pre-048 server); unlock loads galleries BEFORE that feed;
        `addFromLibrary` replaces the #31 move picker (album→album move is now just an add);
        add targets exclude the library.
      - List: Secure Gallery card pinned first, smart albums, Albums (+ New). No per-tile trash.
      - Detail: library ⇒ Import (regular-gallery picker); album ⇒ "Add photos" from Secure
        Gallery + overflow "Delete album" (count prompt). Selection: Add to album + Remove
        from album / Move out of Secure (verb per view).
      - NOT doing: secure-album rename — no server endpoint and no web UI ever existed; the
        "Rename" in L2's line above was never built on web either. Separate request if wanted.
- [x] **Q android:** `e92bfab`. measure the selection lag (Robolectric recomposition count / trace) then fix.
- [x] **G android:** GIFs animate in every grid (main, albums, smart, secure) + viewer; web
      re-checked grid-by-grid for any grid not using `ThumbnailTile`.
      Measured (code read, session 2): viewer already animates (decodes full bytes). A grid tile
      animates only with a local file or a `.gif` thumb (`saveThumbnailToDisk` names by magic);
      phone-uploaded GIFs have JPEG first-frame thumbs (N10) ⇒ still wherever the local file is
      gone. Search + Trash + People/Pets/Memories/Trips never try the local file at all.
      Plan (mirrors web `ThumbnailTile`'s `needsFullGifLoad`):
      - pure `GifTileSource.resolve(...)` → Local / AnimatedThumb / NeedsFull / NotGif (JVM test);
      - `FullGifCache` (Hilt singleton, entry point like `GalleryRowHeight`): decrypt the full GIF
        ONCE to `cacheDir/gif_full/<blobId>.gif` (same plaintext class as the thumbs already on
        disk), 2 in flight, de-duplicated, byte cap with oldest-first trim, every failure logged;
      - `rememberGridImageModel(photo)` used by Gallery, AlbumDetail, Search, PhotoIds grids;
        Trash keeps its still (it is a recovery list, and its rows have no PhotoEntity).
      Done (session 2): + web `AlbumTile` (album detail, People/Pets/Memories/Trips grids, picker)
      uses the existing `useGifAutoplay` when its sniffed thumb is a still. Logout wipes the GIF
      cache. **Known gap:** web Search tiles only have a server id, and phone-uploaded rows have no
      server-side file (F9) — still frames there until search results carry the blob id.
- [x] **D:** D1 server `5d3e126`; D2 clients paint the last lists first (Android: `filesDir/discover_cache.json`, web: memory only); both wiped on logout.
- [x] **Deploy** (backup + rollback written first; migr 048 = DB snapshot is the rollback).
      Owner OK'd "deploy when green" 2026-12-01. Box `0dbc2ff` (migr 47; 11,479 secure rows, 11,389
      distinct photos ⇒ expect 11,389 library rows) → `dev` `d280102`, `deploy-fresh.ps1 -NoWipe
      -SkipAssets` (server + web + APK). **Backup** `/root/sp-deploy-backups/l1-20261201-195910/` =
      keyed `sqlcipher_export` DB (quick_check ok, migr 47, 11,479 items = live) + live APK +
      `web-dist.tgz` + SHA256SUMS; image `rollback-0dbc2ff`. **Blast radius:** schema 47→48 + 11,389
      inserted rows; writes after 19:59:10Z are lost by a DB rollback.
      **Rollback (in order):** `docker compose down` · move `data/db/simple-photos.db*` aside into
      the backup dir (keep it) · copy the backup `simple-photos.db` into `data/db/` · `docker tag
      simple-photos-server:rollback-0dbc2ff simple-photos-server:latest` · `git reset --hard 0dbc2ff`
      · restore `web/dist` from the tgz + the APK · `docker compose up -d --force-recreate`.
      NEVER start the 0dbc2ff image on the 048 DB (it would not know `kind`; L1 invariant breaks).
      **Verify:** HEAD, image Created ≈ now, health, restarts 0, migr 48, `kind='library'` = 1 row,
      library items = distinct secured photos, served APK sha = local, ERROR census.
      **DEPLOYED 2026-12-01 20:03Z** box `cb5f613`. Verified: HEAD clean, image created 20:03:12Z,
      restarts 0, health 200, secure list 401 unauth (routed), migr 48, 1 library gallery, library
      items 11,389 = distinct secured photos, 0 secured photos without a library row, album rows
      unchanged (11,479), served APK `a438234c…` = local build, ERROR census empty.
      **Still owed (owner, device):** L3 Secure screen + G grid GIFs on the new APK.

### NOT doing (and why)
- No change to secure trash/delete semantics beyond what L needs (409-on-secured stays).
- No secure-album sharing, no per-album passwords (account gate stays).
- No BOM bump for Android (separate task, see N12 decision).

## 4g. Session 2026-12-01 (3) — N4, N8, debt, web Search GIFs (Tier 2)

### Owner answers (2026-12-01, session start)
- New APK (20:03Z) **not installed yet** ⇒ L3/G device checks stay owed.
- Scope: **all four** — N4, N8, engineering debt, web Search GIFs. Order + approach are mine.
- N8 symptom: **both** (one person split across groups AND different people merged).
- **Deploy when green** (backup + written rollback first, same procedure as 4f).

### Measured (read-only, box `cb5f613`)
- **N4 (phone client logs, 12-01 12:13–12:47Z re-login):** 9,312 rows processed = 5,181 adopted
  from the server + 4,130 registered against a local twin + **1** real upload; server created 1
  photo row / 2 blobs in that window. ⇒ **nothing is re-encrypted any more** (F2a/F2b + N1c).
  What remains: the pass reports all 9,312 as `/status/encryption/contribute` pending ⇒ the
  banner reads "Encrypting photos… n/9312" and the notification "9312 item(s) to back up";
  each row also costs one `lookup-hashes` HTTP call. That is the "re-encrypts everything" now.
- **N8 (keyed `mode=ro` attach):** real SCRFD + ArcFace (`w600k_r50`) loaded; 11,610 faces, all
  512-d. 5,185 clusters: 3,942 single-photo, 273 **ghosts** (0 faces, stored `photo_count>0` —
  they pass the People filter). Merges: cluster 135 = 1,554 faces/1,140 photos with 48% of
  members < 0.42 to its own centroid (min 0.09); cluster 728 (213) 39%. Splits: 25 centroid
  pairs ≥ 0.45 (817 ↔ 5 small clusters). Singletons are mostly genuine (4% of a 300 sample
  near any centroid). 1,893 faces < 64 px (725 < 40 px).
  **Structural bug (code read):** `run_clustering` re-clusters ALL faces from scratch, then maps
  each new cluster to the DB cluster of its FIRST already-assigned face ⇒ (a) a new cluster
  spanning two DB clusters folds one into the other and leaves the loser a ghost; (b) a DB
  cluster that should split maps both halves back to itself ⇒ a wrong merge is permanent;
  (c) manual merge/split/assign and labels are silently undone/mixed on the next pass.
- **Debt:** lint 1 error = `NavGraph.kt` `navController.currentBackStack` (RestrictedApi in
  navigation 2.7.7; `visibleEntries` is public but only on-screen entries). E2E reds at HEAD
  (6 failed / 8 errors): test_21 ×3 (user B lists 10 blobs, expects 2 — suspect server
  encrypt-at-rest twins of B's 4 photos, to verify); test_71 ×8 (fixture writes the SQLCipher
  DB with plain `sqlite3`); test_85 ×2 + test_86 ×1 (fixtures' most-photographed city becomes
  the inferred HOME (issue #6) and is correctly excluded — tests predate home inference; no E2E
  covers home at all). Real bug found: `infer_home` has no tie-break.
- **Web Search GIFs:** server `SearchResult` has no blob id; phone uploads have `file_path=''` ⇒
  `/photos/:id/file` can't serve them; tile shows the still thumb.

### Decisions (mine) — recorded in decisions.md
- **N4:** a pass first **triages** (stream-hash every candidate, batch `lookup-hashes` ≤500 per
  call, adopt the held ones) and only then reports/announces what truly needs encrypting.
  The main loop reuses the triage hash (no second read for adopted/twin rows) and re-digests
  bytes it actually uploads. `countPendingUploads` stops counting rows whose hash already has a
  SYNCED local twin (registration, not encryption). Hashes are trusted for ONE pass only (an
  edited file keeps its URI). Rejected: persisting triage hashes across passes (edit ⇒ wrong
  adoption = un-uploaded photo marked backed up); rewording only (still one HTTP call per row).
- **N8:** measure-driven. Offline evaluator over an export of the live embeddings (dev box
  scratchpad, deleted at session end) compares: current algorithm; DBSCAN-style core points
  (Immich's approach: a face links only if it has ≥ k neighbours); a minimum face size for
  linking; threshold sweep. Proxies (no ground truth): biggest-cluster impurity, # impure
  clusters, # centroid pairs ≥ 0.5, # clusters ≥ 3 photos. Ship the winner + fix the remap:
  **incremental assignment that keeps existing clusters stable** (labels, manual merges/splits
  survive), ghosts deleted, and an admin dry-run → apply re-cluster for the one-time repair.
- **Lint:** rebuild the route stack from public APIs (`currentBackStackEntry` +
  `previousBackStackEntry` on each change; pure `BackStackTracker.reconcile`, JVM-tested).
  Rejected: suppression (forbidden), navigation 2.8 (needs the rejected Compose BOM bump).
- **E2E:** test_85/86 fixtures pin a manual home (a city with no photos) + NEW test for inferred
  home exclusion; test_71 ported to the real EXIF→geocoder pipeline (`geo_fixtures`) — no DB
  writes from tests; test_21 asserts B's own blob set exactly + every extra blob is an
  encrypted twin of one of B's photos (verify first).
- **Dead code:** delete `SecureMovePlan.planPull` + `SecureGalleryRepository.moveItem` (+ their
  tests) — unused since L3; git is the undo.

### Plan — one commit each, in order
- [x] **T0 docs:** stale TODO boxes (S2–S6, N3f/g done; N1/N3/N6/N7/N9–N12 shipped, device
      check owed) → checked, with one "Owed on device" list in §5.
- [x] **D1 android lint:** `a70f374` (lint 0 err / 128 warn; JVM 510). `BackStackTracker` + NavGraph wiring; lint 0 errors; then lint gated
      in the ground rules.
- [x] **D2** `ebacf98` test_85/86 home pin + home-exclusion test; server `infer_home`
      tie-break (unit test RED first).
- [x] **D3** `7985a9d` test_71 on the real pipeline. + **D3b** `eba94bf` test_67 opens the SQLCipher DB
      (`helpers.open_server_db`, new pinned dep `sqlcipher3-wheels`) — 36 errors → 36 pass.
- [x] **D4** `be82477` test_21: extras verified = encrypt-at-rest twins (assert derives them).
      + **D6** `56ec296` test_19 read the server log as cp1252 (UnicodeDecodeError after test_07/43).
- [x] **D5** `9194e2e` dead move path removed on BOTH clients (server `/move` kept for old APKs).
- [x] **W1** `1754c1d` search GIFs: server `SearchResult.encrypted_blob_id` (+E2E), web tile sniffs its
      thumb and uses `useGifAutoplay` (vitest wiring RED first).
      **Found while writing W1's E2E (RED on `9194e2e`):** server Search returned a photo moved into
      the Secure Gallery — name + tile, no unlock. Search now uses `ELIGIBLE_PREDICATE` (same
      commit; test_109).
- [x] **S7** `2f29549` (test_110 RED on all 7 endpoints, now green): the whole geo module (`geo/handlers.rs`,
      ~20 `FROM photos` queries: locations, map, timeline, memories, trips + their photo lists,
      counts) has no secure exclusion ⇒ secured photos likely surface in Places/Map/Timeline/
      Memories/Trips. E2E: GPS photo → secure it → absent from every geo endpoint. Fix = the
      shared `ELIGIBLE_PREDICATE` (alias `p`), plus a guard test that every geo `FROM photos`
      carries it.
- [x] **N4** `9e039c4` (JVM 522; RED check of the wiring guards was ambiguous — re-verify on device: next re-login pass logs `Backup triage` with lookupRequests ≈ rows/500): `BackupTriage` (pure, JVM) + `ServerHashLookup.prefetch` (batched) +
      worker wiring + count query. RED: wiring test + count test.
- [x] **N8a measure:** export + offline evaluator → choose algorithm/params (numbers here).
      Evaluator = scratchpad `n8_eval3.py` (numpy, 10 s). Proxies over the 11,610 live faces:
      `conflict` = two DISSIMILAR (< 0.5) faces of one photo in one person (near-certain merge
      error; plain "same photo" is polluted by 89 duplicate detections/collage copies ≥ 0.8).
      | variant | conflict | impure | biggest | split pairs ≥ .5 | people ≥3 | faces covered |
      |---|---|---|---|---|---|---|
      | live as stored | 348 | 229 | 1,554 (12%) | 8 | 440 | 7,621 |
      | today's algorithm t=.42 | 316 | 172 | 1,445 (10%) | 8 | 451 | 7,580 |
      | DBSCAN t=.42 k=3 (Immich-style) | 1,444† | 767 | 2,343 (27%) | 2 | 404 | 6,770 |
      | **chosen** | **65** | **11** | **445 (0%)** | 16 | 432 | 7,111 |
      († old metric, before the duplicate split — DBSCAN alone chains WORSE here.)
      **Chosen:** link threshold 0.46; a face may LINK only if it is ≥ 48 px (long bbox edge) and
      has ≥ 1 neighbour ≥ 0.46 — smaller/isolated faces only JOIN their best linkable neighbour's
      person; centroid-linkage guard kept; **soft cannot-link**: never merge two clusters that
      hold dissimilar (< 0.5) faces of the same photo; then a centroid merge pass at ≥ 0.5 under
      the same cannot-link (recovers splits). Plain cannot-link (any shared photo) rejected:
      duplicates/collages made split pairs 55–98. Threshold 0.5 rejected: −10% coverage for no
      conflict gain once cannot-link is on.
- [x] **N8b server:** `78ffef2` clustering algorithm change (unit tests on synthetic embeddings: chain
      through low-quality faces must not merge; same-person split halves must join).
- [x] **N8c server:** `78ffef2` (c1) + c2 commit after it. stable incremental assignment + ghost cleanup + manual corrections kept;
      admin dry-run/apply full re-cluster (dry-run default, confirm count, backup first).
      **Plan (2026-12-02):** one pure `ai/face_clustering.rs::cluster_people` serves both modes —
      a face's current `cluster_id` is its **anchor**; anchored faces never move and two anchored
      people never merge (so the incremental pass = same algorithm with anchors; the repair = no
      anchors). Pets keep `clustering::cluster_faces` (not N8).
      - **c1 (commit with N8b):** `run_clustering` loads every face (+ photo, px from
        `MAX(bbox_w·width, bbox_h·height)` like the evaluator; unknown size = 0 ⇒ never links),
        runs in `spawn_blocking`, then ONE `begin_write` tx: new person rows, assign ONLY
        `cluster_id IS NULL` faces, recount touched people, delete ghosts (0 faces; ids + labels
        logged). Tags only for newly placed faces (was: every face every pass). Config default
        0.42 → 0.46 (box `config.toml` must be checked at deploy for a pinned value).
        Test (DB): a pass never moves an assigned face, never merges two people, removes ghosts.
      - **c2:** migration 049 undo log (pattern of 043). `POST /api/ai/faces/recluster` (admin,
        own library): dry-run by default → counts (faces moving, people before/after, named
        people kept/split, ghosts). Apply needs `expect_changed` == a fresh dry-run's count (else
        409) and writes every old `cluster_id` + old person rows to the log under one batch id.
        `keep_named` option: named people become anchors (left exactly as they are).
        `POST /api/ai/faces/recluster/undo {batch_id}` restores. Label carry-over without anchors:
        each new group adopts at most one old id — greedy by (named first, most shared faces) — so
        unchanged people keep id, name and URL. Tests: dry-run writes nothing; stale/absent count
        refuses; apply → undo restores exactly; documented reverse of 049 runs.
      - Recovery for the live apply: verified DB backup (deploy procedure) AND the in-DB undo.
      - **Done 2026-12-02:** unit 750 (11 algorithm, 4 pass, 9 repair); E2E test_50/59/60/67/78 108 pass /
        5 skip. test_59 was RED at HEAD for a test reason (it found faces through the People list, which
        hides one-photo people) — now reads `/ai/photos/{id}/faces`; + E2E for the repair endpoint.
        Caveat: its 10 strangers don't fool the old algorithm either; the merge-bug RED is in unit tests.
      - **Deploy step (next):** check box `config.toml` `[ai] face_similarity_threshold` (a pinned 0.42
        overrides the new default) → dry run on live → owner reads the summary → apply with its count.
- [x] **Deploy** (backup + rollback written first) → N8 dry run on live → apply → verify.
      **Recon (2026-12-02 ~08:00Z, read-only):** box `cb5f613` clean, restarts 0, migr 48; `config.toml`
      `[ai]` has only `enabled = true` (no pinned threshold; no env override exists) ⇒ 0.46 applies.
      11,610 faces (0 unassigned), 5,185 people, 1 named, 1 user. Disk `/` 8.5 GB free.
      **Plan:** `cb5f613` → `dev` HEAD via `deploy-fresh.ps1 -NoWipe -SkipAssets` (server + web + APK).
      **Backup first** `/root/sp-deploy-backups/n8-<ts>/` = keyed `sqlcipher_export` DB (quick_check,
      migr 48, face/people counts = live) + live APK + `web-dist.tgz` + SHA256SUMS; image tag
      `rollback-cb5f613`.
      **Blast radius:** schema 48→49 (3 additive tables). First background pass on the new binary
      deletes the 273 ghost people (0 faces; ids + labels logged) — nothing else moves until the repair is
      applied. Writes after the backup timestamp are lost by a DB rollback.
      **Rollback — code only** (049 additive, `set_ignore_missing` ⇒ the old binary runs on a 049 DB):
      `docker tag simple-photos-server:rollback-cb5f613 simple-photos-server:latest` · `git reset --hard
      cb5f613` · restore `web/dist` from the tgz + the APK · `docker compose up -d --force-recreate`.
      ⚠ the old binary's pass re-clusters from scratch ⇒ it would undo a repair; undo the repair first.
      **Rollback — data:** `docker compose down` · move `data/db/simple-photos.db*` aside into the backup
      dir · copy the backup DB in · code rollback above.
      **Verify:** HEAD, image Created ≈ now, health, restarts 0, migr 49, 3 recluster tables, faces
      11,610 still assigned, people = 5,185 − ghosts, served APK sha = local, ERROR census, "ghost" log line.
      **DEPLOYED 2026-12-02 08:03Z** box `fa7dabe`. Backup `/root/sp-deploy-backups/n8-20261202-075830`
      (quick_check ok, migr 48, 11,610 faces / 5,185 people = live) + image `rollback-cb5f613`.
      Verified: HEAD clean, started 08:03:47Z, restarts 0, health 200, recluster unauth 401, migr 49,
      3 recluster tables, 11,610 faces 0 unassigned, served APK `29998eb5…` = local build.
      Ghosts still 273: the incremental pass only runs after the AI processes a NEW photo (by design) —
      they go on the next upload, or with the repair. ERROR census: 2× `[LADDER] probe source: no
      decodable video stream` (boot backfill; the #46/#49 corrupt-bitstream videos, not N8).
      **Live DRY RUN (08:06Z, keep_named):** faces 11,610 · **changed 1,928** · people listed (≥ 2 photos)
      970 → 968 · largest 1,554 → **445** (= evaluator's chosen variant) · new people 520 · person rows
      removed 279 (273 ghosts + 6 emptied) · named: Veronica (id 137) 250 → 250 untouched · names lost 0.
      **APPLIED 2026-12-02 08:05:40Z** (owner OK) batch `ebb56da8-0566-41be-9f63-01489b932448`: moved
      1,928, removed 279 — identical to the dry run. Verified (keyed copy): 11,610 faces, 0 unassigned,
      0 dangling, 5,426 person rows (= 5,185 + 520 − 279), 0 ghosts, largest 445, Veronica 137 = 250,
      photo_count consistent on every row, undo log = 1,928 faces + 5,185 old people; `GET /ai/faces`
      lists 968. No ERROR lines. **Undo:** `POST /api/ai/faces/recluster/undo {"batch_id":"ebb56da8-…"}`.
      **Owed (owner):** look at People — the old 1,554-face mix is gone; spot-check a few big people.

### NOT doing (and why)
- No new face models (SCRFD/ArcFace are the right ones; measured).
- No face-quality UI (hide/ignore person) this session.
- No Compose BOM / navigation bump.

## 4h. Owner requests (2026-12-02) — queued after N8 + deploy
- [x] **V1 viewer ⋮ "Open in new window":** DONE (session 8) — Android regular → `photo_viewer/{id}?albumId=`;
      secure → new whitelisted `secure_item/{albumId}/{itemId}` (password gate first, then album, then
      the item; pending link cleared on back). Web regular → sessionStorage handoff + nonce
      (`utils/viewerWindow.ts`); secure → `/secure-gallery?album=&open=` through the page's own gate.
      Device + browser check owed. Original: the photo viewer's three-dot menu gets "Open in new
      window", opening THIS photo's viewer in a second window. Must appear in the main gallery,
      regular albums, the Secure Gallery and secure albums. Android already has the plumbing
      (`ui/navigation/NewWindow.kt` `openInNewWindow(context, route)`, window cap, #21) — wire the
      viewer route into it; a secure viewer window must not open without the secure unlock. Web
      viewer: same item if the web viewer has a ⋮ menu (check; web multi-window = #21 BroadcastChannel).
- [x] **V2 viewer ⋮ "Add to album":** DONE (session 8) — Android regular → `AlbumPickerDialog` →
      `AlbumRepository.addPhotosAndPublish` (gallery + album VMs moved onto it); secure → the hoisted
      `SecureAddToAlbumDialog` → `pushItemsTo`. Web regular → `AddToAlbumModal`; secure →
      `SecureAddToAlbumDialog` + shared `addSecureItemsTo`; picker choice = pure `viewerAddPicker`
      (mutation-checked: a secured photo never falls back to the regular picker). Original: the same menu gets "Add to album" for the photo on screen, in
      all four places above. Regular photo → regular album picker; secured photo → secure album
      picker only (never offer a regular album for a secured photo — it would un-hide it). Reuse
      the existing add-to-album / secure-add paths, not a new endpoint.
- [x] **V3 secure video orientation:** DONE (session 6) — Android root cause: `SecureVideoPage` drew a bare
      TextureView (no `unappliedRotationDegrees`, stretched). Now both viewers call the shared
      `viewer/VideoSurface.kt` (also applies the secure item's saved crop/rotate/brightness). Web secure
      = the same `<video objectFit:contain>` as the regular viewer ⇒ no web change. Device check owed (S21+).
      Original report: videos in secure albums render wrong — portrait videos
      show as landscape, and similar rotation/aspect cases. Compare the secure player's geometry
      source with the regular viewer's (rotation metadata / w-h transposition — see the #49 note
      "photos w/h TRANSPOSED vs ffprobe"). Both clients until proven Android-only.
- [x] **V4 secure viewer gestures:** DONE (session 7) — the regular viewer's inline zoom layer and
      vertical swipe moved into shared `viewer/ViewerGestures.kt`; both Android viewers call it. Secure
      viewer now: pinch / double-tap zoom + zoomed pan on photos, tap hides/shows chrome, swipe up =
      Info, swipe down = back (off while zoomed / 360° live / Info open). Web secure already shared
      `useZoomPan`/`useSwipeNavigation` ⇒ no web change. 11 Robolectric tests (mutation-checked).
      Device check owed (S21+). Original: the secure viewer has no pinch/double-tap zoom and none of
      the regular viewer's swipe commands. Reuse the regular viewer's gesture layer, not a copy.
- [x] **V5 secure viewer edit options:** DONE (session 9) — server `6bf32b4` new
      `POST /galleries/secure/{id}/items/{item_id}/duplicate` (copy filed as 'moved' memberships in
      the Secure Gallery + every album of the original, same tx; token required; no key ⇒ refused;
      plaintext drop guard on both duplicate handlers). Web `fd9cd67` Save Copy in the secure edit
      panel. Android `2b688e4` (extraction: `ViewerEditState`/`ViewerCropOverlay`/`ViewerEditDisplay`)
      + `725c1cf` (secure viewer Edit/Save/Save Copy; secure image pages now APPLY the stored crop —
      they ignored it before). NOT deployed (server + APK). Device + browser check owed: edit a secure
      photo → Save shows the crop in viewer + tile; Save Copy → copy in Secure Gallery and the
      original's albums, NOT in the main gallery. Original: the secure viewer has no edit options. An
      edited secure photo must stay secure (its saved copy/edit must never land in the regular library).
      Follow-ups (not done): secure video playback ignores a saved trim (regular enforces it in
      `VideoPlayerPage`); five Android tests carry a private copy of the source-locator now in
      `testutil/MainSource.kt`.
- [x] **V6 Android photo cleanup ignores secure items:** DONE (session 10) — server `12e6297`
      `POST /photos/held` (hash → proven on disk; secured flagged; trashed/missing/truncated absent);
      Android `a3a31d8` (hash-keyed plan, streamed re-hash, `MediaStore.createDeleteRequest`, Room
      forgets only confirmed-gone files). Also fixed: the old code deleted NOTHING on Android 11+
      (swallowed `SecurityException`). NOT deployed (server + APK). Device check owed: Settings →
      Free Up shows "N of them are in your Secure Gallery" → system dialog → files leave Samsung
      Gallery; client_logs tag `FreeUpSpace` shows scan/verify/settled counts. Original: the phone's "free up space / cleanup"
      button doesn't account for items moved into secure albums (owner report). Decide the right
      behaviour from the code first: a secured item whose bytes are verified on the server is
      safely backed up — find whether cleanup skips it, double-counts it, or deletes something it
      must not. Treat as destructive-path work (guard-destructive; test that nothing un-backed-up
      is deleted).
- Owner instruction (2026-12-02): **stop and report after each major item.**

### §4h plan (session 6, 2026-12-02) — order and shape are mine
**Finding that shapes everything:** web's secure viewer IS `pages/Viewer.tsx` in `secureGallery`
mode — it already shares `useZoomPan`/`useSwipeNavigation`, `<video objectFit:contain>` (browser
applies rotation) and the crop edit panel. Android's is a separate 850-line
`securegallery/SecurePhotoViewer.kt` that shares none of the regular viewer's gesture, video
geometry or edit code. So V3/V4/V5 are Android-first; web gets checked, not rewritten.
**Architecture decision:** keep `SecurePhotoViewer` (it is keyed on `SecureGalleryItem` + the
secure VM's decrypt path; folding it into `PhotoViewerScreen` means un-coupling that screen from
`PhotoEntity`/Room — a rewrite, not a fix). Instead EXTRACT the regular viewer's pieces into shared
composables/modifiers and call them from both viewers. No copies.

Order (each one = build + tests + commit + stop):
1. **V3** — extract `VideoPlayer.kt`'s surface block (frame size + `unappliedRotationDegrees` +
   aspect letterbox + saved crop/rotate/brightness) into a shared `VideoSurface`; `SecureVideoPage`
   uses it with the item's `cropMetadata`. Root cause (code): `SecureVideoPage` draws a bare
   `fillMaxSize` TextureView ⇒ no aspect, no container rotation ⇒ a portrait phone video (stored
   landscape + rotate=90) shows sideways/stretched. Test: pure geometry fn (rotation 90 ⇒ swapped,
   aspect from frame) JVM-tested. Web: same `<video>` path as regular ⇒ note only.
2. **V4** — extract the regular viewer's pinch/double-tap/pan layer (`PhotoPageContent` zoom state)
   and the vertical swipe (up=info, down=close) into shared modifiers; both viewers use them.
   Shape (session 7): new `viewer/ViewerGestures.kt` = `ViewerZoomState` + `rememberViewerZoomState
   (isActivePage, onZoomChange)` (owns the off-page reset + zoom report) + `Modifier.viewerZoomGestures
   (state, onTap)` + `Modifier.viewerZoomTransform(state)` + `Modifier.viewerVerticalSwipe(enabled,
   onSwipeUp, onSwipeDown)`; swipe classification as a pure fn. Regular viewer: behaviour-identical
   move (threshold stays 100 px, 1.5× dominance, 24 px lock, touch-slop pan). Secure viewer: zoom on
   image pages (not video — the regular viewer doesn't zoom video either), tap toggles chrome,
   swipe up = its Info dialog, swipe down = back; swipe gated off while zoomed or a pano is live.
   Tests: Robolectric compose on the shared modifiers (double-tap 1×↔2×, pinch clamp, swipe up/down,
   horizontal & disabled & short swipes do nothing). Undo = `git revert`; nothing destructive.
3. **V1+V2** — one menu pass, both clients, all four places. Android secure "new window" needs a
   new whitelisted route `secure_gallery?album=&item=` that lands on the PasswordGate (unlock is
   per-ViewModel ⇒ a new window always re-asks; `GalleryTokenHolder` is process-wide but never
   checked by the gate). Add-to-album: regular → existing album picker; secured → secure album
   picker (existing secure-add path) only.
   Shape (session 7, owner: "do V1/V2/V5/V6 in one go, one APK"):
   - Android regular ⋮: "Open in new window" → `photo_viewer/{localId}?albumId=` (already
     whitelisted); "Add to album" → `AlbumPickerDialog` (all albums but the open one, + create) →
     new `AlbumRepository.addPhotosAndPublish` (add + manifest sync — the sequence the gallery and
     album VMs each copy; they move onto it too).
   - Android secure ⋮: "Open in new window" → new route `secure_item/{albumId}/{itemId}` (whitelisted,
     3 segments) → `SecureGalleryScreen` with a pending deep link: PasswordGate first (new VM ⇒ always
     asks), then select album/smart album, then open the viewer on the item (burst frame → its cover
     page; pure `SecureDeepLink.pageFor`). "Add to album" → the existing push picker, hoisted out of
     the selection bar into one dialog both use → `pushItemsTo` (secure albums only).
   - Web: no new-window code exists. Regular → `utils/viewerWindow.ts`: write the viewer's nav state to
     sessionStorage under one key + nonce, `window.open('/photo/:id?handoff=nonce')` (an opened tab gets
     a copy of sessionStorage), Viewer adopts it when `location.state` is empty. Secure →
     `window.open('/secure-gallery?album=…&open=<blob>')`: the page's own gate + `?album` restore, then
     opens the viewer — no secure item list in storage. Add to album: regular → `AddToAlbumModal`
     `[id]`; secure → `SecureAddToAlbumDialog` + `addSecureItemsTo` extracted from SecureGallery.
   - Tests: route whitelist (new route accepted, malformed rejected), `pageFor`, handoff write/read/
     nonce-mismatch, `viewerAddPicker` (secured ⇒ secure picker or nothing). Top-bar call-through NOT
     tested — web has no jsdom (see #51 note); the picker rule it guarded is the pure fn instead.
   - Verified (session 8): JVM 544/544, Android lint 0 errors / 128 warnings (= baseline; flagged
     lines in touched files are pre-existing), web tsc 0, vitest 451/451.
4. **V5** — Android secure viewer gets the shared `ViewerEditPanel`; Save = secure crop endpoint
   (web already uses it); Save Copy → must land in Secure Gallery + the original's secure albums.
   Shape (session 9, read-only findings first):
   - Findings: `POST /photos/:id/duplicate` is regular-only (no membership, so a copy of a secured
     photo would appear in the main gallery). Regular feeds hide by `ELIGIBLE_PREDICATE` (subqueries
     on `encrypted_gallery_items`), so a copy is hidden iff its `photos` row and its memberships
     commit in ONE transaction. Android secure image page applies NO saved crop at all (web does);
     the secure video page applies it via `VideoSurface`. Regular save-copy leaks plaintext on
     error: the decrypted temp source and the rendered `uploads/copy-*` file are only removed on
     the success path.
   - **Server:** new `POST /galleries/secure/{id}/items/{item_id}/duplicate {crop_metadata}` —
     requires the `X-Gallery-Token` (fail closed; the crop PUT doesn't, this one reads + writes
     secure bytes). `save_copy.rs` split into render + persist; both handlers call them (no copy).
     Secure persist: refuses without an encryption key (never an unencrypted secure file on disk);
     the `photos` row + blob rows + one `'moved'` membership per gallery the source photo is in
     (always incl. the Secure Gallery) in the same tx. Temp/rendered plaintext removed on EVERY
     exit (drop guard), both handlers. Source photo = `photos.id = gi.blob_id`, else
     `gi.original_blob_id` (legacy clone row); none ⇒ 422 + log.
   - **Web:** `ViewerEditPanel` shows Save Copy in secure mode; `useViewerActions` secure branch →
     `api.secureGalleries.duplicateItem` → `secure.onCopied()` reloads the secure feed. Secure GIF
     keeps its metadata Save (works today) and gains Save Copy.
   - **Android:** extract from `PhotoViewerScreen`/`PhotoPageContent` (no copies): pure
     `buildEditMetadataJson` + `EditMetadata.parse` (`viewer/ViewerEditState.kt`), the crop-handle
     overlay (`viewer/ViewerCropOverlay.kt`), and the display transform (crop fit / rotation /
     brightness, live while editing) (`viewer/ViewerEditDisplay.kt`). `ViewerEditPanel` takes
     `mediaType` + `hasSavedEdit` instead of a `PhotoEntity`. `SecurePhotoViewer`: Edit button,
     pager + swipes locked while editing, Save → existing `setItemCrop`, Save Copy → new repo call →
     refresh feeds. Secure image pages now show the saved crop (parity bug fixed by the extraction).
   - Tests: server unit (memberships land in library + every album of the source, nothing for
     another user, copy NOT eligible for the main feed after commit); E2E (secure copy hidden from
     `/photos`, listed in each album, no-token ⇒ 401, other user's item ⇒ 404); JVM
     (`buildEditMetadataJson` defaults ⇒ null, trim only when changed); vitest on the panel's
     button choice if extracted pure.
   - NOT doing: merging the viewers; changing regular Save Copy's behaviour beyond the plaintext
     cleanup; secure trim playback enforcement beyond what `VideoSurface` already gets.
   - Undo: `git revert`; no migration, no destructive data step (copy only ADDS rows).
5. **V6** — destructive. Read the cleanup code first; guard-destructive; test that an item the
   server does not verifiably hold is never deleted.
   Findings (session 10, code read — `SettingsViewModel.calculateFreeableSpace`/`freeUpSpace`):
   - **The reported bug:** "held by the server" = the set of `encryptedBlobId`s from a full
     `encrypted-sync` walk, which EXCLUDES secured photos (`ELIGIBLE_PREDICATE`). A secured phone
     photo keeps its Room row (SYNCED, `localPath` set — `tombstoneVictims` never drops a row with a
     `localPath`) ⇒ every secured photo is skipped as "not on server" and left out of the count.
   - **Worse — it almost certainly deletes nothing on the S21+:** `contentResolver.delete(uri)` of
     media the app didn't create throws `SecurityException`/`RecoverableSecurityException` on API
     29+ (no MANAGE_MEDIA in the manifest); the loop's `catch (_: Exception) {}` swallows it.
   - **Guard holes:** an unreadable local file (`localHash == null`) or a row with no hash on either
     side is DELETED (fails open); "held" is a DB listing, never checks the blob file is on disk;
     `readBytes()` buffers whole videos (OOM = `Error`, not `Exception` ⇒ crash); count and delete
     use different filters; logs only to logcat (invisible in client_logs).
   Design (decided, session 10):
   - **Server** `POST /api/photos/held {hashes:[≤500]}` (read-only) → `{held:{hash:{photo_id,
     encrypted_blob_id, size_bytes, secured}}}`. A hash is held iff: a `photos` row of this user has
     `photo_hash = hash` AND `encrypted_blob_id` set; that blob row is the user's; its file exists at
     `storage_root/storage_path` with on-disk size == `blobs.size_bytes`. Secured photos count (owner,
     session 5). Trashed photos have no `photos` row ⇒ never held. Storage offline ⇒ 503 (fail
     closed). Keyed on HASH, not Room's `serverBlobId`: proves "these exact bytes are on the server"
     regardless of stale Room state; reuses `lookup-hashes` validation + json_each shape.
   - **Android** pure `data/cleanup/FreeUpPlan.kt`: `planFreeUp(rows, held)` → candidates + skip
     counts (noHash, notHeld); `verdictFor(freshHash, candidate)` — fresh streamed hash must equal the
     row hash AND the held hash, null ⇒ SKIP. `FreeUpRepository`: held lookups in batches of 500,
     streamed hashing, `DiagnosticLogger` (client_logs) for before/after counts. Delete: API ≥ 30 →
     `MediaStore.createDeleteRequest` (system confirm dialog = second confirmation, chunks of 500);
     after the result, re-check each URI and clear `localPath` ONLY for ones actually gone; API < 30
     → `contentResolver.delete` with every exception logged + counted. Empty candidate list ⇒ refuse.
     Dialog states count + bytes + how many are secured.
   - Tests: server unit (held/secured/trashed/missing file/short file/other user/no hash ⇒ only the
     first two held), E2E (secured photo held, other user's hash not, 501 hashes ⇒ 400); JVM pure
     planner/verdict (unreadable ⇒ skip, mismatch ⇒ skip, not held ⇒ skip, empty ⇒ nothing).
   - NOT doing: system trash (`createTrashRequest`) — frees no space for 30 days, defeats the
     button; the existing dialog already says "permanently"; recovery path = the server copy the
     held check just proved. No automatic/background cleanup.
   - Undo: `git revert`; the code adds no data step. Runtime blast radius = phone originals the user
     confirms twice; each is proven on the server's disk first.
   - Verified (session 10): server unit 768/768 (12 new; 2 mutations caught), E2E test_112 6/6 +
     test_96 4/4, clippy/fmt clean; Android JVM 575/575 (17 new; 3 mutations caught), lint 0 errors /
     128 warnings (baseline), assembleDebug OK. Lint's NewApi caught an API-30 call on a path only
     the runtime flow guarded — made explicit, not suppressed.

**NOT doing:** merging the two Android viewers; any server endpoint V1–V4 don't need; web rewrites
where web already shares the regular path.

- **Owner answers (2026-12-02, session 5 start):** V6 — a secured photo whose bytes the server
  holds counts as backed up ⇒ "free up space" DELETES the phone original too (also takes it out of
  the phone's own gallery). V5 — a secure edit behaves exactly like a regular edit, except any
  saved copy lands in the Secure Gallery + the original's secure albums, never the regular library.

## 4i. Session 11 (2026-12-03) — V5 follow-ups + box checks (Tier 1)
Owner answers (session start): **do NOT deploy V1–V6 yet.** Do (a) secure video trim, (b) test
source-locator dedup, (c) read-only box verification. Stop after each major section.

### (a) Secure video playback honours a saved trim — Android only — DONE `58bc2e8` (not deployed)
- **Verified:** JVM 588/588 (13 new in `VideoTrimTest`; 3 mutations caught — edit-mode loops instead of
  pausing, `durationKnown` overwrites a set end, secure page drops the call), lint 0 errors / 128
  warnings (baseline), assembleDebug OK. Device check owed (S21+): trim a secure video → it starts at
  the start handle and loops at the end; Trim tab end handle pauses playback; regular trimmed video
  stops/loops at its end (the `onEvents` suspicion above).
- **Measured (code read):** web's secure viewer is `Viewer.tsx` and reads `cropData` from the secure
  item's `crop_metadata` (`secureItems` fallback) ⇒ its `onTimeUpdate` trim loop already applies ⇒ no
  web change. Android `SecureVideoPage` has no trim code at all: a trimmed secure video plays (and
  loops) the full clip, and while editing Trim the end handle doesn't stop playback.
- **Also measured:** the regular `VideoPlayerPage` checks `trimEnd` inside `Player.Listener.onEvents`,
  which media3 calls only when an event fires (state/isPlaying/discontinuity), not while frames
  play. **Suspicion, not yet a finding:** a trimmed regular video may run past `trimEnd`. A unit test
  can't drive ExoPlayer, so it stays a question for the device check. The shared enforcement
  below polls the position instead, so it doesn't rely on `onEvents` either way.
- **Shape:** new `viewer/VideoTrim.kt`: pure `trimAction(positionMs, trimStart, trimEnd, editMode)` →
  `None | SeekTo(ms) | PauseAt(ms)` (viewing: past end or >0.5 s before start ⇒ seek start; edit:
  past end ⇒ pause at end) + `@Composable EnforceVideoTrim(player, trimStart, trimEnd, editMode)`
  (STATE_READY ⇒ initial seek to start; 100 ms position poll while playing). `VideoPlayerPage`'s
  inline listener is replaced by it (no copy). `ViewerEditState.durationKnown(dur)` (the regular
  `onDurationKnown` body) — the secure page reports its player's duration so a secure item with no
  `duration_secs` still gets a usable Trim slider. Secure trim source: the live edit while editing,
  else `editStartFrom(item.cropMetadata, 0f)`.
- **Tests:** JVM `trimAction` table (mutation-checked); `durationKnown` fills only an unset end;
  wiring (via `testutil/mainSource`) that both video pages call `EnforceVideoTrim`.
- **NOT doing:** media3 `ClippingConfiguration` (needs a re-prepare per edit and hides the trimmed-out
  range from the Trim scrubber); any server change. Undo = `git revert`; nothing destructive.

### (b) Private source-walk copies → `testutil/mainSource` — DONE
Measured: not five but **ten** identical private `source(relative)` copies + `DiscoverSectionsWiringTest`'s
lazy variant — all eleven now call `mainSource`, which also normalises CRLF (DiscoverSections did it
privately; tests slice on `"
    }
"`). Left alone on purpose: `FastScrollWiringTest`, `RouteStackTest`,
`LifecycleComposeGuardTest` walk the whole tree, not one file. Per-file test counts identical before/after
(79 across the 12 files), suite 588/588.

### (c) Box-side verification — DONE 2026-12-03 07:43Z (read-only: docker logs, `mode=ro` keyed attach)
Box `fa7dabe`, migr 49, image 12-02 08:03Z, 0 restarts, health 200. Phone APK = the 12-01 build.
**Closed by evidence:**
- **N7** — 0 "<section> list failed" ever; 0 server `Database error`. (People list loaded 12-02 11:09.)
- **N11** — last "Could not run backup as foreground service" 12-01 06:39Z (pre-fix APK). Since the
  fix: 0 refusals, 0 "Backup pass stopped", 165 worker passes. The `ignoringBatteryOptimizations`
  field has never been logged because no refusal happened — so the "Allow" tap is unproven but moot.
- **P2** — 104 secured 1970 rows → **0**. One non-secured 1970 row left (`c3ae6772…`, 0×0, size 0,
  created 11-24): the automatic repair lists it every pass and reports `notOnPhone=1`. Harmless;
  nothing on the phone can date it. Left alone (deleting it is the owner's call, not a fix).
- **B2** — calibration readout: image **2.06 MB/s**, video **0.81 MB/s** measured on CT132 and
  restored at boot (seeds retired). 5,720 skipped paths, 0 at the 3-strike cap.
- **B4** — 661 rendition rows: 177 rungs produced, 460 not-needed, 45 source rows, 24 retired by
  the attempt cap. `rungs=0` in every sweep ⇒ the rung backfill has drained.
- **N2** — watchdog heartbeat every 10 min, async/blocking ping 0.0 ms, RSS ~1.6 GB, no stall.
- Library: 17,569 photos, all encrypted, 0 parked. Quarantine 1,015 blobs / 4.46 GB still awaits
  the owner (N3g).

**Found (new — live, deployed code):**
1. **Android crash: People detail grid.** 2 × `IllegalArgumentException: Key "<photo id>" was
   already used` in a LazyGrid while flinging, 12-02 11:08:49Z and 11:09:26Z. Mechanism, measured:
   `GET /ai/faces/{id}/photos` returns one row **per detection**; Android maps to `photoId` and keys
   `items(photoIds, key = { it })` (`LibraryFeatureScreens.kt` `PhotoIdsGridScaffold`). Both crash
   ids have 2 and 3 detections in one cluster. Live: **365 (photo, person) pairs over 102 people**
   — every one of those People pages can crash. Pets/objects: 0 today (same code shape). Web is
   immune: `PeopleView.tsx` dedups with `new Set`.
2. **Secured photos listed in People / Pets / Things drill-downs.** `list_cluster_photos`,
   `list_pet_cluster_photos`, `list_object_photos` have no `ELIGIBLE_PREDICATE` (every geo list
   has it; the cluster *representative* has it). Both crash ids are in the Secure Gallery.
   No pixels leak — `serve_thumbnail` 404s without the gallery token — so Android draws **blank
   tiles** for them, and the list reveals that a secured photo exists. Web drops them (its mirror
   has no secured rows).
3. **Codec backfill never drains.** 2 videos (`20260609_015118.MP4`, `20260417_222427.mp4`) fail
   `probe source: no decodable video stream` in `phase="backfill"` every hourly sweep — 48 ERROR
   lines/day, forever. The rung phase retires a file after 3 attempts; the backfill phase doesn't.
   Cheap (0.1 s) but it's the re-thrash shape and it pollutes the ERROR census.
4. **WARN flood.** "face cluster has no thumbnail-resolvable representative" — 8,480 WARN in one hour
   (one per fully-secured cluster per `/ai/faces` call). 9,328 of the 9,378 WARN/ERROR lines since
   boot. Buries real warnings.
5. Watch only: one `OutOfMemoryError` 12-01 09:53Z in `downloadAndDecryptBlobToFile` — a 37 MB
   **v1 monolithic** blob decrypted in one allocation (v2 chunked streams). Not repeated. No action.

### (d) Fixes for (c) 1–4 — PLAN (mine; one commit each, in order; not started)
- **d1 Android** — `gridPhotoIds` dedups `serverIds` (first occurrence wins, order kept). Pure fn ⇒
  JVM test with a duplicated id; fails on revert. Covers People/Pets/Memories/Trips/Search grids.
  Client must survive any server list, so this lands even with d2.
- **d2 Server** — the three AI drill-downs join `photos p` and apply `ELIGIBLE_PREDICATE`. Response
  shape unchanged (detection rows; bbox per detection). Test: a secured photo's detection is absent
  from all three; an eligible one is present.
- **d3 Server** — codec-backfill failure is charged like a rung failure (read `rung_queue`'s
  backfill candidate query first; reuse the existing attempt/verdict columns, no new migration if
  avoidable). Test: 3 failures ⇒ no longer a candidate.
- **d4 Server** — ~~the representative WARN becomes one summary line per request~~ **Revised
  before coding:** a cluster with no eligible representative has NO eligible photo at all, so after
  d2 its card opens onto an empty list, and the blank tile itself reveals a secured person exists.
  The WARN was faithfully reporting a list row that should not exist. ⇒ People + Pets lists drop
  such clusters in SQL (`r.rep_photo IS NOT NULL`, free — the CTE already computes it); the per-
  cluster WARN is dead code and goes (no replacement count: it would cost a second query on a hot
  endpoint to report a state that is now normal). Test: all-secured cluster absent from
  both lists (the old `all_secured_yields_null_representative` asserted it listed — replaced).
  Cost accepted: "Assign to person" can't target a fully-secured person (its card was blank anyway).
- **NOT doing:** deleting the 1970 row; v1-blob streaming decrypt; cluster `photo_count` excluding
  secured photos (count semantics change — separate question).
- Rollback: `git revert` each; nothing destructive, no migration planned.
- **DONE:** d1 `ee56152` · d2 `16e77d1` · d3 `90719f4` · d4 `2ac4d8d`. Server 770/770, JVM 589/589,
  web 454/454 + tsc; fmt + clippy `-D warnings` clean. Each fix mutation-checked (revert ⇒ its test red).

### (e) Deploy V1–V6 + (a) + (d) — owner said yes (session 12)
**Plan:** box `fa7dabe` → `dev` HEAD via `deploy-fresh.ps1 -NoWipe -SkipAssets` (server + web + APK).
No migration since `fa7dabe` (schema stays 49) ⇒ code rollback is complete on its own.
**Backup first** `/root/sp-deploy-backups/s12-<ts>/` = keyed `sqlcipher_export` DB (quick_check, migr
49, photo count = live) + live APK + `web-dist.tgz` + SHA256SUMS; image tag `rollback-fa7dabe`.
**Blast radius:** new endpoints (secure duplicate, `/photos/held`) are additive; d3 writes ≤ 3 attempt
rows per unprobeable video; d4 hides fully-secured clusters (read-only). Writes after the backup
timestamp are lost only by a DATA rollback, which nothing here should need.
**Rollback — code:** `docker tag simple-photos-server:rollback-fa7dabe simple-photos-server:latest` ·
`git reset --hard fa7dabe` · restore `web/dist` from the tgz + the APK · `docker compose up -d
--force-recreate`. **Data:** `docker compose down` · move `data/db/simple-photos.db*` into the backup
dir · copy the backup DB in · code rollback.
**Verify:** HEAD + clean, image Created ≈ now, health 200, restarts 0, migr 49, `/photos/held` unauth
401, served APK sha = local, ERROR/WARN census (0 "no thumbnail-resolvable representative").
**DEPLOYED 2026-12-03 08:27Z** box `2ac4d8d`. Backup `/root/sp-deploy-backups/s12-20261203-082244/`
(quick_check ok, migr 49, 17,569 photos / 11,610 faces = live) + image `rollback-fa7dabe`
(`10a1b70b1ab8`); the script's own raw copy is in `…/20261203-082428/`. Verified: HEAD clean, image
`e7dd0b474566` started 08:27:28Z, restarts 0, health 200, `/photos/held` + `/ai/faces` unauth 401,
migr 49, counts unchanged, served APK `2013d310…` = local build. Census since boot: **2 ERROR, 0 WARN**
(was ~8.5k WARN/h) — the 2 ERRORs are the dead videos' attempt 1/3, and `video_renditions` now holds
an `attempt_count=1, last_error='probe source: …'` row for each (d3 live). They retire on the 3rd sweep
(~2 h) with one "retiring video rendition" WARN each.
⚠ `deploy-fresh.ps1 -DryRun` still runs the real `git push` (it pushed `fa7dabe..2ac4d8d`; covered by the
owner's go-ahead). Gotcha logged.
**Owed:** install the new APK on the S21+ → People pages open without crashing; device checks for
V1–V6 + (a); browser V1/V2/V5. Box re-check in ~2 h: both dead videos at attempt 3, then silent.


## 4j. Owner report 2026-12-03 — O1–O11 (sessions 13–25, moved from TODO.md 2026-12-08, verbatim)

### 0. Session 13 plan (2026-12-03) — owner decisions + order
- **Owner decisions (asked up front, 12-03):**
  - O2 ⇒ **merge UI + suggestions** on both clients (people AND pets): multi-select → Merge, plus a
    "Same person?" list from near-miss clusters. Automatic clustering stays conservative — face
    embeddings are weak across ages, so a looser threshold would also merge siblings.
  - **Deploy each finished section** to CT132 myself (backup + rollback image + verification, the
    §4i (e) procedure); APK built for the owner to install.
  - O3 failure modes the owner sees: **pets missed, same pet split, different pets merged** (not
    false positives).
- **Order** (one section = one O item; stop + report after each):
  O10 (secure leak) → O7 (secure 401) → O4 → O1 → O9 → O8 → O5 → O6 → O2 → O3.
  **O11** (slow video loading, added 12-03 mid-O1) — owner: **right after O1**; slow on Android AND
  web, Secure Gallery AND regular library. New order: O1 → O11 → O9 → O8 → O5 → O6 → O2 → O3.
- **Owner decisions (asked up front, 12-07 session 18):** deploy O1 + O11 now; GIF backfill authed by
  a short admin JWT minted on the box; **O8 happens on BOTH Android and web**; **O9 same rule in the
  Secure Gallery** — a copy made inside a secure album lands in that secure album, next to the original.

### 1. Owner report (2026-12-03) — not yet investigated or triaged
Recorded as reported. Root causes unknown; each needs a measurement before a plan. Check prior notes
first (C1 GIF detection #14, G grid GIFs, #48/#48b face centering, C1(d) pet bbox, N8 People
clustering, A2 secure-add batch, web secure token, scroll restoration, F9 Save Copy).
- [x] **O1 GIF detection misses some GIFs.** Not all GIFs are detected as GIFs. Find which ones (by
      source/client) and why the magic-byte sniff + backfill skips them.
  - **Measured 12-03 (live snapshot 12:00Z; every `photo`-typed row's bytes read — file-backed from
    disk, blob-only by decrypting the first bytes on the box; Secure Gallery included, its 25,634
    items are `moved` rows of `photos`):** of the rows tagged `photo`,
    **≈807 are animated WebP** (717 phone uploads + 84 Takeout files + 4 named `.jpg` + 2 blob-only)
    and **5 are real GIFs named `.jpeg`** (phone uploads, `koxh9545xdgc1.jpeg` …). 0 APNG. All 2,744
    `.gif` files are tagged right.
    Why missed: (1) every classifier is GIF-only — animated WebP is an animated image to the owner
    but `media_type` is from MIME (`image/webp` ⇒ photo); (2) **register-encrypted trusts the
    client MIME** and the phone takes it from MediaStore (extension-based) — the #14 backfill only
    reads `file_path`, and phone rows have `file_path=''` (3,857 rows it never saw).
    Also found: neither client's delta sync updates `media_type`/`mime_type` on a row it already
    holds (web `syncReconcile` update branch, Android `syncFromServerEncrypted` existing branch) ⇒ a
    server re-tag would never reach a cached row.
  - **Decision:** `media_type = 'gif'` means **animated image** (the GIF album, badge and grid
    autoplay all key on it); an animated WebP gets `gif` but KEEPS `mime_type = image/webp`.
    Anything that needs GIF *bytes* keys on `mime_type = 'image/gif'` (server render/save-copy
    already do; GIF-thumb regen, trash blob_type and both clients' edit rules must).
  - **Plan (3 commits):**
    1. Server: `media::animated_override(media_type, header)` (GIF ⇒ `image/gif`+gif; animated WebP
       ⇒ gif, mime kept), header reads 16 → 32 B, used by every ingest path; **register-encrypted
       sniffs the uploaded blob** (`chunked::decrypt_head` — first v2 frame / small v1 envelope)
       when the client says `photo`; failures log and keep the client's type. Admin backfill
       `POST /api/admin/maintenance/animated-retag` (dry run default, `apply` + `confirm_count`,
       migration 050 `media_retag_log` with old values ⇒ `/undo {run_id}`). GIF-thumb regen limited
       to `mime_type='image/gif'`; trash restore blob_type from MIME.
    2. Web: delta update adopts server `mediaType`/`mimeType`; edit rules use
       `editMediaType(mediaType, mime)` (animated WebP edits like a still, as today).
    3. Android: same two (DAO `updateMediaType`; `editMediaType` in the viewer).
  - **Tests:** server — animated/still WebP + GIF headers; register-encrypted with a `.jpeg` GIF
    and an animated WebP blob ⇒ `gif` (RED on HEAD); backfill dry run writes nothing, apply needs
    the matching count, undo restores old values, empty candidate set is a no-op. Web/Android —
    a delta record with a changed media type updates the cached row (RED on HEAD); edit rule maps
    webp-gif → photo.
  - **Deploy:** with O11 (owner 12-03: fix both, then deploy). Then dry-run → apply the backfill
    (expect ≈812), verify counts, record run id + undo.
  - **NOT doing:** animated editing of WebP (edits flatten as they do today); APNG (0 in library);
    sniffing on the phone before upload (the server sniff covers every client); MP4 "GIFs".
- [x] **O2 People: one person split into many clusters**, especially across ages (child vs adult
      photos of the same person). Clustering quality, not a display bug. N8 (archive §4g) is the
      baseline: threshold 0.46, cannot-link, repair batch `ebb56da8…`. **Owner 12-03: still
      reproduces on the updated APK, AFTER the N8 repair** ⇒ N8 did not fix the split case.
  - **Measured 12-08 (live snapshot 06:43Z, 11,640 faces / 5,439 people, offline numpy):** People
    LISTS only **127** (≥ 2 photos + an eligible photo); 4,471 are one-photo, the rest Secure-only.
    9 named (Me, mom, Emily, Grandma, troy, dad, erica, Veronica, sean). Centroid cosine between
    listed people: median nearest 0.25, p90 0.42; **28 pairs ≥ 0.30** once cannot-link pairs are
    dropped (top: unnamed 100-photo person vs two 2026-only people at 0.39 / 0.42; troy vs a 7-photo
    person 0.50; Me vs a 2015 pair 0.46). Cannot-link matters: the top raw pair (0.68) shares 20
    photos with two different faces — two people. Within one person, earliest vs latest fifth of
    faces still score ~0.70 ⇒ the age splits are the ones the clusterer never bridged.
    Listed↔hidden fragment pairs ≥ 0.45: 66. Top-3 face-pair linkage was no better than centroid.
    **Pets:** 18 clusters (7 listed); the embedding is MobileNet class LOGITS — dog vs cat scores
    0.56 ⇒ it cannot tell animals apart (O3). Pet clustering is still the pre-N8 from-scratch remap
    (`processor::run_pet_clustering`) — a manual merge survives it (both halves map to the merged id).
    **Existing merge endpoints** (`/ai/faces|pets/merge`): no client calls them; no transaction;
    `[5,5]` deletes person 5 and orphans its faces; a named source's name is dropped; `person:`/`pet:`
    tags are not rewritten; no undo.
  - **Owner 12-08:** suggestions = visible people **AND** hidden fragments that strongly match a
    visible person; pets get **Merge only** — pet suggestions move to O3.
  - **Plan (5 commits):**
    1. Server `ai/merge.rs` (faces + pets, one code path): body `{cluster_ids: [target, ...sources],
       label?}` (back-compatible). 400 on duplicates / target among sources / < 1 source / foreign id.
       ONE write tx: log (migration 051: `cluster_merges`, `cluster_merge_sources` = deleted rows,
       `cluster_merge_faces` = moved detections), move, delete sources, recount, name = `label` ‖
       target's ‖ first named source's, retag the affected photos. Returns `merge_id`.
       `POST /ai/{faces|pets}/merge/undo {merge_id}`: re-creates the source rows (same ids + names),
       moves back faces STILL in the target (others counted `skipped`), restores the target's name,
       recounts, retags; 409 when already undone or the target is gone.
    2. Server `GET /ai/faces/suggestions` → `[{target, other, similarity}]` (FaceClusterSummary
       each, eligible representative + bbox): L2 centroids over each person's faces; listed↔listed
       ≥ 0.30, listed↔fragment (unlisted, has an eligible photo) ≥ 0.45; drop cannot-link (a shared
       photo whose faces score < 0.5) and pairs marked different; target = named, then more photos;
       sorted desc, capped 200. `POST /ai/faces/suggestions/dismiss {a, b}` → `cluster_pair_verdicts`
       (051). Read pool + `spawn_blocking`; log count + elapsed.
    3. Web: People/Pets list "Select" mode → Merge (dialog states how many people and which name is
       kept; a picker when names differ) → toast with Undo. People shows "N possible matches ·
       Review" → `/albums/smart-people/suggestions`: one pair at a time, Same person (merge + Undo) /
       Not the same (dismiss) / Skip. Logic in pure modules (node-only vitest).
    4. Android: long-press selects on People/Pets → Merge action + same dialog → Snackbar Undo;
       People banner → Suggestions screen with the same three buttons.
    5. E2E (`tests/`) merge → undo → dismiss round trip; API_REFERENCE; deploy.
  - **Tests:** server — `[5,5]` / target-in-sources / foreign id ⇒ 400 and NOTHING changed (RED on
    HEAD for `[5,5]`); merge moves faces, keeps the source's name when the target has none, retags,
    and undo restores rows, names, faces and tags exactly; a face moved elsewhere after the merge is
    not dragged back; second undo ⇒ 409; suggestions rank a near pair, drop a cannot-link pair, a
    dismissed pair, a Secure-only person and a fragment below 0.45. Web/Android — merge plan (target,
    kept name, picker needed) and the review queue.
  - **NOT doing:** changing automatic clustering or thresholds; fragment↔fragment pairs; pet
    suggestions / pet embedding / pet remap algorithm (O3); a split UI; viewing photos to grade
    suggestions — the owner's Same/Not-the-same answers are the precision measure (logged).
  - **Rollback:** migration 051 is additive (prod migrator ignores missing) ⇒ image rollback alone.
    A bad merge ⇒ `/merge/undo`; the merge log keeps every moved face and deleted row.
  - **DONE:** `dfc9717` server merge (unit 806/806; `[5,5]` test watched RED with the guard removed)
    · `e53db38` suggestions (812/812; cannot-link test watched RED) · `81dee3b` web (vitest 572/572,
    tsc 0; toast-action de-dupe test watched RED) · `0804242` E2E test_116 (5) · `2acbf42` Android
    (681/681, lint 0 errors). E2E test_50/59/60/78/116: 86 passed, 5 skipped. **Browser-checked** on a
    seeded local release server (Playwright): Select→Merge→Undo, name-clash picker, Escape, review
    (Not the same / Same person / empty), pet merge, no pet banner. Found + fixed in review: identical
    toasts were de-duplicated, which would have swallowed a second merge's Undo.
    Gotcha: E2E photos from `generate_test_jpeg(w, h)` are identical bytes ⇒ the server dedupes them
    into ONE photo — vary the size per upload.
  - **Deploy O2 (session 23).** Box `a9d895e` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe
    -SkipAssets`. **Migration 051** (4 new tables, additive). No data rewrite on deploy; merges only
    happen when the owner taps Merge / Same person, each logged + undoable. **Blast radius:** the
    People/Pets lists (selection, banner), the new review screen, the merge endpoints (now
    transactional). Backup + image `rollback-a9d895e` first.
    **Rollback — code:** `docker tag simple-photos-server:rollback-a9d895e simple-photos-server:latest`
    · `git reset --hard a9d895e` · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk
    downloads/simple-photos.apk` · `docker compose up -d --force-recreate`. The 051 tables stay
    (ignored by the old binary). **Data:** each merge has `/merge/undo {merge_id}`
    (`cluster_merges` lists them); full restore = the backup DB.
    **Verify:** HEAD + clean, health 200, restarts 0, migr 51 + the 4 tables, counts = backup, O2
    string in the served bundle, served APK sha = local build, one read-only GET
    `/api/ai/faces/suggestions` as the owner (count, top similarities, elapsed from the log line —
    expect ≈ 28 listed + ≤ 66 fragment pairs minus Secure-only), ERROR/WARN census.
    **Backup 12-08 07:42Z** `/root/sp-deploy-backups/s23-o2-20261208-074233/` (keyed DB export,
    quick_check ok, migr 50, 17,605 / 22,608 / 54,275 = live, APK, web-dist.tgz, GIT_HEAD,
    SHA256SUMS) + image `rollback-a9d895e` (`0db8d1072163`).
  - **DEPLOYED 2026-12-08 07:48Z** box `6d547a4` (= origin/dev) via `deploy-fresh.ps1 -Branch dev
    -NoWipe -SkipAssets`. Verified: HEAD clean, image `2759818905f5` started 07:48:19Z, restarts 0,
    health 200, `/api/photos` unauth 401, index 200, **migr 51 + 4 tables**, counts = backup, O2
    string in served `AlbumDetail-B-7QOQO7.js`, served APK `fe19e5c1…` = local build. Live
    suggestions (owner, read-only GET, 10-min token): **HTTP 200 in 0.85 s, 47 pairs** (25 listed,
    22 fragment; 73 candidates, 26 Secure-only withheld; top 0.518), every pair has covers. Census
    since boot (ANSI stripped) **0 ERROR / 0 WARN** (2,363 lines). No merge was run on live.
  - **Owed (owner):** install the APK. People → "47 possible matches · Review": answer some pairs
    (Same person / Not the same); try Select → Merge → Undo on both clients; Pets → Select → Merge.
    Your answers are the precision measure — `cluster_merges` / `cluster_pair_verdicts` count them.
- [x] **O3 Pet detection is poor.** Quantify misses / false positives before changing anything.
      Owner 12-03: still poor on the updated APK.
  - **Measured 12-08 (live snapshot, read-only):** **113 pet rows in 13,374 photos** (65 dog, 46 cat,
    2 bird; 105 photo / 5 video / 3 GIF); **113/113 boxes are the full frame**; embeddings 4000 B =
    the 1000 MobileNetV2 logits. 18 pet clusters, 2 named (Henry dog 55, lilly cat 42), 16 unnamed
    (12, 6, 4, 3, 3, then 1-photo). No merges / verdicts yet. Box: 4 CPU, 6 GB, no GPU; models are a
    read-only mount of host `/opt/simple-photos/server/models`.
  - **Root causes (code):** (1) **misses** — there is no detector: `object::classify_mobilenet`
    squashes the WHOLE photo to 224², keeps top-5 softmax ≥ 0.5 and reports a full-frame box ⇒ a pet
    only counts when it fills the frame. (2) **split / merged** — the "pet embedding" is the full-frame
    logit vector (crop to a full-frame box = no crop) ⇒ it encodes scene + breed, not the animal
    (dog vs cat 0.56). (3) **merged** — `run_pet_clustering` re-clusters from scratch every pass
    (single-link union-find) and maps each new group to the first old cluster any member had ⇒ two
    groups sharing an old member collapse into one. (4) two dogs in one photo = ONE row (species dedupe).
  - **Owner 12-08:** Pets = **dogs and cats only** (other animals keep their search tags);
    **rebuild from scratch, carry names** (Henry/lilly go to the new group holding most of their old
    photos; plan shown to the owner BEFORE apply; undoable); owner has more pets than Henry/lilly
    (list not received yet — ask in the report).
  - **Spike 12-08 (scratchpad, public images):** YOLOX-s finds the dogs/cat at 0.90–0.94 with tight
    boxes (BGR, raw 0–255, top-left letterbox pad 114, grid decode strides 8/16/32). DINOv2-small CLS
    (384-d) on the crop: same animal flipped / rotated / cropped **0.78–0.95**, two different dogs
    **0.27–0.38**, dog vs cat **≈ −0.1**.
  - **Plan (7 commits):**
    1. Server `ai/animal/`: `detect.rs` YOLOX-s (Apache-2.0, `yolox_s.onnx` 35.9 MB sha `c5c2d13e…`)
       → cat/dog boxes, score = obj × cls ≥ 0.45, class-agnostic NMS 0.45, ≤ 10 per photo;
       `embed.rs` DINOv2-small (Apache-2.0, `dinov2_small.onnx` 88.5 MB sha `f22797ea…`) CLS of the
       box + 10 % pad, letterboxed square 224, L2. Models fetched by sha-verified download when absent
       (read-only dir ⇒ WARN + pets off — never fall back to logits). The MobileNet logits path goes.
    2. Server migration 052: `pet_detections.model` (`'mnv2'` default; new rows `'yolox-dinov2s'`),
       `pet_scans` (photo, model, found; CASCADE) = backfill progress, rebuild log tables. Pipeline:
       one row PER BOX. Backfill pass when the main queue is empty: every AI-processed photo without a
       `pet_scans` row (videos/oversized via the poster thumbnail). New rows wait unclustered until the
       user's library is switched (`user_settings.pet_model`), so the old list is untouched until apply.
       Clustering pass for switched users = `face_clustering::cluster_people` with pet params and
       ANCHORS (incremental: existing pets never move, names/merges survive) — the remap is deleted.
    3. Server `POST /ai/pets/rebuild` (admin, caller's library) like `recluster.rs`: dry run default →
       groups, sizes, names carried / lost, `changed`; apply needs `expect_changed`, one tx: log old
       clusters + old memberships, adopt ids greedily (named first, most shared photos), assign new
       rows, retag `pet:` tags, switch `pet_model`. `…/rebuild/undo {batch_id}`; 409 once a pet merge
       happened after it. `threshold` param (0.30–0.95) so the dry run can be swept on live data.
    4. Server `GET /ai/pets/suggestions` + `POST …/dismiss` via `suggestions::candidate_pairs`
       (kind `pet`; verdict table already allows it).
    5. Web: Pets list "N possible matches · Review" → the O2 review screen, generalised by kind.
    6. Android: same.
    7. E2E (`tests/`), API_REFERENCE, deploy + models to the host mount, backfill, **dry-run sweep →
       report to the owner and STOP** (apply only after the owner OKs the plan).
  - **Tests:** decode/NMS/letterbox/crop maths on synthetic tensors; model-backed detection +
    similarity test `#[ignore]` (needs the two ONNX files); pipeline writes one row per box and a
    `pet_scans` row (also on a load failure — never a retry loop); clustering pass leaves an
    un-switched user's clusters byte-identical (RED on HEAD: the remap rewrites them); anchored pet
    never moves; two dogs in one photo never share a pet; rebuild dry run writes nothing; apply with a
    stale `expect_changed` ⇒ 409 + nothing changed; names carried; undo restores rows, names, tags.
  - **NOT doing:** non-dog/cat pets; a split UI; changing People; deleting the old `mnv2` rows (kept,
    clusterless, until a later purge); GPU; uploading models to the `assets-models` release
    (outward-facing — owner's call); grading by viewing the owner's photos.
  - **Rollback:** 052 is additive ⇒ image rollback; before apply nothing user-visible changes; after
    apply `/rebuild/undo`; backup DB is the floor.
  - **DONE (plan steps 1+2, one commit — the pipeline cannot compile half-switched):** YOLOX/DINOv2
    module + migration 052 + per-box rows + `pet_scans` + backfill + anchored incremental pass; remap,
    logits path, `cluster_faces` (+ its 7 tests, owner OK 12-08), `apply_pet_tag` and the
    `pet_similarity_threshold` config key removed. Unit 822/822 (+1 model test `--ignored`, passes on
    the real models); guard test watched RED with `active_link` forced on. E2E test_50/51/59/60/78/99/116:
    89 passed, 5 skipped.
  - **DONE step 3:** `/ai/pets/rebuild` (+ `/undo`), audit `pet_rebuild`. Unit 827/827; stale
    `expect_changed` test watched RED with the guard removed. Undo restores rows, pets, names, covers
    and tags exactly (test).
  - **DONE step 4:** `GET /ai/pets/suggestions` + `POST …/dismiss` (generic `suggest<S: ClusterCard>`;
    same-species only, new-model rows only; floors 0.45 / 0.55 provisional). Unit 828/828; species
    test watched RED (cat look-alike offered) with the filter removed.
  - **DONE step 5 (web):** `ClusterSuggestionsView` (was PeopleSuggestionsView) takes `kind`; copy in
    pure `reviewCopy`/`cardName`/`bannerText`; shared `SuggestionsBanner`; `/albums/smart-pets/suggestions`.
    vitest 575/575, tsc 0. **Browser-checked** (seeded local release server, Playwright): Pets banner
    "2 possible matches" → fragment first → Not the same → Same pet → toast "Merged 2 pets into “Henry”
    Undo" → list Henry + cat, banner gone; the 0.95 look-alike cat never offered.
  - **DONE step 6 (Android):** `ClusterSuggestionsViewModel` base + People/Pet subclasses, one
    `ClusterSuggestionsScreen`, `ReviewKind` copy (pure, tested), Pets banner → `library/pet-suggestions`.
    JVM 683/683, lint 0 errors. Not device-checked (no device here) — owner check owed.
  - **DONE step 7a:** E2E `test_117_pet_rebuild.py` (dry run writes nothing; 400/409/403 guards; apply →
    Henry + lilly carried, suggestion → dismiss, undo preview + undo → list as before, second undo 404).
    test_117/116/60: 20 passed, 5 skipped. API_REFERENCE updated. Next: deploy + models + backfill + sweep.
  - **Deploy O3 (session 24).** Box `6d547a4` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe
    -SkipAssets`. **Migration 052** (column + 4 tables, additive). Models `yolox_s.onnx` +
    `dinov2_small.onnx` copied into host `/opt/simple-photos/server/models` (sha verified 15:48Z;
    additive — the old binary ignores them). **No user-visible change on deploy:** the backfill writes new
    rows that wait unclustered; the Pets list stays the old one until `/ai/pets/rebuild` is applied
    (owner OK first). **Blast radius:** AI CPU for the backfill (~hours, 4 cores), pet tags of scanned photos
    gain `pet:dog`/`pet:cat` species tags.
    **Rollback — code:** `docker tag simple-photos-server:rollback-6d547a4 simple-photos-server:latest`
    · `git reset --hard 6d547a4` · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk
    downloads/simple-photos.apk` · `docker compose up -d --force-recreate`. 052 stays (old binary never
    names it). **Data:** before apply nothing to undo; after apply `/ai/pets/rebuild/undo`; floor = backup DB.
    **Backup 12-08 15:48Z** `/root/sp-deploy-backups/s24-o3-20261208-154834/` (keyed export, quick_check ok,
    migr 51, 17,605 / 22,730 / 54,275 = live, APK, web-dist.tgz, GIT_HEAD, SHA256SUMS) + image
    `rollback-6d547a4` (`2759818905f5`).
  - **DEPLOYED 2026-12-08 15:52Z** box `71b45aa` via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets`.
    Verified: HEAD clean, image `e5d96bd1e769` started 15:52:53Z, restarts 0, health 200, `/api/photos`
    unauth 401, index 200, **migr 52 + 4 tables + `model` column**, counts = backup, O3 string in served
    `AlbumDetail-Cz6MU9Yu.js`, served APK `f51848ea…` = local build, log "pet models loaded (YOLOX-s +
    DINOv2-small)", 0 ERROR / 0 WARN. Old pets untouched (113 `mnv2` rows, 18 pets).
  - **Backfill done 17:04Z (71 min, 0 ERROR/WARN):** 17,611 photos scanned → **895 animals (512 cat,
    383 dog) in 791 photos** (was 113 photos); 4 unreadable (recorded, not retried). Recall on the old
    pipeline's pet photos **106/113** (Henry 51/55, lilly 42/42; misses = 5 dogs + 2 birds, out of scope).
    Hit rate: photos 722/13,380, videos 37/662, GIFs 32/3,569.
  - **Threshold study (export, offline):** burst pairs ≤ 2 min apart (same-animal proxy, n=394) median
    0.84; two same-species pets in one photo (different-animal proxy, n=111) median 0.64. Linked at
    0.60 / 0.65 / 0.70 / 0.75: bursts 86/81/76/70 %, same-photo 59/46/31/21 %.
  - **Dry-run sweep (live, read-only, 30–150 ms each):** three dominant animals at every threshold —
    Henry (dog), lilly (cat) and an UNNAMED cat as big as Henry. listed pets / Henry / lilly / big cat:
    0.60 → 39 / 229 / 125 / 241 · 0.65 → 51 / 202 / 69 / 216 · **0.70 → 65 / 138 / 54 / 148** ·
    0.75 → 94 / 90 / 24 / 132. No name lost at any threshold. **Recommended 0.70** (now `DEFAULT_LINK`):
    errs toward splits — a split is one "Same pet?" tap, a wrong merge has no split UI.
  - **Bug found live:** 33 `ai_processed_photos` rows outlived their photos (no FK) ⇒ "backfill left 33"
    forever ⇒ apply refused. Both counts now join `photos` (tests watched RED first).
  - **DEPLOYED fix 2026-12-08 17:19Z** box `cb95f67` (backup `/root/sp-deploy-backups/s24b-o3fix-20261208-171533/`,
    quick_check ok, migr 52, counts = live; image `rollback-71b45aa` = `e5d96bd1e769`). Verified: HEAD clean,
    health 200, restarts 0, scans 17,614 = photos, 0 ERROR/WARN; dry run at 0.70 → `backfill_left=0`,
    changed 1,008, same groups as above.
  - **STOPPED before apply (owner OK needed).** To apply: as the owner (admin) `POST /api/ai/pets/rebuild
    {"threshold":0.70}` → read `changed` → `{"threshold":0.70,"dry_run":false,"expect_changed":<changed>}`.
    Undo: `POST /api/ai/pets/rebuild/undo {"batch_id":…,"dry_run":false}` (refused while a later pet merge
    is live). Then check the Pets list + "Same pet?" queue size (only computed once switched).
  - **Owner OK 12-08 (session 25): apply at 0.70.** Owner will name the groups in the app (no pet list).
    **Apply plan (five gates):** (1) target = the pets owner's library only (endpoint scopes to the caller);
    box HEAD must be `cb95f67`. (2) fresh keyed DB export `/root/sp-deploy-backups/s25-o3apply-<ts>/`
    (quick_check + counts = live) BEFORE apply. (3) dry run at 0.70 → `changed`, `backfill_left=0`, names
    lost = []. (4) apply `{threshold:0.70, dry_run:false, expect_changed:<changed>}` — the stale-count guard
    refuses if anything moved. (5) **Undo:** `POST /api/ai/pets/rebuild/undo {"batch_id":"<id>","dry_run":false}`
    (record the id here); floor = the s25 backup. Verify: `/ai/pets` list size + Henry/lilly counts match the
    dry run, `/ai/pets/suggestions` count, 0 ERROR/WARN.
  - **APPLIED 2026-12-08 17:24Z** — backup `/root/sp-deploy-backups/s25-o3apply-20261208-172354/` (quick_check
    ok, migr 52, 17,615 / 22,730 / 54,295 = live, box HEAD `cb95f67`); dry run = plan (changed 1,008, no names
    lost, backfill_left 0); applied with `expect_changed=1008` → **batch `10d5ab30-81a4-4b42-9745-bf6b861a1c04`**
    (cleared 113, placed 895, removed 12). **Undo:** `POST /api/ai/pets/rebuild/undo
    {"batch_id":"10d5ab30-81a4-4b42-9745-bf6b861a1c04","dry_run":false}` (refused once a later pet merge is live —
    undo those merges first). Verified: `/ai/pets` lists **63** (plan 65: 2 groups are Secure-only and hidden,
    the People rule) — big cat 148, Henry 138, lilly 54, cat 41, cat 29 …; 0 ERROR/WARN.
  - **"Same pet?" queue after apply:** capped at 200 (cut at 0.609; floors 0.45 / 0.55 ⇒ the full queue is
    larger). 54 listed↔listed (0.60–0.75), 146 listed↔fragment (one-photo fragments mostly 0.60–0.70); dog #76
    (24 photos) has 31 pairs, Henry 29 ⇒ likely Henry splits. **Decision: floors stay** — the queue is
    best-first, every merge drops its stale pairs on both clients (`withoutClusters`), and "Not the same"
    is remembered; tighten only if the owner finds the tail noisy (fragment pairs at 0.60–0.65 are near the
    different-animal median 0.64).
  - **Owed (owner):** review "Same pet?" from the top (dog #76 vs Henry first); name the big unnamed cat and
    other groups in the app; install the APK (Android pet review not device-checked).
- [x] **O4 People cover photos are stretched / wrongly cropped.** The cover should be a crop around
      the person's face, at the correct aspect ratio — not a stretched image or an off-face crop.
      Owner 12-03: still wrong on the updated APK (so not fixed by #48 / §4i d1–d4).
  - **Measured 12-03 (live snapshot 12:00Z, 11,610 face detections, 967 listed People clusters):**
    (1) **Stretch:** a face box's PIXEL aspect (`bbox_w·width / bbox_h·height`) averages **0.767**;
    9,862 / 11,610 are narrower than 0.85 (SCRFD boxes are taller than wide). Both clients'
    `faceCropRect` scale the box by ONE factor per axis in normalised units, which is distortion-free
    only for a pixel-square box (#48's stated assumption, never true) ⇒ the window is ~3:4 and gets
    drawn into a square tile ⇒ faces stretched ~1.3× horizontally. Pets: YOLO body boxes, worse.
    (2) **Off-face:** of the **119 listed** People covers (eligible clusters only — §4i d4), **19 are
    videos** (16 %); across all 967 clusters 152 GIF + 38 video. The box comes from
    one frame (GIF first frame / the chosen video frame); the tile shows an animated GIF or a
    different poster frame ⇒ the crop drifts off the face. The representative is "highest
    confidence", media type ignored. (`fc.representative` is NULL for all 5,425 clusters ⇒ the
    fallback subquery decides every cover.)
    Checked and NOT a cause: bbox is normalised against the EXIF-oriented full image (SCRFD
    letterbox undone); server, Android and web thumbnails are aspect-preserving + oriented.
  - **Plan (3 commits):**
    1. Server: `eligible_representative_sql` orders by `p.media_type = 'photo' DESC` before
       confidence ⇒ a cluster with any still photo gets a still cover (People + Pets share it).
       GIF/video-only clusters keep their best detection. Re-measure the list query on the snapshot
       (D1 budget: 0.39 s).
       **DONE:** snapshot: video covers 19 → 2 of 119, rep CTE 0.43 s → 0.39 s; unit 775/775.
    2. Web: `faceCropRect(box, imageAspect, opts)` — the window is a **pixel square** (side =
       `max(face px w, h) / targetFraction`, clamped to `[short side / FACE_MAX_ZOOM, short side]`),
       centred on the face and shifted inside the image; `imageAspect` = the drawn image's natural
       W/H, read on load (the only source guaranteed to match what is drawn). New `FaceFramedImg`
       (hidden until its natural size is known — no jump) used by `SmartClusterList`, the Albums
       People/Pets rows and the info-panel chip. Containers are square (all are today).
    3. Android: same signature in `FaceCrop.kt`; `ClusterTile` takes the aspect from Coil's
       `onSuccess` painter intrinsic size; drawn only once known.
  - **Tests:** property tests on both platforms — for 0.77-aspect boxes on 4:3, 3:4 and 1:1 images,
    the window is square in pixels (`zx·W == zy·H`) AND the face centre lands at the tile centre
    unless clamped (RED on HEAD's formula); server — a GIF detection with higher confidence loses to
    a photo detection; a GIF-only cluster still gets its GIF (RED on HEAD).
  - **NOT doing:** a "set as cover" picker; re-running AI; changing GIF/video detection frames;
    non-square containers.
  - **DONE:** `001327e` server (unit 775/775) · `cc5e9bd` web (495/495, tsc clean; 12 RED on HEAD's
    maths) · `3d920c0` Android (610/610, lint 0; 3 RED on HEAD's maths). E2E test_50/60/78: 64
    passed, 5 skipped.
  - **Backup 12-03 13:05Z** `/root/sp-deploy-backups/s15-o4-20261203-130537/` (CT132): keyed DB export
    (quick_check ok, migr 49, 17,570 photos / 25,634 secure items = live), APK `8110089e…`,
    `web-dist.tgz`, GIT_HEAD `6bfe2d6`, SHA256SUMS; image `rollback-6bfe2d6` (`4e753cbded38`). No
    migration ⇒ code rollback is complete on its own.
    **Rollback (CT132, /opt/simple-photos):** `docker tag simple-photos-server:rollback-6bfe2d6
    simple-photos-server:latest` · `git reset --hard 6bfe2d6` · `tar -C web -xzf <B>/web-dist.tgz` ·
    `cp <B>/simple-photos.apk downloads/simple-photos.apk` · `docker compose up -d --force-recreate`
    (in `docker-instances/simple-photos`). Blast radius: read-only query order + client rendering.
  - **DEPLOYED 2026-12-03 13:09Z** box `04e7a7a` (server + web + APK) via `deploy-fresh.ps1 -NoWipe
    -SkipAssets`. Verified: HEAD clean, image `7450e66d0dc9` started 13:09:23Z, restarts 0, health 200,
    `/ai/faces` unauth 401, migr 49, 17,570 photos / 25,634 secure items unchanged, served APK
    `227378f1…` = local build, **0 ERROR / 0 WARN** since boot.
  - **Owed (owner):** install the APK; People and Pets pages + the Albums-page rows (both clients) and
    the web info-panel face chip: faces not stretched, crop on the face; tiles appear without a jump.
- [x] **O10 ⚠ Re-login pass shows duplicates — INCLUDING Secure Gallery items** (owner 12-03,
      Android, updated APK). After logging back in: nothing is re-encrypted (N4 confirmed), but
      while the pass runs (a) the in-app **banner** (not the notification — owner confirmed 12-03)
      appears and disappears several times during one pass, and
      (b) the grid shows tons of duplicate tiles, among them photos that are in the Secure Gallery.
      **(b) is a secure leak ⇒ highest priority of this batch.** Suspects to separate, not assume:
      Room rows inserted by the triage/adopt step before the twin-collapse (P3) runs; the secure
      exclusion list (`/galleries/secure/blob-ids`, P4 `0d45cb2` `serverPhotoId` match) not loaded
      yet after re-login while the grid already draws; N4 `BackupTriage` adoption. Evidence first:
      phone `client_logs` around the re-login window + Room counts before/after the pass.
  - **Measured 12-03 (client_logs + live DB snapshot):** re-login at ~11:02:50Z wiped Room (11,358 →
    0). The MediaStore scan inserts every device file as PENDING with **no server ids and no hash**;
    the server sync inserts the server rows. Room peaked at 12,216 rows (11:05:58; steady state
    11,358). Big pass: triage 11:05:55–11:09:26 (8,874 candidates → 4,838 adopted + 4,036 local
    twins), then the upload loop registered the twins until 11:19:47.
    **5,179 of the 5,204 adoptions landed on Secure Gallery photos** ⇒ ~5k secured photos were
    drawn in the main grid as plain device rows until triage adopted them (`excludeSecure` matches
    only server ids — an untriaged row has none). Twins drew as duplicates for ~14 min.
  - **Root causes:** (b) `PhotoDao.getAllPhotos` draws every row, including device rows nobody has
    checked against the server yet. (a) `BackupTriage.run` calls `remember()` (writes `photoHash`)
    for the whole 200-row chunk BEFORE the lookup/adopt; `countPendingUploads` (pushed by the banner
    every 2 s) counts PENDING+hash+no-blob ⇒ each chunk reads as ~200 uploads, then 0 once adopted
    ⇒ the banner flickers once per chunk (26 chunks in 6 min). The server lookup DOES report
    secured photos as held (no secure filter) — so adoption itself hides them correctly.
  - **Plan (Android only, 2 commits):**
    1. `BackupTriage`: decide first, then `remember` — only for a local twin or a definitive
       `Absent` (or a no-ask row). Adopted rows get their hash from `markSynced`; an `Unknown`
       answer (lookup failed) leaves the hash unwritten, so the row stays unverified. Fixes (a).
    2. Library query (`getAllPhotos` → renamed `getLibraryPhotos`, every caller is a library
       surface): a device row (`localPath` set, no server ids) is drawn only once triage cleared it —
       `photoHash` set AND no SYNCED row holds that hash. Fail closed: unverified = not drawn. Fixes
       (b) for secure leak AND twin duplicates.
  - **Tests:** triage — adopted/Unknown rows are never remembered (RED on HEAD). DAO (Robolectric
    Room) — untriaged device row hidden, twin hidden, cleared row shown, synced shown (RED on HEAD).
  - **Trade-off accepted:** a brand-new camera photo appears only after a backup pass has asked the
    server about it (seconds when online). Offline, it doesn't appear in THIS app until the server
    answers — it can't be told apart from a secured file restored after a re-login.
  - **NOT doing:** twin registration speed (4,036 register calls, 10 min — invisible after the
    gate); the banner's `catch → active=false` on a single failed poll; server changes.
  - **DONE 12-03:** `4e2da98` (a) triage remembers only after deciding · `947cb25` (b)
    `getLibraryPhotos` gate. Android 596/596, lint 0 errors. **APK deployed 11:57Z** (sha
    `ddb0c9c7…`, served by `/api/downloads/android` — verified). Server unchanged (`2ac4d8d`).
    Rollback: `cp /root/sp-deploy-backups/s13-o10-apk/simple-photos.apk
    /opt/simple-photos/downloads/simple-photos.apk` inside CT132 (sha `2013d310…`).
  - **Owed (owner):** install the APK, log out + back in: no secured photos and no duplicate tiles
    in the grid while the pass runs; the banner shows at most once (or not at all — nothing new to
    encrypt). Box-side proof after that re-login: client_logs "Local DB photo status" + no flicker.
- [x] **O5 Videos don't autoplay when swiping in the photo viewer.** Swiping onto a video page
      should start playback. Confirm which clients. **Owner 12-03: Android only.**
  - **Session 21 (12-08) diagnosis, from the code** (O11 telemetry records ready/stall, not
    play state, so client_logs cannot show it; no device on this PC ⇒ Robolectric is the measurement):
    - (a) **Secure Gallery viewer:** `SecureVideoPage` builds each page's player with
      `playWhenReady = false` and nothing ever sets it true ⇒ secure videos never autoplay (open or
      swipe). Nothing pauses a page swiped away from either (audio runs until the page disposes).
    - (b) **Main viewer:** `VideoPlayerPage`'s "pause when leaving" effect compares against the
      `activeVideoUri` *parameter captured at composition* (still the old video). On video→video,
      if it runs after the new page's load effect, it pauses the video that just started.
      Effect-order dependent ⇒ "sometimes".
  - **Plan:** W0 red Robolectric tests that compose the real pages in a `HorizontalPager` with a
    real ExoPlayer (asserting `playWhenReady` — the app-side state, no decoding needed) for both
    viewers: swipe video→video both directions, photo→video, video→photo pauses. Then:
    (b) pause-on-leave checks the player's *actual* current item (`currentMediaItem` URI ==
    this page's effective URI), so it is order-independent; (a) the active page prepares AND plays,
    an inactive page pauses. Opening a secure video now plays, like the main viewer.
    **Not doing:** settledPage-based start (mid-swipe start is existing behaviour), web, telemetry.
    No destructive steps; deploy = APK only (server unchanged) with the usual APK backup.
  - **DONE `77b90ac`.** Measured (Robolectric, real pager swiped by touch + real ExoPlayer): main
    viewer red on "pause a, swipe to b, swipe back" — trace showed `VideoPlayer.kt:252` (b's leave
    pause) firing after a loaded; plain b→a passed only because effects ran in the other order
    there. Secure red on all three "should autoplay" cases. Fix: leave-pause checks the player's
    real `currentMediaItem`; secure pages use `PlayWhileActive` (prepare+play active, pause left).
    `loadSharedVideo` extracted from the screen so the test drives the real load. Android 660/660,
    lint 0 errors (none in touched files).
  - **Deploy O5 (session 21).** Box `f654f63` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe
    -SkipAssets` (server image rebuilt from unchanged server code; the APK is the change). No
    migration (50), no data write. **Blast radius:** video play/pause in the Android viewers only.
    **Backup 12-08 01:45Z** `/root/sp-deploy-backups/s21-o5-20261208-014507/`: keyed DB export
    (quick_check ok, migr 50, 17,604 / 22,608 / 54,273 = live), APK (`f197c190…`), web-dist.tgz,
    GIT_HEAD `f654f63`, SHA256SUMS ok; image `rollback-f654f63` (`bab9bfc11c9d`).
    **Rollback — code:** `docker tag simple-photos-server:rollback-f654f63 simple-photos-server:latest`
    · `git reset --hard f654f63` · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk
    downloads/simple-photos.apk` · `docker compose up -d --force-recreate`. No data rollback needed.
    **Verify:** HEAD + clean, health 200, restarts 0, migr 50, counts = backup, served APK sha =
    local build, ERROR/WARN census.
  - **DEPLOYED 2026-12-08 01:46Z** box `3e5c7f8` (= origin/dev) via `deploy-fresh.ps1 -Branch dev
    -NoWipe -SkipAssets`. Verified: HEAD clean, image `ffcc6463521a` started 01:46:42Z, restarts 0,
    health 200, `/api/photos` unauth 401, migr 50, counts = backup, served APK `a9680986…` = local
    build, census since boot (ANSI stripped) **0 ERROR / 0 WARN** (2,357 lines).
  - **Owed (owner):** install the APK. Main viewer: swipe between two videos both ways, and pause one,
    swipe away and back — each video starts on its own. Secure Gallery: open a video (it plays),
    swipe to another video (it plays; the first one's sound stops at once). Pause stays paused until
    you swipe away.
- [x] **O6 Settings: photo-size toggle → dropdown** (Android + web). Options: Small, **Normal
      (default)**, Large, Huge. Built so more options can be added later. Existing saved toggle values
      must map onto the new setting.
  - **Measured 12-08 (code read):** the setting is client-only (test_17 asserts the server ignores
    it). Web: zustand store `web/src/store/thumbnailSize.ts`, localStorage `thumbnailSize` =
    `"normal"|"large"` ⇒ row height 180/280 px (+ Tailwind fallback columns for SharedAlbumDetail).
    Android: DataStore `thumbnail_size` = `"normal"|"large"` ⇒ `rememberGalleryRowHeight()` 180/240 dp,
    used by all 9 grids. Both UIs are a Switch. `GalleryViewModel.thumbnailSize` is loaded, never read.
    Every thumbnail is ≤512 px long edge (server `photos/thumbnail.rs`, web `thumbnailGenerate`,
    Android `BackupWorker.fitThumbnail`).
  - **Owner 12-08:** Huge keeps the 512 px thumbnails and may look softer; sharper tiles = a later item.
  - **Decision:** one ordered size table per client is the single source of truth (id, label,
    row height); adding a size = one table row. Stored ids stay the same strings under the same
    keys ⇒ `"normal"`/`"large"` map 1:1 with no migration; anything unknown/missing ⇒ Normal.
    Row heights — web px: Small 120 · Normal 180 · Large 280 · Huge 400; Android dp: 120 · 180 · 240 ·
    320 (Normal/Large unchanged on both). UI: web `<Select>` (existing ui/Select); Android a
    TextButton + DropdownMenu with a check on the active one (the AlbumSortMenu pattern).
  - **Plan (2 commits):**
    1. Web: `THUMBNAIL_SIZES` table + `parseThumbnailSize`; store `setThumbnailSize` (drop `toggle`);
       Settings → Select; SharedAlbumDetail columns from the table.
    2. Android: `ThumbnailSize` enum (`fromStored`) in ui/components; `rememberGalleryRowHeight` and
       `SettingsViewModel.setThumbnailSize` use it; `ThumbnailSizeMenu` composable in Settings; drop
       the dead GalleryViewModel field.
  - **Tests:** web — stored `"large"`/`"normal"` read back as themselves, junk/missing ⇒ normal,
    `"huge"` ⇒ 400; Settings select lists 4 options and choosing Huge persists `huge` (RED on HEAD).
    Android — `fromStored` mapping incl. legacy + junk, heights strictly ascending; Robolectric
    compose test: menu shows 4 sizes, picking Huge reports HUGE (RED on HEAD).
  - **NOT doing:** bigger thumbnails/renditions; syncing the setting via the server; per-screen sizes.
  - **DONE** web `44568fd` (vitest 560/560, tsc 0, vite build ok, new grid classes in the CSS);
    Android `6c81ca7` (666/666, lint 0 errors). The menu compose test failed once on a duplicate node
    (button + item both say "Large") — a test bug, fixed before commit. The JVM signature clashed
    with the property setter ⇒ VM method is `chooseThumbnailSize`.
  - **Deploy O6 (session 22).** Box `3e5c7f8` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe
    -SkipAssets` (pushes dev; server image rebuilt from unchanged server code; web bundle + APK are
    the change). No migration (50), no data write. **Blast radius:** grid row height + the Settings
    size control, both clients; the stored value is read with a Normal fallback, so a bad deploy
    can't lose a saved choice. **Backup 12-08 06:37Z** `/root/sp-deploy-backups/s22-o6-20261208-063723/` (keyed DB export, quick_check ok, migr 50, 17,605 / 22,608 / 54,275 = live,
    APK, web-dist.tgz, GIT_HEAD, SHA256SUMS) + image `rollback-3e5c7f8`.
    **Rollback — code:** `docker tag simple-photos-server:rollback-3e5c7f8 simple-photos-server:latest`
    · `git reset --hard 3e5c7f8` · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk
    downloads/simple-photos.apk` · `docker compose up -d --force-recreate`. No data rollback needed.
    **Verify:** HEAD + clean, health 200, restarts 0, migr 50, counts = backup, O6 string in the
    served bundle, served APK sha = local build, ERROR/WARN census.
  - **DEPLOYED 2026-12-08 06:39Z** box `a9d895e` (= origin/dev) via `deploy-fresh.ps1 -Branch dev
    -NoWipe -SkipAssets`. Verified: HEAD clean, image `0db8d1072163` started 06:39:30Z, restarts 0,
    health 200, `/api/photos` unauth 401, index 200, migr 50, counts = backup, O6 string in served
    bundle `index-BCEMpfge.js`, served APK `0e56a386…` = local build, census since boot (ANSI
    stripped) **0 ERROR / 0 WARN** (2,357 lines).
  - **Owed (owner):** install the APK. Settings → Display → Thumbnail Size shows your old choice
    (Normal or Large) on both clients; pick each of Small / Normal / Large / Huge and check the Photos
    grid, an album and the Secure Gallery all change row height. Huge is expected to look softer.
- [x] **O7 Adding ~900 items to an album → temporary 401 in the Secure Gallery** until the owner
      backed out and came back in. Large-batch add; likely secure-token expiry/refresh during a long
      operation. Find the exact failing request.
  - **Measured 12-03 (audit_log, live snapshot):** Android uploaded a 316 KB album manifest at
    08:43/08:44Z (the ~900 add). At **10:27:25–10:27:53 Android made 30 `/auth/refresh` calls in
    28 s**, while its access token (refreshed 09:31:16, TTL 3600) was still valid ⇒ those 401s were
    NOT access-token expiry. Nothing logged them: client_logs have no 401, and the server's media
    gate (`require_secure_access`) returns 401 without a log line.
  - **Root cause:** the secure unlock token (`sec_<issued>_<tag>`) has a **hard 1-hour TTL from
    unlock** (`secure_token::TOKEN_TTL_SECS`), and nothing renews it while the gallery is in use.
    After the hour, every secure thumbnail/media request 401s. Both clients read any 401 as "access
    token expired" ⇒ Android refreshes once per failing request (the storm; each one rotates the
    refresh token), the retry 401s again, tiles stay broken. Re-entering the screen = a new unlock
    = a new token, which is why backing out fixed it. The 900-item add only kept the owner in the
    gallery past the hour. Web has the same misreading (core.ts refreshes on every 401) and
    re-locks only when a LIST call fails, never on media.
  - **Owner decision 12-03:** stay unlocked while in use; lock after ~1 h unused, or on leaving.
  - **Plan (3 commits: server, Android, web):**
    1. Server: `AppError::GalleryLocked` ⇒ 401 + header `X-Gallery-Locked: 1` + `error_code:
       "gallery_locked"`, used by EVERY gallery-token rejection (media gate `access.rs`,
       `require_header`, the two copies in `secure.rs` folded into `require_header`), each logged
       WARN with the reason. New `POST /api/galleries/secure/renew`: valid `X-Gallery-Token`
       required ⇒ fresh token (same shape as unlock). An expired token can't renew ⇒ idle lock holds.
    2. Android: the authenticator never refreshes on an `X-Gallery-Locked` 401 — it reports it to
       `GalleryTokenHolder` and the Secure Gallery drops to its unlock gate ("session expired").
       While the screen is STARTED (nav-entry lifecycle: on screen + app foreground) the VM renews
       a token older than 10 min (checked each minute) ⇒ the idle lock lands 50–60 min after the
       last use. VM token and holder token stay one value (list calls send both). Leaving the
       screen clears the holder (only if it still holds this VM's token — multi-window).
    3. Web: `request()` never refreshes on an `X-Gallery-Locked` 401 — it clears the token (the
       page's clear listener drops to the gate). `useGalleryTokenRenewal` runs on the Secure
       Gallery page and the secure viewer while the tab is visible; list calls read the CURRENT
       token at call time.
  - **Tests:** server — the marker on every rejection site; renew: valid ⇒ new token, expired /
    missing ⇒ marked 401. Android — authenticator: marked 401 ⇒ no refresh + rejection reported;
    plain 401 ⇒ refresh (unchanged); renewal policy (age/issued parse/foreground). Web — core.ts:
    marked 401 ⇒ no `/auth/refresh`, token cleared, no logout; renewal policy.
  - **NOT doing:** a longer TTL (an hour unused still locks); renewing outside the secure screens.
    (Android's `@Header` + interceptor double `X-Gallery-Token` WAS fixed: the interceptor now
    skips a request that names its own — otherwise the authenticator read a different value
    than the server judged.)
  - **Deploy:** server image (+web bundle) per §4i (e): backup + rollback image + verify; APK.
  - **DONE:** `0d5684e` server (unit 773/773; E2E test_113 + 06/111/94 = 77 passed) · `2633339`
    Android (606/606, lint 0; policy test RED 3/5 with the marker branch off) · `7ef3a15` web
    (466/466, tsc clean; core test RED 3/4 on HEAD's core.ts).
  - **Backup 12-03 12:35Z** `/root/sp-deploy-backups/s14-o7-20261203-123452/` (CT132): keyed DB
    export (quick_check ok, migr 49, 17,570 photos / 25,634 secure items = live), served APK
    (`ddb0c9c7…`), `web-dist.tgz`, GIT_HEAD `2ac4d8d`, SHA256SUMS; image `rollback-2ac4d8d`
    (`e7dd0b474566`). No migration in O7 ⇒ code rollback is complete on its own.
    **Rollback (CT132, /opt/simple-photos):** `docker tag simple-photos-server:rollback-2ac4d8d
    simple-photos-server:latest` · `git reset --hard 2ac4d8d` · `tar -C web -xzf <B>/web-dist.tgz` ·
    `cp <B>/simple-photos.apk downloads/simple-photos.apk` · `docker compose up -d --force-recreate`
    (in `docker-instances/simple-photos`). Old APKs keep working against the new server (the
    marker is a header; renew is additive) and the new APK against the old one (no marker ⇒ old
    behaviour; renew 404 ⇒ logged, token simply expires as before).
  - **DEPLOYED 2026-12-03 12:41Z** box `6bfe2d6` (server + web + APK) via `deploy-fresh.ps1 -NoWipe
    -SkipAssets` (script's raw copy `…/20261203-123736/`). Verified: HEAD clean, image
    `4e753cbded38` started 12:41:10Z, restarts 0, health 200, migr 49, 17,570 photos / 25,634
    secure items unchanged, `/galleries/secure/renew` routed (unauth 401; bogus path 405), an
    account 401 carries no marker, served APK `8110089e…` = local build, **0 ERROR / 0 WARN** since
    boot. No authenticated live probe (no test account on the box) — E2E test_113 covers it.
  - **Owed (owner):** install the APK; open the Secure Gallery and stay > 1 h (e.g. a big add): tiles
    keep loading, no 401. Leave it > 1 h in the background ⇒ it asks to unlock again ("session
    expired"). Browser: same on the Secure Gallery page. **Box proof after that:** no
    `[DIAG:SECURE_TOKEN]` WARN while in use, and no `token_refresh` burst in `audit_log`.
- [x] **O8 Scroll position lost after adding items to an album** (and similar actions). The grid
      should return to where the user was, not the top — users have to scroll through thousands of
      items to get back.
  - **Owner answers (12-08, session 20):** seen in the **main Photos grid** (select → Album), an
    **album's + picker**, and **Secure Gallery add**; also after **delete/trash**, **Move to
    Secure**, and **back from the viewer**. After adding from an album's + picker: picker closes,
    the album stays where it was, and reopening the picker returns to the old library position.
    Both clients.
  - **Read 12-08 (code, no device/emulator here):** Android grids own their scroll state *inside
    composition* (`JustifiedGrid`'s default `rememberLazyListState()`), so anything that removes a
    grid from composition on a live screen resets it to the top. Found:
    (1) Secure Gallery detail: `if (viewerIndex != null) { SecurePhotoViewer(…); return }` drops the
        grid while the viewer is open ⇒ back-from-viewer = top.
    (2) Album detail: `when { loading -> spinner; showAddPanel -> picker; … else -> grid }` — the +
        picker REPLACES the album grid, and `loadAlbum()` (after every add/remove) sets
        `loading = true` ⇒ spinner ⇒ grid rebuilt at top.
    (3) Every picker (album +, secure import, secure "add from library") is conditionally composed ⇒
        reopens at the top.
    (4) Row keys are positional (`row_<startIdx>`), so a delete/move above the viewport renames
        every later row and Compose can't anchor on the first visible row.
    Web: (5) `AddPhotosPanel` has its own scroll box but no memory ⇒ reopens at top; (6) the secure
    album's "Add from your Secure Gallery" picker scrolls the *document* above the album grid ⇒
    closing it clamps the page at an arbitrary spot, reopening starts at top; (7) web main-grid
    add/delete: no cause visible in code (grid heights are precomputed, the modal doesn't touch
    scroll) ⇒ **measure in a real browser before changing it.**
  - **Plan (Tier 2; one commit per unit; decision in decisions.md 12-08 "O8 scroll anchors"):**
    1. Android `ScrollAnchor` (ui/components): `{key, index, offset}` owned by the ViewModel, so it
       survives composition exits and nav. `JustifiedGrid(anchor=…)`: rows keyed by their first
       item's key (stable across deletes elsewhere); records the first visible item; on (re)entry
       restores to the row holding the anchor key, else the row at the saved item index (anchor
       photo deleted ⇒ its neighbour, never the top). Same helper for `LazyGridState` (album
       picker). Robolectric tests: leave composition + return ⇒ same first item; delete above ⇒
       same first item; anchor photo deleted ⇒ neighbour, not top.
    2. Android wiring: Gallery (VM anchor); AlbumDetail (grid + picker anchors; spinner only on an
       EMPTY first load); Secure detail (per-view anchor map + import/move picker anchors).
    3. Web W0 measurement: release binary + scratch data dir + Playwright (F4 harness), ~2k
       generated photos: main grid select→Album, delete, secure-add round trip, secure viewer back,
       album + picker. Record scrollY before/after for each.
    4. Web fixes from W0: picker scroll memory (`AddPhotosPanel`, secure move picker in its own
       bounded scroll box), plus whatever W0 shows for the main grid / viewer-back.
    5. Full suites, review, deploy (backup + rollback image + verification) + APK.
  - **Done 12-08:** step 1+2 Android `f1d7392` (643 JVM tests, lint 0 errors).
  - **W0 measured 12-08** (release binary + scratch server, 1,200 seeded photos, headless Chromium,
    page 75k px, sync settled first): main grid select→Album **kept** (8000→8000), delete **kept**
    (12000→12000); viewer back **LOST** (16000→208 via history, →743 via Escape); album + picker
    reopen **LOST** (scrollTop 3000→0). Viewer cause, instrumented: the route swap collapses the page
    to 1,008 px, the browser clamps to y=208 and fires `scroll`, and `useScrollMemory`'s listener
    (still attached until React's passive cleanup) saves 208 over 16000. First runs showed a
    ~900 px jump on "Select" — **probe artifact**: `locator.click()` scrolled an overscan-row button
    into view; mouse clicks on an on-screen button show no jump.
  - **Done 12-08:** step 4 web `322c833` (553 vitest, tsc 0). Browser re-run on the fixed build:
    viewer back 16000→16000 (history AND Escape), album + picker 3000→3000, secure album viewer back
    6000→6000, secure "add from Secure Gallery" picker 2500→2500 (first fixed build reopened it at 0:
    restore-once-per-MOUNT; the page stays mounted ⇒ `RestoreGate`, once per OPENING); add/delete held.
  - **Deploy O8 (session 20).** Box `9e1fd07` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe
    -SkipAssets` (server image rebuilt but server code unchanged; web + APK are the change). **No
    migration** (50), no data write. **Blast radius:** client scroll behaviour only; worst case a grid
    lands somewhere other than intended, nothing persisted. Album/secure data untouched.
    **Backup first** `/root/sp-deploy-backups/s20-o8-<ts>/` (keyed DB export + APK + web-dist.tgz +
    GIT_HEAD + SHA256SUMS), image tag `rollback-9e1fd07`.
    **Rollback — code:** `docker tag simple-photos-server:rollback-9e1fd07 simple-photos-server:latest`
    · `git reset --hard 9e1fd07` · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk
    downloads/simple-photos.apk` · `docker compose up -d --force-recreate`. No data rollback needed.
    **Verify:** HEAD + clean, image ≈ now, health 200, restarts 0, migr 50, counts = backup, served web
    bundle carries the O8 hook, served APK sha = local, ERROR/WARN census.
  - **Backup 12-08 01:27Z** `/root/sp-deploy-backups/s20-o8-20261208-012731/`: keyed DB export
    (quick_check ok, migr 50, 17,604 / 22,608 / 54,273 = live), APK, web-dist.tgz, GIT_HEAD `9e1fd07`,
    SHA256SUMS ok; image `rollback-9e1fd07` (`dea7908a1552`).
  - **DEPLOYED 2026-12-08 01:30Z** box `f654f63` via `deploy-fresh.ps1 -Branch dev -NoWipe -SkipAssets`.
    Verified: HEAD clean = origin/dev, image `bab9bfc11c9d` started 01:30:07Z, restarts 0, health 200,
    `/api/photos` unauth 401, served bundle carries the O8 hook, migr 50, counts = backup, served APK
    `f197c190…` = local build, census since boot (ANSI stripped) **0 ERROR / 0 WARN** (2,361 lines).
  - **Owed (owner):** install the APK. On the phone (not testable here — no emulator): scroll far down
    the main grid → select → Album → add: stays put; delete: stays put; open a photo, back: same place.
    Album: + picker, scroll far, add ⇒ album where it was; + again ⇒ picker where it was. Secure
    Gallery: open a photo, back; Import / Add photos picker reopen at the same place. Browser: same
    flows (already checked by the harness on a scratch server, not on the live library).
  - **NOT doing:** Search/Trash/People grids (not reported; they get the stable row keys for
    free); "scroll to the last photo viewed" after swiping in the viewer (owner asked for "where I
    was"); any server change.
  - **Rollback:** client-only. `git revert` the O8 commits; box rollback image taken at deploy.
- [x] **O9 Save Copy lands in the wrong place.** The copy must appear wherever it was made: saved
      from inside an album ⇒ also in that album. And it must sort directly next to the original in
      scroll order, so the two appear side by side.
  - **Measured 12-07 (live snapshot, session 19):** only **2** Save Copy rows exist (both 08-05), and
    zero Save Copy lines in `client_logs` (11-24 → now) or trash ⇒ no incident to replay; O9 is a
    design gap, read from code:
    (1) **regular copies join NO album** on either client (`/photos/:id/duplicate` has no album
        input; albums are E2E manifests only clients can write). Secure copies already join the
        Secure Gallery + every secure album holding the original (V5).
    (2) **ordering is a tie, not adjacency:** the copy keeps the original's `taken_at`, so it sits
        next to it only when nothing else shares that timestamp. Server breaks ties by filename
        (`Copy of …` sorts under C), web Dexie by random IDB key, Android by filename; same-second
        runs are common (Android `AppDiagnostic` logs thousands of "Duplicate takenAt").
    (3) **cross-client album ids disagree:** web manifests hold its IDB key (= `photos.id` for
        server-synced rows), Android holds `encrypted_blob_id`; on the box `photos.id ≠
        encrypted_blob_id` for **17,604 / 17,604** rows ⇒ a member added on one client is
        invisible on the other. A copy added to an album must show on both, so this is in scope.
    (4) web Save Copy keys its IDB row by a random UUID, not the server's photo id.
  - **Owner decision 12-07:** a copy joins **every album holding the original** (regular and secure
    alike — secure already does), wherever it was saved from.
  - **Tie census 12-07 (live):** **5,902 / 17,604 photos (34%) share their exact sort key** with
    another photo (2,090 groups, largest 12); 17,475 keys are whole seconds. So a date offset
    (first idea: copy = original + 1 ms) is wrong — it lifts the copy above the WHOLE tie group, up
    to 11 photos from the original. Abandoned before commit.
  - **Rule:** the copy keeps the original's dates; **every sorter breaks a date tie by the base name**
    (filename minus one leading `Copy of `), then filename, then id. Same date + same base ⇒ the copy
    and its original are neighbours in every date-ordered view, ascending or descending.
  - **Plan (one commit per unit):**
    1. Server: `/api/photos` list `ORDER BY` + `SECURE_ITEM_ORDER`/`SECURE_AGGREGATE_ORDER` (the
       secure default order both clients show) get the base-name term. Shared SQL const.
    2. Web: `compareAlbumPhotos` tie-break (albums + secure sort) and the main grid re-sort
       (`Gallery.tsx`) through one `compareFeedTie` helper.
    3. Android: `PhotoDao` library `ORDER BY`, the gallery comparators, `sortAlbumItems` tie-break —
       one `copyBaseName()` helper.
    4. Both clients: album membership matches a manifest id against **either** id of a photo (web
       `blobId | serverPhotoId | storageBlobId`; Android `serverBlobId | serverPhotoId`).
    5. Web Save Copy: IDB row keyed by the server copy id; add the copy to every regular album
       holding the original (one `saveAlbumManifest` per album; a failure is logged + shown, copy
       kept).
    6. Android Save Copy: same, via `addPhotosToAlbumAndPublish` (device/source albums excluded).
  - **NOT doing:** no server album table; no manifest rewrite to one id form; no change to the secure
    album rule (V5 already files into every album of the original); no backfill of the 2 old
    copies; Name sort stays a pure name sort (`Copy of …` under C is what Name means).
  - **Rollback:** server — previous image (`rollback-<head>`); clients — previous APK / web build.
    No migration, no data rewrite.
  - **Done 12-07 (session 19), all on `dev`:** server tie-break `21ca0a4`; web sorters `262a792`;
    Android sorters `f02a964`; web id tolerance `08fbf44`; Android id tolerance `23073c4`; web Save
    Copy → albums `ef718c2`; Android Save Copy → albums `875a681`. Server unit 798 (+5), web 546, Android
    635 (+lint 0 errors). Targeted E2E (02/03/06/89/105/106/111): only pre-existing reds — test_106 ×4
    also red on `e1d5f24`; test_06 `decryptable_primary` flaky (sleep(3) race). Not live-proven: no
    Save Copy has been made since 08-05.
  - **Deploy O9 (session 19).** Box `43f23f0` → `dev` HEAD via `deploy-fresh.ps1 -Branch dev -NoWipe
    -SkipAssets` (server + web + APK). **No migration** (still 50), no boot repair, no data rewrite.
    **Blast radius:** read order changes only inside a date tie where a filename starts with `Copy of `
    (2 such rows live); album manifests change only when a user saves a copy (client-side, one
    manifest upload per album holding the original).
    **Backup first** `/root/sp-deploy-backups/s19-o9-<ts>/` (keyed DB export + APK + web-dist.tgz +
    GIT_HEAD + SHA256SUMS), image tag `rollback-43f23f0`.
    **Rollback — code:** `docker tag simple-photos-server:rollback-43f23f0 simple-photos-server:latest`
    · `git reset --hard 43f23f0` · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk
    downloads/simple-photos.apk` · `docker compose up -d --force-recreate`. Data rollback not needed
    (nothing written by the deploy); the backup DB is there if it were.
    **Verify:** HEAD + clean, image Created ≈ now, health 200, restarts 0, migr 50, counts = backup,
    served APK sha = local, ERROR/WARN census; `/api/photos` order spot-check on the 2 live copies.
  - **Backup 12-08 00:13Z** `/root/sp-deploy-backups/s19-o9-20261208-001352/` (CT132): keyed DB export
    (quick_check ok, migr 50, 17,604 photos / 22,608 secure items / 54,273 blobs = live), APK, web-dist.tgz,
    GIT_HEAD `43f23f0`, SHA256SUMS ok; image `rollback-43f23f0` (`a33a22d54684`).
  - **DEPLOYED 2026-12-08 00:18Z** box `9e1fd07` (server + web + APK) via `deploy-fresh.ps1 -Branch dev
    -NoWipe -SkipAssets`. Verified: HEAD clean, image `dea7908a1552` started 00:18:06Z, restarts 0, health
    200, `/api/photos` + `/blobs/x/stream` unauth 401, migr 50, counts = backup (17,604 / 22,608 / 54,273),
    served APK `7f5e04ab…` = local build, census since boot (ANSI stripped) **0 ERROR / 0 WARN**.
  - **Owed (owner):** install the APK; Save Copy on a photo that is in an album, on phone AND browser:
    the copy sits right beside the original in the main grid and in the album, and appears in every
    album holding the original on BOTH clients. Same in a secure album. A photo added to an album on
    the browser now also shows in that album on the phone (and vice versa).
- [x] **O11 Video loading is extremely slow** (owner 12-03). LAN and disks are fast, so serving
      media over the LAN should be quick. Measure before planning: time-to-first-frame per client
      (web/Android) and per path (regular vs Secure Gallery, original vs #49 ladder rung), server
      time split (blob read, v2 chunk decrypt, Range handling, transcode-on-demand), and whether
      the player waits for the whole blob instead of streaming Ranges. Prior notes: #49 video ladder,
      B6 media cache headers, chunked blob v2 (`decrypt_chunked_range_from_file`).
  - **Measured 12-03 (CT132):** the server side is NOT the bottleneck. Storage is a CIFS mount of the
    NAS: 0.8–1.4 GB/s sequential, an 8 MiB read mid-file of a 3.7 GB blob in 7 ms; AES-256-GCM
    3.9 GB/s/core; the blob Range route seeks + streams. The time goes to **how clients fetch**:
    (1) **Web — every video, regular AND Secure Gallery, and every #49 rung — is downloaded whole,
    decrypted whole in JS, then played** (`useViewerMedia.loadEncryptedMedia`, `useVideoRendition`):
    first frame waits for the entire file; 45 s watchdog kills big ones. 787 videos, avg 108 MB,
    max 4.6 GB.
    (2) **Android Secure Gallery downloads the whole video to a temp file** before playing
    (`SecureVideoPage` → `secure_play_*`); the regular viewer streams `spblob://` frames.
    (3) Android regular streams one 4 MiB frame per blocking request, no read-ahead, one-frame
    cache (a moov-at-end MP4 re-fetches frame 0 after reading the tail).
    (4) **#49 rung blob rows are wrong:** written with `encrypt_file_chunked` (v2 bytes) but recorded
    `blob_format = 1` and `size_bytes` = PLAINTEXT length (all 132; e.g. 270,117,369 vs 270,119,642
    on disk). The blob route takes the length from the row ⇒ a full download is cut short by the
    frame overhead and a Range probe reports the wrong total ⇒ the last frame is unreadable.
    (5) No client logs a video load at all (0 rows in `client_logs`) — no timings to look at.
    Also: 30 originals > 32 MiB are real v1 envelopes (no Range on them anywhere) — follow-up.
  - **Plan (4 commits):**
    1. Server: rung rows record `blob_format = 2` and the ENCRYPTED size; a gated one-time repair
       sets both for existing rung blobs from the file on disk (logs each before/after).
    2. Server: `GET /api/blobs/{id}/stream` — plaintext + Range by BLOB id (the id every web
       client holds for regular, secure and rung videos alike). **Done `4aad170`** (E2E test_115).
    3. Web: video/audio play by **streaming** `/api/blobs/{id}/stream?token=&gallery_token=` — for
       the photo's own blob AND a #49 rung. Type comes from a hint (`db.photos` row, or the secure
       item, which never enters `db.photos`); no hint ⇒ old download path. IDB-cached small videos
       still open from IDB. A player error on a stream URL refreshes the token ONCE and resumes at
       the same playhead (1 h access TTL). Adjacent preload skips secure videos too (it only knew
       `db.photos`, so the Secure Gallery pre-downloaded up to 7 whole neighbouring videos).
       Logs `video ready` with ms-to-metadata (client log). Pure logic in `api/mediaStream.ts`.
    4. ~~Android: `ChunkedRandomReader` 3-frame cache + prefetch~~ — **changed (decisions.md
       12-07):** `spblob://` now plays `/api/blobs/{id}/stream` via `OkHttpDataSource` on the app
       client (auth + gallery token + refresh for free, ExoPlayer read-ahead); device-side frames
       only on a 404 (old server). Secure page streams too (no temp file, prepared only when on
       screen). Time-to-ready/rebuffers/errors logged per open. **Done `6c6eaa1`.**
    5. Server fix found on the way: a 206 for `bytes=0-` collected the WHOLE range in RAM before the
       first byte. Now streamed frame by frame. **Done `92a3fd5`.**
  - **Status 12-07:** all O11 code committed (`51bd299`, `4aad170`, `2de93cd`, `92a3fd5`, `6c6eaa1`);
    server unit 793, E2E stream set 60/60, web 526, Android 624. **NOT deployed** — deploys with O1.
  - **Deploy O1 + O11 — owner said yes 12-07 (session 18).** Box `04e7a7a` → `dev` HEAD via
    `deploy-fresh.ps1 -NoWipe -SkipAssets` (server + web + APK). **Migration 050** (`media_retag_log`,
    additive); prod migrator has `set_ignore_missing(true)` ⇒ the `04e7a7a` binary still starts on
    schema 50 ⇒ code rollback is complete on its own (the table is just ignored).
    **On boot:** `rung_blob_repair` rewrites `blob_format`/`size_bytes` of ≤ 132 rung blob rows to
    match the file on disk (logs each before/after). Undo = the backup DB (data rollback).
    **Backup first** `/root/sp-deploy-backups/s18-o1o11-<ts>/`: keyed `sqlcipher_export` DB
    (quick_check, migr 49, photo + secure counts = live) + live APK + `web-dist.tgz` + GIT_HEAD +
    SHA256SUMS; image tag `rollback-04e7a7a`.
    **Rollback — code:** `docker tag simple-photos-server:rollback-04e7a7a simple-photos-server:latest`
    · `git reset --hard 04e7a7a` · `tar -C web -xzf <B>/web-dist.tgz` · `cp <B>/simple-photos.apk
    downloads/simple-photos.apk` · `docker compose up -d --force-recreate`. **Data:** `docker compose
    down` · move `data/db/simple-photos.db*` into the backup dir · copy the backup DB in · code rollback.
    **Blast radius:** stream route + retag endpoints are additive; rung repair touches ≤ 132 rows'
    two columns; retag (separate, gated step) touches ≈ 812 rows' `media_type`/`mime_type`, undoable
    by run id.
    **Verify:** HEAD + clean, image Created ≈ now, health 200, restarts 0, migr 50, `/blobs/x/stream` +
    `/admin/maintenance/animated-retag` unauth 401, rung repair log line + 0 rung rows still `format 1`,
    served APK sha = local, ERROR/WARN census.
    **Then GIF backfill (owner: mint a short admin token on the box):** HS256 JWT, 10 min, for the admin
    user, signed with config.toml `jwt_secret`, never written to disk outside `/tmp` (deleted after) ·
    dry run → read counts → apply with `confirm_count` → record run id + undo command here.
  - **Backup 12-07 22:22Z** `/root/sp-deploy-backups/s18-o1o11-20261207-222233/` (CT132): keyed DB export
    (quick_check ok, migr 49, 17,604 photos / 22,608 secure items / 54,273 blobs = live), APK
    `227378f1…`, `web-dist.tgz`, GIT_HEAD `04e7a7a`, SHA256SUMS ok; image `rollback-04e7a7a`
    (`7450e66d0dc9`). Script's own raw copy `…/20261207-222423/`.
  - **DEPLOYED 2026-12-07 22:27Z** box `43f23f0` (server + web + APK) via `deploy-fresh.ps1 -Branch dev
    -NoWipe -SkipAssets`. Verified: HEAD clean, image `a33a22d54684` started 22:27:22Z, restarts 0,
    health 200, `/blobs/x/stream` + `/admin/maintenance/animated-retag` unauth 401, **migr 50**, counts
    unchanged, served APK `07e55a84…` = local build. **Rung repair:** checked 133, fixed 133, missing 0
    ⇒ all 133 non-source rung blobs now `blob_format = 2` (133 not 132: one more rung written by the
    old writer since 12-03). Census since boot (ANSI stripped): **0 ERROR**; 9 WARN, all from the
    retag calls below (2 retag markers, 2 slow-request, 5 watchdog "request awaiting headers > 30 s"
    for the 161 s dry run).
  - **GIF backfill APPLIED 22:31:27Z** — dry run (161 s): scanned 14,183 `photo` rows, found 810
    (805 animated WebP, 5 GIF), unreadable 0. Apply `confirm_count = 810` (27 s): retagged 810,
    skipped 0, **run `aad0a54a-21b8-4484-acba-23ab04feed7b`**. DB proof: `media_retag_log` 810 rows,
    810 now `gif` (801 webp→webp, 4 `image/jpeg`→`image/webp`, 5 `image/jpeg`→`image/gif`), 810
    `photo_change_log` rows at 22:31:27 ⇒ both clients pick it up on their next delta. Library now
    gif 3,569 / photo 13,373 / video 662. Reports in `/root/sp-deploy-backups/s18-retag-{dry,apply}-*.json`.
    **Undo:** `POST /api/admin/maintenance/animated-retag/undo {"run_id":"aad0a54a-…","apply":true}`
    (admin; restores rows nobody changed since). Scan peaked RSS 3.3 GB (HWM) — whole v1 blobs are
    decrypted for phone uploads — back to 2.1 GB/6 GB after; don't run it casually.
  - **Owed (owner):** install the new APK. GIF album / badges: animated WebPs (e.g. `25393328.webp`)
    now show as GIFs and animate in the grid, both clients, after one sync. Video: open a big video
    (regular + Secure Gallery, phone + browser) — first frame should come in seconds, scrubbing works.
    **Box proof after that:** `client_logs` "Video playback summary" / "Video ready" rows with timings.
  - **After deploy, measure:** `client_logs` "Video playback summary" (Android, ms_to_ready,
    rebuffers) and "Video ready" (web, ms_to_metadata). If 4K rebuffers: the regular viewer's
    LoadControl caps the buffer at 2.5 MB (sized for local files) — raise it only with that data.
  - **Known, not done:** stream MIME for a legacy secure `gi.encrypted_blob_id` blob is
    octet-stream (players sniff; plays). Regular-viewer AUDIO still decrypts to a temp file.
  - **Tests:** server — rung writer records v2 + encrypted size; repair fixes a mislabelled row, is
    idempotent, leaves real v1 alone. Web — a server-backed video gets a streaming URL (token,
    gallery token, rendition), a local-only one keeps the blob path. Android — reader serves a
    frame re-read from cache without a fetch; prefetch fetches frame n+1 once.
  - **NOT doing:** re-encrypting the 30 big v1 originals to v2 (separate guarded job, next);
    transcoding; changing ExoPlayer buffer sizes without a measurement.

## 4k. Session 25–41 (2026-12-08 → 12-09) — §2 done items, F14/F15, Owner report Q1–Q13 (moved from TODO.md 2026-12-09, verbatim)

### §2 done items (session 25)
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

### F14/F15 backup replication (session 41)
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

#
### 2b. Owner report (2026-12-08, session 25) — work AFTER §2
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

## 5. Verification debt — as of 2026-12-03 (superseded by TODO.md "Owed checks")
**Owed on the S21+ (shipped + deployed; only the device check is left):** N1 (verified 11-26),
N3 scroll/covers/GIFs (both clients), N5 toggle off ⇒ no secure prompt, N6 fast-scroller thumb,
N9 secure sort (both clients), N10 secure GIF tiles animate, N12 Settings opens, L3 Secure screen,
G grid GIFs, F7 Room ≈ server count (box: 17,569 rows server-side incl. secured; phone Room 11,359
on 12-02 — compare against the phone's own eligible count, not the raw total).
Box-side: N3g purge of the 15 GIF-thumb runs after the owner looks.
**Closed 12-03 by §4i (c):** N7, N11, P2, B2 calibration, B4 rung backfill. **B3/#46 codec
backfill does NOT drain** (2 undecodable videos retried hourly) ⇒ §4i (d3).
A2/#38 also closed: migr 033 long since applied (box at 49), `photo_change_log` 17,602 rows.
Still open: A1/#42 badge counts (a client-side look, not a box query).
Device (S21+): B4 quality swap, E1/#43, F1/#41, D2/#50, E3, E3a, Z1e, B5.
Browser: B4 web quality swap, D2 iOS safe-area, A3/#51 virtualization, E3 web, Z1d.
Full detail: `git show f6c9ded^:todo.md`, section "2. Verification debt".
