# RubyCam — Software Requirements Specification

**Document version:** 1.0 (aligned with app v7.3.4)  
**Purpose:** Enable a developer to implement a functionally equivalent Android camera app without access to the original source tree.

---

## 1. Introduction

### 1.1 Product vision

A portrait-locked Android camera application that operates **fully offline** for capture and voice control, saves media to a standard gallery folder, and optionally exposes files on the local Wi‑Fi network via an embedded HTTPS server.

### 1.2 Target platform

| Item | Requirement |
|------|-------------|
| OS | Android 8.0+ (API 26 minimum) |
| Target SDK | 35 |
| Orientation | Portrait fixed (`screenOrientation=portrait`) |
| Primary language (voice) | Mandarin Chinese (offline ASR) |
| Media output | `DCIM/<AppName>/` via MediaStore (Android 10+) or direct file + MediaScanner (older) |

### 1.3 Out of scope

- Cloud upload, accounts, or remote streaming outside LAN file transfer
- iOS or web client as a first-class product (browser is a download client only)
- Multi-language voice UI beyond configurable Mandarin phrases
- Video editing, filters, or social sharing

---

## 2. Architecture overview

```
┌─────────────────────────────────────────────────────────────┐
│ MainActivity (single activity, custom top bar + preview)    │
├──────────────┬──────────────┬──────────────┬────────────────┤
│ Camera2 idle │ Camera2      │ Vosk ASR     │ ML Kit pose    │
│ preview +    │ record +     │ (idle +      │ (TextureView   │
│ JPEG still   │ MediaRecorder│ shared mic)  │ sampling)      │
├──────────────┴──────────────┴──────────────┴────────────────┤
│ VideoPcmAacMuxer (video-only MP4 + live AAC sidecar → MP4)  │
├─────────────────────────────────────────────────────────────┤
│ RemoteTransferManager (embedded HTTPS + browser UI/JS)      │
└─────────────────────────────────────────────────────────────┘
```

**Camera stack:** Pure Camera2 at runtime (no CameraX preview path). Idle pipeline and record pipeline are separate sessions with coordinated lifecycle.

---

## 3. Functional requirements

### 3.1 Permissions and startup

