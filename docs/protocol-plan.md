# Protocol & module plan — Phase 2 (Wyoming satellite, wake word, Rust core)

Status: **plan, grounded in primary sources fetched 2026-12-26**. No code in
this document exists yet except where marked "Phase 1 (shipped)".

How to read claims:

- **[VERIFIED]** — fetched from the official docs/source linked in the same
  bullet. Treat as fact.
- **[DECISION]** — our design choice, made for stated reasons.
- **[VERIFY]** — not yet confirmed from a primary source or on a device;
  listed as an explicit task, never assumed.

Hard constraints carried over from the project spec: no Google services /
Firebase / accounts / cloud (LAN-local only), minSdk 26, old/low-spec phones,
one foreground service, GPL-3.0.

---

## 1. Sources used (primary only)

| Area | Source |
|---|---|
| Wyoming wire format + events | https://github.com/OHF-Voice/wyoming (`wyoming/event.py`, `audio.py`, `pipeline.py`, `satellite.py`, README) |
| Satellite behaviour | https://github.com/rhasspy/wyoming-satellite (`wyoming_satellite/satellite.py`) **[VERIFIED as reference behaviour; its `RunPipeline(name=…, snd_format=…)` usage targets a newer wyoming than HA pins — see §9]** |
| HA Wyoming (server side) | https://github.com/home-assistant/core `homeassistant/components/wyoming/` (`manifest.json`, `assist_satellite.py` — audited at dev HEAD and tag 2026.5.4; they pin different wyoming versions, see §7) |
| HA REST API | https://developers.home-assistant.io/docs/api/rest/ |
| HA `ai_task` | https://www.home-assistant.io/actions/ai_task.evaluate/ and .../ai_task.generate_data/ |
| HA generic camera | https://www.home-assistant.io/integrations/generic/ |
| Companion registration + sensors | https://contributors.home-assistant.io/companion/mobile-app-api/setup/ and .../sensors/ |
| Android FGS types | https://developer.android.com/develop/background-work/services/fgs/service-types |
| Android NSD | https://developer.android.com/reference/android/net/nsd/NsdManager |
| TF Lite delegates | https://www.tensorflow.org/lite/android/delegates/nnapi (NNAPI deprecation notice) |
| Rust Android targets | https://doc.rust-lang.org/nightly/rustc/platform-support/android.html (Tier 2) |
| openWakeWord | https://github.com/dscripka/openWakeWord (`README.md`, `openwakeword/model.py`, `openwakeword/__init__.py`) |
| Community wake-word collection licences | https://github.com/fwartner/home-assistant-wakewords-collection (`LICENSES.md`) |

---

## 2. Module map

### 2.1 Today (Phase 1, shipped)

```
Kotlin/Android only
  SatelliteService (single FGS) ── CameraPipeline (Camera2)
        │                              MotionDetector (pure Kotlin, JVM-tested)
        ├─ LanHttpServer (MJPEG + control)
        ├─ HaClient (REST/webhook) ── SnapshotQueue ── LocalTts
        └─ WyomingFraming (pure Kotlin codec, JVM-tested — NOT yet wired to a socket)
```

### 2.2 Target (Phase 2) — where Rust goes and where it does not

**[DECISION] Rust owns pure, hot, untrusted-input protocol logic. Kotlin owns
everything that is Android-platform lifecycle.** Rationale: parsing network
bytes from HA/peers and per-frame audio/motion loops benefit from compiled,
memory-safe, unit-testable code; Camera2/AudioRecord/NSD/TFLite-Java/Sensors
are Android APIs with no Rust advantage and large JNI surface if forced.

| Module | Language | Responsibilities | Why |
|---|---|---|---|
| `app` shell (existing) | Kotlin | `SatelliteService` lifecycle, permissions, FGS types, boot, UI, settings/secrets | Android lifecycle is main-thread/framework-bound |
| `camera` (existing) | Kotlin | Camera2 `ImageReader`s, YUV→luma downsample | Platform API; already works |
| `audio` (new) | Kotlin | `AudioRecord` capture thread, `AudioTrack` playback, TTS fallback | Platform API; low-latency properties are device-tuned |
| `wyoming` proto (new Rust crate `core/wyoming-proto`) | **Rust** | Framing encode/decode (canonical upstream form), event types, **satellite state machine** (pure transition function: `(state, event) → actions/bytes`) | Untrusted TCP input; exact upstream semantics; `cargo test` with golden vectors from upstream Python |
| `audiopipe` (new Rust, same crate) | **Rust** | PCM ring buffer, chunk repacketisation (any-length input → 1024-sample Wyoming chunks / 1280-sample wake frames), sample-rate conversion (linear interpolation v1), volume multiply | Per-sample loops at 16 kHz continuous; testable against fixtures |
| `motion` (existing pure Kotlin) | Kotlin → optionally Rust later | Frame-diff + zones | Already pure + tested on JVM; port only if profiling on target phones shows it matters **[VERIFY]** |
| `wakeword` (new) | Kotlin (TFLite Java API, CPU) | Load feature models + user-supplied classifier `.tflite`, frame pump, threshold/debounce/refractory logic calls into Rust state machine | TFLite Android Java API is first-party; NNAPI delegate is deprecated in Android 15; the suggested migrations are TFLite Play Services (requires Google Play — excluded here) and the GPU delegate **[VERIFIED]**. Note the official Android page now positions `Interpreter` as the maintained-for-compatibility basic API behind the LiteRT `CompiledModel` API **[VERIFIED via audit]** — **[DECISION]** we still use the CPU `Interpreter`-style API for simplicity/no-Google, pinned per §7 |
| `nsd` (new) | Kotlin | `NsdManager` advertisement `_wyoming._tcp` | Platform API |
| `ha` (existing) | Kotlin | REST/webhook/companion (corrected per §8) | HTTP via `HttpURLConnection` already works; no async runtime needed |

