# Findings

- HA AI Task: app must NOT hard-code a model. HA exposes `ai_task.*` entities;
  `ai_task.evaluate` (questions: noul/choice/score) and `ai_task.generate_data`
  (task_name + instructions) are the service calls. Attachments must be
  media-source ids HA already knows (e.g. `media-source://camera/<entity_id>`),
  not raw uploaded bytes — hence the phone exposes its own snapshot/MJPEG over
  LAN and the documented HA automation attaches via a camera entity pointing
  at the phone (or pulls `/snapshot.jpg`). In-app "snapshot-to-HA-AI" test uses
  the same mechanism with a user-configurable media-source id.
- Generic state push with no custom HA integration: user creates a
  webhook-trigger automation in HA; the app POSTs flat JSON (motion, battery,
  thermal status, fps, last_snapshot_at) to `/api/webhook/<id>`. Template
  sensors then mirror it. Companion-style registration
  (`POST /api/mobile_app/registrations`) is supported as an alternative;
  labelled experimental.
- Wyoming (Phase 2): header JSON line + optional data section + payload.
  Satellite events: run-satellite / pause-satellite, audio-chunk/start/stop.
- targetSdk 34 rationale: Android 15 (targetSdk 35) restricts starting
  camera/microphone/dataSync FGS from BOOT_COMPLETED receivers; our whole
  use case is a phone that reboots and comes back unattended.
- Wyoming canonical encoder (upstream `event.py`): header
  `{type,version,data_length?,payload_length?}` + separate data section;
  our Phase 1 Kotlin encoder inlines `data` (still readable upstream).
  Version pin follows the HA release tested: HA 2026.5.4 → `wyoming==1.7.2`,
  dev HEAD → `1.11.0` (audit-corrected; earlier note conflated them).
  rhasspy satellite master uses `RunPipeline(name,snd_format)` fields that
  exist in neither.
- HA connects TO the satellite (satellite listens, ref. port 10700);
  zeroconf `_wyoming._tcp.local.`; HA sends run-satellite → describe→info;
  ping/pong 2s/5s both ways; HA converts mic audio to 16kHz/16bit/mono.
- Companion sensors must be `register_sensor`-ed before
  `update_sensor_states`; registration requires `app_name`+`os_name`
  (Phase 1 experimental code lacks both — fix list in protocol-plan §8).
- HA REST service `?return_response` envelope (core source beats docs
  example): `{changed_states, service_response:<unwrapped handler response>}`
  — no `<domain>.<service>` keying.
- Generic Camera UI has NO custom-headers option → `?token=` query is the
  only HA-pull auth path. TFLite NNAPI delegate deprecated (Android 15);
  successor path needs Google Play Services → excluded; use CPU interpreter.
- Wake-word licences: openWakeWord code Apache-2.0, its pre-trained
  classifiers CC BY-NC-SA (do not bundle); community collection models
  (ok_nabu/hey_nabu/jarvis) have unclear per-model licences upstream →
  Phase 2 ships no classifier, models are user-supplied (protocol-plan §9).
