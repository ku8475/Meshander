
package com.meshand.app.ui.flights

import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import java.util.Locale

enum class TagPhase(val label: String) {
    OPEN("Open"), LANDED("Landed · awaiting retrieval"), RETRIEVED("Retrieved"), VOIDED("Voided")
}

enum class FixAge(val label: String) {
    FRESH("Fresh here"), STALE("GPS stale"), NO_FIX("Never fixed"), UNAVAILABLE("No valid GPS")
}

enum class BoundaryDisplay(val label: String) {
    INSIDE("Measured inside"), OUTSIDE_PENDING("Outside fix · pending"),
    OUTSIDE_CONFIRMED("Outside confirmed"), UNKNOWN("Current location unknown")
}

enum class DeliveryDisplay(val label: String) {
    PENDING("Post pending"), POSTED("Posted"), DISABLED("Notifications disabled"),
    DENIED("Notification permission denied"), FAILED("Notification post failed")
}

data class MeasuredFix(
    val receiverId: String?,
    val latitude: Double,
    val longitude: Double,
    val at: Instant,
    val decimalPlaces: Int = 7,
    val sourceLabel: String = "LIVE",
    val isReferenceOnly: Boolean = false,
    val observationId: String? = null,
    val groundSpeedMps: Double? = null,
    val groundTrackDeg: Double? = null,
) {
    val coordinates: String
        get() = String.format(Locale.ROOT, "%+.${decimalPlaces}f, %+.${decimalPlaces}f", latitude, longitude)

    fun ageAt(reference: Instant): String {
        val age = Duration.between(at, reference)
        if (age.isNegative) return "Unknown"
        return "${age.seconds.toBigDecimal().add(age.nano.toBigDecimal().movePointLeft(9))
            .stripTrailingZeros().toPlainString()} s"
    }
}

private val utcFormatter = DateTimeFormatterBuilder().appendInstant(3).toFormatter()

fun Instant.utcLabel(): String = utcFormatter.format(this)
    .replace('T', ' ')
    .removeSuffix("Z")
    .removeSuffix(".000") + " UTC"

data class WarningDisplay(
    val title: String,
    val at: Instant,
    val delivery: DeliveryDisplay,
    val firstVisibleAt: Instant? = null,
    val evidence: MeasuredFix? = null,
    val detail: String? = null,
    val incidentKey: String? = null,
    val detectedAt: Instant? = null,
    val postedAt: Instant? = null,
    val deliveryDetail: String? = null,
    val originalDueAt: Instant? = null,
    val isHistorical: Boolean = false,
) {
    val visibilityLabel: String
        get() = firstVisibleAt?.let { "First visible ${it.utcLabel()}" } ?: "Visibility unverified"
}

data class FlightTarget(val nodeId: String, val flightId: String)

sealed interface LaunchTime {
    data class Known(val at: Instant) : LaunchTime
    data object Unknown : LaunchTime
}

sealed interface LandingTime {
    data object AtNow : LandingTime
    data class Known(val at: Instant) : LandingTime
    data class Range(val earliest: Instant, val latest: Instant) : LandingTime
    data object Unknown : LandingTime
}

data class TagDisplay(
    val id: String,
    val label: String,
    val phase: TagPhase,
    val target: FlightTarget?,
    val launchTime: LaunchTime = LaunchTime.Unknown,
    val fixAge: FixAge = FixAge.NO_FIX,
    val fix: MeasuredFix? = null,
    val priorFix: MeasuredFix? = null,
    val currentCoverage: Boolean = false,
    val boundary: BoundaryDisplay = BoundaryDisplay.UNKNOWN,
    val warnings: List<WarningDisplay> = emptyList(),
    val history: List<WarningDisplay> = emptyList(),
    val actionNote: String? = null,
    val isUncertain: Boolean = false,
    val endSummary: String? = null,
    val isDisputed: Boolean = false,
) {
    val rowKey: String get() = target?.flightId?.let { "$id|$it" } ?: id
    val isOpen: Boolean get() = phase == TagPhase.OPEN
    val needsAttention: Boolean
        get() = isOpen && (isUncertain || fixAge != FixAge.FRESH || !currentCoverage ||
            boundary != BoundaryDisplay.INSIDE || warnings.isNotEmpty())
}

