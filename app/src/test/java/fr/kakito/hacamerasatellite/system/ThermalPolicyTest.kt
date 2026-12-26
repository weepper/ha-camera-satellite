package fr.kakito.hacamerasatellite.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalPolicyTest {

    @Test
    fun coolDeviceKeepsFullFps() {
        assertEquals(5, ThermalPolicy.degradedFps(5, ThermalPolicy.STATUS_NONE))
        assertEquals(5, ThermalPolicy.degradedFps(5, ThermalPolicy.STATUS_LIGHT))
    }

    @Test
    fun hotDeviceDegradesFpsButNeverToZero() {
        assertEquals(3, ThermalPolicy.degradedFps(5, ThermalPolicy.STATUS_MODERATE))
        assertEquals(2, ThermalPolicy.degradedFps(5, ThermalPolicy.STATUS_SEVERE))
        assertEquals(1, ThermalPolicy.degradedFps(5, ThermalPolicy.STATUS_CRITICAL))
        assertEquals(1, ThermalPolicy.degradedFps(3, ThermalPolicy.STATUS_SHUTDOWN))
        assertEquals(1, ThermalPolicy.degradedFps(1, ThermalPolicy.STATUS_EMERGENCY))
    }

    @Test
    fun streamingPausesOnlyAtEmergencyAndAbove() {
        assertFalse(ThermalPolicy.shouldPauseStreaming(ThermalPolicy.STATUS_CRITICAL))
        assertTrue(ThermalPolicy.shouldPauseStreaming(ThermalPolicy.STATUS_EMERGENCY))
        assertTrue(ThermalPolicy.shouldPauseStreaming(ThermalPolicy.STATUS_SHUTDOWN))
    }

    @Test
    fun namesAreStableForStatusPublishing() {
        assertEquals("moderate", ThermalPolicy.nameOf(2))
        assertEquals("unknown(99)", ThermalPolicy.nameOf(99))
    }
}
