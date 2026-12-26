#!/usr/bin/env bash
# Guided on-device test for HA Camera Satellite (Phase 1 acceptance).
#
# Run this from a workstation/NAS shell on the same LAN as the phone:
#
#   scripts/device-test.sh --phone-url http://<PHONE_IP>:8080 --token <LAN_TOKEN>
#   scripts/device-test.sh --install app/build/outputs/apk/debug/app-debug.apk \
#       --phone-url http://<PHONE_IP>:8080 --token <LAN_TOKEN>
#
# The script automates everything checkable over adb/HTTP and pauses for the
# manual actions only you can do on the phone/HA (grant permissions, draw a
# zone, wave your hand, check an HA automation trace, toggle airplane mode).
# Every step records PASS / FAIL / SKIP and a summary is printed at the end.
#
# Flags:
#   --phone-url URL     e.g. http://192.168.1.55:8080
#   --token TOKEN       LAN token shown in the app Settings
#   --apk PATH          also `adb install -r` this APK first
#   --skip-adb          for endpoint-only runs without adb/a device attached
#   --only-endpoints    skip HA/manual phone steps, check HTTP endpoints only
#   --non-interactive   never wait for Enter (manual steps become SKIP)
#
# Exit code: 0 = no FAILs, 1 = at least one FAIL, 2 = bad usage/missing deps.
set -u

PHONE_URL=""
LAN_TOKEN=""
APK=""
SKIP_ADB=0
ONLY_ENDPOINTS=0
NONINTERACTIVE=0

while [ $# -gt 0 ]; do
  case "$1" in
    --phone-url) PHONE_URL="${2:?missing value for --phone-url}"; shift 2 ;;
    --token) LAN_TOKEN="${2:?missing value for --token}"; shift 2 ;;
    --apk) APK="${2:?missing value for --apk}"; shift 2 ;;
    --skip-adb) SKIP_ADB=1; shift ;;
    --only-endpoints) ONLY_ENDPOINTS=1; shift ;;
    --non-interactive) NONINTERACTIVE=1; shift ;;
    -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1 (try --help)" >&2; exit 2 ;;
  esac
done

PASS_N=0; FAIL_N=0; SKIP_N=0
FAILED_STEPS=""

pass() { PASS_N=$((PASS_N+1)); printf '  [PASS] %s\n' "$1"; }
fail() { FAIL_N=$((FAIL_N+1)); FAILED_STEPS="$FAILED_STEPS\n  - $1"; printf '  [FAIL] %s\n' "$1"; }
skip() { SKIP_N=$((SKIP_N+1)); printf '  [SKIP] %s\n' "$1"; }
info() { printf '  %s\n' "$1"; }
step() { printf '\n=== %s ===\n' "$1"; }

# Pause for a manual action. In non-interactive mode (or on EOF) just returns.
pause_for() {
  if [ "$NONINTERACTIVE" = "1" ]; then return 0; fi
  printf '\n>>> ACTION REQUIRED: %s\n' "$1"
  printf '    Do it now, then press Enter to continue (Ctrl-C to abort)... '
  read -r _ || true
  printf '\n'
}

# Ask a yes/no manual-verification question. Echoes "yes"/"no"/"skip".
ask_yes_no() {
  if [ "$NONINTERACTIVE" = "1" ]; then echo "skip"; return 0; fi
  printf '>>> %s [y/n/Enter=skip] ' "$1"
  read -r ans || ans=""
  case "$ans" in y|Y|yes|YES) echo "yes" ;; n|N|no|NO) echo "no" ;; *) echo "skip" ;; esac
}

manual_check() { # manual_check "<what to verify>" "<step label>"
  case "$(ask_yes_no "$1")" in
    yes) pass "$2" ;;
    no) fail "$2 (you reported it did NOT happen)" ;;
    *) skip "$2" ;;
  esac
}

need_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "missing dependency: $1" >&2; exit 2; }
}
need_cmd curl
need_cmd python3

if [ -z "$PHONE_URL" ]; then
  echo "error: --phone-url is required (see --help)" >&2; exit 2
fi
PHONE_URL="${PHONE_URL%/}"

# --- helpers ---------------------------------------------------------------

http_code() { # http_code <method> <path> [extra curl args...] ; body to $TMP_BODY
  local method="$1" path="$2"; shift 2
  curl -sS -m "${HTTP_TIMEOUT:-10}" -o "$TMP_BODY" -w '%{http_code}' \
    -X "$method" ${LAN_TOKEN:+-H "X-Satellite-Token: $LAN_TOKEN"} "$@" \
    "$PHONE_URL$path" 2>/dev/null || echo "000"
}

