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