data class CandidateDisplay(
    val id: String,
    val label: String,
    val ready: Boolean,
    val readiness: String,
    val speedHint: String? = null,
)

internal data class StageGroupReview(
    val candidates: List<CandidateDisplay>,
    val expectedWaveCount: Int,
    val revision: String?,
) {
    fun confirmation(state: FlightsDisplay): FlightIntent.StageNodes? {
        val ids = candidates.mapTo(LinkedHashSet()) { it.id }
        val current = state.departures.reviewStageGroup(ids, state.durableRevision) ?: return null
        if (ids.size != current.candidates.size || expectedWaveCount != current.expectedWaveCount ||
            revision != current.revision
        ) return null
        return FlightIntent.StageNodes(ids)
    }
}

data class OtherNodeDisplay(val id: String, val label: String, val role: String)

data class PendingActionReview(
    val actionLabel: String,
    val actionId: String,
    val tagIds: List<String>,
    val markerStatus: String,
)

data class DepartureDisplay(
    val expectedCount: Int,
    val selected: List<CandidateDisplay>,
    val available: List<CandidateDisplay>,
    val otherNodes: List<OtherNodeDisplay>,
    val pending: Boolean = false,
    val error: String? = null,
    val retryAvailable: Boolean = false,
    val selectionEnabled: Boolean = true,
    val launchAllowed: Boolean = true,
    val committedRosterCount: Int = 0,
    val committedExpectedCount: Int? = null,
    val committedDiscrepancyLabel: String? = null,
    val missingReadiness: List<CandidateDisplay> = emptyList(),
    val overCapacityWarning: String? = null,
    val missedDepartureAllowed: Boolean = false,
    val rosterEditable: Boolean = selectionEnabled,
    val pendingActionLabel: String? = null,
    val discoveredEligible: List<CandidateDisplay> = emptyList(),
    val stagingExpectedCount: Int? = null,
) {
    internal fun reviewStageGroup(checkedIds: Set<String>, revision: String?): StageGroupReview? {
        if (!rosterEditable || pending || checkedIds.isEmpty()) return null
        val selected = discoveredEligible.filter { it.id in checkedIds }
        if (selected.size != checkedIds.size) return null
        return StageGroupReview(selected, stagingExpectedCount ?: selected.size, revision)
    }

    val discrepancyLabel: String
        get() = committedDiscrepancyLabel ?: when {
            selected.size < expectedCount -> "${expectedCount - selected.size} short"
            selected.size > expectedCount -> "${selected.size - expectedCount} excess"
            else -> "Count matched"
        }
    val readyCount: Int get() = selected.count { it.ready }
    val canConfirm: Boolean get() = selectionEnabled && launchAllowed && !pending && selected.isNotEmpty() && overCapacityWarning == null
}

