package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.FlightWarning
import com.meshand.app.domain.flightlog.WarningKind
import java.time.Instant
import java.util.Locale

/** Builds stable incident identities and named warning messages (including historical tags and 90-tag bursts). */
object FlightWarningFormatter {
    fun stableIncidentKey(waveId: String, stationId: String, warning: FlightWarning): String =
        "$waveId|$stationId|${warning.member.flight}|${warning.kind.name}|${warning.observation?.id ?: warning.thresholdOrReceiptAt}"

    fun displayName(nodeId: String, labels: Map<String, String>, excluded: Set<String>): String {
        val label = labels[nodeId]?.trim()?.takeIf { it.isNotEmpty() } ?: return nodeId
        val collides = labels.count { (id, name) -> id !in excluded && name.trim() == label } > 1
        return if (collides) "$label …${nodeId.takeLast(4)} ($nodeId)" else "$label $nodeId"
    }

    fun format(
        waveId: String,
        stationId: String,
        warning: FlightWarning,
        labels: Map<String, String>,
        excluded: Set<String>,
    ): PresentedAlert {
        val name = displayName(warning.member.node, labels, excluded)
        val isHistorical = warning.kind == WarningKind.HISTORICAL_OUTSIDE
        val catchUpSuffix = if (warning.historicalDeadlineMissed) {
            " · catch-up (original due ${utc(warning.originalDueAt ?: warning.dueAt)})"
        } else ""
        val (title, detail) = when (warning.kind) {
            WarningKind.FIRST_OUTSIDE_PENDING -> {
                val obs = warning.observation
                val coords = obs?.point?.let {
                    String.format(Locale.US, "%.5f, %.5f", it.latitude, it.longitude)
                } ?: "coordinates unavailable"
                val fixUtc = obs?.measuredAt?.let(::utc) ?: "unknown"
                val rxUtc = obs?.receivedAt?.let(::utc) ?: utc(warning.thresholdOrReceiptAt)
                "Outside fix · pending: $name" to "Fix $fixUtc · rx $rxUtc · $coords · ${obs?.source?.name ?: "LIVE"}$catchUpSuffix"
            }
            WarningKind.HISTORICAL_OUTSIDE -> {
                val obs = warning.observation
                val coords = obs?.point?.let {
                    String.format(Locale.US, "%.5f, %.5f", it.latitude, it.longitude)
                } ?: "coordinates unavailable"
                val fixUtc = obs?.measuredAt?.let(::utc) ?: "unknown"
                val rxUtc = obs?.receivedAt?.let(::utc) ?: utc(warning.thresholdOrReceiptAt)
                "Historical outside: $name" to "HISTORICAL · fix $fixUtc · rx $rxUtc · $coords · ${obs?.source?.name ?: "LIVE"}$catchUpSuffix"
            }
            WarningKind.GPS_STALE -> {
                "GPS stale: $name" to "Location unknown · threshold ${utc(warning.thresholdOrReceiptAt)}$catchUpSuffix"
            }
            WarningKind.NO_VALID_FIX -> {
                "No valid GPS fix: $name" to "Location unknown · launch threshold ${utc(warning.thresholdOrReceiptAt)}$catchUpSuffix"
            }
            WarningKind.LAUNCH_TIME_UNKNOWN -> {
                "Open · launch time unknown: $name" to "Immediate timing attention required · recorded ${utc(warning.thresholdOrReceiptAt)}$catchUpSuffix"
            }
            WarningKind.CLOCK_CHECK -> {
                "Clock check required: $name" to "Wall-clock discontinuity at ${utc(warning.thresholdOrReceiptAt)}$catchUpSuffix"
            }
        }
        return PresentedAlert(
            incidentKey = stableIncidentKey(waveId, stationId, warning),
            waveId = waveId,
            stationId = stationId,
            warning = warning,
            displayName = name,
            title = title,
            detail = detail,
            isHistorical = isHistorical,
        )
    }

    /** Always preserves every affected named tag for 90-tag burst readability. */
    fun formatBurstSummary(activeBurst: List<PresentedAlert>): String {
        if (activeBurst.isEmpty()) return "No active flight warnings"
        val names = activeBurst.map { it.displayName }.distinct()
        return "${activeBurst.size} active warning(s): ${names.joinToString(", ")}"
    }

    private fun utc(epochMs: Long): String = Instant.ofEpochMilli(epochMs).toString()
}
