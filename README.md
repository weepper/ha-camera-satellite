# HA Camera Satellite

An open-source Android app that turns an old phone into **both** a Home
Assistant voice satellite **and** a surveillance camera — motion detection
on-device, snapshots evaluated by *your* Home Assistant AI task, spoken
answers/announcements on the phone itself.

- **Phase 1 (this release):** Camera2 capture (screen-off capable), frame-diff
  motion detection with user-drawn zones, MJPEG-over-HTTP streaming,
  LAN control endpoints (`/speak`, `/snapshot`, `/status`), HA integration
  (token or companion-style registration, `ai_task.*` picker, webhook state
  push), local motion announcements + LAN-down snapshot queue.
- **Phase 2 (planned, not in this release):** Wyoming satellite (mDNS
  `_wyoming._tcp`, stock-HA discovery), on-device wake word
  (openWakeWord/TFLite, pluggable `.tflite` model), “What do you see?”
  Assist flow. The Wyoming wire framing codec already ships in Phase 1
  (pure, unit-tested) so the format is locked down early.

**Security posture:** LAN-local only. No Google services, no Firebase,
no accounts, no cloud, no analytics, no telemetry of any kind. The only
network traffic is (a) to the Home Assistant URL *you* configure and
(b) the phone's own token-protected HTTP server bound to your LAN
interface. Plain HTTP is used on the LAN (token ≠ encryption — see
“Security notes”; never port-forward this).

**Explicit scope:** there is **no face recognition** anywhere in this app,
and none is planned. Person *presence* judgement, if any, happens only if
*you* configure your HA AI task to answer such a question; the phone
itself does frame-diff motion detection (no ML in Phase 1).

> Copyright: Kakito \<OWNER NAME TO CONFIRM\> — GPL-3.0 (see `LICENSE`, `NOTICE`).

---

## Compatibility

| | |
|---|---|
| minSdk | **26** (Android 8.0) — the repurposed-old-phone floor |
| compileSdk | 35 |
| targetSdk | **34** (see “Android-version quirks” for why not 35) |
| Language / build | Kotlin, Gradle wrapper 8.9, AGP 8.7.3, JDK 17 |
| Runtime deps | Android platform + `androidx.security-crypto` only |

### Feature-gate matrix (probed at startup)

The Settings screen lists every row as **Active / Inactive + reason** for
the actual device (via `CapabilityProbe`). Nothing crashes on old
hardware; unsupported pieces degrade and say why.

| Feature | Gate | Degradation if absent |
|---|---|---|
| Camera2 back camera (LEGACY/LIMITED/FULL/LEVEL_3) | back camera + YUV_420_888 output | Camera pipeline stays off; HA endpoints still answer `/status` with the reason |
| Full-res JPEG snapshots | JPEG sizes advertised | Snapshots unavailable; motion still detected on luma frames |
| Screen-off capture | ImageReader-only session (no preview surface) | On quirky HALs capture may stall with screen off — noted per-device in quirks |
| Analysis fps 1–5, downscaled grayscale | always (software throttle) | — |
| Thermal-status listener | API 29+ | Pre-29: fps fixed, battery temp still published |
| SoC temperature | *no public API on most devices* | We honestly publish battery temperature + thermal *status* enum instead |
| H.264/AVC encoder | `MediaCodecList` probe | RTSP is not built (non-goal); probe informs a future Phase 2/3 |
| Low-latency AudioRecord | `FEATURE_AUDIO_LOW_LATENCY` | Phase 2 mic quality warning only |
| Wake word (openWakeWord/TFLite) | Phase 2 | Listed Inactive (“Phase 2”) in Phase 1 |
| mDNS `_wyoming._tcp` | Phase 2 (NSD) | Listed Inactive in Phase 1 |
| Encrypted secrets | AndroidKeyStore/`EncryptedSharedPreferences` | Fallback: app-private prefs, flagged in the matrix |
| Boot autostart | `BOOT_COMPLETED` receiver + pref | OEM battery savers may still block (whitelist the app) |

Battery/thermal budget: motion checks run on ~320px-wide grayscale frames
at 1–5 fps; the thermal listener (API 29+) scales fps down
(×1.0 → ×0.75 → ×0.5 → ×0.34 → ×0.25) instead of dying; local TTS and the
snapshot queue keep working whenever HA is unreachable.

