# VoiceCamera — Max recording resolution (S8-class devices)

**Context:** Primary test device Samsung Galaxy S8 (SM-G950U1, Android 9). App uses CameraX 1.4.2 with Preview + ImageCapture + VideoCapture + ImageAnalysis (person pose). External audio is muxed in `VideoPcmAacMuxer.kt` after CameraX writes a **video-only** MP4.

**Observed ceiling today:** **720×1280** (HD portrait) on **both** front and back, even after:

- Fixing `QualitySelector` order (was SD-first → 480×720; now FHD-first)
- Preview + ImageAnalysis fixed at **480×720**
- ImageCapture capped to **1920×1080** 16:9 (not 1920×1920)
- **`BindMode.RECORDING`**: unbind `ImageCapture` while encoding
- Disabling person detection (no `ImageAnalysis`)

---

## 1. Why CameraX caps at 720×1280 on this device

CameraX does **not** give each use case an independent sensor pipe when multiple use cases are bound to one camera. It builds a **single session** (often via **Stream Sharing** / a **virtual camera**), then **`ResolutionsMerger`** picks sizes that satisfy **all** attached surfaces and the HAL’s stream combination rules.

### Log evidence pattern (S8, May 2026 sessions)

| Stage | What logs show | Implication |
|--------|----------------|-------------|
| **A. Wrong quality order (fixed)** | `rawSupportedQualities=[FHD, HD, SD]` but `orderedForSelector=[SD, HD, FHD]` → `Set custom ordered resolutions = [720x480, 1280x720, 1920x1080]` → `suggested resolution 480x720 is not in custom ordered resolutions` → `MediaFormat` **480×720** | App bug: reversed `Quality.getSortedQualities()` made CameraX prefer SD. **Not** the current 720×1280 issue. |
| **B. Correct selector, merger wins (current)** | `orderedForSelector=[FHD, HD, SD]` and `Set custom ordered resolutions = [1920x1080, 1280x720, 720x480]` **then** `VideoCapture: onSuggestedStreamSpecUpdated: StreamSpec{resolution=720x1280, ...}` and `suggested resolution 720x1280 is not in custom ordered resolutions [1920x1080, 1280x720, 720x480]` | **Software asks for FHD; merged session negotiates HD portrait.** Encoder follows **720×1280**, not 1920×1080. |
| **C. Stream sharing / virtual camera** | Virtual camera id in bind path; merger activity when Preview + Analysis + Video share one configuration | One shared configuration; video cannot “opt out” to full sensor while preview stays small. |
| **D. Portrait vs landscape tables** | Ordered list is **landscape** (1920×1080); suggested spec is **portrait** (720×1280) | UI/preview is portrait; HAL/CameraX maps qualities to **9:16** output. Merger may not offer FHD portrait in the **combined** stream set even if FHD exists for video-only. |
| **E. RECORDING bind + no analysis** | Still **720×1280** with `ImageCapture` removed and person detection off | Cap is **not only** still capture or ML Kit — **Preview + VideoCapture** sharing is enough to hold HD on this OEM. |

**Plain summary:** On S8, FHD is **advertised** for `VideoCapture` qualities, but the **merged** stream configuration for concurrent use cases stabilizes at **720×1280**. That is a **platform/CameraX + HAL stream-combination** limit, not a wrong `QualitySelector` anymore.

**“Raw sensor + downscale for preview” in CameraX alone:** Not supported. You need **separate Camera2 outputs** (or accept record-only bind with minimal preview).

---

## 2. Approach comparison

