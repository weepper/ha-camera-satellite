# Progress log

## 2026-12-26 — Phase 1 scaffold + pure logic
- Verified upstream facts before coding:
  - HA `ai_task.evaluate` and `ai_task.generate_data` are both current services;
    attachments are media-selector shaped (`media_content_id: media-source://camera/<entity>`,
    `media_content_type: image/jpeg`). Sources: home-assistant.io/actions/ai_task.evaluate|generate_data.
  - Wyoming wire format: single-line JSON header + optional `data_length` UTF-8 JSON
    section (merged over header `data`) + `payload_length` binary. Source: OHF-Voice/wyoming README.
- Toolchain (user-space, outside repo): Temurin JDK 17.0.21.1, Android platform 35 +
  build-tools 35.0.0 under `/workspace/.sdk` (NAS container has no system JDK/Android SDK).
- Repo created at `/workspace/ha-camera-satellite`, branch `main`, GPL-3.0 LICENSE fetched from gnu.org.
- Wrote: Gradle project (AGP 8.7.3/Kotlin 2.0.21, minSdk 26 / compileSdk 35 / targetSdk 34),
  manifest (single FGS camera|microphone, boot receiver), pure modules
  (MotionDetector+zones, WyomingFraming, ThermalPolicy, HaPayloads) + JVM unit tests.
- Pending verification: `testDebugUnitTest` + `assembleDebug` once Gradle wrapper exists.
- Gradle 8.9 wrapper generated; first compile caught 2 HaPayloads typos → fixed.
- Implemented Phase 1b–1d: CameraPipeline (YUV luma + JPEG readers, no preview),
  LanHttpServer (MJPEG/token + /speak,/snapshot,/status), HaClient (list ai_task,
  evaluate/generate_data, webhook push, experimental companion registration),
  SnapshotQueue (bounded 50, LAN-down replay), LocalTts, SatelliteService (single
  camera|microphone FGS, thermal fps degradation, wake/wifi locks, 60s status push),
  BootReceiver, MainActivity + ZonesOverlayView (draw zones on latest service frame).
- Verification (2026-12-26): `./gradlew testDebugUnitTest assembleDebug lintDebug`
  → BUILD SUCCESSFUL; 26 unit tests, 0 failures (Motion 10, Wyoming 6, HA payloads 6,
  Thermal 4); lint 0 errors after explicit CAMERA permission check; APK 1.9 MB.
  aapt badging: sdkVersion 26, targetSdkVersion 34, compileSdk 35,
  foregroundServiceType 0xc0 (camera|microphone). Grep: no firebase/gms/model
  hard-coding (only the `ai_task.` domain prefix filter).
- NOT verified: on-device/emulator behaviour (no /dev/kvm and no system image on
  this NAS container; no physical phone attached). Acceptance (a) and (c) remain
  to be run via the README manual checklist on a real API 26+ device.
- STOPPED after Phase 1 for review (per spec) — Phase 2 not started.
- GitHub: created public `weepper/ha-camera-satellite`, pushed `main`
  (`dec2067`), released `v0.1.0` with `ha-camera-satellite-0.1.0-debug.apk`
  (SHA-256 `8d44cfbc…f19e357`).
- Added guided on-device test: `scripts/device-test.sh` (interactive,
  PASS/FAIL per step) + `docs/manual-test-runbook.md`. Verified against a
  local mock phone server: correct token → 9 PASS/0 FAIL exit 0; wrong
  token → 6 FAIL exit 1. Script bug found+fixed by the mock run (key-presence
  vs non-empty check for nullable `last_motion_at`).