---

## Build

```bash
# JDK 17 + Android SDK platform 35 / build-tools 35 required
./gradlew testDebugUnitTest assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions (`.github/workflows/build.yml`) runs unit tests +
`assembleDebug` on every push/PR and uploads the debug APK artifact.

Unit tests cover: motion-diff/zones/cooldown (`MotionDetectorTest`),
Wyoming framing (`WyomingFramingTest`), thermal fps policy
(`ThermalPolicyTest`), HA payloads (`HaPayloadsTest`). Run them with
`./gradlew testDebugUnitTest`.

---

## Setup

1. Install the APK on the old phone; grant **Camera** (and Microphone —
   required for the Phase 2 satellite; Phase 1 only probes it) and
   **Notifications** (API 33+) when prompted.
2. **Whitelist the app in battery settings** (“Unrestricted”) — every OEM
   kills background cameras otherwise. Keep the phone plugged in.
3. Fill in **Home Assistant** (below), pick zones/sensitivity, tap
   **Save settings**, then **Start service**. The persistent notification
   (“HA Camera Satellite — watching…”) is the Android 8+ requirement for
   foreground services, and proof the camera is live.
4. Zones: with the service running, the setup image shows the latest frame
   the service captured. **Drag on the image to draw a detection zone**,
   tap Save. No zones = whole frame monitored. (Zones are *detection*
   zones; on-device privacy masking is a stretch goal — see below.)

### Home Assistant pairing

Nothing about your install is hard-coded: no model name, no HA URL, no
entity id in the app. You configure:

- **HA base URL** — any host/port, e.g. `http://192.168.1.10:8123`.
- **Long-lived access token** — HA → your profile → *Long-Lived Access
  Tokens* → Create. Stored in `EncryptedSharedPreferences` on the phone,
  sent only as `Authorization: Bearer …` to your HA host, never logged.
- **Webhook ID** (for state push) — create a webhook-trigger automation
  (example below) and paste its `webhook_id`. This is the generic,
  no-custom-integration way arbitrary state (motion, battery, thermal,
  fps, last-snapshot time) gets into HA as template sensors.
- **AI task entity** — tap *List `ai_task.*` entities from HA*; the app
  calls `GET /api/states` with your token and filters the `ai_task`
  domain. **You pick** which entity to use. The model, provider, and
  instructions live entirely in your HA AI-task configuration.
- *Alternative:* “Register as HA companion device (experimental)” calls
  `POST /api/mobile_app/registrations` and stores the returned webhook id
  + secret; state push then uses companion sensor-update payloads. The
  manual webhook path above is the primary, fully-supported route.

#### LAN token