| Approach | Max res on S8-class | Multi-camera / lifecycle | Audio (VoiceCamera) | APK / maintenance | Fit for VoiceCamera |
|----------|---------------------|---------------------------|---------------------|-------------------|---------------------|
| **CameraX (current)** — Preview + IC + Video + Analysis; RECORDING omits IC | **720×1280** observed; FHD listed but merger blocks | Excellent (`ProcessCameraProvider`, lifecycle) | **Already solved** (video-only + PCM/AAC mux) | Low; already shipped | Keep for **preview, photo, person, camera cycle** |
| **CameraX — VideoCapture + Preview only** (no IC/Analysis while idle) | May still hit merger; worth one experiment | Good | Same mux | Low | Quick test only; unlikely alone to beat 720×1280 on S8 |
| **CameraX — VideoCapture only while recording** | Sometimes higher; OEM-dependent; preview frozen/black | Awkward UX | Same mux | Low | Stopgap, not product goal |
| **Camera2 record path** — `StreamConfigurationMap.getOutputSizes(MediaRecorder/Surface)` / `Recording` profile; dedicated session at max size | **Usually yes** — pick largest 16:9 or camcorder size per `cameraId` | Manual (you own open/close, rotation, torch, flip) | Keep **existing** `AudioRecord` + `VideoPcmAacMuxer` (encode to temp file or surface) | Medium; ~1 module + lifecycle glue | **Recommended record engine** |
| **MediaRecorder / MediaCodec direct** | Same sizes as Camera2 (Camera2 configures recorder) | Manual | Mux: either MediaRecorder AV or continue PCM sidecar | Medium–high | Use **inside** Camera2 path, not instead of it |
| **GStreamer** (`ahcsrc` / `androidmedia`, `camerabin2`, JNI) | Can reach max **if** element opens Camera2 with chosen size | You reimplement lifecycle, permissions, errors | **Hard** — sync, clock, pause; redo what `VideoPcmAacMuxer` already does | **Large** APK (+20–80 MB typical), NDK, plugins, device QA | **Phase C only** if Camera2 fails on specific OEMs |
| **Prebuilt CameraX Recorder only** | Same merger limits when combined with Preview | N/A | Built-in AAC — **conflicts** with Vosk shared mic design | Low | Poor fit unless app drops separate PCM pipeline |

---

## 3. GStreamer on Android (specifics)

### Typical pipelines

- **Camera2-backed (common on Android):**  
  `ahcsrc` / `androidmedia` → `videoconvert` → `x264enc` or hardware encoder → `h264parse` → `mp4mux` → `filesink`  
- **Legacy / desktop-style:**  
  `camerabin` / `camerabin2` (plugins-bad) — higher-level, less control on Android NDK builds.

`ahcsrc` and similar elements generally talk to **Camera2** (or legacy API), **not** CameraX’s `ResolutionsMerger`. So they **can** request full **camcorder** / `Surface` sizes from `StreamConfigurationMap` **without** sharing a virtual camera with Preview — **if** you open a dedicated session (or use a GStreamer pipeline that does).

### vs CameraX Recorder

| Topic | GStreamer | CameraX + Camera2 record |
|-------|-----------|---------------------------|
| **Max resolution** | Yes, with correct caps/session | Yes, with dedicated Camera2 session |
| **Concurrent preview + max encode** | Two pipelines or one pipeline with tee — **your** problem | Camera2: 2 surfaces in one session, or 2 sessions if HAL allows |
| **APK size** | +libs, plugins, ABI splits | +0 (platform APIs) |
| **Latency** | Buffering, pipeline preroll | Lower with `MediaCodec` surface |
| **Audio + Vosk** | Rebuild clocks, A/V sync, stop/start | **Reuse** `VoskVoiceHelper` + `VideoPcmAacMuxer` |
| **Maintenance** | Versions, OEM quirks, security updates | Kotlin + Android docs |

**Verdict:** GStreamer is **not** worth it for VoiceCamera **unless** Phase B Camera2 still fails on a named device after diagnostics. Complexity >> benefit vs a **recording-only Camera2** module that feeds the **existing** muxer.

**Minimal PoC (if ever needed):** JNI or `gst-android` skeleton that records 10 s to `/sdcard/` with `ahcsrc` at fixed 1920×1080 — **document only**; do not merge into main app until Phase B numbers are known.

---

## 4. Recommended path (phased)

### Phase A — Diagnostics (1–2 days)

**Goal:** Prove per-camera **HAL maximum** vs **CameraX merged** ceiling.

- Log for each `cameraId` (back, front, tele if any):
  - `StreamConfigurationMap.getOutputSizes(MediaRecorder::class.java)` (or `SurfaceHolder` / `ImageFormat.JPEG` for still max)
  - `getOutputSizes(MediaCodec::class.java)` if using surface encoding
  - High-speed / `SCALER_STREAM_CONFIGURATION_MAP` limits if needed
