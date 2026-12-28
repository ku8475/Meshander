package com.meshand.app.domain.recovery

import com.meshand.app.ui.flights.FixAge
import com.meshand.app.ui.flights.FlightTarget
import com.meshand.app.ui.flights.LaunchTime
import com.meshand.app.ui.flights.TagPhase
import java.time.Instant

const val MAX_RECOVERY_EXPORT_TAGS = 90

/**
 * Identity and evidence fingerprint for a recovery record.
 * Deliberately excludes export timestamp / UI timer ticks so age ticking alone
 * never invalidates a reviewed handoff snapshot.
 */
data class RecoveryEvidenceKey(
    val stationId: String,
    val waveId: String,
    val nodeId: String,
    val flightId: String,
    val phase: TagPhase,
    val launchTime: LaunchTime,
    val endSummary: String?,
    val observationId: String?,
    val latitude: Double,
    val longitude: Double,
    val gpsUtc: Instant,
    val receiverId: String,
    val sourceLabel: String,
    val fixAge: FixAge,
    val currentCoverage: Boolean,
    val isReferenceOnly: Boolean,
    val clockTrusted: Boolean,
    val ageComputable: Boolean,
)

/**
 * Immutable, self-contained last-known-position snapshot shared across QR, clipboard, and GPX.
 */
data class RecoveryRecord(
    val stationId: String,
    val waveId: String,
    val nodeId: String,
    val shortLabel: String?,
    val flightId: String,
    val phase: TagPhase,
    val launchTime: LaunchTime,
    val endSummary: String?,
    val latitude: Double,
    val longitude: Double,
    val gpsUtc: Instant,
    val exportUtc: Instant,
    val receiverId: String,
    val sourceLabel: String,
    val observationId: String?,
    val fixAge: FixAge,
    val currentCoverage: Boolean,
    val isReferenceOnly: Boolean,
    val clockTrusted: Boolean,
    val clockUncertaintyMs: Long,
    val groundSpeedMps: Double? = null,
    val groundTrackDeg: Double? = null,
) {
    val target: FlightTarget get() = FlightTarget(nodeId, flightId)

    val ageComputable: Boolean get() = clockTrusted && !exportUtc.isBefore(gpsUtc)

    val evidenceKey: RecoveryEvidenceKey
        get() = RecoveryEvidenceKey(
            stationId = stationId,
            waveId = waveId,
            nodeId = nodeId,
            flightId = flightId,
            phase = phase,
            launchTime = launchTime,
            endSummary = endSummary,
            observationId = observationId,
            latitude = latitude,
            longitude = longitude,
            gpsUtc = gpsUtc,
            receiverId = receiverId,
            sourceLabel = sourceLabel,
            fixAge = fixAge,
            currentCoverage = currentCoverage,
            isReferenceOnly = isReferenceOnly,
            clockTrusted = clockTrusted,
            ageComputable = ageComputable,
        )

    /** Distinct human-readable label always carrying the canonical node ID. */
    val waypointName: String
        get() {
            val clean = shortLabel?.trim()?.takeIf { it.isNotEmpty() && !it.equals(nodeId, ignoreCase = true) }
            return if (clean != null) "$clean $nodeId" else nodeId
        }

    val statusFlags: List<String>
        get() = buildList {
            when {
                phase == TagPhase.LANDED -> add("CLOSED (LANDED AWAITING RETRIEVAL)")
                fixAge == FixAge.STALE -> add("STALE")
                fixAge == FixAge.FRESH && currentCoverage && clockTrusted -> add("FRESH")
            }
            if (phase == TagPhase.OPEN && !currentCoverage) add("COVERAGE UNKNOWN")
            if (isReferenceOnly || phase == TagPhase.LANDED || !currentCoverage) add("REFERENCE ONLY")
            if (!clockTrusted) add("CLOCK UNCERTAIN")
        }
}

sealed interface RecoveryEligibility {
    data class Eligible(val record: RecoveryRecord) : RecoveryEligibility
    data class Ineligible(val reason: String) : RecoveryEligibility
}

data class RecoveryReviewSnapshot(
    val stationId: String,
    val waveId: String,
    val exportUtc: Instant,
    val records: List<RecoveryRecord>,
) {
    val targets: List<FlightTarget> get() = records.map { it.target }
}

sealed interface ReviewValidation {
    data object Valid : ReviewValidation
    data class Invalidated(val reasons: List<String>, val canRefresh: Boolean) : ReviewValidation
}

sealed interface PreparedExportResult {
    data class Ready(val snapshot: RecoveryReviewSnapshot) : PreparedExportResult
    data class Invalidated(val validation: ReviewValidation.Invalidated) : PreparedExportResult
}

sealed interface RecoveryBatchResult {
    data class Ready(val snapshot: RecoveryReviewSnapshot) : RecoveryBatchResult
    data class Invalid(val reasons: List<String>) : RecoveryBatchResult
}

data class QrMatrix(
    val size: Int,
    val quietZoneModules: Int,
    val modules: BooleanArray,
) {
    init {
        require(size > 0) { "QR size must be positive" }
        require(quietZoneModules >= 0) { "Quiet zone must be non-negative" }
        require(modules.size == size * size) { "QR module count mismatch" }
    }

    fun get(x: Int, y: Int): Boolean = modules[y * size + x]

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QrMatrix) return false
        return size == other.size && quietZoneModules == other.quietZoneModules && modules.contentEquals(other.modules)
    }

    override fun hashCode(): Int {
        var result = size
        result = 31 * result + quietZoneModules
        result = 31 * result + modules.contentHashCode()
        return result
    }
}

sealed interface RecoveryExportOutcome {
    data class Success(val message: String) : RecoveryExportOutcome
    data class Cancelled(val message: String) : RecoveryExportOutcome
    data class Failed(val message: String) : RecoveryExportOutcome
}
