# TODO — Open work

> Open items only. Finished sessions (§1–§4i: plans, measurements, deploys, rollbacks) were moved verbatim to `TODO-completed.md` on 2026-12-03 — read the
> matching section there before re-planning an area it covers. Older history:
> `git show f6c9ded^:todo.md` / `git show f6c9ded^:todo-completed.md`.

**Ground rules (unchanged):** one conventional commit per issue on `dev`; every fix
ships with a test that fails without it; never commit red — `cargo test --bin
simple-photos-server`, `npx vitest run` + `npx tsc -b` in `web/`,
`.\gradlew.bat :app:testDebugUnitTest` (+ `:app:lintDebug`, 0 errors since D1), and the
touched `tests/` E2E files.

**Box state (2026-12-08 17:24Z):** CT132 runs `cb95f67` (migr 52). **O3 pets REBUILT** (batch `10d5ab30…`, undo in §1 O3; backup
`s25-o3apply-20261208-172354`). Rollback image `rollback-71b45aa` / `rollback-6d547a4` (pre-O3) — procedure in §1 O3.
GIF backfill run `aad0a54a-21b8-4484-acba-23ab04feed7b` applied (810 rows, undoable).

---

## 0. Session 13 plan (2026-12-03) — owner decisions + order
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

## 1. Owner report (2026-12-03) — not yet investigated or triaged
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
- [ ] **O2 People: one person split into many clusters**, especially across ages (child vs adult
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

## 2. Open engineering items (carried)
- [x] **Unknown `/api/...` GET returns 200 `text/html`** (the SPA fallback serves `index.html`), found
      12-07 verifying O11. Pre-existing, not from the deploy. An API client that typos a path gets HTML
      instead of a 404 — unknown `/api/*` should 404 JSON. Small server fix + E2E test.
  - **Plan (session 25):** `routes::api_not_found` = the `/api` router's own `.fallback` (axum 0.8 uses a
    nested router's fallback before the outer `fallback_service`) → `AppError::NotFound` JSON
    `{"error":"Not found"}`, logged at INFO (method + path; bots probe `/api/*`, WARN would pollute the
    census). Outside the wizard gate (unknown path ⇒ 404 even mid-wizard). Tests: unit — real `api_routes`
    nested under a `ServeDir` SPA fallback with a temp `index.html` ⇒ `/api/nope` 404 JSON, `/albums` still
    HTML (RED on HEAD: 200 html); E2E — unknown GET/POST under `/api` ⇒ 404 JSON (RED on HEAD: empty body).
  - **DONE (not deployed):** unit 831/831 (spa test watched RED: 200 html with the fallback removed); E2E
    `test_118` 6/6, watched 5/6 RED on a release build without the fallback; test_116/117 green; fmt + clippy 0.
- [x] **Log census grep was blind** (12-07): `docker logs` lines carry ANSI colour codes, so
      `grep -c ' WARN '` counted 0. **Fixed (session 25):** the box tooling is now committed in `scripts/box/`
      (`box.ps1` runner with `-Vars`, `census.sh` strips codes, `backup-db.sh NAME=… [ROLLBACK_TAG=…]` refuses a
      missing/unsafe name) — no more scratchpad copies lost on reboot. `tests/test_119_box_scripts.py` (6/6;
      the coloured-levels test watched RED as `ERROR: 0  WARN: 0` with the strip removed). Live census of the
      17:19Z boot: 0 ERROR, 1 WARN (sqlx slow statement, `SELECT p.encrypted_blob_id, p.encrypted_thumb_blob_id
      FROM …`) — watch, not chased. Earlier O7/O4 "0 WARN" claims: re-census only if a problem is suspected.
- [ ] **N2 Server stops answering until restarted** (browser spins then times out; process alive).
      N2a watchdog deployed 11-26 (`af5ffca`), diagnostics only. **On the next death:** grep
      "N2 watchdog" in `docker logs` and match the fingerprint to suspicions S1–S4 (archive §4,
      "N2 suspicions") before fixing anything.
- [ ] **F5** Album manifests that reference a device row's *own* (orphan) blob id lose that member
      when the P3 twin-collapse moves the row onto the canonical blob. Rare (blob dedup missed — e.g.
      videos with no `content_hash`); remap ids in local manifests if it shows up.
- [ ] **F14** Backups don't replicate moved originals' `photos` rows (parity with the clone era:
      membership + encrypted blob/thumb only).
- [ ] **F15** `backup_list_blobs` hides secure blobs from the primary's delta ⇒ re-sent every sync
      (pre-existing for clones).
- [ ] **A1/#42** badge counts — a client-side look, not a box query.
- [x] **Box re-check (from §4i e):** the 2 undecodable videos reach attempt 3, log one "retiring
      video rendition" WARN each, then go silent. **Checked 12-08 (live DB copy):** all 26 failing rungs are at
      attempt 3, incl. `b0fcab30…`/`b9f4bd9f…` ("no decodable video stream", retired 12-03 10:22); no attempt
      since, across several boots.
- [ ] **N3g purge — owner's call:** 15 GIF-thumb regen runs (1,015 blobs / 4.46 GB) sit in
      `.quarantine/`. After the owner looks at secure GIF tiles on both clients: purge one run at a
      time, endpoint dry run first, `confirm_count` = rows. Undo per run until then. Run ids:
      `SELECT DISTINCT run_id FROM gif_thumb_regens`.
- Watch only: one v1 monolithic-blob `OutOfMemoryError` (12-01) in `downloadAndDecryptBlobToFile`;
  not repeated.

## 2b. Owner report (2026-12-08, session 25) — work AFTER §2
Recorded as reported; each needs a measurement before a plan (same rule as §1). Client named where the owner
named it; "both?" = check web too. Prior notes to read first are in brackets.
- [ ] **Q1 Android: Back inside a secure album leaves the Secure Gallery.** Phone Back from a secure album goes
      to the normal gallery; it should return to the Secure Gallery screen. [L3 Secure screen, nav back stack]
- [ ] **Q2 Android: per-day select is a "Select" label.** Should be a bubble (circle check) on the day header
      that selects every item of that day in one tap.
- [ ] **Q3 Justified grid makes portrait photos tiny.** Rows are built, columns aren't — a row with a pano or
      several landscapes shrinks portraits until they're hard to see. Grid needs reworking (both?).
      [justified-grid-pano-lookback 06-19, A3/#51 virtualization, N6 scroller]
- [ ] **Q4 Album ⋮ menu everywhere, with Slideshow.** Every opened album gets a top-right 3-dot menu with options
      such as Delete; **Slideshow is the big missing one** (both?). [burst-secure-search-slideshow 06-22]
- [ ] **Q5 Multi-window: grey out "New window" at the limit** instead of saying "limit reached". [#21 todo2]
- [ ] **Q6 Panoramic photos still misdetected** (both directions? measure). [item07 pano false positives 07-01]
- [ ] **Q7 Viewer zoom-out drifts off screen forever.** Zooming out should stay snapped to the photo (min scale
      = fit, re-centre on release) (both?).
- [ ] **Q8 Secure Gallery: a "Recently added" section** like the main library.
- [ ] **Q9 Smart albums (People, Memories, Trips): swiping in the viewer doesn't show the album's items.** Opening
      a photo then scrolling walks something else instead of that album's list. [E3/E3a viewer resolver]
- [ ] **Q10 Android: screen off ⇒ playing video must pause** (it keeps playing). [O5 autoplay]
- [ ] **Q11 Android: unlocking the phone while in the Secure Gallery doesn't re-verify.** Expected: on screen
      off/lock, leave the secure section for the regular gallery; on return show the unlock option to re-open
      it. [O7 secure token renewal, web secure token, biometric item17]

## 3. Owed checks (shipped + deployed; only the look is left)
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
- Older: B4 quality swap, E1/#43, F1/#41, D2/#50, E3, E3a, Z1e, B5.

**Browser:** V1/V2/V5 · N3 · N9 · B4 web quality swap · D2 iOS safe-area · A3/#51 virtualization ·
E3 web · Z1d.

**Server-side proof:** N7 — during the next processing pass the discover sections stay up; any
failure shows in `client_logs` as "<section> list failed".
