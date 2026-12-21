package com.meshand.app.domain.geofence

import com.meshand.app.domain.Geo
import java.time.Duration
import java.time.Instant
import kotlin.math.max

/**
 * Tracks per-tag flight endurance budgets and launch timestamps.
 *
 * Auto-launches when ground speed derived strictly from GPS [PositionFix.fixTime] exceeds
 * [takeoffSpeedThresholdMps]. Supports manual launch and reset per tag.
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
    fun onFix(fix: PositionFix) {
        val current = timers[fix.nodeId] ?: TagTimer()
        var launchTime = current.launchTime
        var autoTriggered = current.autoTriggered

        if (launchTime == null && fix.groundSpeedMps != null && fix.groundSpeedMps >= takeoffSpeedThresholdMps) {
            launchTime = fix.fixTime ?: fix.receivedAt
            autoTriggered = true
        }

        val fixTime = fix.fixTime
        if (fixTime == null) {
            if (launchTime != current.launchTime) {
                timers[fix.nodeId] = current.copy(launchTime = launchTime, autoTriggered = autoTriggered)
            }
            return
        }

        val prev = current.lastTimedFix
        if (prev != null && prev.fixTime != null && !fixTime.isAfter(prev.fixTime)) {
            if (launchTime != current.launchTime) {
                timers[fix.nodeId] = current.copy(launchTime = launchTime, autoTriggered = autoTriggered)
            }
            return
        }

        if (launchTime == null && prev?.fixTime != null) {
            val dtSec = Duration.between(prev.fixTime, fixTime).toMillis() / 1000.0
            if (dtSec > 0.0) {
                val dist = Geo.distanceMeters(prev.latitude, prev.longitude, fix.latitude, fix.longitude)
                val speedMps = dist / dtSec
                if (speedMps >= takeoffSpeedThresholdMps) {
                    launchTime = fixTime
                    autoTriggered = true
                }
            }
        }
        timers[fix.nodeId] = TagTimer(
            lastTimedFix = fix,
            launchTime = launchTime,
            autoTriggered = autoTriggered,
        )
    }

    fun manualLaunch(nodeId: Long, now: Instant) {
        val current = timers[nodeId] ?: TagTimer()
        timers[nodeId] = current.copy(launchTime = now, autoTriggered = false)
    }

    fun resetTimer(nodeId: Long) {
        val current = timers[nodeId] ?: return
        timers[nodeId] = current.copy(launchTime = null, autoTriggered = false)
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
        const val DEFAULT_ENDURANCE_SECONDS = 600L
        const val DEFAULT_TAKEOFF_SPEED_MPS = 12.0
    }
}
