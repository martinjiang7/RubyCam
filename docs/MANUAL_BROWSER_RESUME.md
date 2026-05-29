# Agent disk browser resume test

**Release gate:** Any change to browser download/resume JavaScript in [`RemoteTransferManager.kt`](../app/src/main/java/com/example/rubycam/RemoteTransferManager.kt) must pass the **agent-driven disk test** on a real PC + phone before release.

## Disk-only resume (6.4.8+)

- **No IDB checkpoints** for download progress (`dl:` / `saved:` removed).
- On each Download click the browser checks the **Downloads folder** (one-time folder picker on Windows/Mac; stored as `meta:downloadsDir` in IDB).
- Final file exists with matching size → **“Already on disk”**, no download.
- `*.vcpartial` exists → resume from **file size on disk** (cross-browser: same path in Downloads).
- Human-readable sizes in the file list (`kB` / `MB` / `GB`) use **decimal SI** (multiples of 1000), matching **Ubuntu Files** (Nautilus), not 1024-based units. Exact byte lengths used for resume (`data-plain-length`) are unchanged.

## Linux Chrome (6.4.10+)

Chrome on Linux **blocks** File System Access API access to the Downloads directory from LAN HTTPS origins. RubyCam avoids this by:

- **No folder picker** on Linux — uses Save/Open file dialogs instead.
- **No `startIn: 'downloads'`** on Linux — the Save dialog may open in Home; navigate to Downloads once on first save.
- After the first successful save, later pickers open in the **same folder as your `.vcpartial`** (6.4.14+ uses the stored file handle as `startIn`, which overrides Chrome’s remembered picker folder).

### Picker sidebar vs actual save folder (6.4.14+)

Chrome’s Save dialog can **highlight Downloads in the sidebar** while the active directory is **Documents** (or Home). The file is saved wherever you click **Save** — not where the sidebar points.

Older VoiceCamera/RubyCam builds used one picker id (`voicecamera-dl` / `rubycam-dl`) that remembered the last folder and could override `startIn: 'downloads'`. If you once saved to Documents, later downloads could land there even when the sidebar showed Downloads.

**6.4.14 fixes (RubyCam 7.1+ ids):**
- Partial Save/Open pickers use id `rubycam-partial`; finalize Save uses `rubycam-final`.
- When a `.vcpartial` or final file handle exists, it is passed as `startIn` so the picker opens in **that file’s folder** (takes precedence over remembered id).
- First save on Linux shows: *“Navigate to Downloads and save `{name}.vcpartial` there.”*

**If files are already in Documents:**
1. Move `.vcpartial` / final file to Downloads manually, **or**
2. Chrome → Site settings → your LAN origin → **Clear data** (resets picker memory), then save the first partial in Downloads again.

### First save on Linux

1. Click **Download** — Chrome opens a **Save file** dialog (not “Choose folder”).
2. If the dialog opens outside Downloads, navigate to your Downloads folder and save `{name}.vcpartial` there.
3. Resume and finalize use the same location; later saves should open in Downloads automatically.

### If you still see “can't open this folder … system files”

You may have stale site data from an older build (6.4.8–6.4.9) that stored a Downloads folder handle:

1. Force-stop RubyCam on the phone and reopen (ensure the latest APK is loaded).
2. In Chrome: Site settings → your LAN origin (e.g. `https://192.168.68.10:8443`) → **Clear data** / IndexedDB.
3. Hard refresh the file list (Ctrl+Shift+R) and try Download again.

6.4.10 clears `meta:downloadsDir` automatically on Linux and never reuses folder-picker mode there.

### Already on disk (6.4.13+)

On Linux file mode the browser cannot scan Downloads automatically like Windows/Mac folder mode. Complete-file skip uses three layers:

1. **Stored final file handle** in IndexedDB (`file:final:{name}`) — verified by size on each Download click.
2. **`rc_final:` localStorage cache** — hint only; verified via live file handle before skip. Cleared when the file is deleted.
3. **Open file dialog** — when a stored handle exists but permission was denied (`complete_unverified`), or when a size cache hints a prior save in this browser.
4. **Locate on disk** button (Linux file mode) — use it **on the same row** as the file you saved. The Open dialog must select a file whose **basename** matches that row (case-insensitive), and byte size must match. If you pick a different `VID_…` name, use **Locate** next to that file’s row instead. (RubyCam 6.4.27+ fixes each row’s Locate/Resume/Finish button so it no longer always targets the last file in the list.)

### On-disk row vs page refresh (6.4.25+)