json_has() { # json_has <file> <key> -> 0 if key present (even if null)
  python3 - "$1" "$2" <<'PY'
import json,sys
try:
    sys.exit(0 if sys.argv[2] in json.load(open(sys.argv[1])) else 1)
except Exception:
    sys.exit(1)
PY
}

json_field() { # json_field <file> <key> -> value or empty
  python3 - "$1" "$2" <<'PY'
import json,sys
try:
    d=json.load(open(sys.argv[1]))
    v=d.get(sys.argv[2],"")
    print("" if v is None else v)
except Exception:
    print("")
PY
}

TMP_BODY="$(mktemp)"
TMP_SNAP="$(mktemp)".jpg
TMP_STREAM="$(mktemp)"
trap 'rm -f "$TMP_BODY" "$TMP_SNAP" "$TMP_STREAM"' EXIT

printf 'HA Camera Satellite — guided device test\nPhone: %s\n' "$PHONE_URL"

# --- 1. adb / install / launch --------------------------------------------
step "1. Device connection (adb)"
if [ "$SKIP_ADB" = "1" ]; then
  skip "adb checks (--skip-adb)"
else
  need_cmd adb
  DEVICES="$(adb devices 2>/dev/null | tail -n +2 | grep -w device | head -1 || true)"
  if [ -n "$DEVICES" ]; then
    pass "phone visible to adb: $(printf '%s' "$DEVICES" | awk '{print $1}')"
  else
    fail "no phone in 'adb devices' — connect USB/Wi-Fi debugging and re-run"
  fi

  if [ -n "$APK" ]; then
    if adb install -r "$APK" >/dev/null 2>&1; then
      pass "APK installed: $APK"
    else
      fail "adb install failed for $APK"
    fi
  fi

  if adb shell am start -n fr.kakito.hacamerasatellite/fr.kakito.hacamerasatellite.ui.MainActivity >/dev/null 2>&1; then
    pass "app launched on phone"
  else
    skip "app launch via adb (may need unlocked phone)"
  fi

  pause_for "ON THE PHONE: grant Camera (+ Microphone) and Notifications; open Settings and confirm the feature matrix shows; whitelist the app in Battery = Unrestricted; fill HA URL/token if testing HA steps; tap Save settings, then Start service. Confirm the persistent 'HA Camera Satellite' notification is showing."
fi

# --- 2. health + auth ------------------------------------------------------
step "2. HTTP server up + authentication"
CODE="$(http_code GET /healthz)"
if [ "$CODE" = "200" ]; then pass "GET /healthz -> 200"; else fail "GET /healthz -> $CODE (is the service started and the phone on this LAN?)"; fi

if [ -n "$LAN_TOKEN" ]; then
  CODE="$(curl -sS -m 10 -o /dev/null -w '%{http_code}' "$PHONE_URL/status" 2>/dev/null || echo 000)"
  if [ "$CODE" = "401" ]; then pass "GET /status without token -> 401 (auth enforced)"; else fail "GET /status without token -> $CODE (expected 401)"; fi
else
  skip "no-token 401 check (no --token given; authenticated checks below will use no header too)"
fi

# --- 3. status -------------------------------------------------------------
step "3. GET /status"
CODE="$(http_code GET /status)"
if [ "$CODE" != "200" ]; then
  fail "GET /status -> $CODE"
else
  pass "GET /status -> 200"
  info "camera_running=$(json_field "$TMP_BODY" camera_running) fps=$(json_field "$TMP_BODY" effective_fps)/$(json_field "$TMP_BODY" configured_fps) thermal=$(json_field "$TMP_BODY" thermal_status) battery=$(json_field "$TMP_BODY" battery_percent)% queued=$(json_field "$TMP_BODY" queued_snapshots)"
  MISSING=""
  for k in service camera_running effective_fps motion last_motion_at last_snapshot_at battery_percent thermal_status queued_snapshots lan_endpoint; do
    json_has "$TMP_BODY" "$k" || MISSING="$MISSING $k"
  done
  if [ -z "$MISSING" ]; then pass "status JSON contains all expected fields"; else fail "status JSON missing fields:$MISSING"; fi
  if [ "$(json_field "$TMP_BODY" camera_running)" = "True" ]; then
    pass "camera pipeline running"
  else
    fail "camera_running is not true (permission? HAL? see app Last error in /status)"
  fi