- Log at record start: `VideoRecordEvent` / `MediaFormat` width×height (re-enable **short** debug lines; v3 removed verbose logs).
- Optional: tiny **debug screen** or one-shot dump from Settings.

**Deliverable:** Table on S8: e.g. “HAL max 1920×1080 / 3840×2160” vs “CameraX merged 720×1280”.

### Phase B — Recording-only Camera2 path (primary fix)

**Goal:** **Highest practical resolution per lens** while keeping CameraX for idle UX.

**Flow:**

1. **Idle:** CameraX `FULL` — Preview, ImageCapture, ImageAnalysis, VideoCapture (or drop VideoCapture from idle bind to reduce merger work — optional).
2. **On record start** (after voice clip, before mic):
   - Stop / unbind CameraX video (or entire provider).
   - Open **Camera2** `CameraDevice` + `CameraCaptureSession` with:
     - **Record surface:** max size from Phase A (prefer largest **16:9** or native camcorder; match orientation).
     - **Preview surface:** lower size (e.g. 480×720) **or** reuse `TextureView` / `PreviewView` bridge if HAL supports 2 outputs at different sizes in one session.
   - `MediaRecorder` or `MediaCodec` + `MediaMuxer` → temp MP4 (video-only, same as today).
3. **On record stop:** Close Camera2 session; rebind CameraX `FULL`.
4. **Unchanged:** `VoskVoiceHelper` shared mic → PCM → `VideoPcmAacMuxer.mux`.

**If HAL cannot do preview + max record in one session:** Short preview freeze, lower-res preview during record, or **second** “preview-only” Camera2 session (only if `getConcurrentStreamingCameraIds()` / combination map allows — test on S8).

### Phase C — GStreamer (optional)

Only if Phase B on a specific OEM cannot reach HAL max after trying:

- Alternate session / encoder
- Different container

Not for S8 until Phase A/B data says Camera2 max &lt; gallery expectation.

---

## 5. Proposed code layout (interfaces only — no full impl)

```
app/src/main/java/com/example/voicecamera/
  camera/
    CameraCapabilities.kt      // StreamConfigurationMap per cameraId; data class MaxVideoSize
    CameraCapabilitiesLogger.kt // Phase A: log sizes + CameraX merged size
    RecordSessionController.kt  // Phase B: lifecycle-owned facade
    Camera2VideoRecorder.kt     // open device, build session, MediaRecorder/MediaCodec → File
    CameraSessionCoordinator.kt // handoff: CameraX ↔ Camera2 (main thread + background HandlerThread)
```

**`RecordSessionController` (sketch):**

```kotlin
interface RecordSessionController {
    fun logCapabilities(context: Context, cameraIds: List<String>)
    suspend fun startRecording(
        cameraId: String,
        previewSurface: Surface?,  // optional lower-res
        outputFile: File,
        onStarted: () -> Unit,
        onError: (Throwable) -> Unit,
    )
    fun stopRecording(onFinished: (File) -> Unit)
    fun isRecording(): Boolean
}
```

**`MainActivity` integration points:**

- `beginVideoCapture` → call coordinator instead of `VideoCapture.output.prepareRecording` when `USE_CAMERA2_RECORD=true` (feature flag).
- `bindUseCases` / `restoreFullBindAfterRecording` → coordinator ensures CameraX rebound after Camera2 close.
- `cycleCamera` → blocked while recording (already); capabilities rebuilt per `CameraEntry.cameraId`.

**Feature flag:** `BuildConfig` or `SharedPreferences` `use_camera2_recorder` for A/B on S8 vs S9.

---

## 6. Comparison table (decision summary)

| Criterion | Stay CameraX-only | **Camera2 record path (recommended)** | GStreamer |
|-----------|-------------------|----------------------------------------|-----------|
| S8 max res (expected) | 720×1280 | 1080p+ if HAL lists it | Similar to Camera2 if configured |
| Effort | Done | Medium | High |
| Risk | Known cap | Session handoff, rotation | APK, sync, support |
| Keeps voice + person + mux | Yes | Yes | Rebuild audio |
| All cameras | Yes (cycle) | Yes (per-id map) | Yes |