Each load of the file list **re-probes** IndexedDB and localStorage. If Chrome has not re-granted read/write on a stored handle yet, `(on disk)` can depend on that probe. After a successful **Locate** or finished **Download**, the app records a **session pin** so the row stays `(on disk)` while the probe still agrees there is relevant state (active partial/stale resume, **`complete`** from a verified final handle/folder scan, or other non‑`none` disk state). **`(on disk)`** is intended to mean verified completion (successful size check via the stored final handle, or folder mode found the file) — **not** “cache hints complete” alone. If you delete the file on disk so the probe returns **`none`**, the session pin is dropped and **`(on disk)`** clears on refresh instead of lingering from pinned session state. When permission is **`denied` / `prompt`** and only a cached size hinted completion (**`complete_unverified`**), the row does not show **`(on disk)`** until **Locate / Download** restores a verified handle. Closing the browser tab clears the pin.

After a refresh, file handles may need permission again. Click **Resume** once and wait — do not double-click. The app re-requests access to the stored `.vcpartial` handle when possible; only one file dialog should appear (Open partial, or Save partial on a fresh start).

Chrome often **cannot rename** a user-picked file in Downloads (`handle.move()` fails even when no `.mp4` exists yet). RubyCam now:

1. On **Finish** (partial already complete), prompts once for the final `.mp4` path while your click is still valid.
2. On completion, **copies** the partial into the final file via the pending handle, the partial’s parent folder, or a browser download fallback — **no second Save dialog** at the start of a fresh download.
3. If you cancel the final save prompt, finalize tries the partial’s parent folder, then a browser download fallback.

A **full-size `.vcpartial` is not final** until finalize runs. If finalize was interrupted, the row shows **Finish** (not “on disk”). Click **Finish** or the filename — you will be prompted for the `.mp4` save location, then the partial is copied to `.mp4`.

After a complete download in this browser, reload the page and click Download again — you should see **“Already on disk”** with no Save/replace prompt.

### Resume after interrupt (6.4.11+)

On Linux, resume cannot scan Downloads automatically — it relies on a stored file handle or an **Open file** dialog:

1. After an interrupt, click **Download** again (or **Resume**).
2. Chrome opens an **Open** dialog — select the **same** `{name}.vcpartial` in Downloads (do **not** Save As a new name).
3. Chrome remembers the handle after a successful open; later resumes may skip the dialog.

### Stale handle recovery (6.4.12+)

If resume shows *"Download failed: … could not be found"* or *"Partial file not found"*:

- The stored file handle pointed at a deleted/moved `.vcpartial` (common after duplicate partials or manual cleanup).
- 6.4.12 verifies handles before writing and prompts **Open** to re-select the partial instead of failing hard.
- Delete duplicate `.vcpartial` files; keep the largest/active one.

If you previously got duplicate partials (e.g. `video.vcpartial` and `video (1).vcpartial`):

- Delete the **older/smaller** `.vcpartial` manually from Downloads.
- Clear site data only if resume still fails (see above).

## Prerequisites

- Phone on same Wi‑Fi as PC, USB debugging enabled
- RubyCam **6.4.14+** installed
- At least one video/photo on the phone
- Google Chrome on the PC (`DISPLAY` set for headed mode)

## Run (primary — agent / CI)

```bash
cd RubyCam
RC_FILE=VID_xxxx.mp4 ./scripts/agent_browser_resume.sh
```

Or via the full suite:

```bash
RC_AGENT_DISK=1 RC_FILE=VID_xxxx.mp4 ./scripts/test-resume-download.sh
```

Or chaos test (server/PIN restarts, hard refresh, stale IDB, Resume clicks):

```bash
RC_FILE=VID_xxxx.mp4 ./scripts/agent_chaos_resume.sh
```

Or via the full suite:

```bash
RC_AGENT_CHAOS=1 RC_FILE=VID_xxxx.mp4 ./scripts/test-resume-download.sh
```

Optional:

- `RC_RESTART_CYCLES=3` — interrupt/resume cycles for agent-disk (default 3)
- `RC_CHAOS_CYCLES=5` — chaos test cycles (default 5)
- `RC_DEBUG=1` — always write debug artifacts even on success
- `RC_DEBUG_DIR=/path/to/dir` — custom artifact directory

## Test pyramid

Full edge-case catalog (IDs, steps, automation status): [TEST_SPEC_EDGE_CASES.md](TEST_SPEC_EDGE_CASES.md).

| Tier | Command | Validates |
|------|---------|-----------|
| Transport | `./scripts/test-resume-download.sh` (default) | JVM + curl Range + phone cache + headless OPFS disk E2E |
| **Chrome acceptance** | `RC_AGENT_DISK=1 ./scripts/test-resume-download.sh` | Real Chrome resume; partial/final on disk |
| **Chaos acceptance** | `RC_AGENT_CHAOS=1 ./scripts/test-resume-download.sh` | Multi server/PIN restart, hard refresh, stale IDB, Resume button |
| **Edge-case backlog** | `python3 scripts/edge_case_http_tests.py …` / `browser_resume_e2e.py --backlog-tests` | Delete-on-phone, empty file, SI sizes, settings version, resume-before-reconnect (see [TEST_SPEC_EDGE_CASES.md](TEST_SPEC_EDGE_CASES.md)) |
| **Firefox acceptance** | `./scripts/firefox_browser_resume.sh` | Firefox disk resume after server/PIN restart |

