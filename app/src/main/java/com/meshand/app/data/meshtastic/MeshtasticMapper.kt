package com.meshand.app.data.meshtastic

import com.meshand.app.domain.PositionAge
import com.meshand.app.domain.model.AltitudeDatum
import com.meshand.app.domain.model.MeshNode
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.NodeInfo
import org.meshtastic.proto.Position
import org.meshtastic.sdk.asNodeInfoUser
import org.meshtastic.sdk.asPosition
import java.time.Instant

/**
 * What a single live mesh packet tells us about its sender. The SDK (0.2.0) merges handshake
 * NodeInfo frames and telemetry into its node map, but not POSITION_APP / NODEINFO_APP packets,
 * nor per-packet SNR/hops/last-heard — so we fold those in ourselves.
 */
data class LiveUpdate(
    val nodeId: Long,
    val heardAt: Instant,
    val snr: Float?,
    val hopsAway: Int?,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val altitude: Int? = null,
    val altitudeDatum: AltitudeDatum = if (altitude != null) AltitudeDatum.MSL else AltitudeDatum.UNKNOWN,
    val shortName: String? = null,
    val longName: String? = null,
    /** GPS fix time (`Position.timestamp`), only sent with the radio's "Timestamp" flag. */
    val fixTime: Instant? = null,
    /** Radio clock time when the packet was built (`Position.time`). */
    val positionTime: Instant? = null,
    val satellites: Int? = null,
    /** Ground speed in m/s (converted once from firmware `Position.ground_speed` km/h!). */
    val groundSpeedMps: Double? = null,
    /** Unconverted firmware ground speed in km/h. */
    val rawGroundSpeedKmh: Double? = null,
    /** Heading over ground in degrees `[0, 360)` (`Position.ground_track * 1e-5`). */
    val groundTrackDeg: Double? = null,
    /** When the latest position packet arrived. */
    val positionHeardAt: Instant? = null,
    /** When the first packet carrying the current coordinates arrived. */
    val positionChangedAt: Instant? = null,
    /** True once a live packet changed the coordinates (not just the first live position). */
    val positionChangeSeen: Boolean = false,
    /** False when the channel truncates coordinates, so GPS jitter can't be seen. */
    val precisePosition: Boolean = true,
) {
    val hasPosition: Boolean get() = latitude != null && longitude != null

    /**
     * Newer packet data wins, EXCEPT an older or untimed position NEVER overwrites a newer valid
     * GPS fixTime. Identical coordinates with a strictly newer valid fixTime are accepted.
     */
    fun mergedWith(newer: LiveUpdate): LiveUpdate {
        val acceptPos = when {
            !newer.hasPosition -> false
            !hasPosition -> true
            fixTime != null && newer.fixTime == null -> false
            fixTime != null && newer.fixTime != null && newer.fixTime.isBefore(fixTime) -> false
            else -> true
        }
        val moved = acceptPos && hasPosition && (newer.latitude != latitude || newer.longitude != longitude)
        return LiveUpdate(
            nodeId = nodeId,
            heardAt = maxOf(heardAt, newer.heardAt),
            snr = newer.snr ?: snr,
            hopsAway = newer.hopsAway ?: hopsAway,
            latitude = if (acceptPos) newer.latitude else latitude,
            longitude = if (acceptPos) newer.longitude else longitude,
            altitude = if (acceptPos) newer.altitude else altitude,
            altitudeDatum = if (acceptPos) newer.altitudeDatum else altitudeDatum,
            shortName = newer.shortName ?: shortName,
            longName = newer.longName ?: longName,
            fixTime = if (acceptPos) newer.fixTime else fixTime,
            positionTime = if (acceptPos) newer.positionTime else positionTime,
            satellites = if (acceptPos) newer.satellites else satellites,
            groundSpeedMps = if (acceptPos) newer.groundSpeedMps else groundSpeedMps,
            rawGroundSpeedKmh = if (acceptPos) newer.rawGroundSpeedKmh else rawGroundSpeedKmh,
            groundTrackDeg = if (acceptPos) newer.groundTrackDeg else groundTrackDeg,
            positionHeardAt = if (acceptPos) newer.positionHeardAt else positionHeardAt,
            positionChangedAt = when {
                !acceptPos -> positionChangedAt
                !hasPosition || moved -> newer.positionChangedAt
                else -> positionChangedAt
            },
            positionChangeSeen = positionChangeSeen || moved,
            precisePosition = if (acceptPos) newer.precisePosition else precisePosition,
        )
    }
}

/**
 * Converts Meshtastic protobuf types (Wire-generated, `org.meshtastic.proto`) into our
 * [MeshNode]. This is the only place that knows the wire representation of node data.
 */
object MeshtasticMapper {

