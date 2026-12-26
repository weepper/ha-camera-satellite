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
