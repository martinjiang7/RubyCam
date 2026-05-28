# VoiceCamera Edge-Case Test Specification

**Target release:** 6.4.33+  
**Purpose:** Structured checklist for automated and manual regression of known bugs and fixes.  
**Related:** [MANUAL_BROWSER_RESUME.md](MANUAL_BROWSER_RESUME.md) (browser resume release gate and harness commands)

---

## Conventions

| Field | Meaning |
|-------|---------|
| **ID** | Stable test case identifier (`TC-<AREA>-<NNN>`) |
| **Priority** | P0 = release blocker, P1 = should automate, P2 = manual/nice-to-have |
| **Tier** | Minimum test layer that can cover the case |
| **Automation** | `existing` = covered today; `partial` = harness exists but case not asserted; `gap` = needs new test |

**Tiers**

| Tier | Description | Typical command |
|------|-------------|-----------------|
| `unit` | JVM unit tests, no device | `./gradlew testDebugUnitTest` |
| `transport` | Phone HTTPS + curl/adb, no browser | `./scripts/test-resume-download.sh` |
| `disk-e2e` | Headless OPFS or disk-only Playwright | `.venv/bin/python scripts/browser_resume_e2e.py --disk-only-tests` |
| `chrome-agent` | Headed Chrome + real FS Access / agent mirror | `VC_AGENT_DISK=1 ./scripts/test-resume-download.sh` |
| `chaos` | Server/PIN restart, IDB clear, hard refresh | `VC_AGENT_CHAOS=1 ./scripts/test-resume-download.sh` |
| `firefox` | Firefox disk resume | `./scripts/firefox_browser_resume.sh` |
| `manual` | Requires human verification (Gallery, Nautilus, etc.) | — |

**Result codes:** `PASS` | `FAIL` | `SKIP` | `N/A`

---

## CAT-01 — LAN / HTTPS server & transport

### TC-SRV-001 — Start/stop/restart race

| | |
|---|---|
| **Issue** | Rapid start/stop/restart could leave server in wrong state. |
| **Fix** | Per-attempt `activeStartToken` / `sessionToken` (6.4.32). |
| **Priority** | P1 |
| **Tier** | `transport` |
| **Automation** | `partial` |

**Preconditions:** App installed; Wi‑Fi on; at least one media file.

**Steps**
1. Tap remote (Wi‑Fi) button to start server.
2. Immediately tap again to stop before connection dialog settles.
3. Repeat 3× rapidly.
4. Start server once more and open file list in browser.

**Expected**
- Server ends in a consistent ON or OFF state (no hung half-start).
- File list loads or login page appears; no duplicate listeners on port.

---

### TC-SRV-002 — HTTP worker pool under load

| | |
|---|---|
| **Issue** | Worker exhaustion under concurrent clients. |
| **Fix** | 12 client threads, TCP keepalive, 5‑min stream read timeout (6.4.32). |
| **Priority** | P2 |
| **Tier** | `transport` |
| **Automation** | `gap` |

**Preconditions:** Server running; session cookie; ≥2 files on phone.

**Steps**
1. Issue 8+ parallel Range GETs on different files (or repeated Range on one file).
2. While transfers run, load `/` index page.

**Expected**
- All requests complete (200/206) or fail cleanly; no indefinite hang.
- Index page responds within timeout.

---

### TC-SRV-003 — Empty file GET / Range

| | |
|---|---|
| **Issue** | Empty file GET returned incorrect 416 or invalid body. |
| **Fix** | 416 only when `total > 0 && bodyStart >= total`; skip stream when `total == 0` (6.4.32). |
| **Priority** | P1 |
| **Tier** | `transport` |
| **Automation** | `existing` (`edge_case_http_tests.py`) |

**Steps**
1. `HEAD /file/{empty}` — note `Content-Length`.
2. `GET /file/{empty}` — full body.
3. `GET /file/{empty}` with `Range: bytes=0-`.