data class FlightsDisplay(
    val at: Instant,
    val station: String,
    val wave: String,
    val recorder: String,
    val revision: String,
    val agreement: String,
    val receiverId: String?,
    val receiverStatus: String,
    val localCoverageCurrent: Boolean,
    val boundaryName: String,
    val allInsideAllowed: Boolean,
    val authorityUncertain: Boolean,
    val measuredInsideCount: Int,
    val tags: List<TagDisplay>,
    val departures: DepartureDisplay,
    val notifications: String,
    val storageFault: String? = null,
    val pendingWrites: Int = 0,
    val durableRevision: String? = null,
    val recovering: Boolean = false,
    val recoveryDetail: String? = null,
    val loadError: String? = null,
    val loading: Boolean = false,
    val actionsEnabled: Boolean = true,
    val stagedCount: Int = 0,
    val stagedReadyCount: Int = 0,
    val landedAwaitingRetrievalCount: Int = 0,
    val retrievedCount: Int = 0,
    val committedDiscrepancy: Int? = null,
    val clockTrusted: Boolean = true,
    val clockUncertaintyMs: Long = 0L,
    val boundaryPresent: Boolean = true,
    val overCapacityWarning: String? = null,
    val recoveryMetricsSummary: String? = null,
    val deepLinkNotice: String? = null,
    val reconciliationNotice: String? = null,
    val pendingActionReview: PendingActionReview? = null,
    val pendingMarkerFault: String? = null,
    val checkingPendingMarker: Boolean = false,
    val archivingPendingMarker: Boolean = false,
    val canArchivePendingMarker: Boolean = false,
    val flightListMissing: Boolean = false,
    val hasRealWave: Boolean = true,
) {
    val openCount: Int get() = tags.count { it.isOpen }
    val freshCount: Int get() = tags.count { it.isOpen && it.fixAge == FixAge.FRESH }
    val activeExceptions: List<TagDisplay> get() = findTags("", exceptionsOnly = true)
    val measuredSummary: String get() = "$measuredInsideCount/$openCount measured inside at rev $revision"
    val showAllInside: Boolean
        get() = !flightListMissing && allInsideAllowed && !authorityUncertain && localCoverageCurrent &&
            clockTrusted && boundaryPresent && overCapacityWarning == null &&
            station == recorder &&
            !recovering && !loading && loadError == null && storageFault == null && pendingWrites == 0 &&
            !departures.pending && pendingActionReview == null && pendingMarkerFault == null &&
            !checkingPendingMarker && !archivingPendingMarker &&
            (committedDiscrepancy?.let { it == 0 } ?: (departures.expectedCount == departures.selected.size)) &&
            openCount > 0 && measuredInsideCount == openCount && activeExceptions.isEmpty()

    fun findTags(query: String, exceptionsOnly: Boolean = false): List<TagDisplay> {
        val term = query.trim()
        return tags.asSequence()
            .filter { (!exceptionsOnly || it.needsAttention) &&
                (term.isEmpty() ||
                    it.label.contains(term, ignoreCase = true) ||
                    it.id.contains(term, ignoreCase = true) ||
                    it.target?.flightId?.contains(term, ignoreCase = true) == true) }
            .sortedWith(compareBy<TagDisplay> { !it.needsAttention }
                .thenBy { !it.isOpen }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }
                .thenBy { it.id }
                .thenBy { it.target?.flightId.orEmpty() })
            .toList()
    }
}

sealed interface FlightIntent {
    data class ToggleTag(val nodeId: String) : FlightIntent
    data object SelectEligible : FlightIntent
    data object ClearSelection : FlightIntent
    data class AddKnownTag(val nodeId: String) : FlightIntent
    data class StageNodes(val nodeIds: Set<String>) : FlightIntent
    data class RemoveStagedTag(val nodeId: String) : FlightIntent
    data class SetExpectedCount(val count: Int) : FlightIntent
    data class ConfirmLaunch(val nodeIds: Set<String>) : FlightIntent
    data object RetryLaunch : FlightIntent
    data object DiscardPendingAction : FlightIntent
    data object RetryPendingMarkerRead : FlightIntent
    data class ResolveUnreadableMarker(val reviewedRevision: String?, val reason: String) : FlightIntent
    data class RecordLanding(
        val target: FlightTarget,
        val time: LandingTime = LandingTime.AtNow,
        val reason: String? = null,
    ) : FlightIntent
    data class CorrectLanding(val target: FlightTarget, val time: LandingTime, val reason: String) : FlightIntent
    data class RecordRetrieval(val target: FlightTarget) : FlightIntent
    data class Restage(val target: FlightTarget) : FlightIntent
    data class CorrectLaunch(val target: FlightTarget, val time: LaunchTime, val reason: String) : FlightIntent
    data class RecordMissedDeparture(val nodeId: String, val time: LaunchTime, val reason: String) : FlightIntent
    data class VoidLaunch(val target: FlightTarget, val reason: String) : FlightIntent
}
