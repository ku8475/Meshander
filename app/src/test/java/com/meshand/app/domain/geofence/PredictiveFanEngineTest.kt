package com.meshand.app.domain.geofence

import com.meshand.app.domain.Geo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class PredictiveFanEngineTest {
    private val t0 = Instant.parse("2026-12-21T10:00:00Z")
    private val nodeId = 7L

    @Test
    fun `returns null with fewer than two timed outside fixes`() {
        val endurance = FlightEnduranceTracker()
        val p1 = PositionFix(nodeId, 40.0, -105.0, null, t0, t0)
        assertNull(PredictiveFanEngine.compute(nodeId, emptyList(), endurance, t0))
        assertNull(PredictiveFanEngine.compute(nodeId, listOf(p1), endurance, t0))
    }

    @Test
    fun `2-point direct vector ignores delayed receivedAt`() {
        val endurance = FlightEnduranceTracker(defaultEnduranceSeconds = 600L)
        endurance.manualLaunch(nodeId, t0)
        val p1 = Geo.destinationPoint(40.0, -105.0, 90.0, 0.0)
        val p2 = Geo.destinationPoint(40.0, -105.0, 90.0, 200.0) // 20 m/s over 10s GPS time
        val fixes = listOf(
            PositionFix(nodeId, p1.latitude, p1.longitude, null, t0, t0),
            // Multi-hop relay delayed receive by 120 seconds!
            PositionFix(nodeId, p2.latitude, p2.longitude, null, t0.plusSeconds(10), t0.plusSeconds(130)),
        )
        val fan = PredictiveFanEngine.compute(nodeId, fixes, endurance, t0.plusSeconds(10))!!
        assertEquals(20.0, fan.groundSpeedMps, 0.2)
        val cone = fan.shape as FanShape.Cone
        assertEquals(90.0, cone.bearingDegrees, 0.5)
        assertTrue("Expected 2-fix cone ~25°, got ${cone.halfAngleDegrees}", cone.halfAngleDegrees in 24.0..26.0)
        assertEquals(20.0 * 590.0 + 250.0, fan.maxRadiusMeters, 150.0)
    }

    @Test
    fun `3-point steady track keeps tight cone and 70-30 weighted bearing`() {
        val endurance = FlightEnduranceTracker(defaultEnduranceSeconds = 600L)
        endurance.manualLaunch(nodeId, t0)
        val p1 = Geo.destinationPoint(40.0, -105.0, 0.0, 0.0)
        val p2 = Geo.destinationPoint(p1.latitude, p1.longitude, 0.0, 200.0) // 20 m/s @ 0°
        val p3 = Geo.destinationPoint(p2.latitude, p2.longitude, 10.0, 200.0) // 20 m/s @ 10°
        val fixes = listOf(
            PositionFix(nodeId, p1.latitude, p1.longitude, null, t0, t0),
            PositionFix(nodeId, p2.latitude, p2.longitude, null, t0.plusSeconds(10), t0.plusSeconds(10)),
            PositionFix(nodeId, p3.latitude, p3.longitude, null, t0.plusSeconds(20), t0.plusSeconds(20)),
        )
        val fan = PredictiveFanEngine.compute(nodeId, fixes, endurance, t0.plusSeconds(20))!!
        val cone = fan.shape as FanShape.Cone
        assertEquals(7.0, cone.bearingDegrees, 1.0)
        assertTrue("Expected tight cone, got ${cone.halfAngleDegrees}", cone.halfAngleDegrees in 15.0..20.0)
    }

    @Test
    fun `3-point sharp turn widens cone half-angle`() {
        val endurance = FlightEnduranceTracker(defaultEnduranceSeconds = 600L)
        endurance.manualLaunch(nodeId, t0)
        val p1 = Geo.destinationPoint(40.0, -105.0, 0.0, 0.0)
        val p2 = Geo.destinationPoint(p1.latitude, p1.longitude, 0.0, 200.0)
        val p3 = Geo.destinationPoint(p2.latitude, p2.longitude, 65.0, 200.0)
        val fixes = listOf(
            PositionFix(nodeId, p1.latitude, p1.longitude, null, t0, t0),
            PositionFix(nodeId, p2.latitude, p2.longitude, null, t0.plusSeconds(10), t0.plusSeconds(10)),
            PositionFix(nodeId, p3.latitude, p3.longitude, null, t0.plusSeconds(20), t0.plusSeconds(20)),
        )
        val fan = PredictiveFanEngine.compute(nodeId, fixes, endurance, t0.plusSeconds(20))!!
        val cone = fan.shape as FanShape.Cone
        assertTrue("Expected widened cone >= 45°, got ${cone.halfAngleDegrees}", cone.halfAngleDegrees >= 45.0)
        assertTrue(cone.halfAngleDegrees <= 60.0)
    }

    @Test
    fun `jitter below 20m falls back to circle`() {
        val endurance = FlightEnduranceTracker(defaultEnduranceSeconds = 600L)
        val p1 = Geo.destinationPoint(40.0, -105.0, 90.0, 0.0)
        val p2 = Geo.destinationPoint(40.0, -105.0, 90.0, 12.0)
        val fixes = listOf(
            PositionFix(nodeId, p1.latitude, p1.longitude, null, t0, t0),
            PositionFix(nodeId, p2.latitude, p2.longitude, null, t0.plusSeconds(10), t0.plusSeconds(10)),
        )
        val fan = PredictiveFanEngine.compute(nodeId, fixes, endurance, t0.plusSeconds(10))!!
        assertEquals(FanShape.Circle, fan.shape)
    }

    @Test
    fun `NOW advances on 30s ticks while MAX stays capped and freezes at zero`() {
        val endurance = FlightEnduranceTracker(defaultEnduranceSeconds = 300L)
        endurance.manualLaunch(nodeId, t0)
        val p1 = Geo.destinationPoint(40.0, -105.0, 90.0, 0.0)
        val p2 = Geo.destinationPoint(40.0, -105.0, 90.0, 150.0) // 15 m/s over 10s
        val fixes = listOf(
            PositionFix(nodeId, p1.latitude, p1.longitude, null, t0, t0),
            PositionFix(nodeId, p2.latitude, p2.longitude, null, t0.plusSeconds(10), t0.plusSeconds(10)),
        )
        val fanAt10 = PredictiveFanEngine.compute(nodeId, fixes, endurance, t0.plusSeconds(10))!!
        val fanAt40 = PredictiveFanEngine.compute(nodeId, fixes, endurance, t0.plusSeconds(40))!!
        val fanFrozen = PredictiveFanEngine.compute(nodeId, fixes, endurance, t0.plusSeconds(400))!!

        assertEquals(fanAt10.maxRadiusMeters, fanAt40.maxRadiusMeters, 1e-6)
        assertEquals(fanAt10.maxRadiusMeters, fanFrozen.maxRadiusMeters, 1e-6)
        assertTrue(fanAt40.nowRadiusMeters > fanAt10.nowRadiusMeters)
        assertFalse(fanAt40.isFrozen)
        assertTrue(fanFrozen.isFrozen)
        assertTrue(fanFrozen.nowRadiusMeters <= fanFrozen.maxRadiusMeters)
        assertNotNull(fanAt10.tofBands.firstOrNull { it.label == "+2m" })
        assertNotNull(fanAt10.tofBands.firstOrNull { it.label == "+4m" })
    }

    @Test
    fun `blends timed position speed with telemetry ground speed`() {
        val endurance = FlightEnduranceTracker(defaultEnduranceSeconds = 600L)
        endurance.manualLaunch(nodeId, t0)
        val p1 = Geo.destinationPoint(40.0, -105.0, 90.0, 0.0)
        val p2 = Geo.destinationPoint(40.0, -105.0, 90.0, 200.0) // 20 m/s over 10s
        val fixes = listOf(
            PositionFix(nodeId, p1.latitude, p1.longitude, null, t0, t0, groundSpeedMps = 10.0),
            PositionFix(nodeId, p2.latitude, p2.longitude, null, t0.plusSeconds(10), t0.plusSeconds(10), groundSpeedMps = 10.0),
        )
        val fan = PredictiveFanEngine.compute(nodeId, fixes, endurance, t0.plusSeconds(10))!!
        // 0.65 * 20 + 0.35 * 10 = 16.5 m/s
        assertEquals(16.5, fan.groundSpeedMps, 0.3)
    }

    @Test
    fun `untimed fixes with telemetry speed use coordinate bearing and ignore receivedAt`() {
        val endurance = FlightEnduranceTracker(defaultEnduranceSeconds = 600L)
        endurance.manualLaunch(nodeId, t0)
        val p1 = Geo.destinationPoint(40.0, -105.0, 90.0, 0.0)
        val p2 = Geo.destinationPoint(p1.latitude, p1.longitude, 90.0, 200.0)
        val fixes = listOf(
            PositionFix(nodeId, p1.latitude, p1.longitude, null, null, t0, groundSpeedMps = 18.0),
            // Huge receive delay must NOT skew speed.
            PositionFix(nodeId, p2.latitude, p2.longitude, null, null, t0.plusSeconds(300), groundSpeedMps = 18.0),
        )
        val fan = PredictiveFanEngine.compute(nodeId, fixes, endurance, t0.plusSeconds(300))!!
        assertEquals(18.0, fan.groundSpeedMps, 0.1)
        val cone = fan.shape as FanShape.Cone
        assertEquals(90.0, cone.bearingDegrees, 0.5)
    }

    @Test
    fun `single outside fix with telemetry speed and track creates immediate wider cone`() {
        val endurance = FlightEnduranceTracker(defaultEnduranceSeconds = 600L)
        endurance.manualLaunch(nodeId, t0)
        val p1 = PositionFix(
            nodeId = nodeId,
            latitude = 40.0,
            longitude = -105.0,
            altitude = 120,
            fixTime = t0,
            receivedAt = t0,
            groundSpeedMps = 15.0,
            groundTrackDeg = 270.0,
        )
        val fan = PredictiveFanEngine.compute(nodeId, listOf(p1), endurance, t0)!!
        assertEquals(15.0, fan.groundSpeedMps, 1e-6)
        val cone = fan.shape as FanShape.Cone
        assertEquals(270.0, cone.bearingDegrees, 0.1)
        assertTrue("Expected wider single-fix cone >= 35°, got ${cone.halfAngleDegrees}", cone.halfAngleDegrees >= 35.0)
    }

    @Test
    fun `cone narrows progressively from 1 fix to 2 fixes to 3 steady fixes`() {
        val endurance = FlightEnduranceTracker(defaultEnduranceSeconds = 600L)
        endurance.manualLaunch(nodeId, t0)
        val p1 = Geo.destinationPoint(40.0, -105.0, 90.0, 0.0)
        val p2 = Geo.destinationPoint(p1.latitude, p1.longitude, 90.0, 200.0)
        val p3 = Geo.destinationPoint(p2.latitude, p2.longitude, 90.0, 200.0)
        val f1 = PositionFix(nodeId, p1.latitude, p1.longitude, null, t0, t0, groundSpeedMps = 20.0, groundTrackDeg = 90.0)
        val f2 = PositionFix(nodeId, p2.latitude, p2.longitude, null, t0.plusSeconds(10), t0.plusSeconds(10), groundSpeedMps = 20.0, groundTrackDeg = 90.0)
        val f3 = PositionFix(nodeId, p3.latitude, p3.longitude, null, t0.plusSeconds(20), t0.plusSeconds(20), groundSpeedMps = 20.0, groundTrackDeg = 90.0)

        val cone1 = PredictiveFanEngine.compute(nodeId, listOf(f1), endurance, t0)!!.shape as FanShape.Cone
        val cone2 = PredictiveFanEngine.compute(nodeId, listOf(f1, f2), endurance, t0.plusSeconds(10))!!.shape as FanShape.Cone
        val cone3 = PredictiveFanEngine.compute(nodeId, listOf(f1, f2, f3), endurance, t0.plusSeconds(20))!!.shape as FanShape.Cone

        assertEquals(35.0, cone1.halfAngleDegrees, 0.1)
        assertEquals(25.0, cone2.halfAngleDegrees, 0.1)
        assertEquals(15.0, cone3.halfAngleDegrees, 0.1)
        assertTrue(cone1.halfAngleDegrees > cone2.halfAngleDegrees && cone2.halfAngleDegrees > cone3.halfAngleDegrees)
    }
}