**Expected**
- HEAD: length 0.
- Full GET: 200, empty body (not 416).
- Range on empty: 416 only if range start ≥ 0 and total is 0 per spec (document actual behavior once).

---

### TC-SRV-004 — Download-all ZIP duplicate entries

| | |
|---|---|
| **Issue** | ZIP contained duplicate entry names. |
| **Fix** | `uniqueZipEntryName` deduplication (6.4.32). |
| **Priority** | P2 |
| **Tier** | `transport` |
| **Automation** | `existing` (`TransferFormatTest` + `edge_case_http_tests.py`) |

**Steps**
1. `GET /download-all` with session.
2. Inspect ZIP entry list (`unzip -l`).

**Expected**
- Every entry name is unique.
- All source files present in archive.

---

### TC-SRV-005 — Complete clears transfer cache

| | |
|---|---|
| **Issue** | `handleFileComplete` left stale cache. |
| **Fix** | Validate item + `fileCache.clearItem()` (6.4.32). |
| **Priority** | P1 |
| **Tier** | `unit` / `transport` |
| **Automation** | `partial` |

**Preconditions:** Partial cache built for a file (interrupt mid-download or warm cache).

**Steps**
1. POST `/file/{name}/complete` with valid session.
2. Modify source file on phone (or replace) and request again.

**Expected**
- Cache entry cleared; subsequent GET reflects current file (ETag/length), not stale partial.

---

### TC-SRV-006 — Idle timeout and PIN lockout

| | |
|---|---|
| **Issue** | Server should auto-stop; brute-force PIN limited. |
| **Fix** | 5 min idle; 10 failed PIN attempts (existing behavior). |
| **Priority** | P2 |
| **Tier** | `manual` / `transport` |
| **Automation** | `gap` |

**Steps**
1. Start server; wait 5+ minutes with no traffic → server stops.
2. Start server; enter wrong PIN 10× → lockout / server off.

**Expected**
- Idle auto-stop.
- Lockout message; server disabled until user restarts from app.

---

## CAT-02 — Transfer cache (`TransferFileCache`)

### TC-CACHE-001 — Concurrent Range / stripe locks

| | |
|---|---|
| **Issue** | Unbounded lock contention. |
| **Fix** | 32 stripe locks (6.4.32). |
| **Priority** | P2 |
| **Tier** | `unit` |
| **Automation** | `partial` |

**Steps**
1. Run `TransferFileCacheTest` (and any concurrent stress if added).

**Expected**
- Unit tests pass; no deadlock under parallel meta reads.

---

### TC-CACHE-002 — clearItem on browser delete

| | |
|---|---|
| **Issue** | Cache not cleared when file deleted from browser. |
| **Fix** | `fileCache.clearItem(item)` in delete handler (6.4.32). |
| **Priority** | P1 |
| **Tier** | `transport` |
| **Automation** | `gap` |

**Preconditions:** Warm partial cache for file A.

**Steps**
1. POST `/file/A/delete`.
2. Re-add file A to phone (same name, different content).
3. GET with Range from 0.

**Expected**
- No stale partial served; full file or fresh cache.

---

### TC-CACHE-003 — Interrupt during cache append

| | |
|---|---|
| **Issue** | Append/stream races during cache build. |
| **Fix** | Striped locks; suffix I/O outside lock where safe (6.4.32). |
| **Priority** | P2 |
| **Tier** | `transport` |
| **Automation** | `partial` |

**Steps**
1. Start large file GET; abort client mid-body repeatedly.
2. Resume with Range from last confirmed byte.

**Expected**
- No corrupt cache file; resume continues or restarts cleanly.

---

## CAT-03 — Browser resume (core)

### TC-RESUME-001 — Interrupt and resume grows partial

| | |
|---|---|
| **Issue** | Resume must continue from disk bytes, not restart from 0. |
| **Fix** | `.vcpartial` size + HTTP Range (6.4.x). |
| **Priority** | P0 |
| **Tier** | `chrome-agent` |
| **Automation** | `existing` |