---

## 7. Action items for product owner

1. **Approve Phase A** — restore minimal resolution logging (or debug screen).
2. **Approve Phase B** — implement `Camera2VideoRecorder` behind flag; keep CameraX for photo/person/preview when not recording.
3. **Defer GStreamer** unless a device fails Phase B with documented HAL sizes.
4. **Acceptance test:** For each camera in cycle, exported MP4 width×height ≥ previous 720×1280 where HAL allows; muxed audio unchanged; voice stop during record still works.

---

## 8. v4.4 — Dual-stream Camera2 for back PERSON_AUTO (UHD-preserving)

**Constraint:** Back PERSON_AUTO records must stay **UHD** (3840×2160) and still auto-stop 5 s
after the person leaves the frame. Binding CameraX `ImageAnalysis` concurrent with `VideoCapture`
forces ResolutionsMerger to portrait HD on every device we tested, so the CameraX path is unusable
when both UHD and live person detection are required.

**Solution:** Add a second `ImageReader` (YUV_420_888 @ 640×480) to the existing Camera2 record
session via `SessionConfiguration` — one output for `MediaRecorder.surface` (UHD), one for the
YUV analysis stream. The `TEMPLATE_RECORD` capture request targets both surfaces. ML Kit pose
runs on the YUV frames on a dedicated analyzer thread and forwards person counts directly to
`PersonWatchdog`, which still owns the 5 s no-person → stop policy.

**Per-lens / per-startMode matrix (v4.4):**

| Lens  | Mode        | Path                  | Encoded video        | Auto-stop source                |
|-------|-------------|-----------------------|----------------------|---------------------------------|
| Back  | Manual      | CameraX UHD           | UHD when HAL allows  | Voice / tap (no auto-stop)      |
| Back  | Person-auto | **Camera2 dual-stream** | **UHD** + YUV 640×480 | ML Kit pose on YUV → watchdog   |
| Front | Manual      | CameraX (no analysis) | FHD when HAL allows  | Voice / tap (no auto-stop)      |
| Front | Person-auto | CameraX + analysis    | FHD or HD (merged)   | CameraX `ImageAnalysis`         |

**Bug 2 (front 480×1280 → FHD) fix:** v4.3 always bound `ImageAnalysis` on front during record.
The merger then collapsed video to 480×1280 even when the user started manually. v4.4 gates the
analysis bind on `recordingStartMode == PERSON_AUTO`, so front MANUAL records run Preview + Video
only — ResolutionsMerger now reaches FHD.

**Code paths:**

| Concern               | File                                              |
|-----------------------|---------------------------------------------------|
| Path selection        | `camera/RecordSessionController.kt` — `pathFor(cameraInfo, lensFacing, startMode)` |
| Dual-stream record    | `camera/Camera2VideoRecorder.kt` — `AnalysisFrameListener`, `setupAnalysisReader`, `resolveVideoConfig(analysisRequest=…)` |
| ML Kit bridge         | `Camera2PersonAnalyzer.kt` — Camera2 `Image` → `InputImage` → `personDetector.detectAsync` |
| MainActivity dispatch | `beginVideoCapture` → `CAMERAX_UHD` / `CAMERA2` / `CAMERA2_WITH_ANALYSIS` |
| Front bind policy     | `shouldBindPersonAnalysisDuringRecord(mode)` — front + PERSON_AUTO only |

**Logs to verify on device:**

```
record path=Camera2+Analysis cameraId=0 ...
recording Camera2 3840x2160 analysisSize=640x480
Camera2: analysis YUV target 640x480 (requested 640x480)
recording Camera2 encoded target 3840x2160 analysisSource=YUV 640x480
```

For front MANUAL:

```
CameraX record prep lens=1 facing=front startMode=MANUAL path=CAMERAX_UHD analysis=false
recording CameraX encoded size 1080x1920 file=vc_v_*.mp4
```

---

## 9. v4.5 — Front-MANUAL FHD fix + Camera2 dual-stream fallback + max-duration cap

### Bug A — Front MANUAL still recorded SD 480×720 after the v4.4 "drop analysis" change

