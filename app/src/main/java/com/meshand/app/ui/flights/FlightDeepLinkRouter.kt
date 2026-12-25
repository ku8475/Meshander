package com.meshand.app.ui.flights

import com.meshand.app.data.flight.FlightControllerState
import com.meshand.app.data.flight.WaveLifecycleState

/** Parsed notification deep-link target for routing cold and warm intents safely. */
data class FlightNotificationTarget(
    val waveId: String,
    val stationId: String,
    val incidentKey: String? = null,
    val nodeId: String? = null,
    val flightId: String? = null,
    val isGroupSummary: Boolean = false,
)

/** Navigation instruction delivered to [FlightsScreen] after recovery completes. */
data class FlightNavigationRequest(
    val nonce: Long,
    val exceptionsOnly: Boolean = false,
    val rowKey: String? = null,
    val notice: String? = null,
)

sealed interface DeepLinkOutcome {
    data object PendingRecovery : DeepLinkOutcome
    data object OpenExceptionsGroup : DeepLinkOutcome
    data class OpenActiveIncident(val rowKey: String, val incidentKey: String?) : DeepLinkOutcome
    data class OpenResolvedHistory(val rowKey: String, val incidentKey: String?, val notice: String) : DeepLinkOutcome
    data class StaleTarget(val reason: String) : DeepLinkOutcome
}

/**
 * Pure deep-link resolver ensuring notification taps open the exact matching incident or
 * exceptions group, wait while recovery runs, reject stale wave/station targets, and route
 * resolved incidents to their history view.
 */
object FlightDeepLinkRouter {
    fun resolve(
        target: FlightNotificationTarget,
        controller: FlightControllerState,
        display: FlightsDisplay,
    ): DeepLinkOutcome {
        if (controller.lifecycle == WaveLifecycleState.RESTORING || controller.recoveryInProgress) {
            return DeepLinkOutcome.PendingRecovery
        }
        if (controller.lifecycle == WaveLifecycleState.INACTIVE || controller.waveId == null || controller.stationId == null) {
            return DeepLinkOutcome.StaleTarget("Notification target ignored: no active flight wave for ${target.waveId}.")
        }
        if (target.waveId != controller.waveId || target.stationId != controller.stationId) {
            return DeepLinkOutcome.StaleTarget(
                "Notification target ignored: belongs to ${target.stationId} · ${target.waveId}, not ${controller.stationId} · ${controller.waveId}.",
            )
        }
        if (target.isGroupSummary) {
            return DeepLinkOutcome.OpenExceptionsGroup
        }

        // 1. Exact incident key match in active warnings.
        if (!target.incidentKey.isNullOrBlank()) {
            val activeTag = display.tags.firstOrNull { tag ->
                tag.warnings.any { it.incidentKey == target.incidentKey }
            }
            if (activeTag != null) {
                return DeepLinkOutcome.OpenActiveIncident(activeTag.rowKey, target.incidentKey)
            }
            // 2. Exact incident key match in warning history (resolved or historical outside).
            val historyTag = display.tags.firstOrNull { tag ->
                tag.history.any { it.incidentKey == target.incidentKey }
            }
            if (historyTag != null) {
                return DeepLinkOutcome.OpenResolvedHistory(
                    rowKey = historyTag.rowKey,
                    incidentKey = target.incidentKey,
                    notice = "Incident resolved or historical · showing warning history for ${historyTag.label}.",
                )
            }
            return DeepLinkOutcome.StaleTarget("Notification incident no longer matches this wave projection.")
        }

        // 3. Fallback by exact flightId / nodeId.
        if (!target.flightId.isNullOrBlank()) {
            val match = display.tags.firstOrNull {
                it.target?.flightId == target.flightId && (target.nodeId == null || it.id == target.nodeId)
            }
            if (match != null) {
                return if (match.warnings.isNotEmpty() || match.needsAttention) {
                    DeepLinkOutcome.OpenActiveIncident(match.rowKey, null)
                } else {
                    DeepLinkOutcome.OpenResolvedHistory(
                        rowKey = match.rowKey,
                        incidentKey = null,
                        notice = "No active warning on ${match.label} · showing flight history.",
                    )
                }
            }
            return DeepLinkOutcome.StaleTarget("Flight ${target.flightId} not found in active wave.")
        }

        if (!target.nodeId.isNullOrBlank()) {
            val match = display.tags.firstOrNull { it.id == target.nodeId && it.isOpen }
                ?: display.tags.lastOrNull { it.id == target.nodeId }
            if (match != null) {
                return if (match.warnings.isNotEmpty() || match.needsAttention) {
                    DeepLinkOutcome.OpenActiveIncident(match.rowKey, null)
                } else {
                    DeepLinkOutcome.OpenResolvedHistory(
                        rowKey = match.rowKey,
                        incidentKey = null,
                        notice = "No active warning on ${match.label} · showing flight history.",
                    )
                }
            }
            return DeepLinkOutcome.StaleTarget("Node ${target.nodeId} not found in active wave.")
        }

        return DeepLinkOutcome.OpenExceptionsGroup
    }
}
