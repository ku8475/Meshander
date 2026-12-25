package com.meshand.app.domain.geofence

import com.meshand.app.domain.Geo
import com.meshand.app.domain.model.LatLon
import java.time.Duration
import kotlin.math.max

/**
 * Tracks per-node geofence containment with anti-jitter hysteresis.
 *
 * Uses ray-casting for polygon boundaries and Haversine distance for circular boundaries.
 * - Immediately surfaces [GeofenceUpdateResult.pendingOutsideEvent] and transitions to
 *   [GeofenceZoneState.PENDING_OUTSIDE] on the FIRST credible outside fix (even inside the margin).
 * - Transitions to [GeofenceZoneState.OUTSIDE] and fires [GeofenceUpdateResult.breachEvent]
 *   after [GeofenceConfig.consecutiveOutsideRequired] consecutive outside fixes OR exceeding
 *   [GeofenceConfig.bufferMarginMeters] beyond the edge.
 */
class GeofenceManager(
    initialBoundary: GeofenceBoundary? = null,
    initialConfig: GeofenceConfig = GeofenceConfig(),
) {
    var boundary: GeofenceBoundary? = initialBoundary
        private set

    var config: GeofenceConfig = initialConfig
        private set

    private val states = HashMap<Long, NodeGeofenceState>()

    fun setBoundary(newBoundary: GeofenceBoundary?) {
        if (boundary != newBoundary) {
            boundary = newBoundary
            states.clear()
        }
    }

    fun updateConfig(newConfig: GeofenceConfig) {
        config = newConfig
    }

    fun resetNode(nodeId: Long) {
        states.remove(nodeId)
    }

    fun stateOf(nodeId: Long): NodeGeofenceState = states[nodeId] ?: NodeGeofenceState()

    fun snapshot(): Map<Long, NodeGeofenceState> = HashMap(states)

    /** Evaluates [fix] against the active boundary, or returns null when no boundary is loaded. */
    fun onFix(fix: PositionFix): GeofenceUpdateResult? {
        val activeBoundary = boundary ?: return null
        val prev = states[fix.nodeId] ?: NodeGeofenceState()

        // Deduplicate stale or repeated GPS timestamps so replays cannot rewind live state
        // or trigger false hysteresis — while still surfacing out-of-order outside exits for review!
        if (fix.fixTime != null && prev.lastProcessedFixTime != null && !fix.fixTime.isAfter(prev.lastProcessedFixTime)) {
            val lateOutside = if (
                fix.fixTime != prev.lastProcessedFixTime &&
                !contains(activeBoundary, fix.latitude, fix.longitude)
            ) {
                val distOut = distanceOutsideMeters(activeBoundary, fix.latitude, fix.longitude)
                BreachEvent(
                    nodeId = fix.nodeId,
                    fix = fix,
                    bearingDegrees = fix.groundTrackDeg,
                    speedMps = fix.groundSpeedMps,
                    distanceOutsideMeters = distOut,
                )
            } else {
                null
            }
            return GeofenceUpdateResult(
                prev,
                breachEvent = null,
                returnedInside = false,
                pendingOutsideEvent = lateOutside,
            )
        }

        val lastFixTime = fix.fixTime ?: prev.lastProcessedFixTime
        val isInside = contains(activeBoundary, fix.latitude, fix.longitude)

        if (isInside) {
            val returned = prev.zoneState == GeofenceZoneState.OUTSIDE
            val next = NodeGeofenceState(
                zoneState = GeofenceZoneState.INSIDE,
                consecutiveOutsideCount = 0,
                outsideFixes = emptyList(),
                lastBreachAt = prev.lastBreachAt,
                lastProcessedFixTime = lastFixTime,
                lastFix = fix,
            )
            states[fix.nodeId] = next
            return GeofenceUpdateResult(next, breachEvent = null, returnedInside = returned)
        }

        val distOut = distanceOutsideMeters(activeBoundary, fix.latitude, fix.longitude)
        val newCount = prev.consecutiveOutsideCount + 1
        val newOutsideFixes = (prev.outsideFixes + fix).takeLast(MAX_OUTSIDE_FIXES)

        if (prev.zoneState != GeofenceZoneState.OUTSIDE) {
            val (bearing, speed) = computeVector(prev.lastFix, fix)
            val event = BreachEvent(
                nodeId = fix.nodeId,
                fix = fix,
                bearingDegrees = bearing,
                speedMps = speed,
                distanceOutsideMeters = distOut,
            )
            val breached = newCount >= config.consecutiveOutsideRequired ||
                (config.bufferMarginMeters > 0.0 && distOut >= config.bufferMarginMeters)
            if (breached) {
                val next = NodeGeofenceState(
                    zoneState = GeofenceZoneState.OUTSIDE,
                    consecutiveOutsideCount = newCount,
                    outsideFixes = newOutsideFixes,
                    lastBreachAt = fix.fixTime ?: fix.receivedAt,
                    lastProcessedFixTime = lastFixTime,
                    lastFix = fix,
                )
                states[fix.nodeId] = next
                return GeofenceUpdateResult(next, breachEvent = event, returnedInside = false)
            }
            val firstPending = prev.zoneState == GeofenceZoneState.INSIDE
            val next = prev.copy(
                zoneState = GeofenceZoneState.PENDING_OUTSIDE,
                consecutiveOutsideCount = newCount,
                outsideFixes = newOutsideFixes,
                lastProcessedFixTime = lastFixTime,
                lastFix = fix,
            )
            states[fix.nodeId] = next
            return GeofenceUpdateResult(
                next,
                breachEvent = null,
                returnedInside = false,
                pendingOutsideEvent = if (firstPending) event else null,
            )
        }

        val next = prev.copy(
            consecutiveOutsideCount = newCount,
            outsideFixes = newOutsideFixes,
            lastProcessedFixTime = lastFixTime,
            lastFix = fix,
        )
        states[fix.nodeId] = next
        return GeofenceUpdateResult(next, breachEvent = null, returnedInside = false)
    }

    /** Computes `(bearingDeg, speedMps)` strictly using GPS [PositionFix.fixTime], falling back to telemetry. */
    private fun computeVector(previous: PositionFix?, current: PositionFix): Pair<Double?, Double?> {
        var legBearing: Double? = null
        var legSpeed: Double? = null
        val t1 = previous?.fixTime
        val t2 = current.fixTime
        if (previous != null && t1 != null && t2 != null) {
            val dtSec = Duration.between(t1, t2).toMillis() / 1000.0
            if (dtSec > 0.0) {
                val dist = Geo.distanceMeters(previous.latitude, previous.longitude, current.latitude, current.longitude)
                if (dist > 0.0) {
                    legBearing = Geo.bearingDegrees(previous.latitude, previous.longitude, current.latitude, current.longitude)
                }
                legSpeed = dist / dtSec
            }
        }
        return (legBearing ?: current.groundTrackDeg) to (legSpeed ?: current.groundSpeedMps)
    }

    companion object {
        private const val MAX_OUTSIDE_FIXES = 10
        private const val EDGE_TOLERANCE_METERS = 1e-6

        /** True when `(lat, lon)` lies inside or on the boundary of [boundary]. */
        fun contains(boundary: GeofenceBoundary, lat: Double, lon: Double): Boolean = when (boundary) {
            is GeofenceBoundary.Circle ->
                Geo.distanceMeters(boundary.center.latitude, boundary.center.longitude, lat, lon) <= boundary.radiusMeters
            is GeofenceBoundary.Polygon -> {
                val p = LatLon(lat, lon)
                if (Geo.distanceToPolygonBoundaryMeters(p, boundary.vertices) <= EDGE_TOLERANCE_METERS) {
                    true
                } else {
                    rayCastInside(lat, lon, boundary.vertices)
                }
            }
        }

        /** Distance in metres outside [boundary], or `0.0` if inside/on the boundary. */
        fun distanceOutsideMeters(boundary: GeofenceBoundary, lat: Double, lon: Double): Double {
            if (contains(boundary, lat, lon)) return 0.0
            return when (boundary) {
                is GeofenceBoundary.Circle -> max(
                    0.0,
                    Geo.distanceMeters(boundary.center.latitude, boundary.center.longitude, lat, lon) - boundary.radiusMeters,
                )
                is GeofenceBoundary.Polygon ->
                    Geo.distanceToPolygonBoundaryMeters(LatLon(lat, lon), boundary.vertices)
            }
        }

        /** Standard even-odd ray-casting test along the +longitude ray. */
        private fun rayCastInside(lat: Double, lon: Double, vertices: List<LatLon>): Boolean {
            var inside = false
            val n = vertices.size
            var j = n - 1
            for (i in 0 until n) {
                val yi = vertices[i].latitude
                val xi = vertices[i].longitude
                val yj = vertices[j].latitude
                val xj = vertices[j].longitude
                val intersects = ((yi > lat) != (yj > lat)) &&
                    (lon < (xj - xi) * (lat - yi) / (yj - yi) + xi)
                if (intersects) inside = !inside
                j = i
            }
            return inside
        }
    }
}