    private const val COORD_SCALE = 1e-7
    const val KMH_TO_MPS = 1.0 / 3.6

    /** Node numbers are uint32 on the wire but surface as a signed Kotlin Int. */
    fun nodeNumToLong(num: Int): Long = num.toLong() and 0xFFFF_FFFFL

    fun toMeshNode(info: NodeInfo, ownNodeNum: Int?): MeshNode {
        val user = info.user
        val position = info.position
        val (alt, datum) = position?.let(::altitudeOf) ?: (null to AltitudeDatum.UNKNOWN)
        val rawKmh = position?.let(::rawGroundSpeedKmhOf)
        return MeshNode(
            id = nodeNumToLong(info.num),
            shortName = user?.short_name?.takeIf { it.isNotBlank() },
            longName = user?.long_name?.takeIf { it.isNotBlank() },
            latitude = position?.let(::latitudeOf),
            longitude = position?.let(::longitudeOf),
            altitude = alt,
            altitudeDatum = datum,
            batteryLevel = info.device_metrics?.battery_level?.takeIf { it >= 0 }
                ?.let { if (it > 100) MeshNode.BATTERY_POWERED else it },
            snr = info.snr.takeIf { info.last_heard != 0 },
            hopsAway = info.hops_away,
            lastSeen = epochSecondsToInstant(info.last_heard),
            isOwnNode = ownNodeNum != null && info.num == ownNodeNum,
            fixTime = position?.timestamp?.let(::epochSecondsToInstant),
            positionTime = position?.time?.let(::epochSecondsToInstant),
            positionReportedAt = position?.takeIf { latitudeOf(it) != null }?.time?.let(::epochSecondsToInstant),
            groundSpeedMps = rawKmh?.let { it * KMH_TO_MPS },
            rawGroundSpeedKmh = rawKmh,
            groundTrackDeg = position?.let(::groundTrackOf),
        )
    }

    /**
     * Firmware sends latitude_i/longitude_i as degrees * 1e7. A missing field or an exact 0
     * means "no fix"; (0,0) is in the Gulf of Guinea and treated as unknown, matching the
     * official clients.
     */
    fun latitudeOf(position: Position): Double? =
        position.latitude_i?.takeIf { it != 0 }?.let { it * COORD_SCALE }
            ?.takeIf { it.isFinite() && it in -90.0..90.0 }

    fun longitudeOf(position: Position): Double? =
        position.longitude_i?.takeIf { it != 0 }?.let { it * COORD_SCALE }
            ?.takeIf { it.isFinite() && it in -180.0..180.0 }

    /** Reads `altitude` (MSL) when populated, else falls back to `altitude_hae` (HAE) with explicit datum. */
    fun altitudeOf(position: Position): Pair<Int?, AltitudeDatum> {
        val msl = position.altitude
        val hae = position.altitude_hae
        return when {
            msl != null && msl != 0 -> msl to AltitudeDatum.MSL
            hae != null -> hae to AltitudeDatum.HAE
            msl == 0 -> 0 to AltitudeDatum.MSL
            else -> null to AltitudeDatum.UNKNOWN
        }
    }

    /** Firmware sends ground_speed as uint32 km/h (NOT m/s!). */
    fun rawGroundSpeedKmhOf(position: Position): Double? =
        position.ground_speed?.let { (it.toLong() and 0xFFFF_FFFFL).toDouble() }

    /** Converts Meshtastic `Position.ground_speed` (km/h) to m/s once at input. */
    fun groundSpeedOf(position: Position): Double? =
        rawGroundSpeedKmhOf(position)?.let { it * KMH_TO_MPS }

    /** Firmware sends ground_track as uint32 degrees * 1e5. */
    fun groundTrackOf(position: Position): Double? =
        position.ground_track?.let { (((it.toLong() and 0xFFFF_FFFFL) * 1e-5) % 360.0 + 360.0) % 360.0 }

    /** `last_heard` / `time` are fixed32 epoch seconds; 0 means unknown. */
    fun epochSecondsToInstant(seconds: Int): Instant? =
        seconds.takeIf { it != 0 }?.let { Instant.ofEpochSecond(it.toLong() and 0xFFFF_FFFFL) }