## What the chaos agent script does

[`agent_chaos_resume.sh`](../scripts/agent_chaos_resume.sh) simulates a real user recovering from repeated failures:

1. **First download** — interrupt mid-transfer (network abort).
2. **Each cycle** (default 5):
   - **Stop/start HTTPS server** on phone via adb (new PIN each time).
   - **Re-login** in Chrome, or **hard refresh** every other cycle.
   - Every 3rd cycle: **clear IDB partial handle** (partial file kept on disk).
   - Click **Resume** banner button if visible, else **Download**.
   - Interrupt again; assert partial grows, no fatal dialogs.
3. **Final cycle** — complete download after another server restart + new PIN.

Fails on: `Download failed`, `could not be found`, unexpected Save picker on resume, partial not growing, missing final file.

Artifacts: `artifacts/browser-chaos-TIMESTAMP/` (same layout as agent-disk).

## What the agent script does

- Starts remote transfer on the phone (adb)
- Opens **headed Chrome** with real File System Access resume logic (no `rc_e2e` OPFS shim)
- Uses `rc_agent_disk=1` mode: OPFS handle for automation + localhost mirror to `~/Downloads` for verification (native Save picker is not automatable on Linux)
- Interrupts via network route abort (same as headless E2E)
- Restarts phone server between cycles (new PIN each time)
- Asserts: no filechooser on resume, partial file grows on disk, final file in `~/Downloads`
- On failure: writes debug bundle under `artifacts/browser-resume-TIMESTAMP/`

## Debug artifacts (for Cursor Agent triage)

| File | Contents |
|------|----------|
| `report.json` | Phase, failures, IDB snapshots, dialog/filechooser log |
| `trace.zip` | Playwright trace (open in Playwright trace viewer) |
| `console.log` | Browser console output |
| `network.jsonl` | `/file/` request log |
| `screenshots/` | Per-phase screenshots |
| `idb/` | Legacy IDB snapshot (optional debug) |
| `downloads.txt` | `~/Downloads` listing snapshot |

**Agent workflow:** read `report.json` first → check `failures` and `phase` → open matching screenshot → inspect `console.log` / `network.jsonl` → fix [`RemoteTransferManager.kt`](../app/src/main/java/com/example/rubycam/RemoteTransferManager.kt) → re-run.

## Failure triage

| Symptom | `report.json` signal | Likely cause | Fix |
|---------|---------------------|--------------|-----|
| Replace dialog on resume (Chrome) | `unexpected_filechooser_on_resume` | Save picker on resume | Disk probe resumes existing `.vcpartial` |
| Restart from 0 after PIN | `partial lost after server/PIN restart` | Partial not on disk | Ensure Downloads folder; check `.vcpartial` path |
| Already on disk skipped | status `Already on disk` | Final file exists | Expected — delete file to re-download |
| Partial file size mismatch | alert in `dialog_log` | Corrupt partial | Delete `.vcpartial` and restart |
| File not found on resume | `fatal_download_dialog` | Stale IDB handle | 6.4.12+ Open picker recovery; delete orphan partials |
| Final file missing | `final file missing` | finalize/move failed | `finalizePartialHandle` |

## Disk-only tests

```bash
.venv/bin/python scripts/browser_resume_e2e.py --disk-only-tests
```

Covers: skip when final on disk (dir + file mode), cache-only complete skip, orphan partial after IDB clear, cross-session partial import/resume.

## Expected behavior (automated assertions)

### First download

- Save picker fires once (handled by Playwright `filechooser`)
- File writes as `~/Downloads/{name}.vcpartial`
- IDB checkpoint `mode: stream-disk`, `bytesWritten` ≥ interrupt threshold

### Resume (after interrupt)

- Status shows **Resuming…**
- **No** filechooser event
- **No** replace/overwrite dialog
- Partial file byte size increases

### After server restart + new PIN

- Re-login with new PIN
- Resume continues from checkpoint; still no picker

### Complete

- Final file in `~/Downloads/{name}`
- No leftover `*.vcpartial`
- IDB partial cleared; `saved:` marker present

## Optional human fallback

For interactive debugging only:

```bash
RC_FILE=VID_xxxx.mp4 ./scripts/manual_browser_resume.sh
```

Browser opens to login page immediately (URL visible). You click files and confirm dialogs manually.

## Verification commands

```bash
# Partial / final files on PC
ls -la ~/Downloads/*.vcpartial ~/Downloads/VID_*.mp4

# Latest agent artifacts
ls -la artifacts/browser-resume-*/report.json
```

Automated regression: `./scripts/test-resume-download.sh`  
Chrome acceptance: `./scripts/agent_browser_resume.sh` or `RC_AGENT_DISK=1 ./scripts/test-resume-download.sh`  
Firefox acceptance: `./scripts/firefox_browser_resume.sh`