| ID | Requirement |
|----|-------------|
| FR-001 | Request `CAMERA` and `RECORD_AUDIO` at launch; block camera until granted. |
| FR-002 | Use `INTERNET`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE` for LAN server only. |
| FR-003 | `WRITE_EXTERNAL_STORAGE` maxSdk 28 for legacy DCIM writes. |
| FR-004 | `MODIFY_AUDIO_SETTINGS` to cap feedback volume during voice/shutter clips. |

### 3.2 User interface shell

| ID | Requirement |
|----|-------------|
| FR-010 | Full-screen camera preview between a custom top bar and system navigation area. |
| FR-011 | Top bar: **Settings** (left), app title (center), **aspect**, **camera switch**, **remote Wi‑Fi** (right). |
| FR-012 | Top bar **green** when idle, **red** while recording. |
| FR-013 | Status text line below preview for listening hints, errors, and recording state. |
| FR-014 | Scrollable **Settings** dialog (AlertDialog + ScrollView). |
| FR-015 | Separate **remote connection** dialog when LAN server starts (PIN, hostname URL, IP URL). |

### 3.3 Idle camera preview

| ID | Requirement |
|----|-------------|
| FR-020 | Stream Camera2 `TEMPLATE_PREVIEW` to a `TextureView` filling the preview container. |
| FR-021 | Apply FIT_CENTER transform with display rotation; retry transform after layout to avoid black preview. |
| FR-022 | **Aspect toggle** 16:9 ↔ 4:3: rebind HAL preview size; use snapshot blur overlay during transition (blur in → rebind → fade out after first live frame). |
| FR-023 | Block aspect toggle and camera switch while recording or video-start is pending. |
| FR-024 | Enumerate front/back cameras; persist selected camera across sessions. |

### 3.4 Photo capture

| ID | Requirement |
|----|-------------|
| FR-030 | Capture JPEG still via Camera2 `ImageReader` on voice photo command or equivalent trigger. |
| FR-031 | Reject photo while video is recording or start is pending. |
| FR-032 | Save to `DCIM/<AppName>/` with timestamped filename; register in MediaStore gallery. |
| FR-033 | Optional short torch pulse on supported devices as visual feedback. |
| FR-034 | Optional shutter sound clip on STREAM_MUSIC (settings toggle). |

### 3.5 Video recording

| ID | Requirement |
|----|-------------|
| FR-040 | Record H.264 MP4 via Camera2 + `MediaRecorder` **video-only** to a temp file. |
| FR-041 | Mux 16 kHz mono AAC from a parallel mic capture into final MP4 (`MediaMuxer` or PFD write on Android 10+). |
| FR-042 | Start triggers: voice start command, preview tap (idle), or person auto-record. |
| FR-043 | Stop triggers: voice stop command, preview tap (recording), person auto-stop, or error. |
| FR-044 | Before record starts: play “start recording” voice clip **first**, then open mic + camera so the clip is not in the video. |
| FR-045 | After successful save: release mic, play “video saved” clip (except video-only timelapse). |
| FR-046 | **Embedded preview:** optional low-res TextureView surface (≤720p, aspect-matched) during record; retry without embedded surface if HAL configure fails. |
| FR-047 | **Resolution tier** (Settings): Highest / UHD / FHD / SD — applies to JPEG and video for current aspect; HAL fallback to nearest supported size. |
| FR-048 | **Aspect-matched encode:** 16:9 → max 16:9 (e.g. 3840×2160); 4:3 → max 4:3 (e.g. 4032×3024). |
| FR-049 | Torch during video: hold on while recording if variable LED brightness supported (API 33+); otherwise skip video torch to avoid blown-out frames. |
| FR-050 | Unique temp filenames per session (avoid mux races on collision). |

### 3.6 Timelapse recording

| ID | Requirement |
|----|-------------|
| FR-060 | Two mutually exclusive modes in Settings: **video-only timelapse** and **timelapse with audio**. |
| FR-061 | Shared interval: 1–3600 seconds between frames (default 5). |
| FR-062 | Use `MediaRecorder.setCaptureRate(1/interval)` with normal playback frame rate. |
| FR-063 | Video-only: mic runs for Vosk stop commands only (no AAC in saved file). |
| FR-064 | With audio: periodic JPEG stills + continuous AAC; incremental VFR video (one H.264 keyframe per hold); stop muxes AAC only. |
| FR-065 | Auto person-record may run alongside either timelapse mode; person-auto sessions use timelapse capture when enabled. |

### 3.7 Voice control (offline)

| ID | Requirement |
|----|-------------|
| FR-070 | Bundle Vosk small Mandarin model (~42 MB) in APK assets; copy to app files on first use. |
| FR-071 | Idle listening via Vosk `SpeechService`, `VOICE_RECOGNITION` source, 16 kHz mono. |
| FR-072 | Default commands: `拍照` (photo); `开始录像` / `开始录象` / `开始录相` (start); `停止录像` / `停止录象` / `停止录相` (stop). |
| FR-073 | Settings: user-editable comma-separated aliases per action; persist in SharedPreferences. |
| FR-074 | Match **whole normalized phrase** after recognition (not partial hypotheses). |
| FR-075 | 1 s debounce between accepted commands; ignore `[unk]` and partial results. |
| FR-076 | During video: stop Vosk service; dedicated `AudioRecord` (`CAMCORDER`) feeds live AAC encoder **and** Vosk recognizer for stop commands. |
| FR-077 | Status line shows current command hints (two-line format when idle). |

### 3.8 Person detection and auto-record

| ID | Requirement |
|----|-------------|
| FR-080 | Offline ML Kit Pose Detection (bundled model, manifest meta-data). |
| FR-081 | Sample live `TextureView` via throttled `getBitmap` (~5 fps, ~640 px long edge) — same path idle and during record (no extra HAL YUV stream). |
| FR-082 | Settings toggle: auto record when person in view (default ON). |
| FR-083 | Sensitivity presets High / Medium / Low: adjust landmark confidence thresholds only. |
| FR-084 | **PersonWatchdog:** person visible ≥2 s → auto-start video (same flow as manual); no person ≥5 s → auto-stop (**person-auto sessions only**). |
| FR-085 | Manual recordings are **not** auto-stopped by person leaving frame. |
| FR-086 | 10 min max-duration safety cap for person-auto recordings. |
| FR-087 | Status rotator (3.5 s): alternate listening hint and person-count hint when idle and auto-person enabled. |

### 3.9 Screen power behavior

| ID | Requirement |
|----|-------------|
| FR-090 | After 60 s without user activity, set window `screenBrightness` to 0.05 (5%). |
| FR-091 | Activity counts as user activity: touch on main UI, top-bar buttons, preview tap, voice commands, dialog dismiss. |
| FR-092 | Dim applies during idle preview **and** during recording. |
| FR-093 | **Pause** idle dim while Settings or remote-connection modal dialog is open; restart 60 s timer on dismiss. |
| FR-094 | While foreground **and** external power connected: `FLAG_KEEP_SCREEN_ON`. |

### 3.10 LAN remote file transfer

| ID | Requirement |
|----|-------------|
| FR-100 | Toggle embedded HTTPS server on port **8443** from top-bar Wi‑Fi button. |
| FR-101 | Self-signed TLS certificate bound to stable mDNS hostname `rubycam-xxxx.local`; advertise via JmDNS + `NsdManager` (`_https._tcp`). |
| FR-102 | Show connection dialog: 4-digit PIN, `https://hostname:8443/`, IP fallback URL. |
| FR-103 | Browser login page: POST `/auth` with PIN; session cookie; auto-submit when 4 digits entered. |
| FR-104 | Authenticated `GET /` → HTML file list of `DCIM/<AppName>/` media. |
| FR-105 | `GET /file/{name}`: plain stream with `Accept-Ranges`, `ETag`, `206 Partial Content`; server-side `.part` cache for resume. |
| FR-106 | `POST /file/{name}/delete`: remove file from phone + clear cache entry. |
| FR-107 | `POST /file/{name}/complete`: client finished save; clear phone transfer cache for that file. |
| FR-108 | `GET /download-all`: on-the-fly ZIP stream; `POST /download-all/complete` removes source files after client confirms. |
| FR-109 | Embedded browser JS: Range resume, `.vcpartial` temp files, IndexedDB handles, per-file Resume/Finish/Locate, download progress UI. |
| FR-110 | Auto-stop server after **5 minutes** with no HTTP traffic **and** no open client connections; reset idle clock when requests complete. |
| FR-111 | Lock out after **10 consecutive** wrong PIN attempts; stop server. |
| FR-112 | Android 10+: cannot force Wi‑Fi on — open system Wi‑Fi panel if radio off. |
| FR-113 | Android ≤9: may enable Wi‑Fi radio for session and restore prior state on stop. |
| FR-114 | Settings shows remote URL/PIN and failed-PIN count while server active. |

