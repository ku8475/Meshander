package com.meshand.app.domain.flightlog

/** A station-local projection owns one wave. All times are calibrated UTC milliseconds. */
data class FlightLogConfig(
    val wave: String,
    val station: String,
    val assignedReceiver: String,
    val supportNodes: Set<String>,
    val freshMs: Long = 120_000,
    val warningWindowMs: Long = 5_000,
) {
    init {
        require(wave.isNotBlank() && station.isNotBlank() && isNodeId(assignedReceiver))
        require(freshMs > 0 && warningWindowMs > 0)
    }
}

internal fun isNodeId(value: String): Boolean =
    value.matches(Regex("![0-9a-f]{8}")) && value !in setOf("!00000000", "!ffffffff")

enum class ActionKind { STAGE, AMEND, LAUNCH, CORRECT_LAUNCH, VOID, LAND, RETRIEVE, RESTAGE, AUTHORITY, CORRECT_LANDING }

data class FlightMember(val node: String, val flight: String)

/**
 * Immutable action envelope. The caller verifies the authority term, parent chain and sender
 * before calling applyAuthorized. Effective time can be unknown for a correction or landing.
 * For a bounded landing, effectiveAt is the earliest possible end.
 */
data class FlightAction(
    val id: String,
    val wave: String,
    val originStation: String,
    val authoredAt: Long,
    val kind: ActionKind,
    val selected: Set<String> = emptySet(),
    val removed: Set<String> = emptySet(),
    val members: List<FlightMember> = emptyList(),
    val effectiveAt: Long? = null,
    val reason: String? = null,
    val expectedCount: Int? = null,
    val latestEndAt: Long? = null,
    val receiver: String? = null,
    val operator: String? = null,
    val term: String? = null,
    val sequence: Long? = null,
    val parents: Set<String> = emptySet(),
    val targetAction: String? = null,
)

enum class FlightStatus { OPEN, LANDED, RETRIEVED, VOIDED }
data class FlightRecord(
    val member: FlightMember,
    val launchAt: Long?,
    val authoredAt: Long,
    val launchAction: String,
    val selectionFloor: Long?,
    val status: FlightStatus = FlightStatus.OPEN,
    val endAt: Long? = null,
    val latestEndAt: Long? = null,
    val endAction: String? = null,
    val retrievedAt: Long? = null,
)

enum class PointZone { INSIDE, OUTSIDE_NEAR, OUTSIDE_FAR, UNCLASSIFIED }
data class FlightPoint(val latitude: Double, val longitude: Double, val zone: PointZone) {
    val valid: Boolean get() = latitude in -90.0..90.0 && longitude in -180.0..180.0
}

enum class ObservationSource { LIVE, CACHE, TELEMETRY, IMPORTED }
data class FlightObservation(
    val id: String,
    val wave: String,
    val node: String,
    val station: String,
    val receiver: String?,
    val session: String?,
    val measuredAt: Long?,
    val receivedAt: Long,
    val source: ObservationSource,
    val point: FlightPoint? = null,
    val timeUncertaintyMs: Long = 0,
    val rawGpsTime: String? = null,
    val invalidGpsTime: Boolean = false,
    val receiptUncertaintyMs: Long = 0,
)

enum class EvidenceIssue {
    IMPORTED, CACHE, TELEMETRY, EXCLUDED, WRONG_RECEIVER, RETIRED_SESSION, NO_VERIFIED_SESSION,
    MISSING_GPS_TIME, INVALID_GPS_TIME, FUTURE_AT_RECEIPT, CLOCK_UNCERTAIN, INVALID_POINT,
    MEASUREMENT_BEFORE_LAUNCH, RECEIPT_BEFORE_LAUNCH, MEASUREMENT_INTERVAL_AMBIGUOUS,
    RECEIPT_INTERVAL_AMBIGUOUS, MEASUREMENT_AFTER_END, RECEIPT_AFTER_END, UNKNOWN_FLIGHT_TIME, FLIGHT_VOIDED,
}

