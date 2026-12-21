package com.meshand.app.data.osmand

import com.meshand.app.domain.geofence.FanShape
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.geofence.PredictiveFan
import com.meshand.app.domain.geofence.TofBand
import com.meshand.app.domain.model.LatLon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.InputSource
import java.io.StringReader
import java.time.Instant
import javax.xml.parsers.DocumentBuilderFactory

class OsmAndFanRendererTest {
    private val t0 = Instant.parse("2026-12-21T10:00:00Z")

    @Test
    fun `boundary GPX for polygon and circle are valid XML`() {
        val poly = GeofenceBoundary.Polygon(
            "West & North",
            listOf(LatLon(40.0, -105.0), LatLon(40.0, -104.99), LatLon(40.01, -104.99)),
        )
        val polyGpx = OsmAndFanRenderer.buildBoundaryGpx(poly)
        assertValidXml(polyGpx)
        assertTrue(polyGpx.contains("<osmand:color>#FF6D00</osmand:color>"))
        assertTrue(polyGpx.contains("West &amp; North"))

        val circle = GeofenceBoundary.Circle("Dropzone", LatLon(40.0, -105.0), 500.0)
        val circleGpx = OsmAndFanRenderer.buildBoundaryGpx(circle)
        assertValidXml(circleGpx)
        assertTrue(circleGpx.contains("Dropzone"))
    }

    @Test
    fun `cone fan GPX includes perimeter, ToF bands, NOW arcs, and centerline waypoints`() {
        val fan = PredictiveFan(
            nodeId = 1L,
            apex = LatLon(40.0, -105.0),
            apexTime = t0,
            computedAt = t0.plusSeconds(60),
            shape = FanShape.Cone(bearingDegrees = 45.0, halfAngleDegrees = 18.0),
            groundSpeedMps = 15.0,
            headingDeltaDeg = 5.0,
            maxRadiusMeters = 5_000.0,
            nowRadiusMeters = 900.0,
            nowInnerRadiusMeters = 765.0,
            nowOuterRadiusMeters = 1_035.0,
            remainingSecondsAtNow = 240.0,
            isFrozen = false,
            tofBands = listOf(TofBand(2, 1_800.0, "+2m"), TofBand(4, 3_600.0, "+4m")),
        )
        val gpx = OsmAndFanRenderer.buildFanGpx(fan, "Hawk-1", 0xFF1E88E5.toInt())
        val doc = assertValidXml(gpx)
        // 1 perimeter + 2 ToF bands + 3 NOW/cushion arcs = 6 trksegs
        assertEquals(6, doc.getElementsByTagName("trkseg").length)
        // NOW + +2m + +4m + MAX = 4 waypoints
        assertEquals(4, doc.getElementsByTagName("wpt").length)
        assertTrue(gpx.contains("Hawk-1 NOW"))
        assertTrue(gpx.contains("Hawk-1 +2m"))
        assertTrue(gpx.contains("Hawk-1 +4m"))
        assertTrue(gpx.contains("Hawk-1 MAX"))
        assertTrue(gpx.contains("<osmand:color>#1E88E5</osmand:color>"))
    }

    @Test
    fun `circle fallback fan GPX marks frozen state`() {
        val fan = PredictiveFan(
            nodeId = 2L,
            apex = LatLon(40.0, -105.0),
            apexTime = t0,
            computedAt = t0.plusSeconds(700),
            shape = FanShape.Circle,
            groundSpeedMps = 0.2,
            headingDeltaDeg = 0.0,
            maxRadiusMeters = 250.0,
            nowRadiusMeters = 120.0,
            nowInnerRadiusMeters = 102.0,
            nowOuterRadiusMeters = 138.0,
            remainingSecondsAtNow = 0.0,
            isFrozen = true,
            tofBands = emptyList(),
        )
        val gpx = OsmAndFanRenderer.buildFanGpx(fan, "Glider", 0xFFE53935.toInt())
        assertValidXml(gpx)
        assertTrue(gpx.contains("FROZEN"))
        assertTrue(gpx.contains("Glider MAX (FROZEN)"))
    }

    private fun assertValidXml(xml: String) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(InputSource(StringReader(xml)))
}
