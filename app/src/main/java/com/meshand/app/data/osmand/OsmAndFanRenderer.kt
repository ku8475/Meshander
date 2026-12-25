package com.meshand.app.data.osmand

import com.meshand.app.domain.Geo
import com.meshand.app.domain.geofence.FanShape
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.geofence.PredictiveFan
import com.meshand.app.domain.model.LatLon
import java.util.Locale
import kotlin.math.abs

/**
 * Generates lightweight GPX 1.1 files for OsmAnd's AIDL V2 `importGpx` API:
 * - persistent geofence boundary polylines (polygon or circle)
 * - predictive search fans (perimeter, concentric ToF bands, advancing NOW band + cushion, centerline `<wpt>` labels)
 */
object OsmAndFanRenderer {
    const val GEOFENCE_FILE_NAME = "Bloodhound geofence.gpx"
    const val FAN_FILE_PREFIX = "Bloodhound fan - "
    const val DEFAULT_BOUNDARY_COLOR = 0xFFFF6D00.toInt()
    private const val DEFAULT_WIDTH = "medium"
    private const val CIRCLE_STEPS = 72
    private const val MAX_ARC_STEPS = 24
    private const val BAND_ARC_STEPS = 20
    private const val BAND_CIRCLE_STEPS = 48

    fun fanFileName(callsign: String): String = TrailGpx.fileName(FAN_FILE_PREFIX, callsign)

    fun buildBoundaryGpx(boundary: GeofenceBoundary, color: Int = DEFAULT_BOUNDARY_COLOR): String = buildString {
        val hex = TrailGpx.colorHex(color)
        val appearance = "<extensions><osmand:color>$hex</osmand:color><osmand:width>$DEFAULT_WIDTH</osmand:width></extensions>"
        appendHeader(this, "Geofence: ${boundary.name}", "Bloodhound geofence boundary", appearance)
        val points = when (boundary) {
            is GeofenceBoundary.Polygon -> boundary.vertices + boundary.vertices.first()
            is GeofenceBoundary.Circle -> circlePoints(boundary.center, boundary.radiusMeters, CIRCLE_STEPS)
        }
        append("  <trk>\n")
        append("    <name>").append(escape(boundary.name)).append("</name>\n")
        append("    ").append(appearance).append('\n')
        appendTrackSegment(this, points)
        append("  </trk>\n")
        append("</gpx>\n")
    }

    fun buildFanGpx(fan: PredictiveFan, callsign: String, color: Int): String = buildString {
        val hex = TrailGpx.colorHex(color)
        val appearance = "<extensions><osmand:color>$hex</osmand:color><osmand:width>$DEFAULT_WIDTH</osmand:width></extensions>"
        val title = "$callsign predictive fan"
        val description = buildString {
            append(String.format(Locale.US, "Speed %.1f m/s · MAX %s", fan.groundSpeedMps, Geo.formatDistance(fan.maxRadiusMeters)))
            if (fan.isFrozen) append(" · FROZEN")
        }
        appendHeader(this, title, description, appearance)

        val centerlineBearing = when (val shape = fan.shape) {
            is FanShape.Cone -> shape.bearingDegrees
            FanShape.Circle -> 0.0
        }

        // Centerline <wpt> labels (OsmAnd does not render text directly on GPX polylines).
        if (fan.nowRadiusMeters >= 10.0) {
            val nowPt = Geo.destinationPoint(fan.apex.latitude, fan.apex.longitude, centerlineBearing, fan.nowRadiusMeters)
            val nowLabel = if (fan.isFrozen) "$callsign NOW (FROZEN)" else "$callsign NOW"
            appendWaypoint(this, nowPt, nowLabel, hex)
        }
        for (band in fan.tofBands) {
            val pt = Geo.destinationPoint(fan.apex.latitude, fan.apex.longitude, centerlineBearing, band.radiusMeters)
            appendWaypoint(this, pt, "$callsign ${band.label}", hex)
        }
        val maxPt = Geo.destinationPoint(fan.apex.latitude, fan.apex.longitude, centerlineBearing, fan.maxRadiusMeters)
        val maxLabel = if (fan.isFrozen) "$callsign MAX (FROZEN)" else "$callsign MAX"
        appendWaypoint(this, maxPt, maxLabel, hex)

        append("  <trk>\n")
        append("    <name>").append(escape(title)).append("</name>\n")
        append("    <desc>").append(escape(description)).append("</desc>\n")
        append("    ").append(appearance).append('\n')

        // 1. Outer perimeter (cone wedge or fallback circle).
        val perimeterPoints = when (val shape = fan.shape) {
            is FanShape.Cone -> buildList {
                add(fan.apex)
                addAll(arcPoints(fan.apex, fan.maxRadiusMeters, shape.bearingDegrees, shape.halfAngleDegrees, MAX_ARC_STEPS))
                add(fan.apex)
            }
            FanShape.Circle -> circlePoints(fan.apex, fan.maxRadiusMeters, CIRCLE_STEPS)
        }
        appendTrackSegment(this, perimeterPoints)

        // 2. Concentric ToF bands.
        for (band in fan.tofBands) {
            appendTrackSegment(this, shapeArc(fan.apex, band.radiusMeters, fan.shape))
        }

        // 3. Live advancing NOW arc + ±15% radial cushion arcs.
        if (fan.nowRadiusMeters >= 10.0) {
            appendTrackSegment(this, shapeArc(fan.apex, fan.nowRadiusMeters, fan.shape))
            if (fan.nowInnerRadiusMeters >= 5.0 && abs(fan.nowRadiusMeters - fan.nowInnerRadiusMeters) >= 1.0) {
                appendTrackSegment(this, shapeArc(fan.apex, fan.nowInnerRadiusMeters, fan.shape))
            }
            if (fan.nowOuterRadiusMeters <= fan.maxRadiusMeters && abs(fan.nowOuterRadiusMeters - fan.nowRadiusMeters) >= 1.0) {
                appendTrackSegment(this, shapeArc(fan.apex, fan.nowOuterRadiusMeters, fan.shape))
            }
        }

        append("  </trk>\n")
        append("</gpx>\n")
    }

