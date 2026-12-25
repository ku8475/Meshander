package com.meshand.app.domain.flightlog

internal fun FlightObservation.intervalIssue(start: Long?, end: Long?, closed: Boolean): EvidenceIssue? {
    if (start == null || closed && end == null) return EvidenceIssue.UNKNOWN_FLIGHT_TIME
    val measurement = checkNotNull(measuredAt)
    val measuredEarliest = measurement - timeUncertaintyMs
    val measuredLatest = measurement + timeUncertaintyMs
    val receiptEarliest = receivedAt - receiptUncertaintyMs
    val receiptLatest = receivedAt + receiptUncertaintyMs
    return when {
        measuredLatest < start -> EvidenceIssue.MEASUREMENT_BEFORE_LAUNCH
        measuredEarliest < start -> EvidenceIssue.MEASUREMENT_INTERVAL_AMBIGUOUS
        receiptLatest < start -> EvidenceIssue.RECEIPT_BEFORE_LAUNCH
        receiptEarliest < start -> EvidenceIssue.RECEIPT_INTERVAL_AMBIGUOUS
        end != null && measuredEarliest >= end -> EvidenceIssue.MEASUREMENT_AFTER_END
        end != null && measuredLatest >= end -> EvidenceIssue.MEASUREMENT_INTERVAL_AMBIGUOUS
        end != null && receiptEarliest >= end -> EvidenceIssue.RECEIPT_AFTER_END
        end != null && receiptLatest >= end -> EvidenceIssue.RECEIPT_INTERVAL_AMBIGUOUS
        else -> null
    }
}

internal fun FlightObservation.conflictsWith(other: FlightObservation): Boolean =
    point?.latitude != other.point?.latitude || point?.longitude != other.point?.longitude ||
        point?.zone != other.point?.zone

internal fun FlightRecord.evidenceIssue(fix: FlightObservation): EvidenceIssue? =
    if (status == FlightStatus.VOIDED) EvidenceIssue.FLIGHT_VOIDED
    else fix.intervalIssue(launchAt, endAt, status != FlightStatus.OPEN)

internal val FlightObservation.isOutside: Boolean
    get() = point?.zone == PointZone.OUTSIDE_NEAR || point?.zone == PointZone.OUTSIDE_FAR

internal data class OutsideDetection(val observation: FlightObservation, val historical: Boolean)

internal data class FixTrack(
    val latest: FlightObservation?,
    val historical: FlightObservation?,
    val disputed: Boolean,
    val zone: PointZone?,
    val outsideConfirmed: Boolean,
    val outsideDetections: List<OutsideDetection>,
)

internal fun evaluateTrack(
    fixes: List<FlightObservation>, freshMs: Long, associatedAt: Long? = null,
): FixTrack {
    val measurements = fixes.groupBy { checkNotNull(it.measuredAt) }
    val heard = mutableSetOf<Long>()
    val outsideDetections = mutableListOf<OutsideDetection>()
    var newestMeasurement: Long? = null
    var latest: FlightObservation? = null
    var historical: FlightObservation? = null
    var disputed = false
    var confirmed = false
    // Stable receipt order preserves the original order of callbacks tied at one millisecond.
    for (fix in fixes.sortedBy { it.receivedAt }) {
        val measured = checkNotNull(fix.measuredAt)
        if (!heard.add(measured)) continue
        val delayed = newestMeasurement?.let { measured < it } == true
        if (measurements.getValue(measured).any { it.conflictsWith(fix) }) {
            if (!delayed) {
                newestMeasurement = measured
                latest = null
                disputed = true
                confirmed = false
            }
            continue
        }
        if (historical?.measuredAt?.let { measured > it } != false) historical = fix

        val previous = latest
        val freshOnReceipt = fix.receivedAt - measured in 0..freshMs
        val continuesOutside = freshOnReceipt && previous?.isOutside == true &&
            fix.receiver == previous.receiver && fix.session == previous.session &&
            fix.receivedAt - checkNotNull(previous.measuredAt) in 0..freshMs
        if (associatedAt != null && fix.isOutside) {
            val historicalOnly = delayed || !freshOnReceipt || fix.receivedAt < associatedAt
            if (historicalOnly || !continuesOutside) {
                outsideDetections.add(OutsideDetection(fix, historicalOnly))
            }
        }
        if (delayed) continue

        newestMeasurement = measured
        latest = fix
        disputed = false
        confirmed = freshOnReceipt && fix.isOutside && (continuesOutside || fix.point?.zone == PointZone.OUTSIDE_FAR)
    }
    return FixTrack(latest, historical, disputed, latest?.point?.zone, confirmed, outsideDetections)
}
