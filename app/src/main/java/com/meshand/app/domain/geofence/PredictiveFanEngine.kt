package com.meshand.app.domain.geofence

import com.meshand.app.domain.Geo
import com.meshand.app.domain.model.LatLon
import java.time.Duration
import java.time.Instant
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class FanConfig(
    val glideBufferMeters: Double = 250.0,
    val jitterFloorMeters: Double = 20.0,
    val minDirectionalSpeedMps: Double = 1.0,
    val nowCushionFraction: Double = 0.15,
    val bandIntervalMinutes: Int = 2,
)

/**
 * Computes a dead-reckoning predictive search fan from 2–3 out-of-bounds fixes, capped by
 * remaining flight endurance plus an unpowered glide buffer.
 *
 * CRITICAL: All speed and bearing math uses GPS [PositionFix.fixTime], never phone receive time.
 */
object PredictiveFanEngine {
    private const val WEIGHT_NEWEST = 0.7
    private const val WEIGHT_PREVIOUS = 0.3
    private const val BLEND_POS_WEIGHT = 0.65
    private const val BLEND_TEL_WEIGHT = 0.35
    private const val TWO_FIX_BASE_HALF_ANGLE_DEG = 25.0
    private const val THREE_FIX_BASE_HALF_ANGLE_DEG = 15.0
    private const val MIN_HALF_ANGLE_DEG = 15.0
    private const val MAX_HALF_ANGLE_DEG = 60.0
    private const val SINGLE_FIX_MIN_HALF_ANGLE_DEG = 35.0
    private const val SINGLE_FIX_MAX_HALF_ANGLE_DEG = 55.0
    private const val MAX_BAND_CLEARANCE_METERS = 20.0

