package com.meshand.app.domain.geofence

import com.meshand.app.domain.model.LatLon
import java.time.Instant

/** A custom geofence boundary loaded from GPX or configured as a circle. */
sealed interface GeofenceBoundary {
    val name: String

    data class Polygon(
        override val name: String,
        val vertices: List<LatLon>,
    ) : GeofenceBoundary {
        init {
            require(vertices.size >= 3) { "Polygon geofence requires at least 3 vertices" }
        }
    }

    data class Circle(
        override val name: String,
        val center: LatLon,
        val radiusMeters: Double,
    ) : GeofenceBoundary {
        init {
            require(radiusMeters > 0.0) { "Circle geofence radius must be positive" }
        }
    }
}

enum class GeofenceZoneState { INSIDE, OUTSIDE }

/**
 * A single position report for geofence and dead-reckoning evaluation.
 *
 * [fixTime] is the GPS/radio timestamp from the Meshtastic packet (null when unavailable).
 * Speed and vector math MUST use [fixTime], never [receivedAt].
 */
data class PositionFix(
    val nodeId: Long,
    val latitude: Double,
    val longitude: Double,
    val altitude: Int?,
    val fixTime: Instant?,
    val receivedAt: Instant,
    /** Ground speed in m/s from GPS telemetry (`Position.ground_speed`), if reported. */
    val groundSpeedMps: Double? = null,
    /** Course over ground in degrees `[0, 360)` from GPS telemetry (`Position.ground_track`), if reported. */
    val groundTrackDeg: Double? = null,
)

data class GeofenceConfig(
    val alertsEnabled: Boolean = true,
    val bufferMarginMeters: Double = 20.0,
    val consecutiveOutsideRequired: Int = 2,
)

data class NodeGeofenceState(
    val zoneState: GeofenceZoneState = GeofenceZoneState.INSIDE,
    val consecutiveOutsideCount: Int = 0,
    val outsideFixes: List<PositionFix> = emptyList(),
    val lastBreachAt: Instant? = null,
    val lastProcessedFixTime: Instant? = null,
    val lastFix: PositionFix? = null,
)

data class BreachEvent(
    val nodeId: Long,
    val fix: PositionFix,
    val bearingDegrees: Double?,
    val speedMps: Double?,
    val distanceOutsideMeters: Double,
)

data class GeofenceUpdateResult(
    val state: NodeGeofenceState,
    val breachEvent: BreachEvent?,
    val returnedInside: Boolean,
)

data class FlightEnduranceState(
    val nodeId: Long,
    val totalSeconds: Long,
    val launchTime: Instant?,
    val remainingSeconds: Double,
    val isFrozen: Boolean,
    val autoTriggered: Boolean,
)

sealed interface FanShape {
    data class Cone(val bearingDegrees: Double, val halfAngleDegrees: Double) : FanShape
    data object Circle : FanShape
}

data class TofBand(
    val minutesFromFix: Int,
    val radiusMeters: Double,
    val label: String,
)

data class PredictiveFan(
    val nodeId: Long,
    val apex: LatLon,
    val apexTime: Instant,
    val computedAt: Instant,
    val shape: FanShape,
    val groundSpeedMps: Double,
    val headingDeltaDeg: Double,
    val maxRadiusMeters: Double,
    val nowRadiusMeters: Double,
    val nowInnerRadiusMeters: Double,
    val nowOuterRadiusMeters: Double,
    val remainingSecondsAtNow: Double,
    val isFrozen: Boolean,
    val tofBands: List<TofBand>,
)