**Harness:** `VC_AGENT_DISK=1 ./scripts/test-resume-download.sh`

**Expected**
- Status “Resuming…”.
- Partial byte size increases; no Save picker on resume.
- Final file complete; `.vcpartial` removed.

---

### TC-RESUME-002 — No Save picker on resume

| | |
|---|---|
| **Issue** | Chrome showed Save/replace on resume. |
| **Fix** | Disk probe + stored handle before picker. |
| **Priority** | P0 |
| **Tier** | `chrome-agent` |
| **Automation** | `existing` |

**Expected**
- Agent report: no `unexpected_filechooser_on_resume`.

---

### TC-RESUME-003 — Stale IDB handle recovery

| | |
|---|---|
| **Issue** | “Partial file not found” after moved/deleted partial. |
| **Fix** | Verify handle; Open picker; `stale_handle` path (6.4.12+). |
| **Priority** | P0 |
| **Tier** | `disk-e2e` / `chaos` |
| **Automation** | `existing` |

**Harness:** `browser_resume_e2e.py --disk-only-tests` (orphan partial); chaos IDB clear cycle.

**Expected**
- Open dialog or guided recovery; no permanent fatal state.

---

### TC-RESUME-004 — Empty `.vcpartial` escape hatch

| | |
|---|---|
| **Issue** | Empty partial blocked resume. |
| **Fix** | Confirm → clear resume flag → Save new partial (6.4.32). |
| **Priority** | P1 |
| **Tier** | `disk-e2e` |
| **Automation** | `existing` |

**Harness:** `run_empty_final_partial_resume_test`

**Expected**
- User can start fresh download after confirming empty partial.

---

### TC-RESUME-005 — Server/PIN restart then resume

| | |
|---|---|
| **Issue** | New PIN/session broke disk-based resume. |
| **Fix** | Resume from disk bytes, re-login only (6.4.x). |
| **Priority** | P0 |
| **Tier** | `chaos` |
| **Automation** | `existing` |

**Harness:** `VC_AGENT_CHAOS=1 ./scripts/test-resume-download.sh`

**Expected**
- Partial grows after each cycle; final file after last cycle.

---

### TC-RESUME-006 — Resume before server reconnect

| | |
|---|---|
| **Issue** | Click Resume while HTTPS server down → error → later resumes fail. |
| **Fix** | Preflight HEAD; `vcFetchServer`; defer IDB store; network error preserves resume state (6.4.33). |
| **Priority** | P0 |
| **Tier** | `chrome-agent` |
| **Automation** | `existing` (`browser_resume_e2e.py --backlog-tests`) |

**Steps**
1. Stop phone HTTPS server (adb or app toggle).
2. In browser, click **Resume** (or Download on partial row).
3. Assert alert: phone unreachable; partial unchanged.
4. Start server; re-login if needed.
5. Click **Resume** again.

**Expected**
- Step 2: no corrupted IDB state; resume banner remains.
- Step 5: download completes from previous byte offset.

---

### TC-RESUME-007 — Network error during active transfer

| | |
|---|---|
| **Issue** | Generic fatal error instead of resumable interrupt. |
| **Fix** | `vcCode=network` / `truncated`; `vcMarkResumeNeeded` (6.4.33). |
| **Priority** | P1 |
| **Tier** | `chrome-agent` |
| **Automation** | `partial` |

**Steps**
1. Start download; abort network mid-transfer (route drop or server stop).
2. Restore network; resume.

**Expected**
- “Interrupted” or “Phone unreachable” messaging.
- Second attempt succeeds without clearing partial.

---

### TC-RESUME-008 — 416 with zero bytes written

| | |
|---|---|
| **Issue** | Stale Range state returned 416 with no recovery. |
| **Fix** | Reset partial, full GET retry (6.4.x). |
| **Priority** | P1 |
| **Tier** | `transport` |
| **Automation** | `gap` |

