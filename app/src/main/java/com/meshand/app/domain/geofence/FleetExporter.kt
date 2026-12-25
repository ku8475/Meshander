package com.meshand.app.domain.geofence

import com.meshand.app.domain.PositionAge
import com.meshand.app.domain.model.AltitudeDatum
import com.meshand.app.domain.model.MeshNode
import java.time.Instant
import java.util.Locale

/**
 * Generates standalone measured GPX / CSV exports for offline handoff to chase phones.
 * No predicted or fabricated geometry is mixed into measured outputs.
 */
object FleetExporter {
    fun buildMeasuredCsv(nodes: List<MeshNode>, roster: FleetRoster?, now: Instant): String = buildString {
        appendLine("airframe_id,node_id,short_name,gps_fix_utc,rx_utc,latitude,longitude,altitude,alt_datum,speed_mps,speed_kmh,course_deg,snr_db,hops")
        val byId = nodes.associateBy { it.id }
        val entries = roster?.activeEntriesAt(now)?.map { it.airframeId to byId[it.nodeId] }
            ?: nodes.filter { !it.isOwnNode }.map { (it.longName ?: it.shortName ?: it.nodeIdHex) to it }
        for ((afId, node) in entries) {
            if (node == null || !node.hasPosition) {
                append(afId).append(',').append(node?.nodeIdHex.orEmpty()).appendLine(",,,,,,,,,,,,")
                continue
            }
            val validFix = node.fixTime?.takeIf { PositionAge.isPlausible(it, now) }?.toString().orEmpty()
            append(csvEsc(afId)).append(',')
            append(node.nodeIdHex).append(',')
            append(csvEsc(node.shortName.orEmpty())).append(',')
            append(validFix).append(',')
            append(node.positionReportedAt?.toString().orEmpty()).append(',')
            append(String.format(Locale.US, "%.7f", node.latitude)).append(',')
            append(String.format(Locale.US, "%.7f", node.longitude)).append(',')
            append(node.altitude?.toString().orEmpty()).append(',')
            append(node.altitudeDatum.name).append(',')
            append(node.groundSpeedMps?.let { String.format(Locale.US, "%.2f", it) }.orEmpty()).append(',')
            append(node.rawGroundSpeedKmh?.let { String.format(Locale.US, "%.1f", it) }.orEmpty()).append(',')
            append(node.groundTrackDeg?.let { String.format(Locale.US, "%.2f", it) }.orEmpty()).append(',')
            append(node.snr?.let { String.format(Locale.US, "%.1f", it) }.orEmpty()).append(',')
            appendLine(node.hopsAway?.toString().orEmpty())
        }
    }

    fun buildMeasuredGpx(nodes: List<MeshNode>, roster: FleetRoster?, now: Instant): String = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("""<gpx version="1.1" creator="Bloodhound" xmlns="http://www.topografix.com/GPX/1/1">""")
        appendLine("""  <metadata><name>Bloodhound Last Measured Positions</name><desc>Measured WGS84 fixes only; no predictions.</desc></metadata>""")
        val byId = nodes.associateBy { it.id }
        val entries = roster?.activeEntriesAt(now)?.map { it.airframeId to byId[it.nodeId] }
            ?: nodes.filter { !it.isOwnNode }.map { (it.longName ?: it.shortName ?: it.nodeIdHex) to it }
        for ((afId, node) in entries) {
            if (node == null || !node.hasPosition) continue
            val fixStr = node.fixTime?.takeIf { PositionAge.isPlausible(it, now) }?.toString().orEmpty()
            val desc = buildString {
                append(afId).append(" | ").append(node.nodeIdHex)
                if (fixStr.isNotEmpty()) append(" | GPS UTC: ").append(fixStr) else append(" | GPS UTC: MISSING")
                node.altitude?.let { append(" | Alt: ").append(it).append("m ").append(node.altitudeDatum.name) }
                node.groundSpeedMps?.let { append(String.format(Locale.US, " | %.2f m/s", it)) }
                node.groundTrackDeg?.let { append(String.format(Locale.US, " | %.1f deg", it)) }
            }
            append(String.format(Locale.US, "  <wpt lat=\"%.7f\" lon=\"%.7f\">", node.latitude, node.longitude))
            if (node.altitude != null && node.altitudeDatum == AltitudeDatum.MSL) {
                append("<ele>").append(node.altitude).append("</ele>")
            }
            if (fixStr.isNotEmpty()) append("<time>").append(xmlEsc(fixStr)).append("</time>")
            append("<name>").append(xmlEsc(afId)).append("</name>")
            append("<desc>").append(xmlEsc(desc)).append("</desc>")
            appendLine("</wpt>")
        }
        appendLine("</gpx>")
    }

    private fun csvEsc(s: String): String =
        if (s.contains(',') || s.contains('"') || s.contains('\n')) "\"${s.replace("\"", "\"\"")}\"" else s

    private fun xmlEsc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
