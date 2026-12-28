package com.meshand.app.domain.recovery

import com.meshand.app.ui.flights.FixAge
import com.meshand.app.ui.flights.FlightsDisplay
import com.meshand.app.ui.flights.LaunchTime
import com.meshand.app.ui.flights.TagDisplay
import com.meshand.app.ui.flights.TagPhase
import java.time.Instant
import java.time.format.DateTimeParseException

/** Current asynchronous QR encoding state bound strictly to the exact [payloadText]. */
sealed interface QrEncodeState {
    data object Idle : QrEncodeState
    data class Encoding(val payloadText: String) : QrEncodeState
    data class Ready(val payloadText: String, val matrix: QrMatrix) : QrEncodeState
    data class Failed(val payloadText: String, val message: String) : QrEncodeState
}

/**
 * Pure render state for [com.meshand.app.ui.flights.RecoveryQrDialog].
 * Only [Ready] carries a [QrMatrix]; [Superseded], [Encoding], and [EncodeError]
 * structurally cannot leak a previous matrix to the UI.
 */
sealed interface RecoveryQrRenderState {
    data class Superseded(
        val waypointName: String,
        val flightId: String,
        val reasons: List<String>,
        val canRefresh: Boolean,
    ) : RecoveryQrRenderState

    data class Encoding(
        val record: RecoveryRecord,
        val payloadText: String,
    ) : RecoveryQrRenderState

    data class EncodeError(
        val record: RecoveryRecord,
        val payloadText: String,
        val message: String,
    ) : RecoveryQrRenderState

    data class Ready(
        val record: RecoveryRecord,
        val payloadText: String,
        val matrix: QrMatrix,
    ) : RecoveryQrRenderState
}

/**
 * Pure-Kotlin state machine ensuring a superseded QR code or a stale matrix from an
 * earlier payload can never be presented as scannable.
 */
object RecoveryQrStateMachine {
    fun resolve(
        frozenSnapshot: RecoveryReviewSnapshot,
        latestState: FlightsDisplay,
        encodeState: QrEncodeState,
    ): RecoveryQrRenderState {
        val record = frozenSnapshot.records.single()
        val validation = RecoveryExporter.validateReview(frozenSnapshot, latestState)
        if (validation is ReviewValidation.Invalidated) {
            return RecoveryQrRenderState.Superseded(
                waypointName = record.waypointName,
                flightId = record.flightId,
                reasons = validation.reasons,
                canRefresh = validation.canRefresh,
            )
        }
        val expectedPayload = RecoveryExporter.formatQrText(record)
        return when {
            encodeState is QrEncodeState.Ready && encodeState.payloadText == expectedPayload -> {
                RecoveryQrRenderState.Ready(
                    record = record,
                    payloadText = expectedPayload,
                    matrix = encodeState.matrix,
                )
            }
            encodeState is QrEncodeState.Failed && encodeState.payloadText == expectedPayload -> {
                RecoveryQrRenderState.EncodeError(
                    record = record,
                    payloadText = expectedPayload,
                    message = encodeState.message,
                )
            }
            else -> {
                RecoveryQrRenderState.Encoding(
                    record = record,
                    payloadText = expectedPayload,
                )
            }
        }
    }
}

/**
 * Lossless Bundle-safe serializer for a single-tag [RecoveryReviewSnapshot] so Activity
 * recreation / rotation restores and revalidates the exact reviewed snapshot, or fails
 * closed (returns `null`) instead of silently reopening a different point.
 */
object RecoveryQrSnapshotCodec {
    private const val VERSION = "v1"
    private const val FIELD_COUNT = 26

    fun toSaveableList(snapshot: RecoveryReviewSnapshot): List<Any?> {
        require(snapshot.records.size == 1) { "QR snapshot codec requires a single record." }
        val r = snapshot.records.single()
        val launchUtc = (r.launchTime as? LaunchTime.Known)?.at?.toString()
        return listOf(
            VERSION,
            snapshot.stationId,
            snapshot.waveId,
            snapshot.exportUtc.toString(),
            r.stationId,
            r.waveId,
            r.nodeId,
            r.shortLabel,
            r.flightId,
            r.phase.name,
            launchUtc,
            r.endSummary,
            r.latitude,
            r.longitude,
            r.gpsUtc.toString(),
            r.exportUtc.toString(),
            r.receiverId,
            r.sourceLabel,
            r.observationId,
            r.fixAge.name,
            r.currentCoverage,
            r.isReferenceOnly,
            r.clockTrusted,
            r.clockUncertaintyMs,
            r.groundSpeedMps,
            r.groundTrackDeg,
        )
    }

