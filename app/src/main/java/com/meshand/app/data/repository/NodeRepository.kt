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
import kotlinx.coroutines.coroutineScope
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
import org.meshtastic.proto.NodeInfo
import org.meshtastic.proto.PortNum
import org.meshtastic.sdk.NodeChange
import org.meshtastic.sdk.NodeField
import org.meshtastic.sdk.RadioClient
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
    useExternalIngress: Boolean = false,
) {
    private val baseNodes = MutableStateFlow<Map<Long, MeshNode>>(emptyMap())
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
        combine(baseNodes, liveUpdates, _ownNodeId) { base, live, own ->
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
                    baseNodes.value = emptyMap()
                    liveUpdates.value = emptyMap()
                    _ownNodeId.value = null
                }
                if (radio != null) lastRadioAddress = radio.address
            }
        }
        scope.launch {
            client.session.collectLatest { session ->
                if (session != null) observe(session, observePacketsAndNodes = !useExternalIngress)
            }
        }
    }

    private suspend fun observe(session: RadioClient, observePacketsAndNodes: Boolean) = coroutineScope {
        launch {
            session.ownNode.collect { info ->
                if (info != null) _ownNodeId.value = MeshtasticMapper.nodeNumToLong(info.num)
            }
        }
        if (observePacketsAndNodes) {
            launch {
                session.nodes.collect(::ingestNodeChange)
            }
            launch {
                session.packets.collect { packet ->
                    ingestLivePacket(packet, Instant.now())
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

    /** Single-ingress entry point for NodeDB updates from [MeshtasticClient]. */
    fun ingestNodeChange(change: NodeChange) = onNodeChange(change)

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

    private fun onNodeChange(change: NodeChange) {
        when (change) {
            is NodeChange.Snapshot -> {
                if (change.nodes.isEmpty()) {
                    Log.d(TAG, "Empty NodeDB snapshot ignored (session starting)")
                    return
                }
                val mapped = change.nodes.values.mapNotNull(::mapSafely).associateBy { it.id }
                Log.i(TAG, "NodeDB received: ${change.nodes.size} node(s), ${mapped.values.count { it.hasPosition }} with position")
                baseNodes.value = mapped
            }
            is NodeChange.Added -> {
                val node = mapSafely(change.node) ?: return
                Log.i(TAG, "Node added: ${node.nodeIdHex} ${node.longName ?: ""}")
                baseNodes.update { it + (node.id to node) }
            }
            is NodeChange.Updated -> {
                val node = mapSafely(change.node) ?: return
                if (NodeField.Position in change.changed) {
                    Log.i(TAG, "Position update received (NodeDB): ${node.nodeIdHex} lat=${node.latitude} lon=${node.longitude}")
                } else {
                    Log.d(TAG, "Node updated: ${node.nodeIdHex} fields=${change.changed}")
                }
                baseNodes.update { it + (node.id to node) }
            }
            is NodeChange.Removed -> {
                val id = MeshtasticMapper.nodeNumToLong(change.nodeId.raw)
                Log.i(TAG, "Node removed: !%08x".format(id))
                baseNodes.update { it - id }
                liveUpdates.update { it - id }
            }
            is NodeChange.WentOffline ->
                Log.d(TAG, "Node offline: !%08x".format(MeshtasticMapper.nodeNumToLong(change.nodeId.raw)))
            is NodeChange.CameOnline ->
                Log.d(TAG, "Node online: !%08x".format(MeshtasticMapper.nodeNumToLong(change.nodeId.raw)))
        }
    }

    private fun mapSafely(info: NodeInfo): MeshNode? = try {
        MeshtasticMapper.toMeshNode(info, ownNodeNum = null)
    } catch (e: Exception) {
        Log.w(TAG, "Failed to map NodeInfo num=0x${info.num.toUInt().toString(16)}", e)
        null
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
