package com.meshand.app.domain.geofence

import com.meshand.app.domain.PositionAge
import com.meshand.app.domain.model.MeshNode
import java.time.Duration
import java.time.Instant

data class RosterEntry(
    val airframeId: String,
    val nodeId: Long,
    val tagLabel: String = "",
    val assignmentStartUtc: Instant? = null,
    val assignmentEndUtc: Instant? = null,
    val rosterRev: String = "",
) {
    val nodeIdHex: String get() = "!%08x".format(nodeId)

    fun isActiveAt(whenInstant: Instant): Boolean {
        if (assignmentStartUtc != null && whenInstant.isBefore(assignmentStartUtc)) return false
        if (assignmentEndUtc != null && !whenInstant.isBefore(assignmentEndUtc)) return false
        return true
    }
}

data class ReadinessSnapshot(
    val freshCount: Int,
    val denominator: Int,
    val freshIds: List<String>,
    val staleIds: List<String>,
    val neverSeenIds: List<String>,
    val missingIds: List<String>,
    val rosterLocked: Boolean,
)

/**
 * Issued aircraft roster (`airframe_id ↔ node_id` with optional validity window).
 * Rejects overlapping duplicate assignments so the launch-gate denominator can never lie.
 */
data class FleetRoster(
    val entries: List<RosterEntry>,
    val rosterRev: String,
    val sha256: String = "",
) {
    val airframeIds: List<String> get() = entries.map { it.airframeId }.distinct().sorted()

    fun activeEntriesAt(now: Instant): List<RosterEntry> = entries.filter { it.isActiveAt(now) }

    fun activeEntryForAirframe(airframeId: String, now: Instant): RosterEntry? =
        entries.firstOrNull { it.airframeId == airframeId && it.isActiveAt(now) }

    fun activeAssignmentForNode(nodeId: Long, now: Instant): RosterEntry? =
        entries.firstOrNull { it.nodeId == nodeId && it.isActiveAt(now) }

    fun hasAnyAssignmentForNode(nodeId: Long): Boolean = entries.any { it.nodeId == nodeId }

    fun evaluateReadiness(
        nodes: List<MeshNode>,
        now: Instant,
        freshWindow: Duration = Duration.ofSeconds(120),
    ): ReadinessSnapshot {
        val allAirframes = airframeIds
        val byId = nodes.associateBy { it.id }
        val fresh = ArrayList<String>()
        val stale = ArrayList<String>()
        val neverSeen = ArrayList<String>()

        for (airframeId in allAirframes) {
            val entry = activeEntryForAirframe(airframeId, now)
            if (entry == null) {
                neverSeen.add(airframeId)
                continue
            }
            val node = byId[entry.nodeId]
            val fix = node?.fixTime
            if (node == null || !node.hasPosition || fix == null || !PositionAge.isPlausible(fix, now)) {
                neverSeen.add(airframeId)
                continue
            }
            // Pre-assignment cached GPS cannot satisfy a newly assigned airframe!
            if (!entry.isActiveAt(fix)) {
                neverSeen.add(airframeId)
                continue
            }
            val age = Duration.between(fix, now)
            if (!age.isNegative && age <= freshWindow) {
                fresh.add(airframeId)
            } else {
                stale.add(airframeId)
            }
        }
        return ReadinessSnapshot(
            freshCount = fresh.size,
            denominator = allAirframes.size,
            freshIds = fresh.sorted(),
            staleIds = stale.sorted(),
            neverSeenIds = neverSeen.sorted(),
            missingIds = (stale + neverSeen).sorted(),
            rosterLocked = true,
        )
    }

    fun toCsv(): String = buildString {
        appendLine("airframe_id,node_id,tag_label,assignment_start_utc,assignment_end_utc,roster_rev")
        for (e in entries) {
            append(e.airframeId).append(',')
            append(e.nodeIdHex).append(',')
            append(e.tagLabel).append(',')
            append(e.assignmentStartUtc?.toString().orEmpty()).append(',')
            append(e.assignmentEndUtc?.toString().orEmpty()).append(',')
            appendLine(rosterRev)
        }
    }

    companion object {
        val DEFAULT_TAG_PATTERN: Regex = Regex("^H\\d+$", RegexOption.IGNORE_CASE)

        fun fromLiveTags(
            nodes: List<MeshNode>,
            now: Instant,
            tagPattern: Regex = DEFAULT_TAG_PATTERN,
            freshWindow: Duration = Duration.ofSeconds(120),
            revPrefix: String = "LOCK",
        ): Result<FleetRoster> {
            val matched = LinkedHashMap<String, RosterEntry>()
            val seenNodeIds = HashSet<Long>()
            val candidates = nodes
                .filter { !it.isOwnNode && it.hasPosition }
                .sortedBy { (it.shortName ?: it.longName ?: it.nodeIdHex).uppercase() }

            for (node in candidates) {
                val label = listOfNotNull(node.shortName?.trim(), node.longName?.trim())
                    .firstOrNull { it.isNotEmpty() && tagPattern.matches(it) }
                    ?.uppercase() ?: continue
                val fix = node.fixTime ?: continue
                if (!PositionAge.isPlausible(fix, now)) continue
                val age = Duration.between(fix, now)
                if (age.isNegative || age > freshWindow) continue
                if (node.id in seenNodeIds || label in matched) continue
                seenNodeIds.add(node.id)
                matched[label] = RosterEntry(
                    airframeId = label,
                    nodeId = node.id,
                    tagLabel = label,
                    assignmentStartUtc = now,
                )
            }
            if (matched.isEmpty()) {
                return Result.failure(
                    IllegalArgumentException("No fresh tags matching ${tagPattern.pattern} found to lock"),
                )
            }
            val body = matched.values.sortedBy { it.airframeId }.joinToString("\n") {
                "${it.airframeId},${it.nodeIdHex},${it.tagLabel},${it.assignmentStartUtc},,"
            }
            val csvText = "airframe_id,node_id,tag_label,assignment_start_utc,assignment_end_utc,roster_rev\n$body"
            val sha = GeofenceGpxParser.sha256Hex(csvText.trim())
            val rev = "$revPrefix-${sha.take(8)}"
            val entries = matched.values.sortedBy { it.airframeId }.map { it.copy(rosterRev = rev) }
            return Result.success(FleetRoster(entries, rev, sha))
        }

        fun parseCsv(csvText: String): Result<FleetRoster> = try {
            val normalized = csvText.replace("\r\n", "\n").replace("\r", "\n").trimStart('\uFEFF')
            val lines = normalized.lines().filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
            if (lines.isEmpty()) return Result.failure(IllegalArgumentException("Roster CSV is empty"))

            val header = lines.first().split(',').map { it.trim().lowercase() }
            val afIdx = header.indexOf("airframe_id")
            val nidIdx = header.indexOf("node_id")
            if (afIdx < 0 || nidIdx < 0) {
                return Result.failure(IllegalArgumentException("Roster CSV requires airframe_id and node_id columns"))
            }
            val labelIdx = header.indexOf("tag_label")
            val startIdx = header.indexOf("assignment_start_utc")
            val endIdx = header.indexOf("assignment_end_utc")
            val revIdx = header.indexOf("roster_rev")

            val parsed = ArrayList<RosterEntry>()
            val revs = LinkedHashSet<String>()
            for (lineNum in 1 until lines.size) {
                val cols = lines[lineNum].split(',').map { it.trim() }
                val af = cols.getOrNull(afIdx).orEmpty()
                val rawNid = cols.getOrNull(nidIdx).orEmpty()
                if (af.isEmpty() && rawNid.isEmpty()) continue
                if (af.isEmpty() || rawNid.isEmpty()) {
                    return Result.failure(IllegalArgumentException("Line ${lineNum + 1}: airframe_id and node_id required"))
                }
                val nid = parseNodeId(rawNid)
                    ?: return Result.failure(IllegalArgumentException("Line ${lineNum + 1}: invalid node_id '$rawNid'"))
                val start = cols.getOrNull(startIdx).takeIf { startIdx >= 0 }?.takeIf { it.isNotEmpty() }?.let(Instant::parse)
                val end = cols.getOrNull(endIdx).takeIf { endIdx >= 0 }?.takeIf { it.isNotEmpty() }?.let(Instant::parse)
                if (start != null && end != null && !end.isAfter(start)) {
                    return Result.failure(IllegalArgumentException("Line ${lineNum + 1}: end must be after start"))
                }
                val entryRev = cols.getOrNull(revIdx).takeIf { revIdx >= 0 }.orEmpty()
                if (entryRev.isNotEmpty()) revs.add(entryRev)

                val candidate = RosterEntry(
                    airframeId = af,
                    nodeId = nid,
                    tagLabel = cols.getOrNull(labelIdx).takeIf { labelIdx >= 0 }.orEmpty(),
                    assignmentStartUtc = start,
                    assignmentEndUtc = end,
                    rosterRev = entryRev,
                )
                for (prev in parsed) {
                    if (windowsOverlap(prev, candidate)) {
                        if (prev.airframeId == candidate.airframeId) {
                            return Result.failure(IllegalArgumentException("Overlapping assignment for airframe ${candidate.airframeId}"))
                        }
                        if (prev.nodeId == candidate.nodeId) {
                            return Result.failure(IllegalArgumentException("Overlapping assignment for node ${candidate.nodeIdHex}"))
                        }
                    }
                }
                parsed.add(candidate)
            }
            if (parsed.isEmpty()) return Result.failure(IllegalArgumentException("Roster CSV contains no entries"))
            if (revs.size > 1) {
                return Result.failure(
                    IllegalArgumentException("Roster CSV mixes multiple roster_rev values: ${revs.joinToString(", ")}"),
                )
            }
            val sha = GeofenceGpxParser.sha256Hex(normalized.trim())
            val rev = revs.firstOrNull() ?: sha.take(12)
            Result.success(FleetRoster(parsed, rev, sha))
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("Failed to parse roster CSV: ${e.message}", e))
        }

        private fun parseNodeId(raw: String): Long? {
            val cleaned = raw.trim().removePrefix("!").removePrefix("0x").removePrefix("0X")
            return cleaned.toLongOrNull(16)?.takeIf { it in 1L..0xFFFF_FFFFL }
        }

        private fun windowsOverlap(a: RosterEntry, b: RosterEntry): Boolean {
            val aStart = a.assignmentStartUtc ?: Instant.MIN
            val aEnd = a.assignmentEndUtc ?: Instant.MAX
            val bStart = b.assignmentStartUtc ?: Instant.MIN
            val bEnd = b.assignmentEndUtc ?: Instant.MAX
            return aStart.isBefore(bEnd) && bStart.isBefore(aEnd)
        }
    }
}