fi

# --- 4. snapshot -----------------------------------------------------------
step "4. Snapshot endpoints"
CODE="$(http_code POST /snapshot)"
if [ "$CODE" = "202" ] || [ "$CODE" = "200" ]; then pass "POST /snapshot -> $CODE"; else fail "POST /snapshot -> $CODE (expected 202)"; fi

CODE="$(curl -sS -m 15 -o "$TMP_SNAP" -w '%{http_code}' ${LAN_TOKEN:+-H "X-Satellite-Token: $LAN_TOKEN"} "$PHONE_URL/snapshot.jpg" 2>/dev/null || echo 000)"
IS_JPEG="$(python3 -c 'import sys;d=open(sys.argv[1],"rb").read(2);print("yes" if d==b"\xff\xd8" else "no")' "$TMP_SNAP" 2>/dev/null || echo no)"
SIZE="$(wc -c < "$TMP_SNAP" 2>/dev/null || echo 0)"
if [ "$CODE" = "200" ] && [ "$IS_JPEG" = "yes" ] && [ "$SIZE" -gt 5000 ]; then
  pass "GET /snapshot.jpg -> 200, valid JPEG, $SIZE bytes (saved $TMP_SNAP)"
else
  fail "GET /snapshot.jpg -> $CODE jpeg=$IS_JPEG size=$SIZE"
fi

# --- 5. MJPEG stream -------------------------------------------------------
step "5. MJPEG stream"
curl -sS -m 6 ${LAN_TOKEN:+-H "X-Satellite-Token: $LAN_TOKEN"} "$PHONE_URL/stream.mjpeg" -o "$TMP_STREAM" 2>/dev/null || true
FRAMES="$(python3 -c 'import sys;d=open(sys.argv[1],"rb").read();print(d.count(b"Content-Type: image/jpeg"))' "$TMP_STREAM" 2>/dev/null || echo 0)"
if [ "${FRAMES:-0}" -ge 2 ] 2>/dev/null; then
  pass "GET /stream.mjpeg delivered >=2 multipart JPEG frames in ~6s (saw $FRAMES)"
else
  fail "GET /stream.mjpeg saw $FRAMES frames (streaming disabled? camera fps? endpoint path?)"
fi

# --- 6. speak --------------------------------------------------------------
step "6. POST /speak (local TTS)"
CODE="$(http_code POST /speak -H 'Content-Type: application/json' -d '{"text":"Camera satellite test. Motion detection is working."}')"
if [ "$CODE" = "200" ]; then pass "POST /speak -> 200"; else fail "POST /speak -> $CODE"; fi
manual_check "Did the phone SPEAK the test sentence out loud?" "phone spoke the /speak test text"

if [ "$ONLY_ENDPOINTS" = "1" ]; then
  printf '\n--- endpoint-only summary ---\n'
  printf 'PASS=%s FAIL=%s SKIP=%s\n' "$PASS_N" "$FAIL_N" "$SKIP_N"
  [ "$FAIL_N" -gt 0 ] && printf 'Failed:%b\n' "$FAILED_STEPS"
  [ "$FAIL_N" = "0" ] && exit 0 || exit 1
fi

# --- 7. motion -------------------------------------------------------------
step "7. Motion detection"
http_code GET /status >/dev/null || true
BEFORE_MOTION="$(json_field "$TMP_BODY" last_motion_at)"
pause_for "ON THE PHONE'S CAMERA VIEW: wave a hand/object in front of the lens (inside a drawn zone if you set one; clear zones to test whole-frame). Wait ~5s, watching the app notification/status if visible."
MOTION_OK=0
for _ in 1 2 3 4 5 6 7 8 9 10; do
  sleep 2
  http_code GET /status >/dev/null || true
  NOW_MOTION="$(json_field "$TMP_BODY" last_motion_at)"
  CURR_MS="$(python3 -c 'import time;print(int(time.time()*1000))')"
  if [ -n "$NOW_MOTION" ] && [ "$NOW_MOTION" != "None" ] && [ "$NOW_MOTION" != "$BEFORE_MOTION" ]; then MOTION_OK=1; break; fi
  # last_motion_at is epoch ms on the phone; tolerate clock skew by also
  # accepting any non-empty change.
  if [ -n "$NOW_MOTION" ] && [ "$BEFORE_MOTION" = "None" ] && [ "$NOW_MOTION" != "None" ]; then MOTION_OK=1; break; fi
  [ -n "$CURR_MS" ] || true