    private fun shapeArc(apex: LatLon, radiusMeters: Double, shape: FanShape): List<LatLon> = when (shape) {
        is FanShape.Cone -> arcPoints(apex, radiusMeters, shape.bearingDegrees, shape.halfAngleDegrees, BAND_ARC_STEPS)
        FanShape.Circle -> circlePoints(apex, radiusMeters, BAND_CIRCLE_STEPS)
    }

    private fun arcPoints(
        apex: LatLon,
        radiusMeters: Double,
        centerBearingDeg: Double,
        halfAngleDeg: Double,
        steps: Int,
    ): List<LatLon> {
        val result = ArrayList<LatLon>(steps + 1)
        val start = centerBearingDeg - halfAngleDeg
        val span = halfAngleDeg * 2.0
        for (i in 0..steps) {
            val bearing = start + span * (i.toDouble() / steps.toDouble())
            result.add(Geo.destinationPoint(apex.latitude, apex.longitude, bearing, radiusMeters))
        }
        return result
    }

    private fun circlePoints(center: LatLon, radiusMeters: Double, steps: Int): List<LatLon> {
        val result = ArrayList<LatLon>(steps + 1)
        for (i in 0..steps) {
            val bearing = 360.0 * (i.toDouble() / steps.toDouble())
            result.add(Geo.destinationPoint(center.latitude, center.longitude, bearing, radiusMeters))
        }
        return result
    }

    private fun appendHeader(out: StringBuilder, name: String, desc: String, appearance: String) {
        out.append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        out.append("""<gpx version="1.1" creator="Bloodhound" xmlns="http://www.topografix.com/GPX/1/1" xmlns:osmand="https://osmand.net">""").append('\n')
        out.append("  <metadata><name>").append(escape(name)).append("</name><desc>").append(escape(desc)).append("</desc></metadata>\n")
        out.append("  ").append(appearance).append('\n')
    }

    private fun appendWaypoint(out: StringBuilder, pt: LatLon, label: String, colorHex: String) {
        out.append(String.format(Locale.US, "  <wpt lat=\"%.7f\" lon=\"%.7f\">", pt.latitude, pt.longitude))
        out.append("<name>").append(escape(label)).append("</name>")
        out.append("<extensions><osmand:color>").append(colorHex).append("</osmand:color></extensions>")
        out.append("</wpt>\n")
    }

    private fun appendTrackSegment(out: StringBuilder, points: List<LatLon>) {
        out.append("    <trkseg>\n")
        for (p in points) {
            out.append(String.format(Locale.US, "      <trkpt lat=\"%.7f\" lon=\"%.7f\"/>\n", p.latitude, p.longitude))
        }
        out.append("    </trkseg>\n")
    }

    private fun escape(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