    fun fromSaveableList(raw: List<Any?>?): RecoveryReviewSnapshot? {
        if (raw == null || raw.size != FIELD_COUNT) return null
        if (raw[0] != VERSION) return null

        val snapStation = raw[1] as? String ?: return null
        val snapWave = raw[2] as? String ?: return null
        val snapExportUtc = parseInstant(raw[3]) ?: return null

        val stationId = raw[4] as? String ?: return null
        val waveId = raw[5] as? String ?: return null
        val nodeId = raw[6] as? String ?: return null
        val shortLabel = if (raw[7] == null) null else raw[7] as? String ?: return null
        val flightId = raw[8] as? String ?: return null
        val phaseName = raw[9] as? String ?: return null
        val launchTime = if (raw[10] == null) {
            LaunchTime.Unknown
        } else {
            LaunchTime.Known(parseInstant(raw[10]) ?: return null)
        }
        val endSummary = if (raw[11] == null) null else raw[11] as? String ?: return null
        val latitude = raw[12] as? Double ?: return null
        val longitude = raw[13] as? Double ?: return null
        val gpsUtc = parseInstant(raw[14]) ?: return null
        val exportUtc = parseInstant(raw[15]) ?: return null
        val receiverId = raw[16] as? String ?: return null
        val sourceLabel = raw[17] as? String ?: return null
        val observationId = if (raw[18] == null) null else raw[18] as? String ?: return null
        val fixAgeName = raw[19] as? String ?: return null
        val currentCoverage = raw[20] as? Boolean ?: return null
        val isReferenceOnly = raw[21] as? Boolean ?: return null
        val clockTrusted = raw[22] as? Boolean ?: return null
        val clockUncertaintyMs = raw[23] as? Long ?: return null
        val groundSpeedMps = if (raw[24] == null) null else raw[24] as? Double ?: return null
        val groundTrackDeg = if (raw[25] == null) null else raw[25] as? Double ?: return null

        if (snapStation.isBlank() || snapWave.isBlank()) return null
        if (stationId != snapStation || waveId != snapWave) return null
        if (nodeId.isBlank() || flightId.isBlank() || receiverId.isBlank() || sourceLabel.isBlank()) return null
        if (!latitude.isFinite() || latitude !in -90.0..90.0) return null
        if (!longitude.isFinite() || longitude !in -180.0..180.0) return null
        if (clockUncertaintyMs < 0L) return null
        if (groundSpeedMps != null && (!groundSpeedMps.isFinite() || groundSpeedMps < 0.0)) return null
        if (groundTrackDeg != null && (!groundTrackDeg.isFinite() || groundTrackDeg !in 0.0..360.0)) return null

        val phase = TagPhase.entries.firstOrNull { it.name == phaseName } ?: return null
        val fixAge = FixAge.entries.firstOrNull { it.name == fixAgeName } ?: return null

        val record = RecoveryRecord(
            stationId = stationId,
            waveId = waveId,
            nodeId = nodeId,
            shortLabel = shortLabel,
            flightId = flightId,
            phase = phase,
            launchTime = launchTime,
            endSummary = endSummary,
            latitude = latitude,
            longitude = longitude,
            gpsUtc = gpsUtc,
            exportUtc = exportUtc,
            receiverId = receiverId,
            sourceLabel = sourceLabel,
            observationId = observationId,
            fixAge = fixAge,
            currentCoverage = currentCoverage,
            isReferenceOnly = isReferenceOnly,
            clockTrusted = clockTrusted,
            clockUncertaintyMs = clockUncertaintyMs,
            groundSpeedMps = groundSpeedMps,
            groundTrackDeg = groundTrackDeg,
        )
        return RecoveryReviewSnapshot(
            stationId = snapStation,
            waveId = snapWave,
            exportUtc = snapExportUtc,
            records = listOf(record),
        )
    }

    /**
     * Returns [saved] only if it matches the exact single [tag] target; otherwise returns `null`
     * so recreation closes the dialog instead of silently switching to another point.
     */
    fun restoreForTag(saved: RecoveryReviewSnapshot?, tag: TagDisplay): RecoveryReviewSnapshot? {
        if (saved == null || saved.records.size != 1) return null
        val target = tag.target ?: return null
        return saved.takeIf { it.records.single().target == target }
    }

    private fun parseInstant(value: Any?): Instant? {
        val text = value as? String ?: return null
        return try {
            Instant.parse(text)
        } catch (_: DateTimeParseException) {
            null
        }
    }
}