    fun compute(
        nodeId: Long,
        outsideFixes: List<PositionFix>,
        endurance: FlightEnduranceTracker,
        now: Instant,
        config: FanConfig = FanConfig(),
    ): PredictiveFan? {
        val timedRecent = deduplicateByFixTime(outsideFixes).takeLast(3)

        val speedMps: Double
        val bearingDeg: Double?
        val headingDeltaDeg: Double
        val lastDispMeters: Double
        val speedRatioDelta: Double
        val apexFix: PositionFix
        val apexTime: Instant
        val fixCount: Int

        if (timedRecent.size >= 2) {
            // Case 1: 2–3 outside fixes with strictly increasing GPS fixTime.
            val vPos: Double
            if (timedRecent.size == 2) {
                val p1 = timedRecent[0]
                val p2 = timedRecent[1]
                val dt12 = elapsedSeconds(p1.fixTime!!, p2.fixTime!!)
                if (dt12 <= 0.0) return null
                val d12 = Geo.distanceMeters(p1.latitude, p1.longitude, p2.latitude, p2.longitude)
                vPos = d12 / dt12
                bearingDeg = Geo.bearingDegrees(p1.latitude, p1.longitude, p2.latitude, p2.longitude)
                headingDeltaDeg = 0.0
                lastDispMeters = d12
                speedRatioDelta = 0.0
                fixCount = 2
            } else {
                val p1 = timedRecent[0]
                val p2 = timedRecent[1]
                val p3 = timedRecent[2]
                val dt12 = elapsedSeconds(p1.fixTime!!, p2.fixTime!!)
                val dt23 = elapsedSeconds(p2.fixTime, p3.fixTime!!)
                if (dt12 <= 0.0 || dt23 <= 0.0) return null
                val d12 = Geo.distanceMeters(p1.latitude, p1.longitude, p2.latitude, p2.longitude)
                val d23 = Geo.distanceMeters(p2.latitude, p2.longitude, p3.latitude, p3.longitude)
                val v1 = d12 / dt12
                val v2 = d23 / dt23
                val b1 = Geo.bearingDegrees(p1.latitude, p1.longitude, p2.latitude, p2.longitude)
                val b2 = Geo.bearingDegrees(p2.latitude, p2.longitude, p3.latitude, p3.longitude)
                vPos = WEIGHT_NEWEST * v2 + WEIGHT_PREVIOUS * v1
                bearingDeg = Geo.weightedBearingDegrees(b2, WEIGHT_NEWEST, b1, WEIGHT_PREVIOUS)
                headingDeltaDeg = abs(Geo.shortestAngleDeltaDegrees(b1, b2))
                lastDispMeters = d23
                val maxLegSpeed = max(v1, v2)
                speedRatioDelta = if (maxLegSpeed > 0.1) abs(v2 - v1) / maxLegSpeed else 0.0
                fixCount = 3
            }
            val vTel = telemetrySpeedOf(timedRecent)
            speedMps = if (vTel != null && vPos >= config.minDirectionalSpeedMps) {
                BLEND_POS_WEIGHT * vPos + BLEND_TEL_WEIGHT * vTel
            } else {
                vPos
            }
            apexFix = timedRecent.last()
            apexTime = apexFix.fixTime!!
        } else {
            val distinctRecent = deduplicateByPosition(outsideFixes).takeLast(3)
            val vTel = telemetrySpeedOf(distinctRecent)
            if (distinctRecent.size >= 2 && vTel != null) {
                // Case 2: 2–3 outside fixes without valid fixTime, but carrying telemetry speed.
                // Bearing comes from coordinates; speed comes strictly from telemetry (never receivedAt).
                if (distinctRecent.size == 2) {
                    val p1 = distinctRecent[0]
                    val p2 = distinctRecent[1]
                    val d12 = Geo.distanceMeters(p1.latitude, p1.longitude, p2.latitude, p2.longitude)
                    lastDispMeters = d12
                    bearingDeg = if (d12 >= config.jitterFloorMeters) {
                        Geo.bearingDegrees(p1.latitude, p1.longitude, p2.latitude, p2.longitude)
                    } else {
                        p2.groundTrackDeg ?: p1.groundTrackDeg
                    }
                    headingDeltaDeg = 0.0
                    speedRatioDelta = 0.0
                    fixCount = 2
                } else {
                    val p1 = distinctRecent[0]
                    val p2 = distinctRecent[1]
                    val p3 = distinctRecent[2]
                    val d23 = Geo.distanceMeters(p2.latitude, p2.longitude, p3.latitude, p3.longitude)
                    lastDispMeters = d23
                    if (d23 >= config.jitterFloorMeters) {
                        val b1 = Geo.bearingDegrees(p1.latitude, p1.longitude, p2.latitude, p2.longitude)
                        val b2 = Geo.bearingDegrees(p2.latitude, p2.longitude, p3.latitude, p3.longitude)
                        bearingDeg = Geo.weightedBearingDegrees(b2, WEIGHT_NEWEST, b1, WEIGHT_PREVIOUS)
                        headingDeltaDeg = abs(Geo.shortestAngleDeltaDegrees(b1, b2))
                    } else {
                        bearingDeg = p3.groundTrackDeg ?: p2.groundTrackDeg
                        headingDeltaDeg = 0.0
                    }
                    speedRatioDelta = 0.0
                    fixCount = 3
                }
                speedMps = vTel
                apexFix = distinctRecent.last()
                apexTime = apexFix.fixTime ?: apexFix.receivedAt
            } else {
                // Case 3: Single outside fix with telemetry ground speed AND ground track.
                val latest = outsideFixes.lastOrNull() ?: return null
                val latestSpeed = latest.groundSpeedMps ?: return null
                val latestTrack = latest.groundTrackDeg ?: return null
                if (latestSpeed < config.minDirectionalSpeedMps) return null
                speedMps = latestSpeed
                bearingDeg = latestTrack
                headingDeltaDeg = 0.0
                lastDispMeters = config.jitterFloorMeters
                speedRatioDelta = 0.0
                apexFix = latest
                apexTime = latest.fixTime ?: latest.receivedAt
                fixCount = 1
            }
        }

        val shape = if (fixCount == 1) {
            val slowExtra = if (speedMps < 8.0) {
                ((8.0 - speedMps) / 7.0).coerceIn(0.0, 1.0) * 20.0
            } else {
                0.0
            }
            val halfAngle = (SINGLE_FIX_MIN_HALF_ANGLE_DEG + slowExtra)
                .coerceIn(SINGLE_FIX_MIN_HALF_ANGLE_DEG, SINGLE_FIX_MAX_HALF_ANGLE_DEG)
            FanShape.Cone(bearingDeg!!, halfAngle)
        } else if (bearingDeg == null || lastDispMeters < config.jitterFloorMeters || speedMps < config.minDirectionalSpeedMps) {
            FanShape.Circle
        } else {
            val baseHalfAngle = if (fixCount == 2) TWO_FIX_BASE_HALF_ANGLE_DEG else THREE_FIX_BASE_HALF_ANGLE_DEG
            val turnExtra = if (headingDeltaDeg > 15.0) {
                ((headingDeltaDeg - 15.0) / 45.0).coerceIn(0.0, 1.0) * 32.0
            } else {
                0.0
            }
            val slowExtra = if (speedMps < 8.0) {
                ((8.0 - speedMps) / 7.0).coerceIn(0.0, 1.0) * 25.0
            } else {
                0.0
            }
            val speedVarExtra = if (speedRatioDelta > 0.35) {
                ((speedRatioDelta - 0.35) / 0.65).coerceIn(0.0, 1.0) * 10.0
            } else {
                0.0
            }
            val halfAngle = (baseHalfAngle + turnExtra + slowExtra + speedVarExtra)
                .coerceIn(MIN_HALF_ANGLE_DEG, MAX_HALF_ANGLE_DEG)
            FanShape.Cone(bearingDeg, halfAngle)
        }

        // Anchor R_max to remaining endurance at the apex fix time so it remains stable between packets.
        val tRemFromFix = endurance.remainingSeconds(nodeId, apexTime)
        val tRemAtNow = endurance.remainingSeconds(nodeId, now)
        val isFrozen = endurance.stateOf(nodeId, now).isFrozen

        val elapsedSinceFix = max(0.0, elapsedSeconds(apexTime, now))
        val elapsedPowered = min(elapsedSinceFix, tRemFromFix)

        val maxRadiusMeters = (speedMps * tRemFromFix) + config.glideBufferMeters
        val nowRadiusMeters = min(maxRadiusMeters, speedMps * elapsedPowered)
        val nowInnerRadiusMeters = max(0.0, nowRadiusMeters * (1.0 - config.nowCushionFraction))
        val nowOuterRadiusMeters = min(maxRadiusMeters, nowRadiusMeters * (1.0 + config.nowCushionFraction))

        val tofBands = buildList {
            if (speedMps > 0.0 && config.bandIntervalMinutes > 0) {
                var minutes = config.bandIntervalMinutes
                while (minutes * 60.0 < tRemFromFix) {
                    val r = speedMps * (minutes * 60.0)
                    if (r >= maxRadiusMeters - MAX_BAND_CLEARANCE_METERS) break
                    add(TofBand(minutesFromFix = minutes, radiusMeters = r, label = "+${minutes}m"))
                    minutes += config.bandIntervalMinutes
                }
            }
        }

        return PredictiveFan(
            nodeId = nodeId,
            apex = LatLon(apexFix.latitude, apexFix.longitude),
            apexTime = apexTime,
            computedAt = now,
            shape = shape,
            groundSpeedMps = speedMps,
            headingDeltaDeg = headingDeltaDeg,
            maxRadiusMeters = maxRadiusMeters,
            nowRadiusMeters = nowRadiusMeters,
            nowInnerRadiusMeters = nowInnerRadiusMeters,
            nowOuterRadiusMeters = nowOuterRadiusMeters,
            remainingSecondsAtNow = tRemAtNow,
            isFrozen = isFrozen,
            tofBands = tofBands,
        )
    }

