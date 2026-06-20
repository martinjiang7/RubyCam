# RubyCam — App Summary

**RubyCam** (v7.4.6) is an offline Android camera controlled by Mandarin voice. Photos and videos save to **DCIM/RubyCam**.

**Voice & capture:** On-device Vosk recognition (no cloud). Defaults: 「拍照」 photo, 「开始录像」 start, 「停止录像」 stop; aliases editable in Settings. Tap the preview to start/stop video. JPEG stills via Camera2; MP4 video with H.264 and muxed AAC. Optional shutter/voice audio feedback.

**Camera:** Camera2 idle preview on TextureView; 16:9↔4:3 aspect toggle; resolution tiers Highest/UHD/FHD/SD; live embedded preview during record; front/back switch (blocked while recording).

**Person auto-record (optional):** Offline ML Kit pose on preview frames — configurable start/stop hold times in Settings (defaults 2 s / 5 s; auto sessions only); High/Medium/Low sensitivity; 10 min safety cap.

**Timelapse (optional):** Video-only (fast-motion sparse frames) or **with audio** (full-length slideshow: still every N seconds, one encoded keyframe per hold, incremental video during capture, continuous audio); 1–3600 s interval.

**Storage monitor:** Top-bar pill shows free space (green, or **pulsing orange** below 5 GB); refreshes every 30 s. During recording, a centered preview warning appears if space is low — recording is not stopped.

**Settings UX:** Scrollable grouped cards with inline green edits for hold times, voice phrases, and timelapse interval; bold section headers; remote details shown only when the file server is on.

**Power UX:** Screen dims to 5% after 60 s idle (including during record); paused while Settings or remote dialog is open. Screen stays on while charging.

**LAN transfer:** HTTPS on port 8443 with private root CA (`/ca.crt` for one-time PC install), mDNS `rubycam-xxxx.local`, PIN login, Chrome direct download to final filename with Range resume, download-all ZIP; Wi‑Fi dialog uses the same grouped card layout as Settings.

Core camera and voice work without internet.
