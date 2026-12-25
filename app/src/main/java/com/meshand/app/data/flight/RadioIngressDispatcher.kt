package com.meshand.app.data.flight

import com.meshand.app.domain.geofence.PositionFix
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import java.time.Instant

/**
 * Single-ingress fan-out from one [RadioSessionSource] to:
 * 1) [FlightLogController] (raw transport/session/packet/cache events with original tokens)
 * 2) Optional legacy position fix consumer (single collector, never competing on NodeRepository's channel).
 */
class RadioIngressDispatcher(
    private val source: RadioSessionSource,
    private val flightSink: (RadioTransportEvent) -> Unit,
    private val legacyFixSink: ((PositionFix) -> Unit)? = null,
) {
    private val listener: (RadioTransportEvent) -> Unit = { event ->
        flightSink(event)
        if (legacyFixSink != null && event is RadioTransportEvent.PacketReceived &&
            event.kind == PacketKind.POSITION && event.isLiveSessionCallback &&
            event.latitude != null && event.longitude != null
        ) {
            val nodeId = event.fromNodeId.removePrefix("!").toLongOrNull(16)
            if (nodeId != null) {
                legacyFixSink.invoke(
                    PositionFix(
                        nodeId = nodeId,
                        latitude = event.latitude,
                        longitude = event.longitude,
                        altitude = event.altitude,
                        fixTime = event.gpsFixTimeSec?.takeIf { !event.gpsFixTimeInvalid }?.let(Instant::ofEpochSecond),
                        receivedAt = Instant.ofEpochMilli(event.receivedAtUtc),
                        groundSpeedMps = event.groundSpeedMps,
                        groundTrackDeg = event.groundTrackDeg,
                    ),
                )
            }
        }
    }

    @Volatile
    private var started = false

    fun start() {
        if (started) return
        started = true
        source.addListener(listener)
    }

    fun stop() {
        if (!started) return
        started = false
        source.removeListener(listener)
    }
}

/** Convenience single-consumer queue adapter for JVM tests of legacy flow forwarding. */
class SingleConsumerFixQueue {
    private val channel = Channel<PositionFix>(capacity = Channel.UNLIMITED)
    val fixes: Flow<PositionFix> = channel.receiveAsFlow()
    fun offer(fix: PositionFix): Boolean = channel.trySend(fix).isSuccess
}
