package com.meshand.app.data.flight

import com.meshand.app.data.meshtastic.MeshtasticMapper
import com.meshand.app.domain.flightlog.FlightObservation
import com.meshand.app.domain.flightlog.ObservationSource
import com.meshand.app.domain.geofence.GeofenceBoundary
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum
import org.meshtastic.sdk.asPosition

/**
 * Converts Meshtastic wire packets into transport events and BH-02A [FlightObservation]s.
 *
 * Strictly preserves `Position.timestamp` as the GPS measurement time (never substituting
 * `Position.time` packet send time, cached NodeDB times, or Android receipt time).
 */
object MeshtasticFlightMapper {
    /** 2020-01-01T00:00:00Z — GPS times below this are flagged invalid (uninitialized clock). */
    const val PLAUSIBLE_GPS_EPOCH_SEC = 1_577_836_800L

    fun canonicalNodeId(nodeNum: Int): String =
        "!%08x".format(MeshtasticMapper.nodeNumToLong(nodeNum))

    fun canonicalNodeId(nodeId: Long): String =
        "!%08x".format(nodeId and 0xFFFF_FFFFL)

    fun toPacketReceived(
        packet: MeshPacket,
        connectionToken: String?,
        clientInstanceId: String,
        transportAddress: String?,
        receivedAtUtc: Long,
        elapsedMs: Long,
        isLiveSessionCallback: Boolean,
        bufferedUncertain: Boolean = false,
    ): RadioTransportEvent.PacketReceived? {
        if (packet.from == 0) return null
        val kind = when (packet.decoded?.portnum) {
            PortNum.POSITION_APP -> PacketKind.POSITION
            PortNum.TELEMETRY_APP -> PacketKind.TELEMETRY
            PortNum.NODEINFO_APP -> PacketKind.NODEINFO
            else -> PacketKind.OTHER
        }
        val position = if (kind == PacketKind.POSITION) packet.asPosition() else null
        val gpsFixTimeSec = position?.timestamp?.takeIf { it != 0 }?.let { it.toLong() and 0xFFFF_FFFFL }
        val gpsFixRaw = position?.timestamp?.takeIf { it != 0 }?.let { (it.toLong() and 0xFFFF_FFFFL).toString() }
        val gpsFixInvalid = gpsFixTimeSec != null && gpsFixTimeSec < PLAUSIBLE_GPS_EPOCH_SEC
        val packetSendTimeSec = position?.time?.takeIf { it != 0 }?.let { it.toLong() and 0xFFFF_FFFFL }
        val rxTimeSec = packet.rx_time?.takeIf { it != 0 }?.let { it.toLong() and 0xFFFF_FFFFL }
        val packetId = packet.id.takeIf { it != 0 }?.let { it.toLong() and 0xFFFF_FFFFL }
        val altitude = position?.let { MeshtasticMapper.altitudeOf(it).first }
        return RadioTransportEvent.PacketReceived(
            connectionToken = connectionToken,
            clientInstanceId = clientInstanceId,
            transportAddress = transportAddress,
            packetId = packetId,
            fromNodeId = canonicalNodeId(packet.from),
            kind = kind,
            latitude = position?.let(MeshtasticMapper::latitudeOf),
            longitude = position?.let(MeshtasticMapper::longitudeOf),
            altitude = altitude,
            gpsFixTimeSec = gpsFixTimeSec,
            gpsFixRaw = gpsFixRaw,
            gpsFixTimeInvalid = gpsFixInvalid,
            packetSendTimeSec = packetSendTimeSec,
            rxTimeSec = rxTimeSec,
            groundSpeedMps = position?.let(MeshtasticMapper::groundSpeedOf),
            groundTrackDeg = position?.let(MeshtasticMapper::groundTrackOf),
            precisionBits = position?.precision_bits,
            rxSnr = packet.rx_snr.takeIf { it != 0f },
            hopsAway = MeshtasticMapper.hopsAway(packet.hop_start, packet.hop_limit),
            receivedAtUtc = receivedAtUtc,
            elapsedMs = elapsedMs,
            isLiveSessionCallback = isLiveSessionCallback,
            bufferedUncertain = bufferedUncertain,
        )
    }

    fun toFlightObservation(
        observationId: String,
        waveId: String,
        stationId: String,
        receiverNodeId: String?,
        sessionId: String?,
        event: RadioTransportEvent.PacketReceived,
        boundary: GeofenceBoundary?,
        outsideMarginMeters: Double,
        timeUncertaintyMs: Long = 0L,
        receiptUncertaintyMs: Long = 0L,
        quarantineBuffered: Boolean = false,
    ): FlightObservation {
        val source = when {
            event.kind == PacketKind.TELEMETRY -> ObservationSource.TELEMETRY
            !event.isLiveSessionCallback || event.bufferedUncertain || quarantineBuffered -> ObservationSource.CACHE
            else -> ObservationSource.LIVE
        }
        val measuredAtMs = when {
            event.gpsFixTimeInvalid -> null
            event.gpsFixTimeSec == null -> null
            else -> event.gpsFixTimeSec * 1_000L
        }
        val point = BoundaryClassifier.classifyPoint(
            latitude = event.latitude,
            longitude = event.longitude,
            boundary = boundary,
            outsideMarginMeters = outsideMarginMeters,
        )
        return FlightObservation(
            id = observationId,
            wave = waveId,
            node = event.fromNodeId,
            station = stationId,
            receiver = receiverNodeId,
            session = sessionId,
            measuredAt = measuredAtMs,
            receivedAt = event.receivedAtUtc,
            source = source,
            point = point,
            timeUncertaintyMs = timeUncertaintyMs,
            rawGpsTime = event.gpsFixRaw,
            invalidGpsTime = event.gpsFixTimeInvalid,
            receiptUncertaintyMs = receiptUncertaintyMs,
        )
    }
}
