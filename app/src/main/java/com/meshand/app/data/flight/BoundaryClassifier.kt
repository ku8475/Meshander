package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.FlightPoint
import com.meshand.app.domain.flightlog.PointZone
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.geofence.GeofenceManager

/**
 * Classifies a measured coordinate against the active geofence boundary.
 * Never defaults an unclassified or boundary-less point to [PointZone.INSIDE].
 */
object BoundaryClassifier {
    fun classifyPoint(
        latitude: Double?,
        longitude: Double?,
        boundary: GeofenceBoundary?,
        outsideMarginMeters: Double,
    ): FlightPoint? {
        if (latitude == null || longitude == null) return null
        if (!latitude.isFinite() || !longitude.isFinite()) return null
        if (latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        if (latitude == 0.0 && longitude == 0.0) return null
        if (boundary == null) {
            return FlightPoint(latitude, longitude, PointZone.UNCLASSIFIED)
        }
        val zone = if (GeofenceManager.contains(boundary, latitude, longitude)) {
            PointZone.INSIDE
        } else {
            val dist = GeofenceManager.distanceOutsideMeters(boundary, latitude, longitude)
            if (outsideMarginMeters > 0.0 && dist >= outsideMarginMeters) {
                PointZone.OUTSIDE_FAR
            } else {
                PointZone.OUTSIDE_NEAR
            }
        }
        return FlightPoint(latitude, longitude, zone)
    }
}
