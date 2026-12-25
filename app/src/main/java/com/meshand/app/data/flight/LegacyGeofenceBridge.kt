package com.meshand.app.data.flight

import com.meshand.app.domain.geofence.BreachEvent
import com.meshand.app.domain.geofence.FlightEnduranceTracker
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.geofence.GeofenceConfig
import com.meshand.app.domain.geofence.GeofenceManager
import com.meshand.app.domain.geofence.PositionFix

/**
 * Coordinates legacy geofence/endurance alert delivery outside an active flight wave,
 * and suppresses duplicate legacy notifications while an active flight wave owns alerting.
 */
class LegacyGeofenceBridge(
    private val manager: GeofenceManager = GeofenceManager(),
    private val endurance: FlightEnduranceTracker = FlightEnduranceTracker(),
    private val isFlightWaveActive: () -> Boolean,
    private val onLegacyBreach: (event: BreachEvent, pending: Boolean) -> Unit,
) {
    fun setBoundary(boundary: GeofenceBoundary?) = manager.setBoundary(boundary)
    fun updateConfig(config: GeofenceConfig) = manager.updateConfig(config)

    fun onFix(fix: PositionFix): Boolean {
        endurance.onFix(fix)
        val result = manager.onFix(fix) ?: return false
        if (isFlightWaveActive()) {
            return false
        }
        val breach = result.breachEvent
        val pending = result.pendingOutsideEvent
        when {
            breach != null -> {
                onLegacyBreach(breach, false)
                return true
            }
            pending != null -> {
                onLegacyBreach(pending, true)
                return true
            }
        }
        return false
    }
}