**[DECISION] No Tokio/async runtime in the Rust crate for Phase 2.** The Rust
side is a synchronous, pull-style pure library: Kotlin owns threads/sockets,
Rust transforms bytes↔events and decides state transitions. This avoids JNI
callbacks from native threads (attach/detach, GC pressure, old-device
fragility) and keeps every protocol decision unit-testable on the host with
`cargo test`. Revisit only with profiling evidence. **[VERIFY at implementation:
`cargo-ndk` (community-maintained, by bbqsrc) vs invoking `cargo` with explicit
NDK linker flags in Gradle — pick the simpler reproducible one in CI.]**

Rust targets **[VERIFIED Tier 2]**: `aarch64-linux-android` (arm64-v8a),
`armv7-linux-androideabi` (armeabi-v7a), `x86_64-linux-android` (emulators),
`i686-linux-android` (legacy emulator). **[DECISION]** ship arm64-v8a +
armeabi-v7a + x86_64 in the APK (universal APK first; ABI splits later if size
bites). NDK: most recent LTS per Rust platform-support policy **[VERIFIED]**.

---

## 3. Internal (in-process) protocols

### P-01 UI ↔ Service (Kotlin, same process)

- Parties: `MainActivity` ↔ `SatelliteService` (singleton `instance`, as shipped).
- Contract: service lifecycle (`onCreate/onStartCommand/onDestroy`) is
  main-thread; all pipeline startup is posted to the service worker executor
  (fix landed in `9c9db3b`); settings changes go through
  `SettingsStore.save()` + `reloadSettings()`; status reads are `@Volatile`
  fields; `statusSummaryText()`/`buildStatusJson()` are the only UI/status
  surfaces. No IPC (`exported=false`).
- **[DECISION]** Phase 2 keeps this; the Wyoming/audio threads report state
  through the same volatile fields (e.g. `wyomingConnected`, `wakeWordName`,
  `lastDetectionAtMs`) added to `/status` (P-04).

### P-02 Camera2 → motion detector (Phase 1, shipped)

- Transport: `ImageReader` YUV_420_888 callback on the `ha-camera` thread →
  downsampled `GrayFrame` (~320 px wide luma, y-plane copy) → `MotionDetector`.
