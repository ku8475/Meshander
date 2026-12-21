package com.meshand.app.domain.geofence

import com.meshand.app.domain.Geo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class FlightEnduranceTrackerTest {
    private val t0 = Instant.parse("2026-12-21T10:00:00Z")
    private val nodeId = 42L

    @Test
    fun `auto-triggers launch when GPS fixTime speed exceeds threshold`() {
        val tracker = FlightEnduranceTracker(defaultEnduranceSeconds = 600L, takeoffSpeedThresholdMps = 12.0)
        val p1 = Geo.destinationPoint(40.0, -105.0, 90.0, 0.0)
        val p2 = Geo.destinationPoint(40.0, -105.0, 90.0, 150.0) // 15 m/s over 10 s

        tracker.onFix(PositionFix(nodeId, p1.latitude, p1.longitude, null, t0, t0))
        assertNull(tracker.stateOf(nodeId, t0).launchTime)

        tracker.onFix(PositionFix(nodeId, p2.latitude, p2.longitude, null, t0.plusSeconds(10), t0.plusSeconds(10)))
        val state = tracker.stateOf(nodeId, t0.plusSeconds(10))
        assertEquals(t0.plusSeconds(10), state.launchTime)
        assertTrue(state.autoTriggered)
        assertEquals(600.0, state.remainingSeconds, 0.1)
    }

    @Test
    fun `ignores phone receivedAt when fixTime is missing`() {
        val tracker = FlightEnduranceTracker(defaultEnduranceSeconds = 600L, takeoffSpeedThresholdMps = 10.0)
        val p1 = Geo.destinationPoint(40.0, -105.0, 90.0, 0.0)
        val p2 = Geo.destinationPoint(40.0, -105.0, 90.0, 200.0)

        tracker.onFix(PositionFix(nodeId, p1.latitude, p1.longitude, null, null, t0))
        tracker.onFix(PositionFix(nodeId, p2.latitude, p2.longitude, null, null, t0.plusSeconds(10)))
        assertNull(tracker.stateOf(nodeId, t0.plusSeconds(10)).launchTime)
    }

    @Test
    fun `manual launch counts down and freezes at zero`() {
        val tracker = FlightEnduranceTracker(defaultEnduranceSeconds = 300L)
        tracker.manualLaunch(nodeId, t0)
        assertFalse(tracker.stateOf(nodeId, t0.plusSeconds(120)).isFrozen)
        assertEquals(180.0, tracker.remainingSeconds(nodeId, t0.plusSeconds(120)), 0.1)

        val frozenState = tracker.stateOf(nodeId, t0.plusSeconds(400))
        assertTrue(frozenState.isFrozen)
        assertEquals(0.0, frozenState.remainingSeconds, 1e-6)

        tracker.resetTimer(nodeId)
        val resetState = tracker.stateOf(nodeId, t0.plusSeconds(400))
        assertNull(resetState.launchTime)
        assertFalse(resetState.isFrozen)
        assertEquals(300.0, resetState.remainingSeconds, 1e-6)
    }

    @Test
    fun `auto-triggers launch from telemetry groundSpeedMps even without fixTime`() {
        val tracker = FlightEnduranceTracker(defaultEnduranceSeconds = 600L, takeoffSpeedThresholdMps = 12.0)
        tracker.onFix(
            PositionFix(
                nodeId = nodeId,
                latitude = 40.0,
                longitude = -105.0,
                altitude = 100,
                fixTime = null,
                receivedAt = t0,
                groundSpeedMps = 16.0,
            ),
        )
        val state = tracker.stateOf(nodeId, t0)
        assertEquals(t0, state.launchTime)
        assertTrue(state.autoTriggered)
    }
}