**Steps**
1. Request `Range: bytes=999999-` on small file (or simulate via cache mismatch).

**Expected**
- Client or server recovery path; download can complete.

---

### TC-RESUME-009 — 200 response to Range request

| | |
|---|---|
| **Issue** | Full 200 when 206 expected cleared partial incorrectly. |
| **Fix** | `checkResumeRangeResponse` detects mismatch (6.4.x). |
| **Priority** | P1 |
| **Tier** | `disk-e2e` |
| **Automation** | `gap` |

**Steps**
1. Resume with `bytesWritten > 0`; force server/file change so full 200 returned.

**Expected**
- Partial cleared with clear message; user can restart without broken IDB.

---

### TC-RESUME-010 — Orphan partial (IDB cleared, file on disk)

| | |
|---|---|
| **Issue** | Resume failed after clearing site data. |
| **Fix** | Disk-only resume from `.vcpartial` (6.4.x). |
| **Priority** | P0 |
| **Tier** | `disk-e2e` |
| **Automation** | `existing` |

**Harness:** `run_orphan_partial_test`

---

### TC-RESUME-011 — Cross-session / cross-browser partial

| | |
|---|---|
| **Issue** | Partial in Downloads not visible to new browser profile. |
| **Fix** | Open picker / same Downloads path (6.4.x). |
| **Priority** | P1 |
| **Tier** | `disk-e2e` / `firefox` |
| **Automation** | `existing` / `partial` |

**Harness:** `run_cross_browser_disk_test`; `firefox_browser_resume.sh`

---

### TC-RESUME-012 — Duplicate partial files

| | |
|---|---|
| **Issue** | `video.vcpartial` and `video (1).vcpartial` confused resume. |
| **Fix** | Verify largest/active; user deletes duplicates (documented). |
| **Priority** | P2 |
| **Tier** | `manual` |
| **Automation** | `gap` |

**Expected**
- Resume uses user-selected or verified partial; no silent wrong-file merge.

---

## CAT-04 — Linux Chrome & file picker

### TC-LINUX-001 — No Downloads folder picker on Linux

| | |
|---|---|
| **Issue** | FS Access API blocked for Downloads on LAN HTTPS. |
| **Fix** | File mode Save/Open, not directory picker (6.4.10+). |
| **Priority** | P0 |
| **Tier** | `chrome-agent` |
| **Automation** | `existing` |

**Environment:** Linux + Chrome.

**Expected**
- First download uses Save file dialog, not “Choose folder”.

---

### TC-LINUX-002 — Picker opens correct folder (startIn)

| | |
|---|---|
| **Issue** | Sidebar showed Downloads but saved to Documents. |
| **Fix** | Separate picker IDs; `startIn` from stored handle (6.4.14+). |
| **Priority** | P1 |
| **Tier** | `manual` |
| **Automation** | `gap` |

**Expected**
- After first save in Downloads, subsequent pickers open in same folder.

---

### TC-LINUX-003 — Stale `meta:downloadsDir` after upgrade

| | |
|---|---|
| **Issue** | Old IDB folder handle caused “can't open this folder”. |
| **Fix** | Auto-clear on Linux; never folder mode (6.4.10). |
| **Priority** | P2 |
| **Tier** | `manual` |
| **Automation** | `gap` |

**Steps**
1. Simulate old IDB or upgrade from 6.4.8 APK; clear site data once if needed.

**Expected**
- Download works after clear or auto-migration.

---

### TC-LINUX-004 — Finalize when `handle.move()` fails

| | |
|---|---|
| **Issue** | Linux could not rename partial to final. |
| **Fix** | Copy via pending handle / sibling / anchor fallback. |
| **Priority** | P0 |
| **Tier** | `chrome-agent` |
| **Automation** | `existing` |

**Expected**
- Final `.mp4` (or media file) present in Downloads; partial removed or warned.

---

### TC-LINUX-005 — partial_complete → Finish flow

