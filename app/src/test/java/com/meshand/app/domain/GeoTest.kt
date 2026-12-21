package com.meshand.app.domain

import com.meshand.app.domain.model.LatLon
import org.junit.Assert.assertEquals
import org.junit.Test

class GeoTest {
    @Test
    fun `one degree of latitude is about 111 km`() {
        assertEquals(111_195.0, Geo.distanceMeters(41.0, 44.0, 42.0, 44.0), 50.0)
    }

    @Test
    fun `Tbilisi to Kazbegi distance`() {
        // Tbilisi (41.7151, 44.8271) to Stepantsminda (42.6573, 44.6427): ~106 km
        assertEquals(106.0, Geo.distanceMeters(41.7151, 44.8271, 42.6573, 44.6427) / 1000, 1.5)
    }

    @Test
    fun `same point is zero metres`() {
        assertEquals(0.0, Geo.distanceMeters(41.7, 44.8, 41.7, 44.8), 1e-6)
    }

    @Test
    fun `distance formatting`() {
        assertEquals("850 m", Geo.formatDistance(849.6))
        assertEquals("1.2 km", Geo.formatDistance(1_234.0))
        assertEquals("23 km", Geo.formatDistance(23_400.0))
    }

    @Test
    fun `cardinal bearings`() {
        assertEquals(0.0, Geo.bearingDegrees(40.0, -105.0, 40.01, -105.0), 0.1)
        assertEquals(90.0, Geo.bearingDegrees(40.0, -105.0, 40.0, -104.99), 0.1)
        assertEquals(180.0, Geo.bearingDegrees(40.01, -105.0, 40.0, -105.0), 0.1)
        assertEquals(270.0, Geo.bearingDegrees(40.0, -104.99, 40.0, -105.0), 0.1)
    }

    @Test
    fun `destination point round-trips distance and bearing`() {
        val dest = Geo.destinationPoint(40.0, -105.0, 45.0, 1_500.0)
        assertEquals(1_500.0, Geo.distanceMeters(40.0, -105.0, dest.latitude, dest.longitude), 1.0)
        assertEquals(45.0, Geo.bearingDegrees(40.0, -105.0, dest.latitude, dest.longitude), 0.1)
    }

    @Test
    fun `shortest angle delta wraps cleanly across north`() {
        assertEquals(20.0, Geo.shortestAngleDeltaDegrees(350.0, 10.0), 1e-6)
        assertEquals(-20.0, Geo.shortestAngleDeltaDegrees(10.0, 350.0), 1e-6)
        assertEquals(180.0, Geo.shortestAngleDeltaDegrees(0.0, 180.0), 1e-6)
    }

    @Test
    fun `weighted bearing wraps around north`() {
        val mean = Geo.weightedBearingDegrees(10.0, 0.7, 350.0, 0.3)
        // Expected roughly +4 deg
        assertEquals(4.0, mean, 0.5)
    }

    @Test
    fun `segment and polygon boundary distances`() {
        val a = LatLon(40.0, -105.0)
        val b = LatLon(40.0, -104.99)
        val midNorth = Geo.destinationPoint(40.0, -104.995, 0.0, 50.0)
        assertEquals(50.0, Geo.distanceToSegmentMeters(midNorth, a, b), 1.0)

        val square = listOf(
            LatLon(40.0, -105.0),
            LatLon(40.0, -104.99),
            LatLon(40.01, -104.99),
            LatLon(40.01, -105.0),
        )
        val outside = Geo.destinationPoint(40.0, -104.995, 180.0, 25.0)
        assertEquals(25.0, Geo.distanceToPolygonBoundaryMeters(outside, square), 1.0)
    }

    @Test
    fun `bearing formatting`() {
        assertEquals("000°", Geo.formatBearing(359.9))
        assertEquals("045°", Geo.formatBearing(45.2))
        assertEquals("270°", Geo.formatBearing(270.0))
    }

    @Test
    fun `square polygon has 4 symmetric corners at expected edge distance`() {
        val center = LatLon(40.0, -105.0)
        val corners = Geo.squarePolygon(center, 500.0)
        assertEquals(4, corners.size)
        // North and south edges should be ~500 m from center.
        val northEdge = LatLon((corners[0].latitude + corners[1].latitude) / 2.0, center.longitude)
        val southEdge = LatLon((corners[2].latitude + corners[3].latitude) / 2.0, center.longitude)
        assertEquals(500.0, Geo.distanceMeters(center.latitude, center.longitude, northEdge.latitude, northEdge.longitude), 2.0)
        assertEquals(500.0, Geo.distanceMeters(center.latitude, center.longitude, southEdge.latitude, southEdge.longitude), 2.0)
    }
}