The phone generates a random **LAN token** (shown in Settings; rotatable).
Your HA config presents it to the phone's endpoints, preferably as the
`X-Satellite-Token` header. The `?token=` query form exists for HA
generic-camera compatibility — prefer the header where possible (query
strings land in other systems' logs).

### LAN endpoints (phone side)

| Endpoint | Auth | What it does |
|---|---|---|
| `GET /stream.mjpeg` (aliases `/stream`, `/mjpeg`) | token | MJPEG stream (`multipart/x-mixed-replace`) |
| `GET /snapshot.jpg` (alias `/snapshot`) | token | Latest full-res JPEG |
| `POST /speak` `{"text":"…"}` | token | Speak locally via Android TTS |
| `POST /snapshot` | token | Nudge/confirm a fresh snapshot (`202` + `last_snapshot_at_ms`) |
| `GET /status` | token | JSON: motion, fps, thermal, battery, queue depth, HA config state |
| `GET /healthz` | token | `{"ok":true}` liveness |

### Example HA configuration (generic — replace every `<…>` placeholder)

```yaml
# configuration.yaml — a camera entity pointing AT the phone, so HA can
# attach a snapshot to ai_task evaluations as a media-source:// id.
camera:
  - platform: generic
    name: phone_front            # ← your name for this phone
    still_image_url: "http://<PHONE_LAN_IP>:8080/snapshot.jpg?token=<LAN_TOKEN>"
    stream_source: "http://<PHONE_LAN_IP>:8080/stream.mjpeg?token=<LAN_TOKEN>"

# rest_command for talking back to the phone
rest_command:
  phone_speak:
    url: "http://<PHONE_LAN_IP>:8080/speak"
    method: POST
    headers:
      X-Satellite-Token: "<LAN_TOKEN>"
      Content-Type: "application/json"
    payload: '{"text": "{{ text }}"}'

# Optional helpers mirroring the phone's last reported motion state.
input_boolean:
  phone_motion:
    name: Phone Motion
```

```yaml
# automations.yaml (1) — state inlet: mirror the phone's pushes into a
# helper you can dashboard/automate on. Paste the webhook_id you put in
# the app below. (trigger.json fields: motion, battery_percent,
# thermal_status, fps, last_snapshot_at, queued_snapshots, event, ...)
- alias: "Phone satellite state inlet"
  trigger:
    - platform: webhook
      webhook_id: "<WEBHOOK_ID_FROM_APP_SETTINGS>"
      allowed_methods: [POST]
      local_only: true
  action:
    - service: "input_boolean.turn_{{ 'on' if trigger.json.motion else 'off' }}"
      target:
        entity_id: input_boolean.phone_motion
```

*The exact sensor plumbing is your HA, your rules:* copy any
`trigger.json` fields above into helpers/template sensors as you like;
automation (2) below reads them straight from the webhook trigger.

```yaml
# automations.yaml (2) — motion → AI evaluation → notify / speak back.
- alias: "Phone motion → AI check"
  trigger:
    - platform: webhook
      webhook_id: "<WEBHOOK_ID_FROM_APP_SETTINGS>"
      local_only: true
  condition:
    - condition: template
      value_template: "{{ trigger.json.event == 'motion' }}"
  action:
    # Evaluate the phone's own snapshot with YOUR chosen ai_task entity.
    # (ai_task.generate_data — free text — is the sibling service;
    #  evaluate answers structured noul/choice/score questions.)
    - action: ai_task.evaluate
      data:
        entity_id: "<YOUR_AI_TASK_ENTITY>"          # e.g. ai_task.snap_evaluator — picked in the app too
        task_name: "phone snapshot check"
        questions:
          person_present:
            type: noul
            instructions: "Is there a person visible in this image?"
          activity:
            type: choice
            instructions: "What best describes the scene?"
            criteria:
              person: "A person is present"
              pet: "An animal is present, no person"
              vehicle: "A vehicle is present, no person"
              empty: "Nothing of interest is visible"
        attachments:
          - media_content_id: "media-source://camera.camera.phone_front"
            media_content_type: "image/jpeg"
      response_variable: evaluation

    - condition: template
      value_template: "{{ evaluation.answers.person_present.noul > 0.8 }}"
    - alias: "Announce on the phone itself (local TTS via LAN endpoint)"
      action: rest_command.phone_speak
      data:
        text: "A person was detected by the front phone camera."
    - service: notify.persistent_notification
      data:
        message: "Person detected ({{ evaluation.answers.person_present.noul }}) — see phone_front camera."
```

Notes on the example:

- `media-source://camera.camera.phone_front` is the media-source id of the
  generic-camera entity above (adjust to your entity id). HA AI-task
  attachments must be media HA already knows — the app cannot upload raw
  bytes into `ai_task.*`; that is why the phone serves `/snapshot.jpg` and
  HA pulls it through its own camera entity. The in-app
  *“Test snapshot → HA AI task”* button uses exactly this mechanism (paste
  the same media-source id into the app's test field).
- **LAN-down behaviour (acceptance (c)):** if HA is unreachable the phone
  keeps detecting motion, speaks the local announcement if enabled, and
  queues the event + JPEG on disk (bounded to 50, oldest dropped). When HA
  answers again the queued *events* replay via your webhook; HA then pulls
  a fresh `/snapshot.jpg` (a queued JPEG may be stale by replay time).
- The same webhook receives a periodic `status` event (60 s): `motion`,
  `person_event` (always `false` in Phase 1 — placeholder until HA-side AI
  says otherwise), `last_snapshot_at`, `battery_percent`,
  `battery_temperature_c`, `thermal_status`, `charging`, `fps`,
  `queued_snapshots`.

---

## Architecture (Phase 1)

```
 ┌──────────────────────────── phone (one FGS: SatelliteService) ────────────────────────────┐
 │ CameraPipeline (Camera2, ImageReader ×2, no preview)                                      │
 │   ├─ YUV analysis frames → downscaled GrayFrame ──► MotionDetector (zones, cooldown)      │
 │   └─ JPEG frames ──► latestJpeg ─┬─► LanHttpServer  GET /stream.mjpeg · /snapshot.jpg    │
 │                                  │               POST /speak · /snapshot · GET /status   │
 │                                  └─► SnapshotQueue (disk, bounded) ──► HaClient webhook  │
 │ LocalTts (motion announcements + /speak) · Thermal listener → fps scaling                 │
 └──────────────┬───────────────────────────────────────────────┬─────────────────────────────┘
        webhook state/motion events (HTTPS? no — your HA URL)   │  snapshot pull + ai_task.*
                ▼                                               ▼
        Home Assistant (your LAN) ── generic camera entity ──► ai_task.evaluate (YOUR entity)
```

- **One service, always.** `SatelliteService` (`foregroundServiceType="camera|microphone"`)
  hosts every pipeline. Phase 2 adds the Wyoming mic into this same service.
- **No ML in Phase 1.** Motion = previous-frame luma diff inside your zones.
- **Capability-first:** `CapabilityProbe` runs at startup; Settings shows the matrix.

See `docs/adr/0001-mjpeg-stream-choice.md` for the streaming decision (MJPEG now,
RTSP-ready behind `StreamProvider`).

---

## Android-version quirks (field notes)

- **Why targetSdk 34, not 35:** Android 15 (API 35) forbids starting
  camera/microphone/dataSync foreground services from `BOOT_COMPLETED`
  receivers. An unattended phone that must survive reboots cannot accept
  that. We compile against 35 and target 34 deliberately.
- **API 26–28:** no thermal-status API — fps stays at your setting; battery
  temperature is still published. `startForegroundService` FGS rules are
  lenient; OEM battery savers are the main enemy.
- **API 29+:** thermal listener degrades fps under heat (see matrix).
- **API 31+:** background FGS-start restrictions — boot autostart may be
  denied; the service logs and gives up quietly. Whitelist battery usage.
- **API 33+:** `POST_NOTIFICATIONS` runtime permission (asked at launch).
- **API 34+:** FGS type↔permission enforcement — we request the
  camera/microphone types only when the matching permission is granted.
- **OEM battery savers (Xiaomi/MIUI, Samsung One UI, Oppo, …):** exempt the
  app from battery optimisation *and* enable “autostart” in vendor settings,
  or the camera will be killed within minutes. This is the #1 field failure.
- **Camera2 LEGACY HALs:** fps ranges are coarse (often only `[15,15]`/`
  [7,7]`); we pick the closest range and throttle in software to your
  configured 1–5 fps, so HAL cadence doesn't dictate CPU.
- **Auto-exposure hunting** on cheap sensors at dawn/dusk can look like
  motion: raise sensitivity threshold (lower sensitivity %) or shrink zones.
- **Screen-off capture** works via ImageReader-only sessions on most HALs,
  but a minority stall with the display off; if frames freeze screen-off,
  keep the screen on at minimum brightness or pick another device.
- **Keep it plugged in** and expect the battery to live at 100%/charging;
  thermal throttling is handled by fps scaling, not by dying.

---

## Manual device test checklist

> **Executable version:** `scripts/device-test.sh` walks this checklist
> interactively (adb install/launch, endpoint/auth/snapshot/stream/speak
> checks, then paused manual steps for permissions, hand-wave motion, HA
> trace, and airplane-mode). Run `--only-endpoints` for a quick HTTP-only
> pass. Step-by-step reference: `docs/manual-test-runbook.md`.

Phase 1 acceptance, on a real device (emulator camera is a poor substitute
for HAL behaviour):

- [ ] (a) API 26+ device: installs, first-launch permissions, feature matrix
      visible with per-feature Active/Inactive + reasons, no crash on a
      LEGACY-only device.
- [ ] Start service → persistent notification appears → wave a hand →
      “Last motion” updates, notification text updates.
- [ ] HA receives the motion webhook event (check your webhook automation
      trace); status event arrives ≤60 s with battery/thermal/fps fields.
- [ ] `GET /stream.mjpeg` (token header) plays in browser/VLC/HA generic camera.
- [ ] `GET /status` returns sane JSON (fps, thermal name, queue depth).
- [ ] Snapshot→AI: pick your `ai_task.*`, run the in-app test with the
      media-source id of your HA camera entity → evaluation returns
      (person_present/activity answers logged in-app).
- [ ] Example automation: motion → `ai_task.evaluate` on your entity →
      `person_present > 0.8` → phone speaks via `POST /speak`.
- [ ] `POST /speak` from curl with header token works; wrong token → 401.
- [ ] Zones: draw a zone over half the frame, move hand in the other half →
      no motion; move inside zone → motion. Clear zones → whole frame.
- [ ] (c) Airplane-mode/LAN-down: motion still fires locally (TTS if
      enabled), snapshots queue (watch `queued_snapshots`); restore LAN →
      queue drains via webhook replay, no crash, no unbounded growth.
- [ ] Reboot with autostart on → service returns (where OS/OEM allows);
      with autostart off → stays off.
- [ ] Heat soak: run 30+ min plugged in/covered → thermal status rises,
      effective fps in `/status` drops, motion still fires.
- [ ] Battery: battery % + temperature in `/status` track the phone.

Phase 2 acceptance (later): (b) API 34+ FGS camera+mic start cleanly;
wake word opens an Assist conversation answered through the chosen HA
pipeline; “What do you see?” flow speaks the HA evaluation answer.

---

## Phase 2 roadmap (not in this release)

- Wyoming satellite: advertise `_wyoming._tcp` via NSD/mDNS; implement
  `run-satellite`, wake-word streaming, mic audio up, TTS audio down
  (framing codec already in `wyoming/WyomingFraming.kt`, tested).
- On-device wake word: openWakeWord/TFLite with a **pluggable `.tflite`
  model file** — bundle a permissively-licensed default; document
  swapping/training models (e.g. `okay_nabu`, `hey_jarvis` style names).
  **One mic owner at a time:** if this app's satellite is enabled, disable
  the HA Companion app's wake word so the two don't fight over the mic.
- “What do you see?”: wake word + question → fresh snapshot → HA
  evaluation (`ai_task.evaluate`/`generate_data` on your entity) → spoken
  answer on the phone (Wyoming TTS audio down, falling back to local TTS).
- Wyoming satellite discovery must make stock HA see the phone like a
  Voice Preview Edition.

## Known limitations / stretch goals

- **Privacy zones (on-device masking) are a stretch goal, not implemented:**
  today's zones only *limit where motion is detected*; they do not mask
  pixels before snapshots/streaming. Don't point this app at anyone's
  privacy expecting masking yet.
- No RTSP/H.264 encode (ADR-0001), no face recognition (by design), no iOS,
  no cloud/accounts, no Play billing.
- Companion-device registration is experimental; the manual webhook path
  is primary.
- `ai_task.evaluate` question set for the in-app test button is fixed
  (`person_present` noul + `activity` choice); HA-side automations can ask
  anything your entity supports.

## Security notes

- HA long-lived token + LAN token + webhook secret live in
  `EncryptedSharedPreferences` (AndroidKeyStore-backed AES-GCM); values are
  never logged. If your ROM's keystore is broken the app falls back to
  app-private (unencrypted) prefs and *says so* in the feature matrix.
- The LAN server binds to a private LAN IPv4 interface — never `0.0.0.0`,
  never a public address — and every route requires the LAN token
  (constant-time comparison). **Do not port-forward it.** Prefer the
  `X-Satellite-Token` header over `?token=`.
- Rotate the LAN token if you suspect exposure (Settings → Regenerate);
  recreate the HA long-lived token in HA if the phone is decommissioned.
- `allowBackup="false"` in the manifest: secrets never leave the device
  via Android backup/extraction.

## License

GPL-3.0-only — see `LICENSE`. Copyright (C) 2026 Kakito \<OWNER NAME TO CONFIRM\>.
