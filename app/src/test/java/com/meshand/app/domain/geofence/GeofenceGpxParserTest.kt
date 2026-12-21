package com.meshand.app.domain.geofence

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeofenceGpxParserTest {
    @Test
    fun `parses trkpt polygon and strips closing duplicate`() {
        val gpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1">
              <metadata><name>Airfield West</name></metadata>
              <trk><trkseg>
                <trkpt lat="40.0" lon="-105.0"/>
                <trkpt lat="40.0" lon="-104.99"/>
                <trkpt lat="40.01" lon="-104.99"/>
                <trkpt lat="40.01" lon="-105.0"/>
                <trkpt lat="40.0" lon="-105.0"/>
              </trkseg></trk>
            </gpx>
        """.trimIndent()
        val poly = GeofenceGpxParser.parse(gpx, "Fallback").getOrThrow()
        assertEquals("Airfield West", poly.name)
        assertEquals(4, poly.vertices.size)
    }

    @Test
    fun `falls back to rtept and wpt`() {
        val rteGpx = """
            <gpx><rte><name>Route Box</name>
              <rtept lat="1.0" lon="2.0"/>
              <rtept lat="1.0" lon="3.0"/>
              <rtept lat="2.0" lon="3.0"/>
            </rte></gpx>
        """.trimIndent()
        val rtePoly = GeofenceGpxParser.parse(rteGpx, "Fallback").getOrThrow()
        assertEquals("Route Box", rtePoly.name)
        assertEquals(3, rtePoly.vertices.size)

        val wptGpx = """
            <gpx>
              <wpt lat="1.0" lon="2.0"/>
              <wpt lat="1.0" lon="3.0"/>
              <wpt lat="2.0" lon="3.0"/>
            </gpx>
        """.trimIndent()
        val wptPoly = GeofenceGpxParser.parse(wptGpx, "MyField").getOrThrow()
        assertEquals("MyField", wptPoly.name)
        assertEquals(3, wptPoly.vertices.size)
    }

    @Test
    fun `fails on empty, malformed, or insufficient points`() {
        assertTrue(GeofenceGpxParser.parse("").isFailure)
        assertTrue(GeofenceGpxParser.parse("<not xml").isFailure)
        assertTrue(GeofenceGpxParser.parse("<gpx><wpt lat=\"1\" lon=\"2\"/><wpt lat=\"1\" lon=\"3\"/></gpx>").isFailure)
    }
}
