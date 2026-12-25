package com.meshand.app.domain.geofence

import com.meshand.app.domain.Geo
import java.time.Duration
import java.time.Instant
import kotlin.math.max

/** Persisted snapshot of a single tag's active flight launch clock. */
data class SavedLaunchTimer(
    val nodeId: Long,
    val launchTime: Instant,
    val autoTriggered: Boolean,
    val totalSeconds: Long? = null,
)

/**
 * Tracks per-tag flight endurance budgets and launch timestamps.
 *
 * Auto-launches when ground speed (in m/s, already converted from firmware km/h) meets
 * [takeoffSpeedThresholdMps]. Supports manual launch, reset, and restart persistence.
 */
class FlightEnduranceTracker(
    var defaultEnduranceSeconds: Long = DEFAULT_ENDURANCE_SECONDS,
    var takeoffSpeedThresholdMps: Double = DEFAULT_TAKEOFF_SPEED_MPS,
) {
    private data class TagTimer(
        val lastTimedFix: PositionFix? = null,
        val launchTime: Instant? = null,
        val autoTriggered: Boolean = false,
    )

    private val timers = HashMap<Long, TagTimer>()
    private val perTagEnduranceSeconds = HashMap<Long, Long>()

    fun setTagEnduranceSeconds(nodeId: Long, totalSeconds: Long?) {
        if (totalSeconds == null) {
            perTagEnduranceSeconds.remove(nodeId)
        } else {
            require(totalSeconds >= 0L) { "Endurance must be non-negative" }
            perTagEnduranceSeconds[nodeId] = totalSeconds
        }
    }

    fun enduranceSecondsFor(nodeId: Long): Long =
        perTagEnduranceSeconds[nodeId] ?: defaultEnduranceSeconds

    /**
     * Ingests a position fix. Auto-launch triggers when either:
     *  - telemetry [PositionFix.groundSpeedMps] meets [takeoffSpeedThresholdMps], OR
     *  - speed derived strictly from GPS [PositionFix.fixTime] meets [takeoffSpeedThresholdMps].
     * Never derives speed from [PositionFix.receivedAt].
     */
    fun onFix(fix: PositionFix): Boolean {
        val current = timers[fix.nodeId] ?: TagTimer()
        val prev = current.lastTimedFix
        val fixTime = fix.fixTime

        // Reject out-of-order / duplicate GPS fixes BEFORE evaluating auto-launch speed!
        if (fixTime != null && prev?.fixTime != null && !fixTime.isAfter(prev.fixTime)) {
            return false
        }

        var launchTime = current.launchTime
        var autoTriggered = current.autoTriggered
        var launchedNow = false

        if (launchTime == null && fix.groundSpeedMps != null && fix.groundSpeedMps >= takeoffSpeedThresholdMps) {
            launchTime = fixTime ?: fix.receivedAt
            autoTriggered = true
            launchedNow = true
        }

        if (fixTime == null) {
            if (launchTime != current.launchTime) {
                timers[fix.nodeId] = current.copy(launchTime = launchTime, autoTriggered = autoTriggered)
            }
            return launchedNow
        }

        if (launchTime == null && prev?.fixTime != null) {
            val dtSec = Duration.between(prev.fixTime, fixTime).toMillis() / 1000.0
            if (dtSec > 0.0) {
                val dist = Geo.distanceMeters(prev.latitude, prev.longitude, fix.latitude, fix.longitude)
                val speedMps = dist / dtSec
                if (speedMps >= takeoffSpeedThresholdMps) {
                    launchTime = fixTime
                    autoTriggered = true
                    launchedNow = true
                }
            }
        }
        timers[fix.nodeId] = TagTimer(
            lastTimedFix = fix,
            launchTime = launchTime,
            autoTriggered = autoTriggered,
        )
        return launchedNow
    }

    fun manualLaunch(nodeId: Long, now: Instant) {
        val current = timers[nodeId] ?: TagTimer()
        timers[nodeId] = current.copy(launchTime = now, autoTriggered = false)
    }

    fun resetTimer(nodeId: Long) {
        val current = timers[nodeId] ?: return
        timers[nodeId] = current.copy(launchTime = null, autoTriggered = false)
    }

    /** Export active launch timestamps so they survive app/tablet restarts. */
    fun exportLaunchTimers(): List<SavedLaunchTimer> = timers.mapNotNull { (nodeId, timer) ->
        timer.launchTime?.let {
            SavedLaunchTimer(
                nodeId = nodeId,
                launchTime = it,
                autoTriggered = timer.autoTriggered,
                totalSeconds = perTagEnduranceSeconds[nodeId],
            )
        }
    }.sortedBy { it.nodeId }

    /** Restore persisted launch timestamps on startup (preserves remaining endurance accurately!). */
    fun restoreLaunchTimers(saved: List<SavedLaunchTimer>) {
        for (item in saved) {
            val current = timers[item.nodeId] ?: TagTimer()
            if (current.launchTime == null || item.launchTime.isBefore(current.launchTime)) {
                timers[item.nodeId] = current.copy(
                    launchTime = item.launchTime,
                    autoTriggered = item.autoTriggered,
                )
            }
            item.totalSeconds?.let { perTagEnduranceSeconds[item.nodeId] = it }
        }
    }

    /** Remaining endurance in seconds at [at]: `max(0, T_total - (at - t_launch))`. */
    fun remainingSeconds(nodeId: Long, at: Instant): Double {
        val total = enduranceSecondsFor(nodeId).toDouble()
        val launch = timers[nodeId]?.launchTime ?: return total
        val elapsedSec = Duration.between(launch, at).toMillis() / 1000.0
        return max(0.0, total - elapsedSec)
    }

    fun stateOf(nodeId: Long, now: Instant): FlightEnduranceState {
        val timer = timers[nodeId]
        val total = enduranceSecondsFor(nodeId)
        val rem = remainingSeconds(nodeId, now)
        val frozen = timer?.launchTime != null && rem <= 0.0
        return FlightEnduranceState(
            nodeId = nodeId,
            totalSeconds = total,
            launchTime = timer?.launchTime,
            remainingSeconds = rem,
            isFrozen = frozen,
            autoTriggered = timer?.autoTriggered == true,
        )
    }

    fun trackedNodeIds(): Set<Long> = HashSet(timers.keys)

    companion object {
        const val DEFAULT_ENDURANCE_SECONDS = 1800L // 30 min default matching RC flight profile
        const val DEFAULT_TAKEOFF_SPEED_MPS = 12.0
    }
}
