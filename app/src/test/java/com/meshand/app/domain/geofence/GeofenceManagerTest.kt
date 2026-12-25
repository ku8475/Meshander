package com.meshand.app.domain.geofence

import com.meshand.app.domain.Geo
import com.meshand.app.domain.model.LatLon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class GeofenceManagerTest {
    private val t0 = Instant.parse("2026-12-21T10:00:00Z")
    private val nodeId = 101L

    private val lShape = GeofenceBoundary.Polygon(
        name = "L-Shape",
        vertices = listOf(
            LatLon(40.000, -105.000),
            LatLon(40.000, -104.990),
            LatLon(40.005, -104.990),
            LatLon(40.005, -104.995),
            LatLon(40.010, -104.995),
            LatLon(40.010, -105.000),
        ),
    )

    @Test
    fun `concave polygon ray-casting containment`() {
        assertTrue(GeofenceManager.contains(lShape, 40.002, -104.998))
        assertTrue(GeofenceManager.contains(lShape, 40.002, -104.992))
        assertTrue(GeofenceManager.contains(lShape, 40.008, -104.998))
        // Concave cutout (top-right quadrant) must be OUTSIDE.
        assertFalse(GeofenceManager.contains(lShape, 40.008, -104.992))
        assertFalse(GeofenceManager.contains(lShape, 39.999, -104.995))
    }

    @Test
    fun `circle containment and distance outside`() {
        val center = LatLon(40.0, -105.0)
        val circle = GeofenceBoundary.Circle("Field", center, 500.0)
        val insidePt = Geo.destinationPoint(center.latitude, center.longitude, 90.0, 490.0)
        val outsidePt = Geo.destinationPoint(center.latitude, center.longitude, 90.0, 540.0)

        assertTrue(GeofenceManager.contains(circle, insidePt.latitude, insidePt.longitude))
        assertEquals(0.0, GeofenceManager.distanceOutsideMeters(circle, insidePt.latitude, insidePt.longitude), 1e-6)
        assertFalse(GeofenceManager.contains(circle, outsidePt.latitude, outsidePt.longitude))
        assertEquals(40.0, GeofenceManager.distanceOutsideMeters(circle, outsidePt.latitude, outsidePt.longitude), 1.0)
    }

    @Test
    fun `hysteresis requires 2 consecutive outside fixes when within buffer margin`() {
        val center = LatLon(40.0, -105.0)
        val manager = GeofenceManager(
            initialBoundary = GeofenceBoundary.Circle("Field", center, 500.0),
            initialConfig = GeofenceConfig(bufferMarginMeters = 20.0, consecutiveOutsideRequired = 2),
        )
        val out1 = Geo.destinationPoint(center.latitude, center.longitude, 90.0, 510.0)
        val out2 = Geo.destinationPoint(center.latitude, center.longitude, 90.0, 512.0)

        val r1 = manager.onFix(PositionFix(nodeId, out1.latitude, out1.longitude, null, t0, t0))!!
        assertNull(r1.breachEvent)
        assertNotNull(r1.pendingOutsideEvent)
        assertEquals(GeofenceZoneState.PENDING_OUTSIDE, r1.state.zoneState)
        assertEquals(1, r1.state.outsideFixes.size)

        val r2 = manager.onFix(PositionFix(nodeId, out2.latitude, out2.longitude, null, t0.plusSeconds(10), t0.plusSeconds(10)))!!
        assertNotNull(r2.breachEvent)
        assertEquals(GeofenceZoneState.OUTSIDE, r2.state.zoneState)
        assertEquals(2, r2.state.outsideFixes.size)

        // Third fix stays OUTSIDE and does not re-alert.
        val out3 = Geo.destinationPoint(center.latitude, center.longitude, 90.0, 515.0)
        val r3 = manager.onFix(PositionFix(nodeId, out3.latitude, out3.longitude, null, t0.plusSeconds(20), t0.plusSeconds(20)))!!
        assertNull(r3.breachEvent)
        assertEquals(3, r3.state.outsideFixes.size)
    }

    @Test
    fun `single jitter fix suppressed when tag returns inside`() {
        val center = LatLon(40.0, -105.0)
        val manager = GeofenceManager(
            initialBoundary = GeofenceBoundary.Circle("Field", center, 500.0),
            initialConfig = GeofenceConfig(bufferMarginMeters = 20.0, consecutiveOutsideRequired = 2),
        )
        val out1 = Geo.destinationPoint(center.latitude, center.longitude, 0.0, 508.0)
        val backIn = Geo.destinationPoint(center.latitude, center.longitude, 0.0, 490.0)

        assertNull(manager.onFix(PositionFix(nodeId, out1.latitude, out1.longitude, null, t0, t0))!!.breachEvent)
        val returned = manager.onFix(PositionFix(nodeId, backIn.latitude, backIn.longitude, null, t0.plusSeconds(5), t0.plusSeconds(5)))!!
        assertNull(returned.breachEvent)
        assertFalse(returned.returnedInside)
        assertEquals(0, returned.state.consecutiveOutsideCount)
        assertTrue(returned.state.outsideFixes.isEmpty())
    }

    @Test
    fun `buffer margin triggers immediate breach on first far-outside fix`() {
        val center = LatLon(40.0, -105.0)
        val manager = GeofenceManager(
            initialBoundary = GeofenceBoundary.Circle("Field", center, 500.0),
            initialConfig = GeofenceConfig(bufferMarginMeters = 20.0, consecutiveOutsideRequired = 2),
        )
        val inPt = Geo.destinationPoint(center.latitude, center.longitude, 90.0, 480.0)
        val farOut = Geo.destinationPoint(center.latitude, center.longitude, 90.0, 540.0)

        manager.onFix(PositionFix(nodeId, inPt.latitude, inPt.longitude, null, t0, t0))
        val res = manager.onFix(PositionFix(nodeId, farOut.latitude, farOut.longitude, null, t0.plusSeconds(4), t0.plusSeconds(4)))!!
        assertNotNull(res.breachEvent)
        assertEquals(GeofenceZoneState.OUTSIDE, res.state.zoneState)
        assertEquals(15.0, res.breachEvent!!.speedMps!!, 0.5)
        assertEquals(90.0, res.breachEvent.bearingDegrees!!, 1.0)
    }

    @Test
    fun `duplicate fixTime is ignored`() {
        val center = LatLon(40.0, -105.0)
        val manager = GeofenceManager(GeofenceBoundary.Circle("Field", center, 500.0))
        val out1 = Geo.destinationPoint(center.latitude, center.longitude, 90.0, 510.0)

        manager.onFix(PositionFix(nodeId, out1.latitude, out1.longitude, null, t0, t0))
        val dup = manager.onFix(PositionFix(nodeId, out1.latitude, out1.longitude, null, t0, t0.plusSeconds(30)))!!
        assertNull(dup.breachEvent)
        assertEquals(GeofenceZoneState.PENDING_OUTSIDE, dup.state.zoneState)
        assertEquals(1, dup.state.consecutiveOutsideCount)
    }

    @Test
    fun `first-fix breach uses telemetry speed and track when leg cannot be computed`() {
        val center = LatLon(40.0, -105.0)
        val manager = GeofenceManager(
            initialBoundary = GeofenceBoundary.Circle("Field", center, 500.0),
            initialConfig = GeofenceConfig(bufferMarginMeters = 20.0, consecutiveOutsideRequired = 2),
        )
        val farOut = Geo.destinationPoint(center.latitude, center.longitude, 45.0, 550.0)
        val res = manager.onFix(
            PositionFix(
                nodeId = nodeId,
                latitude = farOut.latitude,
                longitude = farOut.longitude,
                altitude = null,
                fixTime = t0,
                receivedAt = t0,
                groundSpeedMps = 22.0,
                groundTrackDeg = 55.0,
            ),
        )!!
        assertNotNull(res.breachEvent)
        assertEquals(22.0, res.breachEvent!!.speedMps!!, 1e-6)
        assertEquals(55.0, res.breachEvent.bearingDegrees!!, 1e-6)
    }
}
