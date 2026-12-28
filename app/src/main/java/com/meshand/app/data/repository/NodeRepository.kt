package com.meshand.app.data.repository

import android.util.Log
import com.meshand.app.data.meshtastic.LiveUpdate
import com.meshand.app.data.meshtastic.MeshtasticClient
import com.meshand.app.data.meshtastic.MeshtasticMapper
import com.meshand.app.data.storage.LocalStore
import com.meshand.app.domain.PositionAge
import com.meshand.app.domain.TeamRules
import com.meshand.app.domain.geofence.PositionFix
import com.meshand.app.domain.model.MeshNode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum
import java.time.Instant

private const val TAG = "Bloodhound"

data class PipelineStats(
    val received: Long = 0,
    val accepted: Long = 0,
    val rejected: Long = 0,
    val dropped: Long = 0,
    val journalWriteFailures: Long = 0,
)

/**
 * Maintains the app's live node list for the current radio session.
 *
 * Uses a NON-DROPPING unbounded [Channel] for validated [PositionFix] events so a temporarily
 * stalled geofence/UI consumer can never silently drop an exit observation, and persists every
 * raw position observation (accepted + rejected) to the durable journal before dispatch.
 */
class NodeRepository(
    client: MeshtasticClient,
    scope: CoroutineScope,
    private val store: LocalStore? = null,
) {
    private val ownRadio = MutableStateFlow<MeshNode?>(null)
    private val liveUpdates = MutableStateFlow<Map<Long, LiveUpdate>>(emptyMap())
    private val _ownNodeId = MutableStateFlow<Long?>(null)
    val ownNodeId: StateFlow<Long?> = _ownNodeId.asStateFlow()

    private val _pipelineStats = MutableStateFlow(PipelineStats())
    val pipelineStats: StateFlow<PipelineStats> = _pipelineStats.asStateFlow()

    // Non-dropping queue! Replaces lossy MutableSharedFlow(extraBufferCapacity=64).tryEmit().
    private val positionFixChannel = Channel<PositionFix>(capacity = Channel.UNLIMITED)

    // Dedicated single-writer async journal queue so packet processing never blocks on disk I/O.
    private val journalChannel = Channel<String>(capacity = Channel.UNLIMITED)

    /** Validated live position fixes (guaranteed non-dropping delivery in arrival order). */
    val positionFixes: Flow<PositionFix> = positionFixChannel.receiveAsFlow()

    /** All known nodes, most recently heard first. */
    val nodes: StateFlow<List<MeshNode>> =
        combine(ownRadio, liveUpdates, _ownNodeId) { radio, live, own ->
            val base = radio?.let { mapOf(it.id to it) }.orEmpty()
            (base.keys + live.keys).map { id -> MeshtasticMapper.merge(id, base[id], live[id], own) }
                .sortedWith(compareByDescending<MeshNode> { it.isOwnNode }.thenByDescending { it.lastSeen })
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    /**
     * [nodes] minus anyone not heard within [TeamRules.ACTIVE_WINDOW] (own radio always kept).
     * Re-evaluated every minute, since nodes age out without any new data arriving.
     */
    val activeNodes: StateFlow<List<MeshNode>> =
        combine(nodes, minuteTicker()) { all, now -> TeamRules.activeNodes(all, now) }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private fun minuteTicker() = flow {
        while (true) {
            emit(Instant.now())
            delay(60_000)
        }
    }

    init {
        if (store != null) {
            scope.launch(Dispatchers.IO) {
                for (line in journalChannel) {
                    if (!store.appendLine(LocalStore.PACKETS_JOURNAL_FILE, line)) {
                        _pipelineStats.update { it.copy(journalWriteFailures = it.journalWriteFailures + 1) }
                    }
                }
            }
        }
        scope.launch {
            var lastRadioAddress: String? = null
            client.activeRadio.collect { radio ->
                if (radio != null && lastRadioAddress != null && radio.address != lastRadioAddress) {
                    Log.i(TAG, "Different radio selected; clearing node list")
                    ownRadio.value = null
                    liveUpdates.value = emptyMap()
                    _ownNodeId.value = null
                }
                if (radio != null) lastRadioAddress = radio.address
            }
        }
        scope.launch {
            client.session.collectLatest { session ->
                // The radio's peer cache mixes networks. Only the local receiver may come from the SDK.
                session?.ownNode?.collect { info ->
                    if (info != null && client.isPrivateSession(session)) {
                        _ownNodeId.value = MeshtasticMapper.nodeNumToLong(info.num)
                        ownRadio.value = MeshtasticMapper.toMeshNode(info, ownNodeNum = info.num)
                    }
                }
            }
        }
    }

    /** Single-ingress entry point for live mesh packets from [MeshtasticClient]. */
    fun ingestLivePacket(packet: MeshPacket, rxNow: Instant = Instant.now()) {
        val update = try {
            MeshtasticMapper.toLiveUpdate(packet, rxNow)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse packet from 0x${packet.from.toUInt().toString(16)}", e)
            null
        } ?: return

        if (update.hasPosition) {
            val rejectReason = validatePositionTimestamp(update.fixTime, rxNow)
            // Enqueue for durable async IO persistence so evidence survives restarts without blocking!
            enqueueJournalLine(update, rejectReason)

            if (rejectReason.isNotEmpty()) {
                Log.w(
                    TAG,
                    "Rejected position !%08x reason=%s fixTime=%s rx=%s".format(
                        update.nodeId, rejectReason, update.fixTime, update.heardAt,
                    ),
                )
                _pipelineStats.update { it.copy(received = it.received + 1, rejected = it.rejected + 1) }
                // Still merge non-position fields (lastSeen/snr/hops) WITHOUT updating coordinates!
                val nonPos = update.copy(
                    latitude = null,
                    longitude = null,
                    altitude = null,
                    fixTime = null,
                    positionTime = null,
                    positionHeardAt = null,
                    positionChangedAt = null,
                )
                liveUpdates.update { cur ->
                    cur + (nonPos.nodeId to (cur[nonPos.nodeId]?.mergedWith(nonPos) ?: nonPos))
                }
                return
            }

            val fix = PositionFix(
                nodeId = update.nodeId,
                latitude = update.latitude!!,
                longitude = update.longitude!!,
                altitude = update.altitude,
                fixTime = update.fixTime,
                receivedAt = update.heardAt,
                groundSpeedMps = update.groundSpeedMps,
                groundTrackDeg = update.groundTrackDeg,
                altitudeDatum = update.altitudeDatum,
                rawGroundSpeedKmh = update.rawGroundSpeedKmh,
            )
            // Merge FIRST with unified fixTime guard, then emit on non-dropping channel.
            liveUpdates.update { cur ->
                cur + (update.nodeId to (cur[update.nodeId]?.mergedWith(update) ?: update))
            }
            val sendRes = positionFixChannel.trySend(fix)
            if (sendRes.isSuccess) {
                _pipelineStats.update { it.copy(received = it.received + 1, accepted = it.accepted + 1) }
            } else {
                Log.e(TAG, "CRITICAL: positionFixChannel rejected fix for !%08x".format(update.nodeId))
                _pipelineStats.update {
                    it.copy(received = it.received + 1, dropped = it.dropped + 1)
                }
            }
        } else if (packet.decoded?.portnum == PortNum.POSITION_APP) {
            Log.i(TAG, "Position packet without coordinates from !%08x".format(update.nodeId))
            liveUpdates.update { cur ->
                cur + (update.nodeId to (cur[update.nodeId]?.mergedWith(update) ?: update))
            }
        } else {
            Log.d(TAG, "Packet ${packet.decoded?.portnum} from !%08x".format(update.nodeId))
            liveUpdates.update { cur ->
                cur + (update.nodeId to (cur[update.nodeId]?.mergedWith(update) ?: update))
            }
        }
    }

    private fun enqueueJournalLine(update: LiveUpdate, rejectReason: String) {
        if (store == null) return
        val line = listOf(
            update.heardAt.toString(),
            "!%08x".format(update.nodeId),
            update.fixTime?.toString().orEmpty(),
            update.latitude?.toString().orEmpty(),
            update.longitude?.toString().orEmpty(),
            update.altitude?.toString().orEmpty(),
            update.altitudeDatum.name,
            update.rawGroundSpeedKmh?.toString().orEmpty(),
            update.groundSpeedMps?.toString().orEmpty(),
            update.groundTrackDeg?.toString().orEmpty(),
            update.snr?.toString().orEmpty(),
            update.hopsAway?.toString().orEmpty(),
            rejectReason,
        ).joinToString(",")
        if (!journalChannel.trySend(line).isSuccess) {
            _pipelineStats.update { it.copy(journalWriteFailures = it.journalWriteFailures + 1) }
        }
    }

    companion object {
        /** Returns empty string if plausible, else explicit reject reason. */
        fun validatePositionTimestamp(fixTime: Instant?, receivedAt: Instant): String = when {
            fixTime == null -> "MISSING_GPS_TIME"
            !fixTime.isAfter(PositionAge.PLAUSIBLE_AFTER) -> "IMPLAUSIBLE_PAST_GPS_TIME"
            fixTime.isAfter(receivedAt.plusSeconds(PositionAge.MAX_FUTURE_SKEW_SECONDS)) -> "FUTURE_GPS_TIME"
            else -> ""
        }
    }
}
