package com.meshand.app.data.flight

import java.util.concurrent.atomic.AtomicLong

/**
 * Immutable provenance handle captured when a verified/connected transport transition occurs.
 * Delayed callbacks retain their original handle even if the SDK reuses the same [RadioClient].
 */
class ConnectionHandle(
    val token: String,
    val clientInstanceId: String,
    val transportAddress: String,
    val connectedAtUtc: Long,
    val connectedAtElapsedMs: Long,
) {
    @Volatile
    var retired: Boolean = false
        internal set
}

data class CapturedPacket(
    val handle: ConnectionHandle?,
    val isLiveSessionCallback: Boolean,
    val bufferedUncertain: Boolean,
)

/**
 * Tracks immutable per-connection handles and quarantines pre-connect or ambiguous buffered
 * packets (including missing or quantized `rx_time` during the post-connect drain window).
 */
class RadioIngressTracker(
    private val clientInstanceId: String,
    private val transportAddress: String,
    private val postConnectDrainWindowMs: Long = DEFAULT_DRAIN_WINDOW_MS,
) {
    @Volatile
    private var currentHandle: ConnectionHandle? = null

    fun activeHandle(): ConnectionHandle? = currentHandle?.takeUnless { it.retired }

    fun onConnected(connectedAtUtc: Long, connectedAtElapsedMs: Long): ConnectionHandle {
        currentHandle?.let { it.retired = true }
        val token = "conn-${globalConnectionSeq.incrementAndGet()}"
        val handle = ConnectionHandle(
            token = token,
            clientInstanceId = clientInstanceId,
            transportAddress = transportAddress,
            connectedAtUtc = connectedAtUtc,
            connectedAtElapsedMs = connectedAtElapsedMs,
        )
        currentHandle = handle
        return handle
    }

    fun retire(handle: ConnectionHandle): Boolean {
        if (handle.retired) return false
        handle.retired = true
        if (currentHandle === handle) {
            currentHandle = null
        }
        return true
    }

    fun retireActive(): ConnectionHandle? {
        val old = currentHandle ?: return null
        currentHandle = null
        old.retired = true
        return old
    }

    /** Captures provenance using the currently active handle at ingress time. */
    fun capturePacket(
        rxTimeSec: Long?,
        gpsFixTimeSec: Long?,
        elapsedMs: Long,
    ): CapturedPacket = classifyPacket(currentHandle, rxTimeSec, gpsFixTimeSec, elapsedMs)

    /** Classifies a packet against the immutable [handle] captured when its callback was registered. */
    fun classifyPacket(
        handle: ConnectionHandle?,
        rxTimeSec: Long?,
        gpsFixTimeSec: Long?,
        elapsedMs: Long,
    ): CapturedPacket {
        if (handle == null) {
            return CapturedPacket(handle = null, isLiveSessionCallback = false, bufferedUncertain = true)
        }
        if (handle.retired) {
            return CapturedPacket(handle = handle, isLiveSessionCallback = true, bufferedUncertain = true)
        }
        val bufferedUncertain = isBufferedUncertain(handle, rxTimeSec, gpsFixTimeSec, elapsedMs)
        return CapturedPacket(
            handle = handle,
            isLiveSessionCallback = true,
            bufferedUncertain = bufferedUncertain,
        )
    }

    private fun isBufferedUncertain(
        handle: ConnectionHandle,
        rxTimeSec: Long?,
        gpsFixTimeSec: Long?,
        elapsedMs: Long,
    ): Boolean {
        if (rxTimeSec != null) {
            val rxMs = rxTimeSec * 1_000L
            // Definitely received before this connection (even accounting for 1 s truncation).
            if (rxMs + 1_000L <= handle.connectedAtUtc) return true
            // Ambiguous second boundary paired with a GPS fix taken before connect.
            if (rxMs <= handle.connectedAtUtc && gpsFixTimeSec != null && gpsFixTimeSec * 1_000L < handle.connectedAtUtc) {
                return true
            }
            return false
        }
        // Missing rx_time: quarantine pre-connect fixes and anything arriving inside the initial drain window.
        if (gpsFixTimeSec != null && gpsFixTimeSec * 1_000L < handle.connectedAtUtc) return true
        return (elapsedMs - handle.connectedAtElapsedMs) < postConnectDrainWindowMs
    }

    companion object {
        const val DEFAULT_DRAIN_WINDOW_MS = 1_500L
        private val globalConnectionSeq = AtomicLong(0L)
    }
}
