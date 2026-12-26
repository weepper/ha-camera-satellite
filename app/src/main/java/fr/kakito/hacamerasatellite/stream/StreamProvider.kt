package fr.kakito.hacamerasatellite.stream

/**
 * A way to get frames off the phone. Phase 1 ships exactly one
 * implementation (MJPEG-over-HTTP, see ADR-0001 in docs/adr). RTSP/H.264
 * can be added behind this same interface later without touching the
 * camera pipeline or the motion detector — it is explicitly not built now
 * (see README "Non-goals").
 */
interface StreamProvider {
    val name: String
    fun start()
    fun stop()
}