| | |
|---|---|
| **Issue** | Full `.vcpartial` treated as complete before finalize. |
| **Fix** | **Finish** button; one final save prompt (6.4.x). |
| **Priority** | P0 |
| **Tier** | `disk-e2e` |
| **Automation** | `existing` |

**Harness:** `run_partial_complete_test`

---

### TC-LINUX-006 — Per-row Locate / Resume / Finish

| | |
|---|---|
| **Issue** | Buttons always targeted last file in list. |
| **Fix** | Row-scoped selectors (6.4.27+). |
| **Priority** | P1 |
| **Tier** | `manual` / `disk-e2e` |
| **Automation** | `existing` (`browser_resume_e2e.py --backlog-tests`; skips if &lt;2 files) |

**Steps**
1. Click **Locate** on row 1; verify dialog references row 1 filename.
2. Repeat for row 2.

**Expected**
- Each row operates on its own `data-filename`.

---

### TC-LINUX-007 — `(on disk)` after refresh / delete

| | |
|---|---|
| **Issue** | Stale “(on disk)” after file deleted locally or unverified cache. |
| **Fix** | Re-probe on load; session pin; drop pin when probe=`none` (6.4.25+). |
| **Priority** | P0 |
| **Tier** | `disk-e2e` |
| **Automation** | `partial` |

**Harness:** `run_disk_deleted_final_test`

**Steps**
1. Complete download; refresh → row shows `(on disk)`.
2. Delete final file on PC; refresh.

**Expected**
- `(on disk)` clears after step 2.
- `complete_unverified` never shows `(on disk)` without verified handle.

---

### TC-LINUX-008 — Deleted final re-download

| | |
|---|---|
| **Issue** | Skipped download when final removed from disk. |
| **Fix** | Clear final cache; allow fresh download (6.4.x). |
| **Priority** | P0 |
| **Tier** | `disk-e2e` |
| **Automation** | `existing` |

**Harness:** `run_disk_deleted_final_test`

---

## CAT-05 — File list, delete, sizes

### TC-MEDIA-001 — SI decimal file sizes in browser

| | |
|---|---|
| **Issue** | Sizes used 1024 (KiB); mismatch with Ubuntu Files. |
| **Fix** | 1000-based `kB`/`MB`/`GB` in Kotlin + JS (6.4.32). |
| **Priority** | P1 |
| **Tier** | `manual` / `unit` |
| **Automation** | `existing` (`TransferFormatTest` + `edge_case_http_tests.py`) |
2. Compare to browser file list `.size` text.

**Expected**
- Same rounding and unit labels (SI, not KiB).

---

### TC-MEDIA-002 — Browser delete removes file from phone

| | |
|---|---|
| **Issue** | Delete hid file in browser but left bytes on phone / ghost index. |
| **Fix** | Delete MediaStore URI + by-name + `DCIM/VoiceCamera/{name}`; success only if gone from disk and index (6.4.33). |
| **Priority** | P0 |
| **Tier** | `transport` / `manual` |
| **Automation** | `existing` (`edge_case_http_tests.py`) |

**Steps**
1. POST delete from browser (or UI Delete button).
2. Reload file list in browser.
3. adb: verify file absent under `/sdcard/DCIM/VoiceCamera/`.
4. Open Gallery/Files app on phone.

**Expected**
- Steps 2–4: file not listed anywhere.
- Delete returns 200 only when fully removed; 500 if incomplete.

---

### TC-MEDIA-003 — MediaStore row enriched with disk path

| | |
|---|---|
| **Issue** | Q+ MediaStore entries had `file=null`; delete skipped physical file. |
| **Fix** | Merge filesystem path into MS rows (6.4.33). |
| **Priority** | P1 |
| **Tier** | `manual` |
| **Automation** | `gap` |

**Expected**
- TC-MEDIA-002 passes on Android 10+ without legacy DATA column.

---

### TC-MEDIA-004 — Download-all consume deletes sources

