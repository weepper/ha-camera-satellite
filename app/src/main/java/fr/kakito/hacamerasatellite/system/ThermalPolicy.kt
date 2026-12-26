package fr.kakito.hacamerasatellite.system

/**
 * Maps Android thermal status (PowerManager.THERMAL_STATUS_*, API 29+ values
 * mirrored here so this stays pure/JVM-testable) to a capture-fps budget.
 *
 * The point on an old phone wedged in a corner charging 24/7: degrade fps /
 * resolution under heat instead of crashing, throttling into oblivion, or
 * cooking the battery. Local function (motion TTS, snapshot queue) keeps
 * working at every level except SHUTDOWN.
 */
object ThermalPolicy {

    const val STATUS_NONE = 0
    const val STATUS_LIGHT = 1
    const val STATUS_MODERATE = 2
    const val STATUS_SEVERE = 3
    const val STATUS_CRITICAL = 4
    const val STATUS_EMERGENCY = 5
    const val STATUS_SHUTDOWN = 6

    fun nameOf(status: Int): String = when (status) {
        STATUS_NONE -> "none"
        STATUS_LIGHT -> "light"
        STATUS_MODERATE -> "moderate"
        STATUS_SEVERE -> "severe"
        STATUS_CRITICAL -> "critical"
        STATUS_EMERGENCY -> "emergency"
        STATUS_SHUTDOWN -> "shutdown"
        else -> "unknown($status)"
    }

    /** Multiplier applied to the user-configured analysis fps. */
    fun fpsScale(status: Int): Double = when (status) {
        STATUS_NONE, STATUS_LIGHT -> 1.0
        STATUS_MODERATE -> 0.75
        STATUS_SEVERE -> 0.5
        STATUS_CRITICAL -> 0.34
        else -> 0.25 // EMERGENCY / SHUTDOWN / unknown: be gentle
    }

    fun degradedFps(baseFps: Int, status: Int): Int {
        val scaled = (baseFps * fpsScale(status)).toInt()
        return scaled.coerceIn(1, baseFps.coerceAtLeast(1))
    }

    /** At EMERGENCY+ we stop the MJPEG stream (encode load) but keep motion. */
    fun shouldPauseStreaming(status: Int): Boolean = status >= STATUS_EMERGENCY
}
