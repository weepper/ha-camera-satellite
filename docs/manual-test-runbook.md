# Manual device test runbook (Phase 1)

Step-by-step actions for testing on a real phone. The executable version is
[`scripts/device-test.sh`](../scripts/device-test.sh) — it walks these same
steps interactively, automates every HTTP/adb check, and records PASS/FAIL per
step. This page is the reference if you want to go slowly by hand.

```bash
# from a workstation/NAS on the same LAN as the phone:
scripts/device-test.sh --phone-url http://<PHONE_IP>:8080 --token <LAN_TOKEN_FROM_APP>
# endpoint-only quick pass (no hand-waving, no HA):
scripts/device-test.sh --only-endpoints --phone-url http://<PHONE_IP>:8080 --token <LAN_TOKEN>
```

`<LAN_TOKEN_FROM_APP>` is shown in the app under “LAN endpoints”
(`LAN token (for HA → phone calls): …`). Never paste it into issues/screenshots.

## A. Install & first launch

| # | Action | Expected | If not |
|---|---|---|---|
| A1 | `adb install -r app-debug.apk` (or sideload), open the app | App opens, no crash | Check Android ≥ 8.0; reinstall |
| A2 | Grant Camera (+ Microphone) and Notifications when prompted | Permissions granted | Settings → Apps → permissions |
| A3 | Read the **Features on this device** list | Each feature Active/Inactive **with a reason**; no crash on LEGACY cameras | Note the exact rows — they explain later gaps |
| A4 | Battery settings → app → **Unrestricted**; enable vendor “autostart” if offered | App exempt from battery optimisation | This is the #1 field failure (README quirks) |

## B. Configure & start

| # | Action | Expected |
|---|---|---|
| B1 | HA base URL + long-lived token; webhook id (optional, for HA push); device name → **Save settings** | “Saved” toast |
| B2 | Tap **List ai_task entities from HA** → pick your entity → Save | Your `ai_task.*` appears in the picker (model lives in HA, never in the app) |
| B3 | Tap **Start service** | Persistent notification “HA Camera Satellite …” appears; status block shows service running, camera analysis/JPEG sizes, fps |
| B4 | From your workstation: `curl -H "X-Satellite-Token: <TOKEN>" http://<PHONE_IP>:8080/status` | JSON with `camera_running:true`, `effective_fps`, `thermal_status`, `battery_percent`, `queued_snapshots`. Without the header → **401** |

## C. Camera & endpoints (≈ acceptance a)

| # | Action | Expected |
|---|---|---|
| C1 | `curl -H "X-Satellite-Token: <TOKEN>" http://<PHONE_IP>:8080/snapshot.jpg -o snap.jpg` and open it | A recognisable, upright photo of what the camera faces |
| C2 | `curl -H "X-Satellite-Token: <TOKEN>" http://<PHONE_IP>:8080/stream.mjpeg` (or open in browser/VLC) | Live MJPEG video at ~your configured fps |
| C3 | `curl -X POST -H "X-Satellite-Token: <TOKEN>" -H 'Content-Type: application/json' -d '{"text":"hello from HA"}' http://<PHONE_IP>:8080/speak` | Phone **speaks** the text (local TTS) |
| C4 | `curl -X POST -H "X-Satellite-Token: <TOKEN>" http://<PHONE_IP>:8080/snapshot` | `202` with `last_snapshot_at_ms` |

## D. Motion & zones

| # | Action | Expected |
|---|---|---|
| D1 | No zones set. Wave a hand/object in front of the camera | Within ~5 s: app status “Last motion” updates, notification text updates, `/status` `last_motion_at` changes (epoch ms) |
| D2 | In the app, **drag on the preview image** to draw a zone over the left half; Save. Wave in the **right** half only | No motion recorded |
| D3 | Wave inside the drawn zone | Motion recorded again |
| D4 | **Clear all zones**, Save. Raise sensitivity, repeat D1 at dusk/auto-exposure hunting | Note false-positive behaviour for your sensor (README quirks) |

## E. Home Assistant round trip

| # | Action | Expected |
|---|---|---|
| E1 | Create the webhook inlet + motion→AI automation from the README example (placeholders replaced: webhook id, your `ai_task.*`, your generic-camera entity pointing at the phone) | HA accepts the YAML |
| E2 | Trigger motion (D1) | HA automation trace shows the webhook event with `motion:true`, `changed_fraction`, …; your mirrored sensor/helper flips |
| E3 | Wait ≤60 s | HA receives a `status` event: `battery_percent`, `thermal_status`, `fps`, `queued_snapshots`, `last_snapshot_at` |
| E4 | Let the AI automation run on a person-present frame | `ai_task.evaluate` on **your** entity returns `person_present` noul; >0.8 triggers your notify and/or the phone speaks via `POST /speak` |
| E5 | In-app: set the attachment media-source id (`media-source://camera/camera.<your_entity>`), tap **Test snapshot → HA AI task** | Log shows HTTP 200 + evaluation JSON (person_present/activity) |

## F. LAN down (acceptance c)

| # | Action | Expected |
|---|---|---|
| F1 | Enable **Airplane mode** on the phone | `/status` unreachable from the workstation |
| F2 | Wave in front of the camera (~10 s) | Motion still detected locally; if “local TTS on motion” is on, the phone **speaks** the announcement with no network |
| F3 | Disable airplane mode, reconnect Wi-Fi | `/status` answers again; `last_motion_at` advanced past F2; `queued_snapshots` drains toward 0 as webhook replays succeed (HA trace shows `snapshot_replay` events) |
| F4 | Leave HA itself stopped for a few minutes while motion fires, then start HA | Queue never exceeds 50; oldest dropped with a log line if it fills; nothing unbounded on disk |

## G. Soak, reboot, heat (optional but recommended)

| # | Action | Expected |
|---|---|---|
| G1 | Leave plugged in 30+ min, covered/warm | `/status` `thermal_status` rises (API 29+); `effective_fps` scales down (×0.75/×0.5…); motion keeps firing; nothing crashes |
| G2 | Reboot the phone (autostart toggle ON) | Service + notification return without opening the app — *where the OS/OEM allows* (README quirks; whitelist is essential) |
| G3 | Reboot with autostart OFF | Service stays off; no crash loop |

## Recording results

Reply/issue with: device model + Android version, the Features matrix rows,
`/status` JSON, and the script’s PASS/FAIL summary — **tokens redacted**.
That maps 1:1 onto acceptance (a) API 26 install/motion/HA/speak and
(c) airplane-mode local TTS + queued snapshots. Acceptance (b) is Phase 2.
