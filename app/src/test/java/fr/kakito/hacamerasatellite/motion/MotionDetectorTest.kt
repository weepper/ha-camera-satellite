package fr.kakito.hacamerasatellite.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionDetectorTest {

    private fun frame(w: Int = 10, h: Int = 10, fill: Int = 100, paint: ((Int, Int) -> Boolean)? = null,
                      paintedValue: Int = 200): GrayFrame {
        val px = ByteArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            px[y * w + x] = (if (paint != null && paint(x, y)) paintedValue else fill).toByte()
        }
        return GrayFrame(w, h, px)
    }

    private val config = MotionConfig(
        pixelDeltaThreshold = 25,
        minChangedFraction = 0.05f,
        cooldownMs = 10_000
    )

    @Test
    fun firstFrameNeverReportsMotion() {
        val d = MotionDetector(config)
        val r = d.process(frame(), 0)
        assertFalse(r.motion)
        assertFalse(r.rawMotion)
        assertEquals(0f, r.changedFraction, 0.001f)
    }

    @Test
    fun identicalFramesNoMotion() {
        val d = MotionDetector(config)
        d.process(frame(), 0)
        val r = d.process(frame(), 1_000)
        assertFalse(r.rawMotion)
        assertEquals(0f, r.changedFraction, 0.001f)
    }

    @Test
    fun bigChangeReportsMotion() {
        val d = MotionDetector(config)
        d.process(frame(), 0)
        // Half the frame changes by +100 luma.
        val r = d.process(frame(paint = { x, _ -> x < 5 }), 1_000)
        assertTrue(r.rawMotion)
        assertTrue(r.motion)
        assertEquals(0.5f, r.changedFraction, 0.01f)
    }

    @Test
    fun smallChangeBelowFractionThresholdNoMotion() {
        val d = MotionDetector(config)
        d.process(frame(), 0)
        // 2 of 100 pixels = 2% < 5% threshold.
        val r = d.process(frame(paint = { x, y -> x == 0 && y < 2 }), 1_000)
        assertFalse(r.rawMotion)
    }

    @Test
    fun subThresholdDeltaIgnored() {
        val d = MotionDetector(config)
        d.process(frame(fill = 100), 0)
        // +20 luma everywhere, threshold is 25.
        val r = d.process(frame(fill = 120), 1_000)
        assertFalse(r.rawMotion)
    }

    @Test
    fun cooldownSuppressesSecondEventThenExpires() {
        val d = MotionDetector(config)
        d.process(frame(), 0)
        val paintLeft = frame(paint = { x, _ -> x < 5 })
        val paintRight = frame(paint = { x, _ -> x >= 5 })
        assertTrue(d.process(paintLeft, 1_000).motion)
        // Within cooldown: raw change exists but event is suppressed.
        d.process(frame(), 2_000) // reset visual baseline region (still in cooldown)
        val second = d.process(paintRight, 3_000)
        assertTrue(second.rawMotion)
        assertFalse(second.motion)
        // After cooldown expires a fresh change fires again.
        d.process(frame(), 4_000)
        val third = d.process(paintRight, 12_000)
        assertTrue(third.motion)
    }

    @Test
    fun zoneRestrictsMonitoredArea() {
        val zone = NormalizedZone(0f, 0f, 0.5f, 1f) // left half only
        val d = MotionDetector(config.copy(zones = listOf(zone)))
        d.process(frame(), 0)
        // Change only in the right half: outside the zone -> no motion.
        val outside = d.process(frame(paint = { x, _ -> x >= 5 }), 100)
        assertFalse("outside-zone change must not fire: $outside", outside.rawMotion)
        assertEquals(0f, outside.zoneChangedFractions[0] ?: -1f, 0.001f)
        // Change inside the zone fires.
        val inside = d.process(frame(paint = { x, _ -> x < 5 }), 200)
        // Note: previous frame was right-half-painted, so left paint vs that
        // baseline also reverts right half; monitored area is left only.
        assertTrue(inside.rawMotion)
        assertTrue((inside.zoneChangedFractions[0] ?: 0f) > 0.9f)
    }

    @Test
    fun frameSizeChangeResetsBaseline() {
        val d = MotionDetector(config)
        d.process(frame(10, 10), 0)
        val r = d.process(frame(8, 8, fill = 200), 100)
        assertFalse(r.motion)
        assertFalse(r.rawMotion)
    }

    @Test
    fun zoneCodecRoundTrips() {
        val zones = listOf(
            NormalizedZone(0.1f, 0.2f, 0.5f, 0.6f),
            NormalizedZone(0.55f, 0.05f, 0.95f, 0.4f)
        )
        val decoded = ZoneCodec.decode(ZoneCodec.encode(zones))
        assertEquals(zones.size, decoded.size)
        for ((a, b) in zones.zip(decoded)) {
            assertEquals(a.left, b.left, 0.001f)
            assertEquals(a.top, b.top, 0.001f)
            assertEquals(a.right, b.right, 0.001f)
            assertEquals(a.bottom, b.bottom, 0.001f)
        }
        assertTrue(ZoneCodec.decode("").isEmpty())
        assertTrue(ZoneCodec.decode(null).isEmpty())
        assertTrue(ZoneCodec.decode("garbage;1,2").isEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidZoneRejected() {
        NormalizedZone(0.5f, 0f, 0.4f, 1f)
    }
}
