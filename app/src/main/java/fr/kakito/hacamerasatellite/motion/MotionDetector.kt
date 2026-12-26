package fr.kakito.hacamerasatellite.motion

/**
 * A motion-detection zone in normalized (0..1) frame coordinates.
 * Stored as "left,top,right,bottom" (see [ZoneCodec]).
 */
data class NormalizedZone(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    init {
        require(left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f) {
            "zone coordinates must be within 0..1: $this"
        }
        require(left < right && top < bottom) { "zone must have positive area: $this" }
    }

    fun contains(nx: Float, ny: Float): Boolean =
        nx >= left && nx < right && ny >= top && ny < bottom

    /** "0.100,0.200,0.500,0.600" */
    fun encode(): String = "%.3f,%.3f,%.3f,%.3f".format(left, top, right, bottom)

    companion object {
        fun parse(encoded: String): NormalizedZone? {
            val parts = encoded.trim().split(",").mapNotNull { it.trim().toFloatOrNull() }
            if (parts.size != 4) return null
            return try {
                NormalizedZone(parts[0], parts[1], parts[2], parts[3])
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

/** Persist zones as a single preference string: zones separated by ';'. */
object ZoneCodec {
    fun encode(zones: List<NormalizedZone>): String = zones.joinToString(";") { it.encode() }

    fun decode(encoded: String?): List<NormalizedZone> {
        if (encoded.isNullOrBlank()) return emptyList()
        return encoded.split(";").mapNotNull { NormalizedZone.parse(it) }
    }
}

/** One downscaled grayscale (luma-only) analysis frame, row-major. */
class GrayFrame(val width: Int, val height: Int, val pixels: ByteArray) {
    init {
        require(width > 0 && height > 0) { "invalid frame size ${width}x$height" }
        require(pixels.size == width * height) {
            "pixel buffer ${pixels.size} != ${width}x$height"
        }
    }

    /** Luma as an unsigned 0..255 value. */
    fun lumaAt(index: Int): Int = pixels[index].toInt() and 0xFF
}

data class MotionConfig(
    /** Per-pixel absolute luma delta above which a pixel counts as "changed". */
    val pixelDeltaThreshold: Int = 25,
    /** Fraction of monitored pixels that must change (0..1). */
    val minChangedFraction: Float = 0.02f,
    /** Minimum gap between two reported motion events. */
    val cooldownMs: Long = 10_000,
    /** Empty = monitor the whole frame. */
    val zones: List<NormalizedZone> = emptyList()
) {
    init {
        require(pixelDeltaThreshold in 1..255)
        require(minChangedFraction in 0.001f..1f)
        require(cooldownMs >= 0)
    }
}

data class MotionResult(
    /** True only when raw motion passes AND the cooldown has elapsed. */
    val motion: Boolean,
    /** True when the changed fraction passes, regardless of cooldown. */
    val rawMotion: Boolean,
    /** Changed fraction over the monitored area (zones union, or whole frame). */
    val changedFraction: Float,
    /** Changed fraction per zone index (empty when no zones configured). */
    val zoneChangedFractions: Map<Int, Float>,
    val atMs: Long
)

/**
 * Frame-diff motion detector. Pure Kotlin (no Android types) so it is unit
 * testable on the JVM and cheap enough to run on old phones: one previous
 * frame buffer, one pass over the pixels, no allocation per frame beyond
 * the result.
 *
 * Deliberately simple (previous-frame diff, no background model, no ML):
 * it is sensitive to lighting changes, which the cooldown and the
 * changed-fraction threshold absorb. Camera auto-exposure hunting on very
 * old devices can cause false positives — raise the threshold / sensitivity
 * setting if so (documented in the README quirks section).
 */
class MotionDetector(@Volatile var config: MotionConfig) {

    private var previous: ByteArray? = null
    private var previousWidth = 0
    private var previousHeight = 0
    private var lastEventMs: Long = Long.MIN_VALUE / 2

    @Synchronized
    fun process(frame: GrayFrame, nowMs: Long): MotionResult {
        val cfg = config
        val prev = previous
        if (prev == null || previousWidth != frame.width || previousHeight != frame.height) {
            previous = frame.pixels.copyOf()
            previousWidth = frame.width
            previousHeight = frame.height
            return MotionResult(false, false, 0f, emptyMap(), nowMs)
        }

        val zones = cfg.zones
        var monitored = 0L
        var changed = 0L
        val zoneMonitored = LongArray(zones.size)
        val zoneChanged = LongArray(zones.size)

        val w = frame.width
        val h = frame.height
        val threshold = cfg.pixelDeltaThreshold
        val cur = frame.pixels

        for (y in 0 until h) {
            val ny = (y + 0.5f) / h
            val rowOffset = y * w
            for (x in 0 until w) {
                val idx = rowOffset + x
                val delta = kotlin.math.abs(
                    (cur[idx].toInt() and 0xFF) - (prev[idx].toInt() and 0xFF)
                )
                val isChanged = delta > threshold
                if (zones.isEmpty()) {
                    monitored++
                    if (isChanged) changed++
                } else {
                    val nx = (x + 0.5f) / w
                    var inAnyZone = false
                    for (zi in zones.indices) {
                        if (zones[zi].contains(nx, ny)) {
                            inAnyZone = true
                            zoneMonitored[zi]++
                            if (isChanged) zoneChanged[zi]++
                        }
                    }
                    if (inAnyZone) {
                        monitored++
                        if (isChanged) changed++
                    }
                }
            }
        }

        // Keep the current frame as the next reference (plain frame-diff).
        System.arraycopy(cur, 0, prev, 0, cur.size)

        val fraction = if (monitored == 0L) 0f else changed.toFloat() / monitored.toFloat()
        val rawMotion = monitored > 0L && fraction >= cfg.minChangedFraction
        val motion = rawMotion && (nowMs - lastEventMs >= cfg.cooldownMs)
        if (motion) lastEventMs = nowMs

        val zoneFractions = HashMap<Int, Float>()
        for (zi in zones.indices) {
            if (zoneMonitored[zi] > 0L) {
                zoneFractions[zi] = zoneChanged[zi].toFloat() / zoneMonitored[zi].toFloat()
            }
        }
        return MotionResult(motion, rawMotion, fraction, zoneFractions, nowMs)
    }

    @Synchronized
    fun reset() {
        previous = null
        previousWidth = 0
        previousHeight = 0
        lastEventMs = Long.MIN_VALUE / 2
    }
}