done
if [ "$MOTION_OK" = "1" ]; then
  pass "motion event recorded (last_motion_at changed to $(json_field "$TMP_BODY" last_motion_at))"
else
  fail "no motion recorded within ~20s (check zones cover where you waved, sensitivity, camera view blocked?)"
fi
manual_check "On the phone app, does the status show the motion time updated?" "app dashboard shows updated last-motion time"

# --- 8. HA-side checks (manual, in HA UI) ----------------------------------
step "8. Home Assistant side (check in the HA UI)"
pause_for "IN HOME ASSISTANT: open the webhook automation from the README example and check its trace for the motion event just triggered; confirm any template sensor/helper mirroring flipped; confirm a status event arrives (battery_percent/thermal_status/fps fields)."
manual_check "Did HA receive the motion webhook event (automation trace / sensor flip)?" "HA received motion webhook event"
manual_check "In the app, tap 'Test snapshot -> HA AI task' (with your media-source attachment id set): did it log an HTTP 200 evaluation response?" "in-app snapshot->HA AI test returned an evaluation"

# --- 9. LAN-down behaviour -------------------------------------------------
step "9. LAN-down behaviour (acceptance c)"
http_code GET /status >/dev/null || true
PRE_OFFLINE_MOTION="$(json_field "$TMP_BODY" last_motion_at)"
pause_for "Turn ON AIRPLANE MODE on the phone (Wi-Fi off). Press Enter once it is on."
CODE="$(curl -sS -m 5 -o /dev/null -w '%{http_code}' ${LAN_TOKEN:+-H "X-Satellite-Token: $LAN_TOKEN"} "$PHONE_URL/status" 2>/dev/null || echo 000)"
if [ "$CODE" = "000" ]; then pass "phone unreachable in airplane mode (expected)"; else info "note: /status still answered ($CODE) — airplane mode may have left Wi-Fi on; continuing."; fi
pause_for "With airplane mode still ON: wave in front of the camera for ~10s. If local TTS-on-motion is enabled you should HEAR the announcement. Then turn airplane mode OFF and reconnect Wi-Fi. Press Enter when /status would be reachable again."
LAN_BACK=0
for _ in $(seq 1 15); do
  sleep 2
  if http_code GET /status >/dev/null && [ -s "$TMP_BODY" ]; then LAN_BACK=1; break; fi
done
if [ "$LAN_BACK" = "1" ]; then
  pass "phone reachable again after LAN restored"
  AFTER_MOTION="$(json_field "$TMP_BODY" last_motion_at)"
  if [ -n "$AFTER_MOTION" ] && [ "$AFTER_MOTION" != "None" ] && [ "$AFTER_MOTION" != "$PRE_OFFLINE_MOTION" ]; then
    pass "motion during LAN-down was recorded (last_motion_at advanced)"
  else
    info "last_motion_at unchanged — if you waved during airplane mode, check zones/sensitivity (queue depth now: $(json_field "$TMP_BODY" queued_snapshots))"
    skip "offline-motion recording (no clear last_motion_at change)"
  fi
  info "queued_snapshots now: $(json_field "$TMP_BODY" queued_snapshots) (drains to 0 as webhook replays succeed)"
else
  fail "phone did not come back on LAN within ~30s of Wi-Fi restore"
fi

# --- 10. optional reboot ----------------------------------------------------
step "10. Boot autostart (optional, manual)"
pause_for "OPTIONAL: reboot the phone. If autostart-on-boot is enabled in the app, the service + notification should return without opening the app (OEM battery savers may block this — see README quirks). Press Enter when the phone is back (or Ctrl-C to skip the rest)."
manual_check "After reboot, is the service running again without opening the app?" "boot autostart restored the service"

# --- summary ----------------------------------------------------------------
step "Summary"
printf 'PASS=%s FAIL=%s SKIP=%s\n' "$PASS_N" "$FAIL_N" "$SKIP_N"
if [ "$FAIL_N" -gt 0 ]; then
  printf 'Failed steps:%b\n' "$FAILED_STEPS"
  exit 1
fi
echo "All automated + confirmed manual checks passed. Bring any FAIL output to the issue tracker with /status JSON attached (tokens redacted)."
exit 0
