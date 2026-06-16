# RubyCam — App Summary

**RubyCam** (v7.4.1) is an offline Android camera controlled by Mandarin voice. Photos and videos save to **DCIM/RubyCam**.

**Voice & capture:** On-device Vosk recognition (no cloud). Defaults: 「拍照」 photo, 「开始录像」 start, 「停止录像」 stop; aliases editable in Settings. Tap the preview to start/stop video. JPEG stills via Camera2; MP4 video with H.264 and muxed AAC. Optional shutter/voice audio feedback.

**Camera:** Camera2 idle preview on TextureView; 16:9↔4:3 aspect toggle; resolution tiers Highest/UHD/FHD/SD; live embedded preview during record; front/back switch (blocked while recording).

**Person auto-record (optional):** Offline ML Kit pose on preview frames — configurable start/stop hold times in Settings (defaults 2 s / 5 s; auto sessions only); High/Medium/Low sensitivity; 10 min safety cap.

**Timelapse (optional):** Video-only or with audio; 1–3600 s between frames; works with auto-person using the same hold times.

**Power UX:** Screen dims to 5% after 60 s idle (including during record); paused while Settings or remote dialog is open. Screen stays on while charging.

**LAN transfer:** HTTPS on port 8443 with private root CA (`/ca.crt` for one-time PC install), mDNS `rubycam-xxxx.local`, PIN login, Chrome direct download to final filename with Range resume, download-all ZIP; auto-stop after 5 min idle or 10 wrong PINs.

Core camera and voice work without internet.
