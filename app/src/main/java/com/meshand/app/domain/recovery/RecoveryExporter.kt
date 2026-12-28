package com.meshand.app.domain.recovery

import com.meshand.app.data.flight.MeshtasticFlightMapper
import com.meshand.app.data.flight.isCanonicalNodeId
import com.meshand.app.domain.flightlog.ObservationSource
import com.meshand.app.ui.flights.FixAge
import com.meshand.app.ui.flights.FlightTarget
import com.meshand.app.ui.flights.FlightsDisplay
import com.meshand.app.ui.flights.TagDisplay
import com.meshand.app.ui.flights.TagPhase
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pure Kotlin validation, review-freezing, revalidation, and formatting rules shared across
 * QR code, clipboard, and GPX recovery handoff exports.
 */
object RecoveryExporter {
    private val GPX_FILE_TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT)
        .withZone(ZoneOffset.UTC)

    /** Returns an operator-facing reason when the current wave state cannot support recovery export. */
    fun waveIneligibilityReason(state: FlightsDisplay): String? = when {
        state.flightListMissing -> "No flight list loaded on this station."
        !state.hasRealWave ||
            state.wave.isBlank() ||
            state.wave == "No active wave" ||
            state.station.isBlank() ||
            state.station == "Unconfigured" -> "No active flight wave."
        state.loading -> "Flight state is still loading."
        state.recovering -> "Flight wave recovery is in progress; evidence is not yet resolved."
        else -> null
    }

    /** Validates a single tag/flight for offline recovery handoff using only its same-flight live fix. */
    fun evaluateSingle(state: FlightsDisplay, tag: TagDisplay): RecoveryEligibility {
        waveIneligibilityReason(state)?.let { return RecoveryEligibility.Ineligible(it) }

        val target = tag.target
            ?: return RecoveryEligibility.Ineligible("No flight record assigned to ${tag.id}.")
        if (!isCanonicalNodeId(target.nodeId) || target.nodeId != tag.id || target.flightId.isBlank()) {
            return RecoveryEligibility.Ineligible("Flight identity is incomplete or invalid.")
        }

        when (tag.phase) {
            TagPhase.VOIDED ->
                return RecoveryEligibility.Ineligible("Voided flight — recovery export disabled.")
            TagPhase.RETRIEVED ->
                return RecoveryEligibility.Ineligible(
                    "Flight already retrieved — recovery export is only available for open or landed awaiting retrieval flights.",
                )
            TagPhase.OPEN, TagPhase.LANDED -> Unit
        }

        if (tag.isDisputed) {
            return RecoveryEligibility.Ineligible(
                "Disputed fixes at the same GPS timestamp — awaiting an unambiguous fix.",
            )
        }
        if (tag.isUncertain) {
            return RecoveryEligibility.Ineligible(
                "Unresolved historical evidence check — recovery export unavailable.",
            )
        }

        val fix = tag.fix ?: return RecoveryEligibility.Ineligible(
            if (tag.priorFix != null) {
                "No measured fix for this flight (prior flight evidence is not exported)."
            } else {
                "No measured GPS fix for this flight."
            },
        )
        if (tag.isOpen && (tag.fixAge == FixAge.NO_FIX || tag.fixAge == FixAge.UNAVAILABLE)) {
            return RecoveryEligibility.Ineligible("No valid GPS fix for this flight.")
        }

        val lat = fix.latitude
        val lon = fix.longitude
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
            return RecoveryEligibility.Ineligible("Measured coordinates are out of valid WGS84 range.")
        }
        if (lat == 0.0 && lon == 0.0) {
            return RecoveryEligibility.Ineligible("Measured coordinates (0, 0) indicate no valid GPS fix.")
        }

        if (fix.at.epochSecond < MeshtasticFlightMapper.PLAUSIBLE_GPS_EPOCH_SEC) {
            return RecoveryEligibility.Ineligible("GPS measurement timestamp is missing or invalid.")
        }
        if (fix.sourceLabel != ObservationSource.LIVE.name) {
            return RecoveryEligibility.Ineligible(
                "Unresolved or non-live measurement source (${fix.sourceLabel}) cannot be exported.",
            )
        }
        val receiverId = fix.receiverId
        if (receiverId == null || !isCanonicalNodeId(receiverId)) {
            return RecoveryEligibility.Ineligible("Measurement receiver identity is missing or unverified.")
        }

        val speedMps = fix.groundSpeedMps?.takeIf { it.isFinite() && it >= 0.0 }
        val trackDeg = fix.groundTrackDeg?.takeIf { it.isFinite() && it in 0.0..360.0 }

        return RecoveryEligibility.Eligible(
            RecoveryRecord(
                stationId = state.station,
                waveId = state.wave,
                nodeId = target.nodeId,
                shortLabel = normalizeShortLabel(tag.label, target.nodeId),
                flightId = target.flightId,
                phase = tag.phase,
                launchTime = tag.launchTime,
                endSummary = tag.endSummary,
                latitude = lat,
                longitude = lon,
                gpsUtc = fix.at,
                exportUtc = state.at,
                receiverId = receiverId,
                sourceLabel = fix.sourceLabel,
                observationId = fix.observationId,
                fixAge = tag.fixAge,
                currentCoverage = tag.currentCoverage,
                isReferenceOnly = fix.isReferenceOnly || tag.phase == TagPhase.LANDED || !tag.currentCoverage || !state.clockTrusted,
                clockTrusted = state.clockTrusted,
                clockUncertaintyMs = state.clockUncertaintyMs.coerceAtLeast(0L),
                groundSpeedMps = speedMps,
                groundTrackDeg = trackDeg,
            ),
        )
    }

    fun snapshotOf(record: RecoveryRecord): RecoveryReviewSnapshot =
        RecoveryReviewSnapshot(
            stationId = record.stationId,
            waveId = record.waveId,
            exportUtc = record.exportUtc,
            records = listOf(record),
        )

    /**
     * Builds an immutable batch review snapshot for the exact selected flights.
     * Rejects invalid selections completely without dropping members or returning partial batches.
     */
    fun createBatchReview(state: FlightsDisplay, targets: Collection<FlightTarget>): RecoveryBatchResult {
        waveIneligibilityReason(state)?.let { return RecoveryBatchResult.Invalid(listOf(it)) }
        if (targets.isEmpty()) {
            return RecoveryBatchResult.Invalid(listOf("Select at least one eligible flight."))
        }

        val uniqueTargets = LinkedHashSet<FlightTarget>()
        val nodeOwners = LinkedHashMap<String, String>()
        val errors = mutableListOf<String>()
        for (target in targets) {
            if (!uniqueTargets.add(target)) continue
            val existingFlight = nodeOwners[target.nodeId]
            if (existingFlight != null && existingFlight != target.flightId) {
                errors.add("Duplicate tag ${target.nodeId}: select at most one flight per tag.")
            } else {
                nodeOwners[target.nodeId] = target.flightId
            }
        }
        if (uniqueTargets.size > MAX_RECOVERY_EXPORT_TAGS) {
            errors.add("At most $MAX_RECOVERY_EXPORT_TAGS distinct tags may be exported in one GPX file (selected ${uniqueTargets.size}).")
        }
        if (errors.isNotEmpty()) return RecoveryBatchResult.Invalid(errors)

        val tagsByTarget = state.tags.mapNotNull { tag -> tag.target?.let { it to tag } }.toMap()
        val eligibleRecords = mutableListOf<RecoveryRecord>()
        for (target in uniqueTargets) {
            val tag = tagsByTarget[target]
            if (tag == null) {
                errors.add("${target.nodeId} (${target.flightId}): flight is no longer present in this wave.")
                continue
            }
            when (val res = evaluateSingle(state, tag)) {
                is RecoveryEligibility.Eligible -> eligibleRecords.add(res.record)
                is RecoveryEligibility.Ineligible ->
                    errors.add("${tag.label} ${target.nodeId} (${target.flightId}): ${res.reason}")
            }
        }
        if (errors.isNotEmpty()) return RecoveryBatchResult.Invalid(errors)

        val sorted = eligibleRecords.sortedWith(
            compareBy<RecoveryRecord, String>(String.CASE_INSENSITIVE_ORDER) { it.waypointName }
                .thenBy { it.nodeId }
                .thenBy { it.flightId },
        )
        return RecoveryBatchResult.Ready(
            RecoveryReviewSnapshot(
                stationId = state.station,
                waveId = state.wave,
                exportUtc = state.at,
                records = sorted,
            ),
        )
    }

    /**
     * Validates a frozen review snapshot against one consistent [latestState] snapshot and
     * builds the final export snapshot with refreshed `exportUtc` / age metadata when valid.
     * Ordinary time passing within the same status does NOT invalidate the review, and the
     * reviewed measurement time (`gpsUtc`) and coordinates stay intact.
     */
    fun prepareExportSnapshot(
        snapshot: RecoveryReviewSnapshot,
        latestState: FlightsDisplay,
    ): PreparedExportResult {
        val waveIssue = waveIneligibilityReason(latestState)
        if (waveIssue != null) {
            return PreparedExportResult.Invalidated(
                ReviewValidation.Invalidated(listOf(waveIssue), canRefresh = false),
            )
        }
        if (latestState.station != snapshot.stationId || latestState.wave != snapshot.waveId) {
            return PreparedExportResult.Invalidated(
                ReviewValidation.Invalidated(
                    listOf("Active station or wave changed (${snapshot.stationId}/${snapshot.waveId} → ${latestState.station}/${latestState.wave})."),
                    canRefresh = false,
                ),
            )
        }

        val tagsByTarget = latestState.tags.mapNotNull { tag -> tag.target?.let { it to tag } }.toMap()
        val reasons = mutableListOf<String>()
        val currentRecords = mutableListOf<RecoveryRecord>()
        var allTargetsEligible = true
        for (frozen in snapshot.records) {
            val tag = tagsByTarget[frozen.target]
            if (tag == null) {
                reasons.add("${frozen.waypointName} (${frozen.flightId}): flight is no longer present.")
                allTargetsEligible = false
                continue
            }
            when (val res = evaluateSingle(latestState, tag)) {
                is RecoveryEligibility.Ineligible -> {
                    reasons.add("${frozen.waypointName} (${frozen.flightId}): ${res.reason}")
                    allTargetsEligible = false
                }
                is RecoveryEligibility.Eligible -> {
                    val current = res.record
                    if (current.evidenceKey != frozen.evidenceKey) {
                        reasons.add(describeEvidenceChange(frozen, current))
                    } else {
                        currentRecords.add(current)
                    }
                }
            }
        }
        return if (reasons.isEmpty()) {
            PreparedExportResult.Ready(
                RecoveryReviewSnapshot(
                    stationId = latestState.station,
                    waveId = latestState.wave,
                    exportUtc = latestState.at,
                    records = currentRecords,
                ),
            )
        } else {
            PreparedExportResult.Invalidated(
                ReviewValidation.Invalidated(reasons, canRefresh = allTargetsEligible),
            )
        }
    }

    /**
     * Checks a frozen review snapshot against the latest UI state before export/handoff.
     * Age ticking alone (`state.at` advancing within the same status) does NOT invalidate the review.
     */
    fun validateReview(snapshot: RecoveryReviewSnapshot, latestState: FlightsDisplay): ReviewValidation =
        when (val prepared = prepareExportSnapshot(snapshot, latestState)) {
            is PreparedExportResult.Ready -> ReviewValidation.Valid
            is PreparedExportResult.Invalidated -> prepared.validation
        }

    fun refreshReview(snapshot: RecoveryReviewSnapshot, latestState: FlightsDisplay): RecoveryBatchResult =
        createBatchReview(latestState, snapshot.targets)

    /** Signed WGS84 decimal coordinate with 7 fractional digits and ASCII dot decimal separator. */
    fun formatCoordinate(value: Double): String {
        val formatted = String.format(Locale.ROOT, "%.7f", value)
        return if (formatted == "-0.0000000") "0.0000000" else formatted
    }

    /** Exact clipboard payload: `<lat>, <lon>` with no extra labels or links. */
    fun formatClipboard(record: RecoveryRecord): String =
        "${formatCoordinate(record.latitude)}, ${formatCoordinate(record.longitude)}"

    /** Age at export in seconds, or `"Unknown"` when the clock cannot support a reliable age. */
    fun formatAgeAtExport(record: RecoveryRecord): String {
        if (!record.clockTrusted || record.exportUtc.isBefore(record.gpsUtc)) {
            return "Unknown"
        }
        val age = Duration.between(record.gpsUtc, record.exportUtc)
        val seconds = age.seconds.toBigDecimal()
            .add(age.nano.toBigDecimal().movePointLeft(9))
            .stripTrailingZeros()
            .toPlainString()
        val unc = if (record.clockUncertaintyMs > 0L) " (±${record.clockUncertaintyMs} ms)" else ""
        return "$seconds s$unc"
    }

    /** Compact, self-contained plain-text record suitable for offline QR scanning and manual ATAK entry. */
    fun formatQrText(record: RecoveryRecord): String = buildString {
        appendLine("BLOODHOUND | LAST KNOWN POSITION")
        appendLine("${record.waypointName} | Flight ${record.flightId}")
        appendLine(formatClipboard(record))
        appendLine("GPS ${formatIsoUtc(record.gpsUtc)}")
        appendLine("Export ${formatIsoUtc(record.exportUtc)} | Age ${formatAgeAtExport(record)}")
        append("${record.stationId} | Wave ${record.waveId} | RX ${record.receiverId}")
        val flags = record.statusFlags
        if (flags.isNotEmpty()) {
            append(" | ").append(flags.joinToString(" | "))
        }
        val motion = formatMotionSummary(record)
        if (motion != null) {
            appendLine()
            append(motion)
        }
    }

    fun gpxFileName(exportUtc: Instant, tagCount: Int): String =
        "Bloodhound_LKP_${GPX_FILE_TIMESTAMP.format(exportUtc)}_$tagCount.gpx"

    /**
     * UTF-8 GPX 1.1 containing strictly `<metadata>` and one `<wpt>` per reviewed tag in schema order.
     * No routes, tracks, speculative geometry, or Bluetooth MAC addresses.
     */
    fun formatGpx(snapshot: RecoveryReviewSnapshot): String = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<gpx version="1.1" creator="Bloodhound" xmlns="http://www.topografix.com/GPX/1/1">""")
        appendLine("  <metadata>")
        append("    <name>").append(escapeXml("Bloodhound LKP ${snapshot.stationId} ${snapshot.waveId}")).appendLine("</name>")
        append("    <desc>").append(
            escapeXml(
                "LAST KNOWN POSITION snapshot (${snapshot.records.size} tag(s)) | " +
                    "Station ${snapshot.stationId} | Wave ${snapshot.waveId} | " +
                    "Measured same-flight live fixes only. Not a confirmed crash location.",
            ),
        ).appendLine("</desc>")
        append("    <time>").append(escapeXml(formatIsoUtc(snapshot.exportUtc))).appendLine("</time>")
        appendLine("  </metadata>")
        for (record in snapshot.records) {
            val desc = buildString {
                append("LAST KNOWN POSITION | ")
                append(record.waypointName).append(" | Flight ").append(record.flightId)
                append(" | ").append(formatClipboard(record))
                append(" | GPS ").append(formatIsoUtc(record.gpsUtc))
                append(" | Export ").append(formatIsoUtc(record.exportUtc))
                append(" | Age ").append(formatAgeAtExport(record))
                append(" | ").append(record.stationId)
                append(" | Wave ").append(record.waveId)
                append(" | RX ").append(record.receiverId)
                append(" | Source ").append(record.sourceLabel)
                val flags = record.statusFlags
                if (flags.isNotEmpty()) append(" | ").append(flags.joinToString(" | "))
                formatMotionSummary(record)?.let { append(" | ").append(it) }
            }
            append("  <wpt lat=\"").append(formatCoordinate(record.latitude))
            append("\" lon=\"").append(formatCoordinate(record.longitude)).appendLine("\">")
            append("    <time>").append(escapeXml(formatIsoUtc(record.gpsUtc))).appendLine("</time>")
            append("    <name>").append(escapeXml(record.waypointName)).appendLine("</name>")
            append("    <desc>").append(escapeXml(desc)).appendLine("</desc>")
            appendLine("  </wpt>")
        }
        appendLine("</gpx>")
    }

    fun formatIsoUtc(instant: Instant): String = instant.toString()

    fun escapeXml(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                '\t', '\n', '\r' -> append(ch)
                else -> if (ch.code >= 0x20 && ch.code != 0xFFFE && ch.code != 0xFFFF) {
                    append(ch)
                }
            }
        }
    }

    private fun normalizeShortLabel(label: String, nodeId: String): String? {
        val trimmed = label.trim()
        if (trimmed.isEmpty() || trimmed.equals(nodeId, ignoreCase = true)) return null
        val disambiguator = " …${nodeId.takeLast(4)}"
        val stripped = if (trimmed.endsWith(disambiguator, ignoreCase = true)) {
            trimmed.dropLast(disambiguator.length).trim()
        } else {
            trimmed
        }
        return stripped.takeIf { it.isNotEmpty() && !it.equals(nodeId, ignoreCase = true) }
    }

    private fun formatMotionSummary(record: RecoveryRecord): String? {
        val parts = mutableListOf<String>()
        record.groundSpeedMps?.let { parts.add(String.format(Locale.ROOT, "Speed %.1f m/s", it)) }
        record.groundTrackDeg?.let { parts.add(String.format(Locale.ROOT, "Track %.1f deg", it)) }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" | ")
    }

    private fun describeEvidenceChange(frozen: RecoveryRecord, current: RecoveryRecord): String {
        val prefix = "${frozen.waypointName} (${frozen.flightId}): "
        val details = buildList {
            if (frozen.phase != current.phase) {
                add("flight status changed (${frozen.phase.label} → ${current.phase.label})")
            }
            if (frozen.observationId != current.observationId ||
                frozen.gpsUtc != current.gpsUtc ||
                frozen.latitude != current.latitude ||
                frozen.longitude != current.longitude
            ) {
                add("newer or updated measurement available")
            }
            if (frozen.receiverId != current.receiverId || frozen.sourceLabel != current.sourceLabel) {
                add("measurement receiver or source changed")
            }
            if (frozen.launchTime != current.launchTime || frozen.endSummary != current.endSummary) {
                add("flight launch or landing details were corrected")
            }
            if (frozen.fixAge != current.fixAge) {
                add("GPS freshness changed (${frozen.fixAge.label} → ${current.fixAge.label})")
            }
            if (frozen.currentCoverage != current.currentCoverage) {
                add(
                    if (!current.currentCoverage) "coverage became unknown"
                    else "coverage status changed to current",
                )
            }
            if (frozen.isReferenceOnly != current.isReferenceOnly) {
                add(
                    if (current.isReferenceOnly) "fix is now reference only"
                    else "reference-only status changed",
                )
            }
            if (frozen.clockTrusted != current.clockTrusted) {
                add(
                    if (!current.clockTrusted) "clock trust lost (export age unknown)"
                    else "clock trust restored",
                )
            } else if (frozen.ageComputable != current.ageComputable) {
                add("export clock precedes GPS timestamp (export age unknown)")
            }
        }
        val body = if (details.isEmpty()) "reviewed evidence changed" else details.joinToString("; ")
        return "$prefix$body."
    }
}
