# RubyCam

Offline Android camera app controlled by **Mandarin voice commands**. Photos and videos save to **DCIM/RubyCam**. No cloud, no API keys — voice recognition runs entirely on-device.

<p align="center">
  <img src="docs/images/rubycam-screenshot.jpg" alt="RubyCam on device — preview, person detection, and top bar" width="360" />
</p>

**Version:** 7.4.6 (versionCode 97)  
**Package:** `com.example.rubycam`  
**Min SDK:** 26 (Android 8.0)

**Download:** [RubyCam-7.4.6-release.apk](https://github.com/martinjiang7/RubyCam/releases/download/v7.4.6/RubyCam-7.4.6-release.apk) ([all releases](https://github.com/martinjiang7/RubyCam/releases))

---

## Features

### Voice & capture
- On-device **Vosk** Mandarin recognition (bundled small Chinese model, ~42 MB, fetched at build time)
- Default commands: 「拍照」 photo · 「开始录像」 start video · 「停止录像」 stop video
- Custom aliases in Settings (comma-separated)
- Tap the preview to start/stop recording
- Camera2 JPEG stills and H.264/AAC MP4 video
- Optional shutter and voice prompt audio feedback

### Camera
- Camera2 preview on `TextureView`
- 16:9 ↔ 4:3 aspect toggle
- Resolution tiers: Highest / UHD / FHD / SD
- Live preview during recording; front/back switch (blocked while recording)

### Person auto-record (optional)
- Offline **ML Kit** pose detection on preview frames
- Configurable start/stop hold times (defaults 2 s / 5 s)
- High / Medium / Low sensitivity; 10-minute safety cap for auto sessions

### Timelapse (optional)
- **Video-only:** sparse frames via `MediaRecorder` capture rate (fast playback, no audio in file)
- **With audio:** full-length slideshow — one still every *N* seconds, one H.264 keyframe per hold, incremental encode during capture, continuous AAC (48 kbps)
- Shared interval: 1–3600 seconds (default 5 s)

### Storage monitor
- Top-bar pill shows free space (green, or **pulsing orange** below 5 GB)
- Refreshes every 30 s; centered preview warning during recording when low (recording continues)

### LAN file transfer (optional)
- Embedded **HTTPS** server on port **8443** (`rubycam-xxxx.local` via mDNS)
- PIN login, private root CA (`/ca.crt`), Chrome direct download with Range resume, download-all ZIP
- See [docs/MANUAL_BROWSER_RESUME.md](docs/MANUAL_BROWSER_RESUME.md) for browser testing

### Power UX
- Screen dims to 5% after 60 s idle (including during record)
- Dim paused while Settings or remote dialog is open; stays awake while charging

---

## Screenshot

Idle preview with person detection, free-storage pill, 16:9 aspect, and voice-status overlay (see image above).

---

## Requirements

### To run
- Android **8.0+** device with camera and microphone

### To build
- **JDK 17**
- **Android SDK** with API **35** and Build-Tools **35.0.0**
- Network on **first build** (downloads Vosk model ~42 MB)

---

## Build

```bash
git clone https://github.com/martinjiang7/RubyCam.git
cd RubyCam

# Point SDK (or let Android Studio create local.properties)
cp local.properties.example local.properties
# edit sdk.dir=...

# Optional: load JDK/SDK paths (see scripts/dev-env.sh)
source scripts/dev-env.sh

./gradlew assembleRelease
```

APK output: `app/build/outputs/apk/release/app-release.apk`

Debug build:

```bash
./gradlew assembleDebug
```

Unit tests:

```bash
./gradlew testDebugUnitTest
```

### Release signing

Release builds expect a keystore **not included in git**:

1. Create `keystore/rubycam-release.jks`
2. Add `keystore.properties` at the repo root:

```properties
storeFile=keystore/rubycam-release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Without these files, `./gradlew assembleRelease` still runs but signing may fall back to debug depending on Gradle config.

### First-time Vosk model

If `app/src/main/assets/vosk-model-small-cn-0.22/` is missing, `./gradlew` downloads it automatically (`prepareVoskModel` task). Requires internet once.

---

## Install on device

**From GitHub release** (no build required):

1. Download [RubyCam-7.4.6-release.apk](https://github.com/martinjiang7/RubyCam/releases/download/v7.4.6/RubyCam-7.4.6-release.apk) on your phone, or transfer it via USB.
2. Open the file and allow install from unknown sources if prompted.

**Via adb** (after building or downloading the APK):

```bash
adb install -r RubyCam-7.4.6-release.apk
# or, if you built locally:
adb install -r app/build/outputs/apk/release/app-release.apk
```

Enable **USB debugging** on the phone and accept the host key when prompted.

---

## Project layout

| Path | Purpose |
|------|---------|
| `app/src/main/java/com/example/rubycam/` | Application code |
| `app/src/main/java/.../camera/` | Camera2 preview, record, resolution |
| `docs/` | Specs, manual tests, git notes |
| `scripts/` | Dev env, browser E2E, agent test helpers |
| `RubyCam Project Summary.txt` | Detailed feature & version history |

Key modules: `MainActivity`, `VoskVoiceHelper`, `Camera2VideoRecorder`, `TimelapseSlideshowRecorder`, `RemoteTransferManager`, `VideoPcmAacMuxer`.

---

## Documentation

- [docs/APP_SUMMARY.md](docs/APP_SUMMARY.md) — short product summary
- [docs/SOFTWARE_REQUIREMENTS_SPEC.md](docs/SOFTWARE_REQUIREMENTS_SPEC.md) — requirements
- [docs/GIT_USAGE.md](docs/GIT_USAGE.md) — git workflow & dev environment
- [docs/MANUAL_BROWSER_RESUME.md](docs/MANUAL_BROWSER_RESUME.md) — LAN download testing

---

## Permissions

| Permission | Used for |
|------------|----------|
| `CAMERA` | Preview, photo, video |
| `RECORD_AUDIO` | Voice commands and video audio |
| `MODIFY_AUDIO_SETTINGS` | Optional feedback clip volume |
| `INTERNET` | LAN HTTPS file server only (not cloud voice) |
| `ACCESS_WIFI_STATE` | Remote transfer / mDNS |

Core camera and voice work **without internet**.

---

## Tech stack

- Kotlin, Android Camera2, MediaRecorder, MediaCodec
- [Vosk](https://alphacephei.com/vosk/) offline speech (Mandarin small model)
- Google ML Kit pose detection
- Bouncy Castle TLS, JmDNS for LAN discovery

---

## Author

**Martin Jiang** — [github.com/martinjiang7](https://github.com/martinjiang7)

---

## License

[MIT](LICENSE) © 2026 [Martin Jiang](https://github.com/martinjiang7)