- Timestamps: `SystemClock.elapsedRealtime()` domain everywhere (monotonic);
  wall-clock only for display. **[DECISION] keep one clock domain per pipeline
  and convert explicitly at boundaries (Wyoming `timestamp` fields are
  milliseconds — see P-10 — their epoch is sender-relative **[VERIFIED from
  wyoming `audio.py` docstrings: "Milliseconds", no epoch specified]**; we
  will send elapsed-realtime ms and never compare them to wall clock.**

### P-03 Motion → snapshot queue (Phase 1, shipped)

- On-device files `<epochMs>.jpg` + `.json` meta (`event`, `at_ms`,
  `changed_fraction`, `zone_changed_fractions`); cap 50, oldest dropped;
  replay = webhook re-post of metadata, HA pulls a *fresh* JPEG (P-05).
  Unchanged in Phase 2.

---

## 4. Phone HTTP API (Phase 1, shipped) — protocol P-04

Server: `LanHttpServer`, binds the LAN IPv4 interface only, one port (8080).

| Endpoint | Auth | Semantics **[VERIFIED = our shipped behaviour]** |
|---|---|---|
| `GET /stream.mjpeg` (`/stream`, `/mjpeg`) | `X-Satellite-Token` header, `Authorization: Bearer`, or `?token=` | `multipart/x-mixed-replace; boundary=frame`, parts are JPEGs from the pipeline |
| `GET /snapshot.jpg` (`/snapshot`) | same | latest JPEG or 503 |
| `POST /speak {"text":…}` | same | local Android TTS; 400 on blank text |
| `POST /snapshot` | same | 202 + `last_snapshot_at_ms` (pipeline is continuous, so "fresh" ≤ 1/fps old) |
| `GET /status` | same | JSON status (extended in Phase 2, §2 P-01) |
| `GET /healthz` | same | `{"ok":true}` |

HA-side consumption **[VERIFIED]**: Generic Camera has **no custom-headers
option** — only username/password (basic/digest) and URL templates
(https://www.home-assistant.io/integrations/generic/). Therefore the
`?token=` query form is the only way for HA's generic camera to pull from
this phone; header auth remains for curl/automations (`rest_command`).
Documented tradeoff stands (query strings may land in logs on the HA side).

---

## 5. Home Assistant REST protocols

### P-05 HA pulls snapshots via its generic camera entity

- HA config: `camera.generic` with `still_image_url: http://<phone>:8080/snapshot.jpg?token=<LAN_TOKEN>`
  and optionally `stream_source: …/stream.mjpeg?token=…`. **[VERIFIED]**
  HA then serves `/api/camera_proxy/camera.<entity>` itself **[VERIFIED,
  REST docs "Other integrations"]**.
- AI attachments reference that entity as a media-source id:
  `media-source://camera/camera.<entity_id>` + `media_content_type: image/jpeg`
  **[VERIFIED: ai_task docs + core test fixtures]**.

### P-06 REST client: states list + service calls

- Auth: `Authorization: Bearer <long-lived token>` on every request
  **[VERIFIED, REST docs]**. Errors: 400/401/404/405, action failure → 500 **[VERIFIED]**.
- `GET /api/states` → JSON array of state objects (`entity_id`, `state`,
  `attributes`, …) **[VERIFIED]**; we filter client-side for `ai_task.*`.
- `POST /api/services/<domain>/<service>` body = action data (may include
  target) **[VERIFIED]**. **Response envelope [VERIFIED from core source +
  API tests, contradicting the REST docs example]:** with
  `?return_response` the body is
  `{"changed_states":[…], "service_response": <handler response, UNWRAPPED>}` —
  i.e. `service_response` **is** `{"answers":{…}}` for evaluate and
  `{"conversation_id":…,"data":…}` for generate_data, with **no**
  `"<domain>.<service>"` keying. (The contributors REST docs show a keyed
  example; core source/tests win. **[DECISION]** parse defensively: accept
  the direct shape, fall back to a keyed shape if present.)
  Misuse (omitting it for response-only actions, or adding it where no
  response exists) → **400** **[VERIFIED]**
- `ai_task.evaluate` **[VERIFIED]**: data = `task_name` (req), `entity_id`
  (opt; preferred entity if omitted — we always send the user's pick),
  `questions` (req): map id → `{type: noul|choice|score, instructions, criteria?}`
  (`choice`: criteria = map name→description, **≥2** entries; `score`: criteria = list of **≥2** strings **[VERIFIED: docs + `QUESTIONS_SCHEMA` Length(min=2) for both]**; the questions map itself requires ≥1 question), `state` (opt, required if no attachments),
  `attachments` (opt list of `{media_content_id, media_content_type}`).
  Response answers **[VERIFIED]**: `noul` → `{type, noul}`; `choice` → `{type, choice, probabilities{…}}`; `score` → `{type, score, probabilities[…]}` (score answers also carry a probabilities list).
- `ai_task.generate_data` **[VERIFIED]**: `task_name`, `instructions` (req),
  `entity_id`, `structure`, `attachments` (same shape). Response:
  `{data: <text|structured>, conversation_id}` **[VERIFIED]**.
- No model name is ever sent by the app **[VERIFIED as a property of these
  APIs: no `model` field exists in the documented data]**.

### P-07 Webhook state push (primary state path)

- `POST <HA>/api/webhook/<webhook_id>` with flat JSON; HA side is a
  webhook-trigger automation reading `trigger.json.*` **[VERIFIED webhook
  trigger semantics from HA docs; our schema is the DECISION in README]**.
- Our payload fields (shipped): `event`, `motion`, `person_event` (placeholder
  false), `last_snapshot_at`, `last_motion_at`, `battery_percent`,
  `battery_temperature_c`, `thermal_status`, `charging`, `fps`,
  `configured_fps`, `queued_snapshots`, request-specific motion fields.
- `local_only: true` on the HA trigger is recommended in README **[VERIFIED
  option exists on webhook triggers]**.

### P-08 Companion registration + sensors (CORRECTED protocol)

**Registration** **[VERIFIED: contributors companion setup docs]**:
`POST /api/mobile_app/registrations` (authenticated), required fields:
`app_id`, `app_name`, `app_version`, `device_name`, `manufacturer`, `model`,
`os_name`. Send-also: `os_version` (docs warn: accepted without it, but then
"setting up the registration then fails, and its webhook doesn't work" —
**treat as required**), `device_id` (stable; without it HA generates a random
one each time). Optional: `supports_encryption` (default false), `app_data`.
Response **201**: `{webhook_id, secret, cloudhook_url, remote_ui_url}` —
`secret` is set **only when `supports_encryption` is true**; the rest are
null when not applicable. `(app_id, device_id)` identify the registration;
re-registering the same pair **replaces** it (new webhook id/secret, old ones
stop working). `mobile_app` loads via `default_config`; registration 404 ⇒
integration not loaded (check `GET /api/config` `components`) **[VERIFIED]**.

**Sensors** **[VERIFIED: contributors sensors docs]** — two-step protocol we
must implement properly (Phase 1 only updates, which fails — §8):

1. **Register** each sensor once via the webhook:
   `{"type":"register_sensor","data":{"type":"sensor"|"binary_sensor","unique_id":…,
   "name":…,"state":…,"device_class":…,"unit_of_measurement":…,"state_class":…,
   "entity_category":…,"icon":…,"attributes":{…},"disabled":…}}`
   → `201 {"success":true}`. Re-registering updates metadata **and applies
   like an update** (omitted `state` ⇒ unknown; omitted `icon`/`attributes`
   ⇒ defaults — always resend them).
2. **Update**: `{"type":"update_sensor_states","data":[{type,unique_id,state,icon?,attributes?}…]}`
   — `state` required (bool/number/string/null; `"unavailable"` allowed).
   Validation is two-phase: whole-list check (valid `type` + `unique_id` on
   every entry; failure ⇒ whole request rejected with `{}` + HTTP 200), then
   per-sensor (unregistered ⇒ `not_registered`; extra keys such as `name` or
   wrong state type ⇒ `invalid_format`; others still apply). Response is a
   per-`unique_id` result map `{success, is_disabled?, error?}`.
   A disabled-in-HA sensor updates successfully but returns `"is_disabled":true`;
   sync source of truth is `get_config` → `entities[unique_id].disabled`.

**[VERIFIED from core source]** The webhook envelope schema allows only
`{type, data}` (or the encrypted variant) — extra top-level keys such as a
stray `device_id` (present in our Phase 1 payload!) fail envelope
validation and the **whole request returns `{}` + HTTP 200 with nothing
applied**. Per-entry extra keys pass phase 1 but fail phase 2 as
`invalid_format`. Registration unknown fields, by contrast, are silently
stripped (`extra=REMOVE_EXTRA` in the registration schema) **[VERIFIED]**,
and `supports_encryption` is required-with-default-false **[VERIFIED]**.

**[DECISION]** Keep companion mode optional/experimental; the P-07 webhook
path stays primary. If implemented, implement it exactly as above
(register-then-update, no top-level `device_id`, no `friendly_name`).

---

## 6. Wyoming transport & framing (P-09)

**Roles [VERIFIED]**: the **satellite listens** (TCP server); HA's Wyoming
integration **connects to it** (`AsyncTcpClient(host, port)` in HA's
`assist_satellite.py`; wyoming-satellite reference uses `--uri tcp://0.0.0.0:10700`).
Discovery: HA manifest declares zeroconf `_wyoming._tcp.local.` **[VERIFIED]**.
Phone therefore: NSD-advertises `_wyoming._tcp` on its Wyoming listen port
(default **[DECISION]** 10700, configurable; bind LAN interface like P-04),
accepts one HA connection at a time.

**Framing [VERIFIED from `wyoming/event.py`]** — canonical upstream encoder:

```
{"type":"…","version":"<installed wyoming dist version>"[,"data_length":N][,"payload_length":M]}\n
<data_length bytes: UTF-8 JSON object>   (only if data non-empty)
<payload_length bytes: binary>           (only if payload truthy)
```

`version` is **always** written; `data_length`/`payload_length` are written
**only when non-empty/truthy** (never `0`). The writer *pops* `data` out of
the header into the data section; the reader merges the data section **on
top of** any header `data` (shallow update, data-section keys win), and
treats absent and `0` lengths identically (no bytes read, `payload=None`).
Our Phase 1 Kotlin encoder instead inlines `data` in the header and omits
`version` — readable by upstream, but the plan **[DECISION]** is to switch
the encoder to the canonical form in Phase 2 (Rust implementation) and keep
the decoder tolerant of both. (Verified at wyoming **v1.11.0**; re-verify at
the actually-pinned version, §7, via golden vectors V1.)
Defensive limits are ours to choose **[DECISION]**: header line ≤ 64 KiB,
data ≤ 1 MiB, payload ≤ 16 MiB (upstream imposes none in `event.py` — an
unbounded `readline()` on a LAN peer is not acceptable on a phone).

**Connection lifecycle [VERIFIED from HA `assist_satellite.py` @2026.5.4]**:
HA reconnects forever (connect retry sleep 10 s; restart sleep 3 s);
on connect HA immediately sends `run-satellite`, then per pipeline loop
sends `describe` and expects `info`. Ping/pong both ways: HA sends `ping`
after a 2 s delay, timeout 5 s, schedules the next after each `pong`;
HA also answers satellite-initiated `ping` with `pong` echoing `text`.
Satellite-initiated ping with 5 s pong timeout exists in the reference
satellite (`_PING_SEND_DELAY=2`, `_PONG_TIMEOUT=5`) **[VERIFIED]** — mirror it.

### P-10 Satellite event flow (local wake word mode)

Event types/fields **[VERIFIED from wyoming source + reference satellite]**:

| Event | Dir | Fields |
|---|---|---|
| `run-satellite` | HA→phone | — (ready to run pipelines) |
| `pause-satellite` | HA→phone | — (stop; e.g. muted/disabled) |
| `describe` / `info` | HA→phone / phone→HA | `Info.event()` always emits `asr,tts,handle,intent,wake,mic,snd` (lists, possibly empty); `satellite` only if not None **[VERIFIED @v1.11.0]**. Classes: `Satellite`/`WakeProgram`/`MicProgram`/`SndProgram` over shared `Artifact{name,attribution{name,url},installed}` (+opt `description`,`version`); `WakeModel` adds required `languages[]` + opt `phrase`; `MicProgram.mic_format`/`SndProgram.snd_format` are required `AudioFormat{rate,width,channels}`; `Satellite` adds opt `area,has_vad,active_wake_words,max_active_wake_words,supports_trigger` **[VERIFIED]**. HA resolves wake phrases via `wake[].models[].name == Detection.name` → `phrase or name` **[VERIFIED]** |
| `detect` | HA→phone (remote mode) / internal to wake engine (local mode) | `names` (**always emitted, `null` when unset** — never omitted/`[]`) **[VERIFIED]**; HA's only satellite-bound send is empty `Detect()` at WAKE_WORD_START **[VERIFIED]** |
| `detection` | phone→HA | `name`, `timestamp`, `speaker` — **all always emitted, nulls allowed** **[VERIFIED]**; `context` only if set. Audio timestamps are ms **[VERIFIED]**; `detection.timestamp` units are **not stated** in `wake.py` **[VERIFY]** — send ms and never compare cross-type |
| `run-pipeline` | phone→HA | `start_stage`, `end_stage`, `restart_on_end`, opt `wake_word_name`, `wake_word_names`, `announce_text` **[VERIFIED @wyoming v1.11.0 — no `name`/`snd_format` fields in that version; re-verify at the chosen pin, §7]** |
| `streaming-started` / `streaming-stopped` | phone→event service (reference) | —; **[DECISION]** we log/expose in `/status` instead of forwarding |
| `audio-start` | phone→HA (mic up) / HA→phone (TTS down) | `rate`, `width`, `channels`, `timestamp?` |
| `audio-chunk` | both ways | same fields + PCM payload |
| `audio-stop` | both ways | `timestamp?` |
| `played` | phone→HA | — "TTS finished playing". Two distinct HA waits **[VERIFIED]**: announcements wait `duration+0.5s`; pipeline TTS uses `max(0,total−send)+1.0s` then the callback sleeps another `+1.0s` (≈remaining+2.0s) before finishing TTS state |
| `transcript` | HA→phone | `text`, `language?`, `context?` **[DECISION]** used by the “what do you see” flow (§7) |
| `synthesize` | HA→phone | `text`, `voice?` (HA sends `voice:{}` even when both fields are null), `text_format?`/`speaker?` exist upstream but HA sends none — informational; audio itself arrives as `audio-*` **[VERIFIED]** |
| `not-detected` | wake engine→phone (local) | `{}` (+ opt `context`) **[VERIFIED]** — completes a detect cycle with no match |
| `ping`/`pong` | both | `text` **always emitted** (string or `null`) and echoed **[VERIFIED]** |
| `error` | HA→phone | `text`, `code?` |

Local-wake sequence **[VERIFIED from `WakeStreamingSatellite`]**:

1. HA connects → phone sends nothing until `run-satellite` (HA sends it) →
   phone answers `describe` with `info`, enters *listening*: sends wake
   engine `detect{names}` + `audio-start{mic format}` (internal), audio goes
   to wake engine, not HA.
2. Wake engine `detection{name}` → refractory check (per-name, monotonic;
   reference default configurable) **[VERIFIED]** → phone forwards
   `detection` to HA, then sends `run-pipeline{start_stage:"asr",
   end_stage:"tts" if snd present else "handle", restart_on_end:false}`
   **[VERIFIED: local-wake branch of `_send_run_pipeline`]**.
   Stage order validation: start ≤ end in wake<asr<intent<handle<tts
   **[VERIFIED `pipeline.py.__post_init__`]**.
3. Streaming: mic chunks → HA. HA converts all inbound chunks to
   **16000 Hz / 2-byte / mono** **[VERIFIED: `AudioChunkConverter(rate=16000,width=2,channels=1)`]**
   — so phone-side conversion to exactly that format is still **[DECISION]**
   (cheaper than relying on conversion, and the wake engine needs 16 kHz anyway).
4. `transcript` or `error` from HA → stop streaming, `streaming-stopped`,
   back to listening (re-send `detect`). `pause-satellite` → paused until
   next `run-satellite`.
5. Remote-wake fallback (if local engine unavailable): `run-pipeline{start_stage:"wake",
   restart_on_end: !vad_enabled}` **[VERIFIED]**; HA then sends only an
   **empty** `Detect()` (`names:null`) at WAKE_WORD_START **[VERIFIED]** — the
   satellite must listen for its own configured `active_wake_words`.
   **[DECISION]** implement local mode first; remote mode only as a degraded
   fallback when no wake model is configured.

Chunking: `samples_per_chunk=1024` is the wyoming library's WAV-converter
CLI default **[VERIFIED]** — not evidence of any satellite mic default;
**[DECISION]** we use 1024-sample mic chunks to match HA's TTS chunking:
HA sends 2048-byte chunks (1024 samples at width=2/channels=1) **[VERIFIED]**.
Stage trap **[VERIFIED]**: HA's `_STAGES` map has **no `intent` entry** —
sending `start_stage` or `end_stage` = `intent` raises `ValueError` in HA
and forces a disconnect/reconnect cycle. The phone must only emit
`wake|asr|handle|tts` stage combinations. (Dev HA additionally auto-starts an
`asr→tts` pipeline if audio arrives after a `Detection` with no
`RunPipeline`; 2026.5.4 drops such audio — another reason to pin HA versions, §7.)

### P-11 Wake-word engine internal protocol

- Input: 16-bit PCM, 16 kHz, mono. Frames should be multiples of **80 ms =
  1280 samples**; other lengths are supported with up to 80 ms detection
  delay **[VERIFIED `model.py` docstring]**.
- Pipeline **[VERIFIED]**: `melspectrogram.tflite` → shared
  `embedding_model.tflite` (Google speech-embedding architecture) →
  per-wake-word classifier `.tflite` (e.g. `hey_jarvis_v0.1.tflite`).
  Upstream Python loads each with `num_threads=1` **[VERIFIED]**.
- `predict()` returns `{model_name: score 0..1}` (multi-class models expand
  via class mappings) **[VERIFIED]**. Quirks to replicate or consciously drop
  **[DECISION — replicate the important ones]**: scores forced to 0 for the
  first 5 frames after init/reset; optional `patience` (N consecutive frames
  ≥ threshold) xor `debounce_time`; `reset()` clears feature + prediction
  buffers (call on pipeline end / mode switch).
- Detection decision (ours, mirroring reference satellite): score ≥ threshold
  (upstream models trained around **0.5** **[VERIFIED README]**; make it a
  setting, default 0.5) → refractory timestamp per wake-word name →
  `detection{name: <model file stem>, timestamp}`. The name **must** match
  the `info.wake[].models[].name` we advertise (HA phrase resolution, P-10).
- **[DECISION]** No Silero VAD in Phase 2a: upstream VAD model is `.onnx`
  **[VERIFIED `__init__.py` VAD_MODELS]** and we are not bundling ONNX Runtime;
  Speex NS is likewise a Python/native add-on on specific platforms only
  **[VERIFIED README]** — skip both initially, revisit with evidence.
- **Model files are user-supplied, not bundled** — see §9 licence findings.
  Phone storage path **[DECISION]**: app-private `files/wakeword/` with
  feature models (`embedding_model.tflite`, `melspectrogram.tflite`) +
  ≥1 classifier `*.tflite`; settings UI lists classifier stems as selectable
  wake words. **[VERIFY]** exact feature-model tensor shapes at load time
  from the interpreters themselves (don't hard-code shapes from memory).

### P-12 TTS audio down (HA → phone speaker)

- HA streams WAV (preferred format; sample rate it *requests* in
  `tts_options` is 22050 Hz **[VERIFIED]**), parses the header, then sends
  `audio-start{rate,width,channels,timestamp}` → `audio-chunk` (2048 bytes)
  → `audio-stop{timestamp}` **[VERIFIED `_stream_tts`]**.
- Phone: configure `AudioTrack` from the `audio-start` fields (any rate —
  resample in Rust `audiopipe` if the device's preferred output rate differs
  **[VERIFY device behaviour]**), write chunks in arrival order, on
  `audio-stop` wait for playback drain then send `played` **[VERIFIED
  expectation]**. The two HA timeout paths differ **[VERIFIED]**: pipeline
  TTS finishes its state after ≈remaining-duration + 2.0 s even without
  `played`; announcements wait exactly duration + 0.5 s.
- Announcements (`ANNOUNCE` feature **[VERIFIED supported_features]**) use
  the same `audio-start/chunk/stop`, hard-coded by HA at 22050 Hz /
  width 2 / channels 1 (`SAMPLE_WIDTH=2`, `SAMPLE_CHANNELS=1` **[VERIFIED]**),
  ffmpeg-converted s16le, with the duration + 0.5 s `played` wait
  **[VERIFIED `async_announce`**].
- Local TTS (Android `TextToSpeech`, Phase 1 `/speak`) remains the fallback
  when Wyoming is disconnected **[DECISION]**.

### P-13 “What do you see?” application flow

Two verified building blocks exist: (a) HA Assist pipeline does
STT→conversation→TTS around the satellite's audio (`transcript`/`synthesize`
events are mirrors for the satellite **[VERIFIED]**); (b) `ai_task.evaluate`
with a camera attachment (P-05/P-06).

**[DECISION] Primary path = HA-automation driven** (reuses only verified
surfaces, no fighting the Assist pipeline): user automation triggers on the
Assist conversation/transcript (HA-side trigger of their choosing), attaches
`media-source://camera/camera.<phone entity>`, calls
`ai_task.evaluate` on their chosen entity (P-06), then speaks the answer
back via `POST /speak` (P-04) — or simply lets the normal Assist TTS run.
**Stretch path = satellite-intercept**: phone watches `transcript` events;
on a configured phrase it captures a fresh JPEG, calls P-06 itself, drops
the incoming TTS `audio-*` for that pipeline (phone controls its own
speaker), and answers via local TTS (P-12 fallback). **[VERIFY]** HA
conversation-agent behaviour for camera questions before choosing stretch.

### P-14 Rust ↔ Kotlin boundary (JNI)

**[DECISION] Synchronous pull model.** Kotlin calls Rust with already-read
bytes / PCM frames; Rust returns owned event/byte buffers. No Rust-owned
threads, sockets, or JNI upcalls in Phase 2a.

Initial exported surface (names indicative, finalise at implementation):

```
wyoming_encode(event_json_bytes, payload) -> framed bytes      // canonical §6
wyoming_decode_feed(bytes) -> [events]                          // incremental, capped
satellite_transition(state_json, event_json) -> {actions…}      // P-10 machine
audio_repacketize(pcm, src_rate) -> [1280-sample frames]        // P-11 pump
audio_resample_linear(pcm, src_rate, dst_rate) -> pcm           // P-10/P-12
motion_process(…)                                               // only if ported (§2.2)
```

Ownership: inputs are copies (`jbyteArray`/direct `ByteBuffer` read once);
outputs are fresh `jbyteArray`s. Audio rates here (≤ 32 KB/s PCM, ≤ ~1 KB
Wyoming headers) make copies irrelevant — **[VERIFY by profiling, then
optimise only with evidence]**. Errors cross as structured codes, never
exceptions across JNI.

### P-15 mDNS advertisement (NSD)

- `NsdManager.registerService(NsdServiceInfo{name, type:"_wyoming._tcp", port}, PROTOCOL_DNS_SD, listener)`
  **[VERIFIED API exists since API 16]**; name **[DECISION]** = sanitised
  device name (unique-ify on conflict via callback).
- Multicast reception on Wi-Fi needs a `WifiManager.MulticastLock` on
  pre-T-extensions-7 devices even in foreground **[VERIFIED NSD docs]** —
  acquire alongside the existing service `WifiLock`, release on stop.
- TXT records: **[VERIFIED]** HA's Wyoming config flow reads **no** TXT
  keys — only `port`, `host`, and `name` (name only builds the discovery
  unique id; the device display name comes from the `info` exchange). If we
  ever add TXT keys, only `NsdServiceInfo.setAttribute(String,String)`
  (API 21) is available at minSdk 26 — the `byte[]` overload is API 37
  **[VERIFIED]**. Advertising needs the same pre-T-extensions-7
  `MulticastLock` handling as discovery **[VERIFIED]**.
- Future Android (API 37 `ACCESS_LOCAL_NETWORK`) **[VERIFIED exists in
  current NSD docs]** — irrelevant at minSdk 26/targetSdk 34 today; noted
  for the targetSdk bump decision.

---

## 7. Version pinning

- **Wyoming: pin the version belonging to the HA release you test
  against [VERIFIED — audit correction]:** HA `2026.5.4` pins
  `wyoming==1.7.2`; `1.11.0` is pinned by **dev HEAD** only. (An earlier
  draft of this plan wrongly paired 1.11.0 with 2026.5.4.) **[DECISION]**
  Choose a concrete HA release at implementation start, pin its wyoming
  version, and generate §11 golden vectors from that tag. Known divergence:
  rhasspy `wyoming-satellite` master sends `RunPipeline(name=…, snd_format=…)`
  which exists in **neither** 1.7.2 nor 1.11.0 **[VERIFIED by reading both
  pipeline.py versions against the satellite source]** — implement against
  the pinned version's fields (P-10 table) and ignore unknown extra fields.
- HA core tested version: record exact HA tag + wyoming pin in the test
  matrix **[VERIFY-MATRIX]**; note at least one known dev-vs-release
  behaviour difference (P-10 auto-pipeline note).
- openWakeWord upstream model files are at `…/releases/download/v0.5.1/…`
  filenames **[VERIFIED `__init__.py`]**, while the Python package is v0.6.0
  — pin by exact file + SHA-256 in our repo docs when a user-supplied model
  is documented.
- TFLite: bundled CPU interpreter AAR, **not** Play-Services variant
  (Google dependency) and **not** NNAPI delegate (deprecated) **[VERIFIED]**.
  **Artifact correction [VERIFIED from Maven metadata]:**
  `org.tensorflow:tensorflow-lite:2.17.0` (metadata "latest") is a
  **relocation stub with no `.aar`** (POM relocates to
  `com.google.ai.edge.litert:litert:1.0.1`); the last release shipping a
  real AAR under those coordinates is **2.16.1**. **[DECISION]** pin
  `org.tensorflow:tensorflow-lite:2.16.1` explicitly, or evaluate the
  `com.google.ai.edge.litert:litert` successor coordinate (Google Maven
  latest 2.5.0 at audit time) — decide at implementation with a build test,
  never assume relocation following.

## 8. Corrections to Phase 1 code (task list, in priority order)

1. **Wyoming encoder canonical form** (`WyomingFraming.encode`): emit
   `{type, version, data_length?, payload_length?}` + data section; keep
   decoder tolerant (already). Update JVM tests with golden vectors.
2. **Companion mode**: add required `app_name` + `os_name` to registration;
   implement `register_sensor` before `update_sensor_states`; align payload
   shapes with P-08 (no top-level `device_id` — it currently makes the
   **entire update** return `{}`+200 and apply nothing **[VERIFIED]**; no
   `friendly_name`). Unknown registration fields are stripped, not
   rejected **[VERIFIED]**, so field cleanup there is hygiene only.
3. **HA service responses**: read `service_response` **directly**
   (`service_response["answers"]` for evaluate; the whole object for
   generate_data) per P-06 — there is no `"<domain>.<service>"` key; parse
   defensively for both shapes.
4. **FGS types when mic lands** (Phase 2): runtime types must become
   `CAMERA|MICROPHONE` **only when both permissions are granted**; with mic
   denied, camera-only start (current Phase 1 behaviour post-`9c9db3b`) —
   passing a **subset** of manifest-declared types to `startForeground()` is
   explicitly legal ("must be a subset flags of what is specified in
   manifest", `IllegalArgumentException` otherwise) and the permission check
   applies to the types actually passed **[VERIFIED Service.startForeground
   docs]**. While-in-use: camera/microphone FGS normally must be created
   while the app has a **visible activity**; the docs say they cannot be
   launched from a `BOOT_COMPLETED` receiver "**with a few exceptions**"
   (system component, widgets, notification interaction, PendingIntent from
   a visible app, device-owner DPC, VoiceInteractionService app, privileged
   `START_ACTIVITIES_FROM_BACKGROUND` — none of which is boot) **[VERIFIED]**.
   Boot autostart on API 34+ is therefore best-effort for this app class
   **[VERIFY]** on device; visible-activity start is the reliable path.
5. **`info` answer to `describe`**: now resolved — implement exactly per
   `wyoming/info.py` at the pinned version (P-10 table: `Artifact` base +
   `Satellite`/`WakeProgram`/`MicProgram`/`SndProgram` shapes) **[VERIFIED]**;
   re-check against the chosen pin (§7) since 1.7.2 vs 1.11.0 may differ in
   details not covered here.

## 9. Licensing findings (decisive for wake-word bundling)

- openWakeWord **code**: Apache-2.0 **[VERIFIED]**.
- openWakeWord **pre-trained classifier models** (alexa, hey_mycroft,
  hey_jarvis, hey_rhasspy, timer, weather): **CC BY-NC-SA 4.0** **[VERIFIED
  README]** — non-commercial; do **not** bundle in this GPL distribution.
- Feature models: embedding model derives from Google's speech_embedding
  (Apache-2.0 stated in README) **[VERIFIED statement]**;
  `melspectrogram.tflite`/`embedding_model.tflite` file-level licences
  **[VERIFY]** before bundling either.
- Community collection (fwartner): repo MIT, but per-model licences mostly
  **unclear** — explicitly including `ok_nabu`, `hey_nabu`, `jarvis`
  **[VERIFIED `LICENSES.md`, checked 2026-12-25 upstream]**. "Bundle
  `okay_nabu`" from the original spec is therefore **not** a safe default.
- **[DECISION]** Phase 2 ships **no wake-word classifier**. The app accepts
  user-supplied `.tflite` classifier(s) (P-11 storage), documents training
  via upstream notebooks/synthetic-data generation with licence
  responsibility on the model producer, and may bundle *feature* models only
  after their file-level licences are verified. This satisfies "pluggable
  model file" with a permissively-clean default: none.

## 10. Rust engineering plan

- Layout: `core/` Rust workspace crate(s) (`wyoming-proto` incl. `audiopipe`),
  built by cargo-ndk (community-maintained by bbqsrc; changelog top entry
  v4.1.2 2025-08-09 at audit time **[VERIFIED]**) or direct cargo+NDK flags —
  **[VERIFY]** the simpler reproducible option in CI (§2.2) — into
  `app/src/main/jniLibs/<abi>/libhacore.so`; Kotlin `System.loadLibrary` +
  thin `external fun` wrappers in one `NativeCore` object.
- CI: `cargo test` on host (golden vectors), then `./gradlew testDebugUnitTest
  assembleDebug` per ABI; emulator smoke (x86_64) in the workstation loop.
- No unsafe code in the protocol crate without documented justification
  **[DECISION]**; all length fields checked against §6 caps before allocation.
- Efficiency claims to validate, not assume: frame-diff and resampling are
  the only hot loops; Wyoming JSON at ≤ a few events/sec is *not* hot — Rust
  earns its place via correctness/testability on untrusted input first,
  speed second. **[VERIFY by measurement on the slowest target device.]**

## 11. Verification tasks (exit criteria per protocol)

| # | Test | Covers |
|---|---|---|
| V1 | Golden-vector tests: frames generated by upstream Python wyoming **at the pinned version (§7)** `async_write_event` → our Rust decoder; and vice versa | P-09 |
| V2 | State-machine tests replaying `WakeStreamingSatellite` sequences (run-satellite→detection→run-pipeline→transcript→listening; pause; ping timeout) | P-10 |
| V3 | Interop vs real HA (emulator phone + HAOS/venv): discovery via `_wyoming._tcp`, Describe/Info, local-wake pipeline to a real Assist conversation answered via the chosen pipeline's TTS | P-09/10/12 |
| V4 | Wake-word: known-answer WAV fixtures (upstream example clips) through feature+classifier chain on emulator CPU; measure per-frame ms on the slowest physical device | P-11 |
| V5 | Companion (if enabled): register→update against real HA; assert entity creation, `not_registered` handling, disabled sync | P-08 |
| V6 | FGS start matrix on API 26 and API 34 emulators (camera±mic permission): no stall, exact `lastError` surfaced | §8.4 |
| V7 | "What do you see" automation path end-to-end (P-13 primary) | P-05/06/13 |

## 12. Sequenced Phase 2 implementation outline

0. §8 corrections (encoder, companion, envelope) + V1 golden vectors. *(Kotlin-portable wins first, cheap.)*
1. Rust crate skeleton + framing + `cargo test` in CI; JNI pull-boundary (P-14) with Kotlin shell still unwired.
2. Wyoming TCP listener + NSD (P-09/P-15) + state machine (P-10) over a silent/audio-only loopback test vs real HA (V3 partial: discovery + describe/info + ping).
3. AudioRecord/AudioTrack plumbing (P-10/P-12) with remote-wake mode (no local model needed) — HA pipeline answers through TTS.
4. Wake-word engine (P-11) with user-supplied models; local-wake mode; refractory/reset semantics; V4.
5. “What do you see” primary path (P-13) + V7; stretch intercept only after evidence.
6. Device/emulator acceptance: (b) API 34+ camera+mic FGS start without crash; wake word opens Assist answered by chosen HA pipeline. Then release.

---

*End of plan. Every [VERIFIED] claim above traces to a URL in §1 or the
section text; everything else is labelled [DECISION] or [VERIFY].*
