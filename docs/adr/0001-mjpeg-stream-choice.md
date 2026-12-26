# ADR-0001: MJPEG-over-HTTP for Phase 1 streaming

- Status: Accepted (Phase 1)
- Date: 2026-12-26

## Context

The app targets old, low-spec phones repurposed as always-on cameras.
Frames must leave the phone over the LAN to Home Assistant (and browsers)
with minimal CPU, battery, and RAM cost, behind a `StreamProvider`
interface so the transport can change later. RTSP/H.264 encoding is an
explicit non-goal for now.

## Decision

Serve **MJPEG-over-HTTP** (`multipart/x-mixed-replace`, token-protected,
bound to the LAN interface) from frames the camera HAL already encodes as
JPEG for snapshots — the same JPEG byte stream feeds snapshots, the
stream, and the AI-evaluation attachment path.

## Alternatives considered

| Option | Why not now |
|---|---|
| RTSP / H.264 (`MediaCodec` AVC encoder) | Needs a real encoder pipeline + RTP packetisation; many target devices are Camera2 LEGACY with spotty encoder/HAL combinations; large battery/CPU cost at useful quality; probing shows AVC presence varies wildly. Kept possible behind `StreamProvider` + the AVC capability probe. |
| WebRTC | Heavy signalling/ICE/NAT machinery, large APK surface, no benefit on a trusted LAN. |
| HA `camera` entity push (upload each frame) | Couples availability to HA upload API and loses live view; LAN pull is simpler and HA's generic camera platform already understands MJPEG/still URLs. |

## Consequences

- (+) Near-zero encode cost: HAL JPEG frames are reused as-is.
- (+) Works in browsers, HA generic camera, `ffplay`, VLC with no client code.
- (+) One JPEG path for stream + snapshot + AI attachment keeps behaviour consistent.
- (−) Higher bandwidth than H.264 at the same quality (irrelevant on home LAN at 2–5 fps).
- (−) No audio in the stream (Phase 2 audio is Wyoming PCM, not part of the video stream).
- (−) Plain HTTP: the token authenticates but does not encrypt. LAN-only by design;
  the server binds to the LAN IPv4 interface, never a wildcard/public address.
  See README "Security notes".

## Revisit when

Phase 2/3 needs lower bandwidth, multi-viewer scaling, or HA RTSP camera
support — then implement RTSP/H.264 behind `StreamProvider` (AVC probe
already reports encoder presence per device).