    private fun telemetrySpeedOf(fixes: List<PositionFix>): Double? {
        val speeds = fixes.mapNotNull { it.groundSpeedMps }
        return when (speeds.size) {
            0 -> null
            1 -> speeds.last()
            else -> WEIGHT_NEWEST * speeds.last() + WEIGHT_PREVIOUS * speeds[speeds.size - 2]
        }
    }

    private fun deduplicateByPosition(fixes: List<PositionFix>): List<PositionFix> {
        val result = ArrayList<PositionFix>(fixes.size)
        for (fix in fixes) {
            val last = result.lastOrNull()
            if (last == null || fix.latitude != last.latitude || fix.longitude != last.longitude) {
                result.add(fix)
            } else {
                // Keep the latest fix at the same coordinates so fresher telemetry is retained.
                result[result.lastIndex] = fix
            }
        }
        return result
    }

    private fun deduplicateByFixTime(fixes: List<PositionFix>): List<PositionFix> {
        val sorted = fixes.filter { it.fixTime != null }.sortedBy { it.fixTime }
        val result = ArrayList<PositionFix>(sorted.size)
        for (fix in sorted) {
            val last = result.lastOrNull()
            if (last == null || fix.fixTime!!.isAfter(last.fixTime)) {
                result.add(fix)
            }
        }
        return result
    }

    private fun elapsedSeconds(from: Instant, to: Instant): Double =
        Duration.between(from, to).toMillis() / 1000.0
}