data class FlightEvidence(val observation: FlightObservation, val issue: EvidenceIssue? = null)
enum class ReceiverState { RECONNECTING, WRONG_RECEIVER, VERIFIED, VERIFIED_REPLACEMENT }
enum class CoverageState { RECONNECTING, AWAITING_NEW_FIX, CURRENT }
enum class GapCause { LINK_DOWN, PROCESS_UNOBSERVED, EVIDENCE_OVERFLOW }
data class FlightGap(
    val id: String,
    val from: Long,
    val cause: GapCause,
    val receiver: String,
    val retiredSession: String? = null,
    val until: Long? = null,
)
enum class MissingReadyReason { NEVER_HEARD_HERE, AWAITING_POST_SELECTION_FIX, GPS_UNAVAILABLE, GPS_STALE, COVERAGE_UNKNOWN }
enum class WarningKind { GPS_STALE, NO_VALID_FIX, LAUNCH_TIME_UNKNOWN, FIRST_OUTSIDE_PENDING, HISTORICAL_OUTSIDE, CLOCK_CHECK }

data class FlightWarning(
    val kind: WarningKind,
    val member: FlightMember,
    val thresholdOrReceiptAt: Long,
    val eligibleAt: Long,
    val detectedAt: Long,
    val dueAt: Long,
    val observation: FlightObservation? = null,
    val originalDueAt: Long? = null,
    val resumedAt: Long? = null,
) {
    val historicalDeadlineMissed: Boolean get() = originalDueAt != null
    internal val key: WarningKey get() = WarningKey(kind, member.flight, thresholdOrReceiptAt, observation?.id)
}

internal data class WarningKey(val kind: WarningKind, val flight: String, val origin: Long, val observation: String?)

enum class DeliveryOutcome { PENDING, POSTED, DISABLED_BY_USER, PERMISSION_DENIED, POST_FAILED }

data class FlightWarningDelivery(
    val kind: WarningKind,
    val flight: String,
    val origin: Long,
    val observationId: String?,
    val outcome: DeliveryOutcome,
    val updatedAt: Long,
    val postedAt: Long? = null,
    val attempts: Int = 0,
    val detail: String? = null,
) {
    internal val key: WarningKey get() = WarningKey(kind, flight, origin, observationId)
}

enum class ApplyStatus { COMMITTED, DUPLICATE, CONFLICT, REJECTED, STORAGE_FAULT }
data class ActionResult(
    val status: ApplyStatus,
    val detail: String? = null,
    val retainPending: Boolean = false,
)

data class FlightSnapshot(
    val revision: String?,
    val recorder: String?,
    val staged: Set<String>,
    val ready: Set<String>,
    val missingReady: Map<String, MissingReadyReason>,
    val open: Set<String>,
    val fresh: Set<String>,
    val stale: Set<String>,
    val noFix: Set<String>,
    val locationUnknown: Set<String>,
    val landed: List<FlightMember>,
    val retrieved: List<FlightMember>,
    val otherNodes: Set<String>,
    val flights: Map<String, FlightRecord>,
    val lastFixByFlight: Map<String, FlightObservation>,
    val historyFixByFlight: Map<String, FlightObservation>,
    val outsidePending: Set<String>,
    val outsideConfirmed: Set<String>,
    val measuredInside: Set<String>,
    val disputed: Set<String>,
    val conflicts: Map<String, List<FlightAction>>,
    /** Expected physical count minus selected count. Positive is short, negative is excess. */
    val countDiscrepancy: Int,
    val receiver: ReceiverState,
    val coverage: CoverageState,
    val gaps: List<FlightGap>,
    val allInside: Boolean,
    val clockTrusted: Boolean,
    val storageFault: String?,
    val pendingEvidenceIds: Set<String>,
    val warningHistory: List<FlightWarning>,
    val expectedCount: Int? = null,
    val selectedRoster: Set<String> = emptySet(),
    val uncertainNodes: Set<String> = emptySet(),
)
