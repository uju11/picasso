# Drawing Buddy (Android, Kotlin, Compose, minSdk 26, MVVM, Hilt)
Two-phone drawing aid + Solo mode. Roles: EYE (fixed camera over canvas/wall,
streams video), VIEWER (zoomed live view + overlay), SOLO (one phone, camera + overlay).

Stack: CameraX, WebRTC (stream-webrtc-android), Ktor WebSocket signaling on Eye,
LocalOnlyHotspot + QR pairing (ssid, password, ip, port, token), ML Kit barcode scan,
OpenCV (edge/posterize/homography), Room, DataStore.

Key design:
- Overview stream 720p low latency + on-demand high-res detail crop (requestDetail).
- Data channel JSON: setZoom, setFocusLock, setExposureLock, setTorch,
  setResolution, setFps, requestDetail, requestKeyframe.
- Overlay settings: opacity, hide/show, scale, rotate, flip, position, lock,
  grid (thirds/NxN/real units), line-art, posterize, brightness/contrast/
  saturation, grayscale, invert, flashlight, screen lock, freeze.
- Large images via BitmapRegionDecoder, never full bitmap in memory.
- No internet. Dark theme.

Rules for you (the agent):
- Read PROGRESS.md first. Work ONLY on the phase I name.
- Change only needed files. Do not rewrite or re-read the whole project.
- No long explanations. End with: files changed + how to test (max 5 lines).
- Update PROGRESS.md at the end.
