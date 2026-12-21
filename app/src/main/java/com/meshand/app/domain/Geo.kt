package com.meshand.app.domain

import com.meshand.app.domain.model.LatLon
import java.util.Locale
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Small spherical-earth helpers for distances, bearings, projections, and geofence geometry. */
object Geo {
    private const val EARTH_RADIUS_M = 6_371_008.8

    /** Great-circle distance in metres (haversine). */
    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_RADIUS_M * atan2(sqrt(a), sqrt(1 - a))
    }

    /** Forward initial azimuth in degrees `[0.0, 360.0)` from `(lat1, lon1)` to `(lat2, lon2)`. */
    fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
        return normalizeDegrees(Math.toDegrees(atan2(y, x)))
    }

    /** Projects a point from `(lat, lon)` along [bearingDegrees] by [distanceMeters] on a sphere. */
    fun destinationPoint(lat: Double, lon: Double, bearingDegrees: Double, distanceMeters: Double): LatLon {
        if (distanceMeters == 0.0) return LatLon(lat, lon)
        val delta = distanceMeters / EARTH_RADIUS_M
        val theta = Math.toRadians(bearingDegrees)
        val phi1 = Math.toRadians(lat)
        val lambda1 = Math.toRadians(lon)
        val sinPhi2 = (sin(phi1) * cos(delta) + cos(phi1) * sin(delta) * cos(theta)).coerceIn(-1.0, 1.0)
        val phi2 = asin(sinPhi2)
        val y = sin(theta) * sin(delta) * cos(phi1)
        val x = cos(delta) - sin(phi1) * sinPhi2
        val lambda2 = lambda1 + atan2(y, x)
        val lonDeg = ((Math.toDegrees(lambda2) + 540.0) % 360.0) - 180.0
        return LatLon(Math.toDegrees(phi2), lonDeg)
    }

    /** Signed shortest angular difference `toDeg - fromDeg` in `(-180.0, 180.0]`. */
    fun shortestAngleDeltaDegrees(fromDeg: Double, toDeg: Double): Double {
        val raw = ((toDeg - fromDeg + 540.0) % 360.0 + 360.0) % 360.0 - 180.0
        return if (raw == -180.0) 180.0 else raw
    }

    /** Circular weighted mean of two bearings in degrees `[0.0, 360.0)`. */
    fun weightedBearingDegrees(
        bearing1Deg: Double,
        weight1: Double,
        bearing2Deg: Double,
        weight2: Double,
    ): Double {
        val r1 = Math.toRadians(bearing1Deg)
        val r2 = Math.toRadians(bearing2Deg)
        val y = weight1 * sin(r1) + weight2 * sin(r2)
        val x = weight1 * cos(r1) + weight2 * cos(r2)
        if (y == 0.0 && x == 0.0) return normalizeDegrees(bearing1Deg)
        return normalizeDegrees(Math.toDegrees(atan2(y, x)))
    }

    /** Shortest distance in metres from [p] to the segment [a]-[b] using a local equirectangular plane. */
    fun distanceToSegmentMeters(p: LatLon, a: LatLon, b: LatLon): Double {
        val refLatRad = Math.toRadians((a.latitude + b.latitude + p.latitude) / 3.0)
        val cosLat = cos(refLatRad)
        val ax = Math.toRadians(a.longitude - p.longitude) * cosLat * EARTH_RADIUS_M
        val ay = Math.toRadians(a.latitude - p.latitude) * EARTH_RADIUS_M
        val bx = Math.toRadians(b.longitude - p.longitude) * cosLat * EARTH_RADIUS_M
        val by = Math.toRadians(b.latitude - p.latitude) * EARTH_RADIUS_M
        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        if (lenSq == 0.0) return sqrt(ax * ax + ay * ay)
        val t = (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0)
        val cx = ax + t * dx
        val cy = ay + t * dy
        return sqrt(cx * cx + cy * cy)
    }

    /** Minimum distance in metres from [point] to any edge of the closed polygon [vertices]. */
    fun distanceToPolygonBoundaryMeters(point: LatLon, vertices: List<LatLon>): Double {
        if (vertices.isEmpty()) return Double.POSITIVE_INFINITY
        if (vertices.size == 1) {
            return distanceMeters(point.latitude, point.longitude, vertices[0].latitude, vertices[0].longitude)
        }
        var minDist = Double.POSITIVE_INFINITY
        for (i in vertices.indices) {
            val a = vertices[i]
            val b = vertices[(i + 1) % vertices.size]
            val d = distanceToSegmentMeters(point, a, b)
            if (d < minDist) minDist = d
        }
        return minDist
    }

    /** "850 m", "1.2 km", "23 km". */
    fun formatDistance(meters: Double): String = when {
        meters < 1_000 -> "${meters.roundToInt()} m"
        meters < 10_000 -> String.format(Locale.US, "%.1f km", meters / 1_000)
        else -> "${(meters / 1_000).roundToInt()} km"
    }

    /** "045°" (zero-padded 3-digit integer heading). */
    fun formatBearing(degrees: Double): String {
        val rounded = normalizeDegrees(degrees).roundToInt() % 360
        return String.format(Locale.US, "%03d°", rounded)
    }

    /** Four corners (NW, NE, SE, SW) of a square centered at [center] with half-side [halfSideMeters]. */
    fun squarePolygon(center: LatLon, halfSideMeters: Double): List<LatLon> {
        require(halfSideMeters > 0.0) { "Square half-side must be positive" }
        val north = destinationPoint(center.latitude, center.longitude, 0.0, halfSideMeters)
        val south = destinationPoint(center.latitude, center.longitude, 180.0, halfSideMeters)
        val nw = destinationPoint(north.latitude, north.longitude, 270.0, halfSideMeters)
        val ne = destinationPoint(north.latitude, north.longitude, 90.0, halfSideMeters)
        val se = destinationPoint(south.latitude, south.longitude, 90.0, halfSideMeters)
        val sw = destinationPoint(south.latitude, south.longitude, 270.0, halfSideMeters)
        return listOf(nw, ne, se, sw)
    }

    private fun normalizeDegrees(degrees: Double): Double = ((degrees % 360.0) + 360.0) % 360.0
}