### 3.11 Settings persistence

All settings stored in `SharedPreferences`:

| Key area | Options |
|----------|---------|
| Auto person record | boolean |
| Person sensitivity | High / Medium / Low |
| Audio feedback | boolean |
| Voice commands | photo / start / stop alias strings |
| Timelapse | video-only OR with-audio (exclusive); interval seconds |
| Capture resolution | Highest / UHD / FHD / SD |
| Preview aspect | 16:9 / 4:3 |

---

## 4. Non-functional requirements

| ID | Requirement |
|----|-------------|
| NFR-001 | Core capture + voice must work in airplane mode (no network). |
| NFR-002 | APK includes Vosk model and ML Kit pose model; no runtime model download on device. |
| NFR-003 | Portrait UI only; handle sensor/display rotation for encode orientation hint and preview transform. |
| NFR-004 | Graceful HAL fallback: drop embedded preview, then analysis, on `onConfigureFailed`. |
| NFR-005 | LAN server not hardened for hostile networks; PIN is access control, TLS is transport security. |
| NFR-006 | Release signing via keystore properties file (not committed). |

---

## 5. Key data flows

### 5.1 Normal video record → gallery

1. User voice/tap/auto → allocate temp `rc_v_*.mp4` + `rc_a_*.vca1` (AAC sidecar).  
2. Play start clip → `startSharedMicForVideo(recordAudio=true)` → pause idle preview → Camera2 record.  
3. Stop → `MediaRecorder.stop` → mux video + AAC → MediaStore pending URI → delete temps → resume Vosk.

### 5.2 Browser file download

1. Phone starts HTTPS server; user opens bookmark URL, enters PIN.  
2. Browser `GET /file/name` with optional `Range` / `If-Range`.  
3. Server streams from cache or MediaStore; client saves with resume support.  
4. Client `POST .../complete` clears phone cache entry.

---

## 6. External dependencies (implementation reference)

| Component | Library / API |
|-----------|----------------|
| ASR | Vosk Android 0.3.75, bundled `vosk-model-small-cn-0.22` |
| Pose | Google ML Kit `pose-detection` 18.0.0-beta5 |
| Camera | Android Camera2 + MediaRecorder + MediaMuxer |
| TLS | `javax.net.ssl` server socket with app-generated self-signed cert |
| mDNS | JmDNS + Android `NsdManager` |

---

## 7. Acceptance criteria (high level)

1. Voice photo/start/stop works offline with default Mandarin phrases.  
2. Photo and video appear in gallery under `DCIM/<AppName>/`.  
3. Tap preview starts/stops video like voice commands.  
4. Person auto-record starts/stops per 2 s / 5 s rules when enabled.  
5. Timelapse (both modes) honors interval setting; voice stop works in both.  
6. Screen dims after 60 s idle; does not dim during Settings scroll.  
7. LAN server serves file list; browser can resume interrupted download after server restart with new PIN (partial on disk).  
8. Server stays up during active download beyond 5 min; stops after 5 min true idle.

---

## 8. Reference implementation map

| Area | Primary modules (RubyCam) |
|------|---------------------------|
| UI orchestration | `MainActivity.kt` |
| Idle preview / photo | `Camera2PreviewController.kt` |
| Video record | `Camera2VideoRecorder.kt`, `RecordSessionController.kt` |
| Voice | `VoskVoiceHelper.kt`, `VoiceCommandPhrases.kt` |
| Person | `PersonDetector.kt`, `PreviewFramePersonAnalyzer.kt`, `PersonWatchdog.kt` |
| Mux | `VideoPcmAacMuxer.kt`, `LiveAacStreamRecorder.kt` |
| LAN server | `RemoteTransferManager.kt`, `TransferFileCache.kt`, `LanTlsCertificate.kt` |
| Idle dim | `ScreenIdleDimmer.kt` |

---

*End of specification.*