    /**
     * Extracts sender info from a decoded inbound packet. [receivedAt] is the phone's clock.
     * Returns null for packets with no usable sender.
     */
    fun toLiveUpdate(packet: MeshPacket, receivedAt: Instant): LiveUpdate? {
        if (packet.from == 0) return null
        val position = packet.asPosition()
        val user = packet.asNodeInfoUser()
        val hasPosition = position != null && latitudeOf(position) != null && longitudeOf(position) != null
        val (alt, datum) = position?.let(::altitudeOf) ?: (null to AltitudeDatum.UNKNOWN)
        val rawKmh = position?.let(::rawGroundSpeedKmhOf)
        return LiveUpdate(
            nodeId = nodeNumToLong(packet.from),
            heardAt = receivedAt,
            snr = packet.rx_snr.takeIf { it != 0f },
            hopsAway = hopsAway(packet.hop_start, packet.hop_limit),
            latitude = position?.let(::latitudeOf),
            longitude = position?.let(::longitudeOf),
            altitude = alt,
            altitudeDatum = datum,
            shortName = user?.short_name?.takeIf { it.isNotBlank() },
            longName = user?.long_name?.takeIf { it.isNotBlank() },
            fixTime = position?.timestamp?.let(::epochSecondsToInstant),
            positionTime = position?.time?.let(::epochSecondsToInstant),
            satellites = position?.sats_in_view?.takeIf { it > 0 },
            groundSpeedMps = rawKmh?.let { it * KMH_TO_MPS },
            rawGroundSpeedKmh = rawKmh,
            groundTrackDeg = position?.let(::groundTrackOf),
            positionHeardAt = receivedAt.takeIf { hasPosition },
            positionChangedAt = receivedAt.takeIf { hasPosition },
            precisePosition = position?.precision_bits?.let { it == 0 || it >= 32 } ?: true,
        )
    }

    /** hop_start is only set by firmware >= 2.3; without it hops can't be derived. */
    fun hopsAway(hopStart: Int, hopLimit: Int): Int? =
        if (hopStart > 0 && hopStart >= hopLimit) hopStart - hopLimit else null

    /**
     * Combines the SDK's NodeDB view ([base]) with packets received since connecting ([live]).
     * Never pairs new coordinates with an old node's fixTime, and never lets an older valid
     * fixTime overwrite a newer one.
     */
    fun merge(id: Long, base: MeshNode?, live: LiveUpdate?, ownNodeId: Long?): MeshNode {
        val node = base ?: MeshNode(
            id = id, shortName = null, longName = null, latitude = null, longitude = null,
            altitude = null, batteryLevel = null, snr = null, hopsAway = null, lastSeen = null,
        )
        if (live == null) return node.copy(isOwnNode = ownNodeId != null && id == ownNodeId)

        val acceptLivePos = when {
            !live.hasPosition -> false
            !node.hasPosition -> true
            node.fixTime != null && live.fixTime == null -> false
            node.fixTime != null && live.fixTime != null && live.fixTime.isBefore(node.fixTime) -> false
            else -> true
        }
        val merged = node.copy(
            shortName = live.shortName ?: node.shortName,
            longName = live.longName ?: node.longName,
            latitude = if (acceptLivePos) live.latitude else node.latitude,
            longitude = if (acceptLivePos) live.longitude else node.longitude,
            altitude = if (acceptLivePos) live.altitude else node.altitude,
            altitudeDatum = if (acceptLivePos) live.altitudeDatum else node.altitudeDatum,
            // Never pair accepted new coordinates with the old NodeDB fixTime!
            fixTime = if (acceptLivePos) live.fixTime else node.fixTime,
            positionTime = if (acceptLivePos) live.positionTime else node.positionTime,
            satellites = if (acceptLivePos) live.satellites else node.satellites,
            groundSpeedMps = if (acceptLivePos) live.groundSpeedMps else node.groundSpeedMps,
            rawGroundSpeedKmh = if (acceptLivePos) live.rawGroundSpeedKmh else node.rawGroundSpeedKmh,
            groundTrackDeg = if (acceptLivePos) live.groundTrackDeg else node.groundTrackDeg,
            positionReportedAt = if (acceptLivePos) live.positionHeardAt else node.positionReportedAt,
            positionChangedAt = if (acceptLivePos) positionChangedAt(node, live) else node.positionChangedAt,
            snr = live.snr ?: node.snr,
            hopsAway = live.hopsAway ?: node.hopsAway,
            lastSeen = maxOfNullable(node.lastSeen, live.heardAt),
        )
        return merged.copy(isOwnNode = ownNodeId != null && id == ownNodeId)
    }

    /** Rejects implausible past or far-future GPS solution timestamps (`> +15 s`). */
    fun isPlausibleFixTime(time: Instant?, receivedAt: Instant): Boolean =
        PositionAge.isPlausible(time, receivedAt)

    private fun positionChangedAt(base: MeshNode, live: LiveUpdate): Instant? = when {
        !live.precisePosition -> null
        live.positionChangeSeen || !base.hasPosition -> live.positionChangedAt
        base.latitude != live.latitude || base.longitude != live.longitude -> live.positionChangedAt
        else -> base.positionReportedAt
    }

    private fun maxOfNullable(a: Instant?, b: Instant): Instant = if (a == null || b > a) b else a
}
