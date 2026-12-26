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
- First on-device report (v0.1.0): Start service appeared to stall on
  "Service starting…". Fixes in v0.1.1: Phase 1 requests only the CAMERA
  FGS type at runtime (mic type is Phase 2; the old untyped fallback
  inferred all manifest types incl. microphone and could fail on
  Android 14+ without RECORD_AUDIO); exact startForeground exception is
  now recorded in `lastError` and shown in Status; pipeline startup moved
  off the main thread (service executor + camera thread); UI polls service
  state for 8 s after Start/Stop and Status shows permission states.
  Plan (per user): when workstation `archlinux` is back, reproduce on
  API 26 + API 34 AVDs there (KVM + logcat) before any v0.1.1 release APK.
- Wrote `docs/protocol-plan.md`: source-verified Phase 2 plan (all modules:
  Android FGS/Camera2/AudioRecord/NSD/TTS/thermal, HA REST/ai_task/webhook/
  companion/generic-camera/Wyoming server side, Wyoming framing+satellite
  events, openWakeWord/TFLite, Rust-on-Android). Researcher subagents all
  failed with a tooling error; every claim was instead fetched directly from
  primary sources (upstream repos/docs listed in the plan §1) and the
  decisive ones (Wyoming event/pipeline/audio/satellite Python, HA
  assist_satellite + companion setup/sensors, openWakeWord model.py) read
  in full. Key corrections vs Phase 1 code recorded in plan §8; wake-model
  bundling ruled out on licence grounds (§9).
- Researcher subagent tooling fix: `agents/researcher.md` had no `model:`
  pin (unlike planner/reviewer/security-reviewer) and died with
  `only "auto" is supported for tool_choice` since 2026-12-22. Pinned
  `opencode-go/muse-ember-1.1#high`, steps 10→30 (framework `f1eac3a` +
  live NAS copy). Smoke-tested OK, then relaunched all three research
  tracks as independent audits of `protocol-plan.md`; all corrections
  folded back (wyoming version pinning per HA release — 2026.5.4→1.7.2,
  dev→1.11.0; REST `service_response` unwrapped, not keyed; `Info` shapes
  resolved; companion envelope extra-key rejection; TFLite 2.17.0 is a
  no-AAR relocation stub, pin 2.16.1/litert; FGS subset confirmed legal).
- Added manual-only device test runbook `docs/manual-test-runbook.md`
  (an automated `device-test.sh` was tried and removed at user's request:
  testing is manual actions on phone/HA only).
