# Task plan — ha-camera-satellite (Phase 1)

Objective: open-source Android app (Kotlin, GPL-3.0) — an old phone that is both a
Home Assistant voice satellite (Phase 2) and a surveillance camera (Phase 1).
LAN-local only: no Google services, no Firebase, no accounts, no cloud.

## Phases
- [x] Phase 0: repo scaffold (Gradle, manifest, license, planning files)
- [x] Phase 1a: pure logic — motion detector + zones, Wyoming framing codec, thermal policy, HA payload builders (+ unit tests)
- [x] Phase 1b: Camera2 pipeline, capability probes, LAN HTTP server (MJPEG + control endpoints)
- [x] Phase 1c: HA client + encrypted secrets, snapshot queue, local TTS
- [x] Phase 1d: single foreground service (camera|microphone), boot receiver, settings/dashboard UI, zones overlay
- [x] Phase 1e: README (HA pairing, example automation, feature-gate matrix, quirks, device checklist), ADR-0001, GitHub Actions (assembleDebug)
- [x] Phase 1f: verify — `testDebugUnitTest` (26 tests) + `assembleDebug` + `lintDebug` green; conventional commits
- [ ] STOP for review before Phase 2 (Wyoming satellite service, mDNS, wake word, "what do you see?")
  — device/emulator acceptance (a)/(c) still needs a real phone; see README checklist

## Acceptance (Phase 1)
- (a) API 26: installs, camera service + motion event reach HA, snapshot evaluates via chosen HA AI task, /speak works
- (c) LAN-down: local motion TTS + queued snapshots (local work continues)
- (b) is Phase 2 (API 34+ FGS mic + wake word) — not in this phase

## Phase 2 plan
- Detailed, source-grounded protocol/module plan: `docs/protocol-plan.md`
  (Wyoming TCP/framing/satellite events, HA REST/ai_task/companion/generic-camera,
  wake-word engine, Rust core boundaries, licence findings, verification tasks).
  Headline corrections vs Phase 1 code are listed there in §8.

## Key decisions
- minSdk 26, compileSdk 35, targetSdk 34 (avoids Android 15 boot-time FGS restrictions; see README).
- One foreground service `SatelliteService` (types camera|microphone where granted) hosts all pipelines. Never two competing services.
- No Compose / no coroutines: classic Views + threads/Handler, minimal deps (androidx.security-crypto only) for old phones.
- HA AI: app lists `ai_task.*` entities via REST, user picks one; model/URL/entity never hard-coded. Primary service call is `ai_task.evaluate` (current HA also exposes `ai_task.generate_data`; both builders provided).
- State push: webhook (user-configured webhook_id) is the generic path; README shows template sensors fed by it. Token used for REST (entity list + service calls).
- Wyoming framing codec written + tested in Phase 1 (pure), satellite service is Phase 2.

## Open questions
- `<OWNER NAME TO CONFIRM>` for GPL-3.0 copyright line (currently "Kakito" placeholder in README/NOTICE).
- Repo remote (GitHub org/name) — not provided; local repo only so far.