**Root cause:** `rebuildPreviewForRecording(recording = true)` built `Preview` with no
`ResolutionSelector`. CameraX's default `Preview.DEFAULT_RESOLUTION_SELECTOR` is
`AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY` with no explicit resolution target, so on
FULL-HAL Samsungs the ResolutionsMerger picked a 4:3 preview that clashed with the 16:9
`QualitySelector` ladder. The merger's only compatible compromise across Preview + VideoCapture
was the SD 720×480 row of the ladder — even though the selector listed FHD/HD/SD and the
"no-analysis during front MANUAL" v4.4 gate worked correctly. Removing `ImageAnalysis` alone
was necessary but not sufficient.

**Fix:** Pin Preview to **16:9 FHD** (lower-then-higher fallback) during a CameraX record bind.

```kotlin
private fun recordingPreviewResolutionSelector(): ResolutionSelector =
    ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(
            ResolutionStrategy(
                Size(1920, 1080),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
            ),
        )
        .build()
```

- **Front MANUAL:** Preview 1080p 16:9 + Video QualitySelector → FHD video (1920×1080 landscape =
  1080×1920 portrait MP4).
- **Back MANUAL UHD:** Preview ≤1080p 16:9 + Video UHD = the guaranteed FULL-HAL combination
  PRIV PREVIEW + PRIV MAXIMUM; UHD preserved.

Diagnostic: `qualitySelectorHighestFirst` now logs `supported=`, `ordered=`, and `floor=` so the
QualitySelector's actual ladder for each lens is visible without an instrumentation hookup.

### Bug B — Back PERSON_AUTO "freezes" after auto-start

**Root causes (multiple):**

1. **Critical correctness bug:** `Camera2VideoRecorder.stopRecordingInternal` always posted
   `success = true`, then `postStopped(...)` cleared `callback`. When `onConfigureFailed`
   subsequently called `postError(...)` the callback was already null, so the surface-combination
   failure was **silently swallowed**. The app behaved as if recording succeeded and immediately
   ended; the user saw "Saving video…" briefly and then the preview returned, with the file empty.

2. **S9 HAL may refuse dual-stream UHD + 640×480 YUV** even at FULL hardware level. The Camera2
   guaranteed combinations table covers `PRIV MAXIMUM + YUV PREVIEW`, but Samsung HALs sometimes
   reject specific UHD + YUV pairings. No retry was attempted.

3. **No safety net for the analyzer.** If the dual-stream session opened but the YUV stream
   stalled (e.g. ML Kit pause or buffer starvation), the no-person watchdog never fired and the
   recording ran until the user manually stopped it.

4. **Documented design caveat:** while Camera2 is recording, CameraX is fully `unbindAll()`'d so
   the preview goes dark. With auto-start this is perceived as "the camera froze". Not a code
   bug, but combines with #1 to make the failure mode look like a hang.

**Fixes:**

1. `stopRecordingInternal(success, error)` accepts explicit status. All error paths
   (`onConfigureFailed`, capture-start exception, retry failure) pass `success = false` with a
   descriptive error so the callback never reports a fake success.

2. `Camera2VideoRecorder.startRecording(..., fallback: VideoConfig?)` accepts a one-shot fallback.
   On `onConfigureFailed` for the primary config, the recorder closes the failed session,
   releases the analysis reader + media recorder, and **reuses the already-open `CameraDevice`**
   to retry with the fallback config (no second `openCamera` round-trip, no extra HAL warm-up
   delay). MainActivity always supplies `config.copy(analysisSize = null)` as the fallback so
   back PERSON_AUTO downgrades from `UHD + YUV` → `UHD record-only` rather than failing outright.

3. `PERSON_AUTO_CAMERA2_MAX_DURATION_MS = 60_000L` schedules a hard auto-stop runnable on
   `onRecordingStarted` for every Camera2 PERSON_AUTO recording. The cap is the sole auto-stop
   when the fallback path is taken (single-stream, no live person detection); when the dual-stream
   path is alive it is a safety net against silent analyzer stalls.

4. Detailed error logging — `openCamera` errors are named (`ERROR_CAMERA_IN_USE` etc.),
   `onConfigureFailed` logs the active config and whether a fallback will be retried, and
   `startRecording` logs primary + fallback configs at INFO.