| | |
|---|---|
| **Issue** | Same delete path as single-file delete. |
| **Fix** | `VoiceCameraMedia.delete()` in `consumeFilesAfterRemoteDelivery`. |
| **Priority** | P1 |
| **Tier** | `chrome-agent` / `manual` |
| **Automation** | `partial` |

**Steps**
1. Download-all with “remove from phone” confirm.
2. Verify phone has zero listed files (or only non-consumed).

**Expected**
- All ZIP sources removed from phone storage and index.

---

## CAT-06 — UI / settings

### TC-UI-001 — Settings shows app version

| | |
|---|---|
| **Issue** | No version visible in settings. |
| **Fix** | `Version X.Y.Z` at top of settings dialog (6.4.33). |
| **Priority** | P2 |
| **Tier** | `manual` |
| **Automation** | `existing` (`edge_case_http_tests.py`) |
2. Read first line.

**Expected**
- Text matches installed APK `versionName` (e.g. `Version 6.4.33`).

---

## Automation implementation

| ID | Title | Suggested implementation |
|----|-------|---------------------------|
| TC-RESUME-006 | Resume before server reconnect | `browser_resume_e2e.py --backlog-tests` (`run_resume_before_reconnect_test`) |
| TC-MEDIA-002 | Browser delete removes from phone | `edge_case_http_tests.py` (`test_browser_delete`) |
| TC-MEDIA-001 | SI size strings | `TransferFormatTest` + `edge_case_http_tests.py` (`test_si_sizes`) |
| TC-SRV-003 | Empty file GET/Range | `edge_case_http_tests.py` (`test_empty_file`) |
| TC-LINUX-006 | Per-row buttons | `browser_resume_e2e.py --backlog-tests` (`run_per_row_controls_test`) |
| TC-UI-001 | Settings version | `edge_case_http_tests.py` (`test_settings_version`) |
| TC-SRV-004 | ZIP duplicate names | `TransferFormatTest.uniqueZipEntryName` + `edge_case_http_tests.py` (`test_download_all_zip`) |

---

## Test run matrix (release gate)

Minimum before release when touching listed areas:

| Change area | Required tiers |
|-------------|----------------|
| `RemoteTransferManager.kt` browser JS | `unit` + `transport` + `disk-e2e` + `chrome-agent` |
| Resume/network error handling | + TC-RESUME-006 manual or automated |
| `VoiceCameraMedia.kt` / delete | + TC-MEDIA-002 |
| `TransferFileCache.kt` | `unit` + `transport` |
| Version strings only | TC-UI-001 smoke |

**Full regression command (browser JS):**

```bash
./gradlew testDebugUnitTest
./scripts/test-resume-download.sh
VC_AGENT_DISK=1 VC_FILE=VID_xxxx.mp4 ./scripts/test-resume-download.sh
VC_AGENT_CHAOS=1 VC_FILE=VID_xxxx.mp4 ./scripts/test-resume-download.sh
.venv/bin/python scripts/browser_resume_e2e.py --disk-only-tests
.venv/bin/python scripts/browser_resume_e2e.py --backlog-tests
python3 scripts/edge_case_http_tests.py --base https://PHONE:8443 --jar /tmp/cookies.jar --adb-serial SERIAL --file VID_xxxx.mp4
```

Edge-case HTTP/adb and backlog browser tests run automatically as part of `./scripts/test-resume-download.sh` after the curl transport checks.

---

## Traceability

| Release | Commits | Primary IDs |
|---------|---------|-------------|
| 6.4.33 | `7fdd1c0` | TC-RESUME-006, TC-RESUME-007, TC-MEDIA-002, TC-MEDIA-003, TC-UI-001 |
| 6.4.32 | `1cc15e6` | TC-SRV-001–005, TC-CACHE-001–003, TC-MEDIA-001, TC-RESUME-004 |
| 6.4.10–6.4.27 | `e008fda` + docs | TC-LINUX-001–008, TC-RESUME-001–005, TC-RESUME-010–011 |