### v4.5 per-lens / per-startMode matrix

| Lens  | Mode        | Path                              | Encoded video         | Auto-stop                     |
|-------|-------------|-----------------------------------|-----------------------|-------------------------------|
| Back  | MANUAL      | CameraX UHD                       | UHD (HAL allows)      | Voice / tap                   |
| Back  | PERSON_AUTO | Camera2 dual-stream → fallback    | UHD primary / UHD fb  | YUV watchdog **+ 60 s cap**   |
| Front | MANUAL      | CameraX (16:9 1080p Preview)      | FHD (HAL allows)      | Voice / tap                   |
| Front | PERSON_AUTO | CameraX + analysis                | FHD or HD (merged)    | CameraX ImageAnalysis         |

### v4.5 test matrix (manual verification on device)

| Lens  | StartMode    | Expected encoded size  | Expected logs (key lines)                                                                                            |
|-------|--------------|------------------------|----------------------------------------------------------------------------------------------------------------------|
| Back  | MANUAL       | UHD 3840×2160 (2160×3840 portrait MP4) | `QualitySelector ... supported=[UHD,FHD,HD,SD]`; `CameraX record prep ... path=CAMERAX_UHD analysis=false`; `recording CameraX encoded size 2160x3840` |
| Back  | PERSON_AUTO  | UHD 3840×2160          | `record path=Camera2+Analysis ...`; `Camera2 startRecording config=3840x2160 ... +analysis 640x480 fallback=3840x2160 ... no analysis`; either `Camera2 record started config=...+analysis` (dual-stream worked) or `Camera2 onConfigureFailed ... → retry with fallback=...` followed by `Camera2 record started` (fallback) and `Camera2 PERSON_AUTO recording: scheduling max-duration cap 60000ms` |
| Front | MANUAL       | FHD 1920×1080 (1080×1920 portrait MP4) | `QualitySelector cameraId=... supported=[FHD,HD,SD]`; `CameraX record prep ... path=CAMERAX_UHD analysis=false`; `recording CameraX encoded size 1080x1920` |
| Front | PERSON_AUTO  | FHD or HD (merger)     | `CameraX record prep ... analysis=true analysisTarget=640x480`; `recording CameraX encoded size 1080x1920` (or `720x1280`) |

### Code paths (v4.5)

| Concern                       | File                                                                                |
|-------------------------------|-------------------------------------------------------------------------------------|
| FHD-pinned recording preview  | `MainActivity.recordingPreviewResolutionSelector` + `rebuildPreviewForRecording`    |
| QualitySelector logging       | `MainActivity.qualitySelectorHighestFirst`                                          |
| Dual-stream fallback chain    | `Camera2VideoRecorder.startRecording(..., fallback)` + `retryWithFallback`          |
| Honest error reporting        | `Camera2VideoRecorder.stopRecordingInternal(success, error)` + `abortOpen`          |
| Named `openCamera` errors     | `Camera2VideoRecorder.openCameraErrorName`                                          |
| Max-duration safety cap       | `MainActivity.scheduleCamera2PersonAutoMaxDurationCap`                              |
| Back PERSON_AUTO callback     | `MainActivity.beginCamera2VideoCapture` (`Callback.onRecordingStarted`)             |

## References in repo

- `MainActivity.kt` — `BindMode.RECORDING`, `qualitySelectorHighestFirst`, `PREVIEW_ANALYSIS_*`, `RECORDING_PREVIEW_*`, `beginVideoCapture`, `shouldBindPersonAnalysisDuringRecord`, `scheduleCamera2PersonAutoMaxDurationCap`
- `camera/Camera2VideoRecorder.kt` — dual-stream `SessionConfiguration` (v4.4) + fallback retry (v4.5)
- `Camera2PersonAnalyzer.kt` — Camera2 → ML Kit pose bridge (v4.4)
- `VideoPcmAacMuxer.kt` — post-record AAC mux (unchanged for Camera2 video track)
- Prior investigation: [VoiceCamera resolution thread](bd106cd4-6abe-4c6e-a547-ec67c8005dc3) — logcat patterns in §1

*Last updated: 2026-05-16 (v4.5)*
