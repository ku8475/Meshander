package com.meshand.app.domain.flightlog

import java.io.IOException
import java.util.Arrays

/**
 * One instance per station and wave. Persist on a worker, and call tick from an independent
 * scheduler. Store writes never hold the projection lock. Snapshots are detached values.
 */
class FlightLog(
    private val config: FlightLogConfig,
    private val journal: FlightJournal,
    resumedAt: Long? = null,
    private val pendingEvidenceLimit: Int = 2_048,
    unobservedFrom: Long? = null,
    private val checkpointStore: FlightCheckpointStore? = null,
    private val deferSelectiveReadsToCaller: Boolean = false,
) {
    private val state = Any()
    private val writes = Any()
    private var actions = FlightActions()
    private val accepted = linkedMapOf<String, FlightJournalEntry.Action>()
    private val boundaryWindows = mutableMapOf<String, MutableList<BoundaryWindow>>()
    private val conflicts = linkedMapOf<String, MutableList<FlightAction>>()
    private val evidence = linkedMapOf<String, FlightEvidence>()
    private val evidenceFrameSeq = HashMap<String, Long>()
    private val evidenceOrder = HashMap<String, Long>()
    private var liveOrderCounter = 0L
    private val byNode = mutableMapOf<String, MutableList<FlightEvidence>>()
    private val admittedByNode = mutableMapOf<String, MutableList<FlightObservation>>()
    private val nodeVersion = mutableMapOf<String, Long>()
    private val maxReceivedAtByNode = mutableMapOf<String, Long>()
    private val hasAnyOutsideByNode = mutableMapOf<String, Boolean>()
    private val flightIdsByNode = mutableMapOf<String, MutableSet<String>>()
    private val trackCache = mutableMapOf<TrackCacheKey, TrackCacheEntry>()
    private val outsideWarningCache = mutableMapOf<String, OutsideWarningCacheEntry>()
    private var projectionVersion = 0L
    private val pendingEvidence = linkedSetOf<String>()
    private val warnings = linkedMapOf<WarningKey, FlightWarning>()
    private val pendingWarnings = linkedSetOf<WarningKey>()
    private val warningDeliveries = linkedMapOf<WarningKey, FlightWarningDelivery>()
    private val pendingDeliveries = linkedSetOf<WarningKey>()
    private val gaps = linkedMapOf<String, FlightGap>()
    private val pendingGaps = linkedMapOf<String, FlightGap>()
    private val seen = linkedSetOf<String>()
    private val retiredSessions = mutableSetOf<String>()
    private var assignedReceiver = config.assignedReceiver
    private var session: String? = null
    private var verifiedAt: Long? = null
    private var linkVersion = 0L
    private var receiverState = ReceiverState.RECONNECTING
    private var authorityUncertain = resumedAt != null
    private var trustedClock = true
    private var untrustedSince: Long? = null
    private var coverageLostByOverflow = false
    private var writeFault: String? = null
    private var recoveryFault: String? = null
    private var recoveryTime: Long? = resumedAt
    private val omittedByNode = HashMap<String, OmittedNodeIndex>()
    private val loadedSelectiveFrames = HashSet<Long>()
    private val pendingSelectiveFrames = LinkedHashSet<Long>()
    private val pendingSelectiveFramesByNode = HashMap<String, MutableSet<Long>>()
    private val uncertainNodes = HashSet<String>()
    @Volatile private var hasPendingSelectiveFrames: Boolean = false
    fun hasPendingSelectiveReads(): Boolean = hasPendingSelectiveFrames
    @Volatile private var deferredHistoryThroughSequence: Long = 0L
    @Volatile var recoveredFromCheckpoint: Boolean = false
        private set
    @Volatile var checkpointFallbackReason: String? = null
        private set
    @Volatile var selectiveFramesLoadedOnRecovery: Int = 0
        private set
    val isHistoryHydrated: Boolean get() = deferredHistoryThroughSequence == 0L
    private var lastDurableAtState: Long? = null
    private var lastDurableSessionState: String? = null

    init {
        require(pendingEvidenceLimit > 0)
        val fastLoaded = tryLoadFromCheckpoint(resumedAt, unobservedFrom)
        if (!fastLoaded) {
            val fileJournal = journal as? FileFlightJournal
            val pendingCpFaults = checkpointStore?.pendingFaults().orEmpty()
            val dirInfo = fileJournal?.inspectDirectory()
            if (fileJournal != null && dirInfo != null && dirInfo.contiguous && dirInfo.latestSequence > 0L) {
                val seqRead = fileJournal.readWithSequences(1L, dirInfo.latestSequence, updateNextSequence = true)
                val allFaults = dirInfo.pendingFaults + seqRead.faults + pendingCpFaults
                recoveryFault = allFaults.takeIf { it.isNotEmpty() }?.joinToString("; ")
                val (lastDurableAt, lastDurableSession) = applySequencedFrames(seqRead.frames)
                lastDurableAtState = lastDurableAt
                lastDurableSessionState = lastDurableSession
                if (resumedAt != null && (lastDurableAt != null || unobservedFrom != null)) {
                    val from = minOf(resumedAt, unobservedFrom ?: checkNotNull(lastDurableAt))
                    recordGap(FlightGap("process-$resumedAt", from, GapCause.PROCESS_UNOBSERVED, assignedReceiver, lastDurableSession))
                }
            } else {
                val stored = journal.read()
                val allFaults = stored.faults + pendingCpFaults
                recoveryFault = allFaults.takeIf { it.isNotEmpty() }?.joinToString("; ")
                val (lastDurableAt, lastDurableSession) = applyEntries(stored.entries)
                lastDurableAtState = lastDurableAt
                lastDurableSessionState = lastDurableSession
                if (resumedAt != null && (lastDurableAt != null || unobservedFrom != null)) {
                    val from = minOf(resumedAt, unobservedFrom ?: checkNotNull(lastDurableAt))
                    recordGap(FlightGap("process-$resumedAt", from, GapCause.PROCESS_UNOBSERVED, assignedReceiver, lastDurableSession))
                }
            }
        }
    }

    private fun frameOrder(sequence: Long, indexInFrame: Int): Long =
        (sequence shl 20) or (indexInFrame.toLong() and 0xF_FFFFL)

    private fun resetInMemoryState() {
        actions = FlightActions()
        accepted.clear()
        boundaryWindows.clear()
        conflicts.clear()
        evidence.clear()
        evidenceFrameSeq.clear()
        evidenceOrder.clear()
        liveOrderCounter = 0L
        byNode.clear()
        admittedByNode.clear()
        nodeVersion.clear()
        maxReceivedAtByNode.clear()
        hasAnyOutsideByNode.clear()
        flightIdsByNode.clear()
        trackCache.clear()
        outsideWarningCache.clear()
        projectionVersion++
        pendingEvidence.clear()
        warnings.clear()
        pendingWarnings.clear()
        warningDeliveries.clear()
        pendingDeliveries.clear()
        gaps.clear()
        pendingGaps.clear()
        seen.clear()
        retiredSessions.clear()
        omittedByNode.clear()
        loadedSelectiveFrames.clear()
        pendingSelectiveFrames.clear()
        pendingSelectiveFramesByNode.clear()
        uncertainNodes.clear()
        hasPendingSelectiveFrames = false
        assignedReceiver = config.assignedReceiver
        session = null
        verifiedAt = null
        linkVersion = 0L
        receiverState = ReceiverState.RECONNECTING
        recoveryFault = null
        deferredHistoryThroughSequence = 0L
        recoveredFromCheckpoint = false
        selectiveFramesLoadedOnRecovery = 0
        lastDurableAtState = null
        lastDurableSessionState = null
    }

    private fun applySequencedFrames(frames: List<SequencedFrame>): Pair<Long?, String?> {
        var lastDurableAt: Long? = null
        var lastDurableSession: String? = null
        for (frame in frames) {
            for ((idx, entry) in frame.entries.withIndex()) {
                val (localAt, localSession) = applyOneEntry(entry)
                if (entry is FlightJournalEntry.Evidence) {
                    val id = entry.value.observation.id
                    evidenceFrameSeq[id] = frame.sequence
                    evidenceOrder[id] = frameOrder(frame.sequence, idx)
                }
                if (localAt != null) lastDurableAt = maxOf(lastDurableAt ?: localAt, localAt)
                if (localSession != null) lastDurableSession = localSession
            }
        }
        return lastDurableAt to lastDurableSession
    }

    private fun applyEntries(entries: List<FlightJournalEntry>): Pair<Long?, String?> {
        var lastDurableAt: Long? = null
        var lastDurableSession: String? = null
        for (entry in entries) {
            val (localAt, localSession) = applyOneEntry(entry)
            if (localAt != null) lastDurableAt = maxOf(lastDurableAt ?: localAt, localAt)
            if (localSession != null) lastDurableSession = localSession
        }
        return lastDurableAt to lastDurableSession
    }

    private fun applyOneEntry(entry: FlightJournalEntry): Pair<Long?, String?> = when (entry) {
        is FlightJournalEntry.Action -> {
            require(entry.value.wave == config.wave) { "Wrong wave journal" }
            acceptCommitted(entry, actions.withAction(entry.value, excluded()))
            entry.appliedAt to null
        }
        is FlightJournalEntry.Conflict -> {
            conflicts.getOrPut(entry.value.id) { mutableListOf() }.add(entry.value)
            null to null
        }
        is FlightJournalEntry.Evidence -> {
            require(entry.value.observation.wave == config.wave) { "Wrong wave journal" }
            addEvidence(entry.value)
            entry.value.observation.receivedAt.takeIf { entry.value.observation.station == config.station } to null
        }
        is FlightJournalEntry.Binding -> {
            require(entry.wave == config.wave && entry.station == config.station) { "Wrong station or wave journal" }
            val changed = assignedReceiver != entry.receiver
            assignedReceiver = entry.receiver
            if (changed) invalidateProjection()
            retiredSessions.add(entry.session)
            entry.verifiedAt to entry.session
        }
        is FlightJournalEntry.Warning -> {
            warnings[entry.value.key] = entry.value
            entry.value.detectedAt to null
        }
        is FlightJournalEntry.WarningDelivery -> {
            warningDeliveries[entry.value.key] = entry.value
            null to null
        }
        is FlightJournalEntry.Gap -> {
            gaps[entry.value.id] = entry.value
            (entry.value.until ?: entry.value.from) to null
        }
    }

    private fun tryLoadFromCheckpoint(resumedAt: Long?, unobservedFrom: Long?): Boolean {
        val cpStore = checkpointStore ?: return false
        val fileJournal = journal as? FileFlightJournal ?: run {
            checkpointFallbackReason = "non_file_journal"
            return false
        }
        val (cp, readReason) = cpStore.readWithReason()
        if (cp == null) {
            checkpointFallbackReason = readReason ?: "checkpoint_unavailable"
            return false
        }
        if (cp.wave != config.wave || cp.station != config.station) {
            checkpointFallbackReason = "checkpoint_identity_mismatch"
            return false
        }
        val dirInfo = fileJournal.inspectDirectory()
        if (!dirInfo.contiguous || cp.throughSequence !in 1L..dirInfo.latestSequence) {
            checkpointFallbackReason = "journal_sequence_mismatch"
            return false
        }
        val expectedDigest = computeFrameSizesDigest(dirInfo.frameSizes, cp.throughSequence)
        if (cp.frameSizesDigest != expectedDigest) {
            checkpointFallbackReason = "checkpoint_digest_mismatch"
            return false
        }
        val tailCrc = fileJournal.frameCrc32(cp.throughSequence) ?: run {
            checkpointFallbackReason = "checkpoint_tail_crc_mismatch"
            return false
        }
        if (tailCrc != cp.tailFrameCrc32) {
            checkpointFallbackReason = "checkpoint_tail_crc_mismatch"
            return false
        }

        val tail = fileJournal.readWithSequences(cp.throughSequence + 1L, dirInfo.latestSequence, updateNextSequence = true)
        if (!tail.writable) {
            checkpointFallbackReason = "tail_frame_unreadable"
            return false
        }

        assignedReceiver = cp.assignedReceiver
        retiredSessions.addAll(cp.retiredSessions)
        seen.addAll(cp.seen)
        for (action in cp.actions) {
            acceptCommitted(action, actions.withAction(action.value, excluded()))
        }
        for (conflict in cp.conflicts) {
            conflicts.getOrPut(conflict.value.id) { mutableListOf() }.add(conflict.value)
        }
        for (gap in cp.gaps) {
            gaps[gap.value.id] = gap.value
        }
        for (warning in cp.warnings) {
            warnings[warning.value.key] = warning.value
        }
        for (delivery in cp.warningDeliveries) {
            warningDeliveries[delivery.value.key] = delivery.value
        }
        for ((idx, ev) in cp.activeEvidence.withIndex()) {
            val id = ev.value.observation.id
            if (idx < cp.activeEvidenceOrder.size) {
                val order = cp.activeEvidenceOrder[idx]
                evidenceOrder[id] = order
                evidenceFrameSeq[id] = order ushr 20
            }
            addEvidence(ev.value)
        }
        for (nodeIdx in cp.omittedNodeIndices) {
            omittedByNode[nodeIdx.node] = nodeIdx
        }

        val preCutoffOrder = (cp.throughSequence + 1L) shl 20
        val (tailLastAt, tailLastSession) = applySequencedFrames(tail.frames)

        // Inspect trailing frames against the omitted-observation index BEFORE returning or dispatching.
        var receiverChangedInTail = false
        for (frame in tail.frames) {
            for (entry in frame.entries) {
                when (entry) {
                    is FlightJournalEntry.Action -> queueNeededFramesForAction(entry.value)
                    is FlightJournalEntry.Binding -> if (entry.receiver != cp.assignedReceiver) {
                        receiverChangedInTail = true
                    }
                    is FlightJournalEntry.Evidence -> {
                        val ev = entry.value
                        if (ev.issue == null && ev.observation.station == config.station) {
                            queueNeededFramesForObservation(ev.observation, preCutoffOrder)
                        }
                    }
                    else -> Unit
                }
            }
        }
        if (receiverChangedInTail) {
            resetInMemoryState()
            checkpointFallbackReason = "receiver_binding_changed_in_tail"
            return false
        }
        if (pendingSelectiveFrames.isNotEmpty()) {
            if (pendingSelectiveFrames.size >= cp.throughSequence) {
                resetInMemoryState()
                checkpointFallbackReason = "tail_requires_full_history"
                return false
            }
            val toLoad = pendingSelectiveFrames.toList()
            val selRead = fileJournal.readFrames(toLoad)
            if (!selRead.writable || selRead.faults.isNotEmpty()) {
                resetInMemoryState()
                checkpointFallbackReason = "selective_frame_corrupt"
                return false
            }
            mergeSelectiveFramesLocked(selRead.frames, toLoad)
            selectiveFramesLoadedOnRecovery = toLoad.size
        }

        val lastDurableAt = listOfNotNull(cp.lastDurableAt, tailLastAt).maxOrNull()
        val lastDurableSession = tailLastSession ?: cp.lastDurableSession
        lastDurableAtState = lastDurableAt
        lastDurableSessionState = lastDurableSession
        val allFaults = dirInfo.pendingFaults + tail.faults + cpStore.pendingFaults()
        recoveryFault = allFaults.takeIf { it.isNotEmpty() }?.joinToString("; ")
        deferredHistoryThroughSequence = cp.throughSequence
        recoveredFromCheckpoint = true
        checkpointFallbackReason = null
        if (resumedAt != null && (lastDurableAt != null || unobservedFrom != null)) {
            val from = minOf(resumedAt, unobservedFrom ?: checkNotNull(lastDurableAt))
            recordGap(FlightGap("process-$resumedAt", from, GapCause.PROCESS_UNOBSERVED, assignedReceiver, lastDurableSession))
        }
        return true
    }

    private fun matchingOmittedFrames(node: String, measuredAt: Long): List<Long> {
        val idx = omittedByNode[node] ?: return emptyList()
        val times = idx.measuredAt
        val pos = Arrays.binarySearch(times, measuredAt)
        if (pos < 0) return emptyList()
        var lo = pos
        while (lo > 0 && times[lo - 1] == measuredAt) lo--
        var hi = pos
        while (hi < times.lastIndex && times[hi + 1] == measuredAt) hi++
        val frames = mutableListOf<Long>()
        for (i in lo..hi) {
            val seq = idx.frameSeqs[i]
            if (seq !in loadedSelectiveFrames) frames.add(seq)
        }
        return frames
    }

    private fun allOmittedFrames(node: String): List<Long> {
        val idx = omittedByNode[node] ?: return emptyList()
        val frames = LinkedHashSet<Long>()
        for (seq in idx.frameSeqs) {
            if (seq !in loadedSelectiveFrames) frames.add(seq)
        }
        return frames.toList()
    }

    private fun enqueueSelectiveFrames(node: String, frames: List<Long>) {
        if (frames.isEmpty()) return
        pendingSelectiveFrames.addAll(frames)
        pendingSelectiveFramesByNode.getOrPut(node) { HashSet() }.addAll(frames)
        hasPendingSelectiveFrames = true
    }

    private fun dequeueSelectiveFramesLocked(loadedSeqs: Set<Long>) {
        pendingSelectiveFrames.removeAll(loadedSeqs)
        val iter = pendingSelectiveFramesByNode.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            entry.value.removeAll(loadedSeqs)
            if (entry.value.isEmpty()) iter.remove()
        }
        hasPendingSelectiveFrames = pendingSelectiveFrames.isNotEmpty()
    }

    private fun clearPendingSelectiveFramesLocked() {
        pendingSelectiveFrames.clear()
        pendingSelectiveFramesByNode.clear()
        hasPendingSelectiveFrames = false
    }

    private fun queueNeededFramesForObservation(obs: FlightObservation, preCutoffOrder: Long) {
        val idx = omittedByNode[obs.node] ?: return
        val measured = obs.measuredAt ?: return
        val matched = matchingOmittedFrames(obs.node, measured)
        if (matched.isNotEmpty()) {
            enqueueSelectiveFrames(obs.node, matched)
        }
        val outOfOrder = obs.receivedAt < idx.maxPreCheckpointReceivedAt
        val conflictsWithActivePreCp = admittedByNode[obs.node]?.any { existing ->
            existing.id != obs.id &&
                (evidenceOrder[existing.id] ?: Long.MAX_VALUE) < preCutoffOrder &&
                existing.measuredAt == measured &&
                existing.conflictsWith(obs)
        } == true
        if (outOfOrder || conflictsWithActivePreCp) {
            val all = allOmittedFrames(obs.node)
            if (all.isNotEmpty()) {
                enqueueSelectiveFrames(obs.node, all)
            }
        }
    }

    private fun queueNeededFramesForAction(action: FlightAction) {
        if (action.kind == ActionKind.AUTHORITY || action.kind == ActionKind.STAGE) return
        val nodes = action.selected + action.removed + action.members.map { it.node }
        for (node in nodes) {
            val all = allOmittedFrames(node)
            if (all.isNotEmpty()) {
                enqueueSelectiveFrames(node, all)
            }
        }
    }

    private fun queueAllOmittedFrames() {
        for (node in omittedByNode.keys) {
            val all = allOmittedFrames(node)
            if (all.isNotEmpty()) {
                enqueueSelectiveFrames(node, all)
            }
        }
    }

    private fun mergeSelectiveFramesLocked(frames: List<SequencedFrame>, requestedSeqs: List<Long>) {
        val affectedNodes = HashSet<String>()
        for (frame in frames) {
            for ((idx, entry) in frame.entries.withIndex()) {
                if (entry is FlightJournalEntry.Evidence) {
                    val ev = entry.value
                    val id = ev.observation.id
                    if (id !in evidence) {
                        val order = frameOrder(frame.sequence, idx)
                        evidenceFrameSeq[id] = frame.sequence
                        evidenceOrder[id] = order
                        evidence[id] = ev
                        val node = ev.observation.node
                        byNode.getOrPut(node) { mutableListOf() }.add(ev)
                        if (ev.issue == null && ev.observation.station == config.station) {
                            admittedByNode.getOrPut(node) { mutableListOf() }.add(ev.observation)
                            val prevMax = maxReceivedAtByNode[node]
                            maxReceivedAtByNode[node] = if (prevMax == null || ev.observation.receivedAt > prevMax) {
                                ev.observation.receivedAt
                            } else prevMax
                            if (ev.observation.isOutside) hasAnyOutsideByNode[node] = true
                        }
                        if (ev.observation.station == config.station && ev.issue !in setOf(
                                EvidenceIssue.IMPORTED, EvidenceIssue.WRONG_RECEIVER, EvidenceIssue.RETIRED_SESSION,
                                EvidenceIssue.NO_VERIFIED_SESSION,
                            )
                        ) {
                            seen.add(node)
                        }
                        affectedNodes.add(node)
                    }
                }
            }
        }
        for (node in affectedNodes) {
            byNode[node]?.sortBy { evidenceOrder[it.observation.id] ?: Long.MAX_VALUE }
            admittedByNode[node]?.sortBy { evidenceOrder[it.id] ?: Long.MAX_VALUE }
            nodeVersion[node] = (nodeVersion[node] ?: 0L) + 1L
        }
        loadedSelectiveFrames.addAll(requestedSeqs)
        dequeueSelectiveFramesLocked(requestedSeqs.toSet())
        invalidateProjection()
    }

    /**
     * Resolves any queued omitted frames required by trailing/live observations or actions.
     * Disk I/O runs strictly OUTSIDE [state] lock without contending with background hydration.
     */
    fun resolvePendingSelectiveFrames() {
        val fileJournal = journal as? FileFlightJournal ?: run {
            synchronized(state) {
                clearPendingSelectiveFramesLocked()
            }
            return
        }
        while (true) {
            val (toLoad, affected) = synchronized(state) {
                if (deferredHistoryThroughSequence <= 0L || pendingSelectiveFrames.isEmpty()) {
                    clearPendingSelectiveFramesLocked()
                    return
                }
                val seqs = pendingSelectiveFrames.filter { it !in loadedSelectiveFrames }
                if (seqs.isEmpty()) {
                    clearPendingSelectiveFramesLocked()
                    return
                }
                val seqSet = seqs.toSet()
                val nodes = pendingSelectiveFramesByNode.filterValues { f -> f.any { it in seqSet } }.keys.toSet()
                seqs to nodes
            }
            val selRead = fileJournal.readFrames(toLoad)
            synchronized(state) {
                if (deferredHistoryThroughSequence <= 0L) {
                    clearPendingSelectiveFramesLocked()
                    return
                }
                if (!selRead.writable || selRead.faults.isNotEmpty()) {
                    val detail = selRead.faults.joinToString("; ").ifBlank { "Selective historical frame read failed" }
                    recoveryFault = if (recoveryFault == null) detail else "$recoveryFault; $detail"
                    uncertainNodes.addAll(affected)
                    loadedSelectiveFrames.addAll(toLoad)
                    dequeueSelectiveFramesLocked(toLoad.toSet())
                    invalidateProjection()
                    return
                }
                mergeSelectiveFramesLocked(selRead.frames, toLoad)
                if (!hasPendingSelectiveFrames) return
            }
        }
    }

    /**
     * Hydrates raw historical frames skipped by checkpoint fast-start.
     * Disk decoding happens outside [state] lock so deadline ticks are never blocked.
     */
    fun hydrateDeferredHistory(): Boolean {
        val targetSeq = deferredHistoryThroughSequence
        if (targetSeq <= 0L) return true
        val fileJournal = journal as? FileFlightJournal ?: run {
            deferredHistoryThroughSequence = 0L
            return true
        }
        val read = fileJournal.readWithSequences(1L, targetSeq, updateNextSequence = false)
        synchronized(state) {
            if (deferredHistoryThroughSequence != targetSeq) return true
            if (read.faults.isNotEmpty() || !read.writable) {
                val detail = read.faults.joinToString("; ").ifBlank { "Historical frame verification failed" }
                recoveryFault = if (recoveryFault == null) detail else "$recoveryFault; $detail"
                omittedByNode.clear()
                loadedSelectiveFrames.clear()
                clearPendingSelectiveFramesLocked()
                deferredHistoryThroughSequence = 0L
                return false
            }
            val historicalByNode = linkedMapOf<String, MutableList<FlightEvidence>>()
            val historicalEvidence = linkedMapOf<String, FlightEvidence>()
            val historicalAdmitted = linkedMapOf<String, MutableList<FlightObservation>>()
            for (frame in read.frames) {
                for ((idx, entry) in frame.entries.withIndex()) {
                    if (entry is FlightJournalEntry.Evidence) {
                        val ev = entry.value
                        val id = ev.observation.id
                        if (id !in historicalEvidence) {
                            evidenceFrameSeq[id] = frame.sequence
                            evidenceOrder[id] = frameOrder(frame.sequence, idx)
                            historicalEvidence[id] = ev
                            historicalByNode.getOrPut(ev.observation.node) { mutableListOf() }.add(ev)
                            if (ev.issue == null && ev.observation.station == config.station) {
                                historicalAdmitted.getOrPut(ev.observation.node) { mutableListOf() }.add(ev.observation)
                            }
                        }
                    }
                }
            }
            // Merge historical entries strictly BEFORE post-checkpoint / live entries without duplicates.
            val mergedEvidence = linkedMapOf<String, FlightEvidence>()
            mergedEvidence.putAll(historicalEvidence)
            for ((id, ev) in evidence) mergedEvidence.putIfAbsent(id, ev)
            evidence.clear()
            evidence.putAll(mergedEvidence)

            val allNodes = historicalByNode.keys + byNode.keys
            for (node in allNodes) {
                val hist = historicalByNode[node].orEmpty()
                val existing = byNode[node].orEmpty()
                val seenIds = hist.mapTo(HashSet()) { it.observation.id }
                val combined = ArrayList<FlightEvidence>(hist.size + existing.size)
                combined.addAll(hist)
                for (ev in existing) {
                    if (seenIds.add(ev.observation.id)) combined.add(ev)
                }
                combined.sortBy { evidenceOrder[it.observation.id] ?: Long.MAX_VALUE }
                byNode[node] = combined
            }
            val allAdmittedNodes = historicalAdmitted.keys + admittedByNode.keys
            for (node in allAdmittedNodes) {
                val hist = historicalAdmitted[node].orEmpty()
                val existing = admittedByNode[node].orEmpty()
                val seenIds = hist.mapTo(HashSet()) { it.id }
                val combined = ArrayList<FlightObservation>(hist.size + existing.size)
                combined.addAll(hist)
                for (obs in existing) {
                    if (seenIds.add(obs.id)) combined.add(obs)
                }
                combined.sortBy { evidenceOrder[it.id] ?: Long.MAX_VALUE }
                admittedByNode[node] = combined
                var maxRx: Long? = maxReceivedAtByNode[node]
                for (obs in hist) {
                    if (maxRx == null || obs.receivedAt > maxRx) maxRx = obs.receivedAt
                    if (obs.isOutside) hasAnyOutsideByNode[node] = true
                }
                if (maxRx != null) maxReceivedAtByNode[node] = maxRx
                nodeVersion[node] = (nodeVersion[node] ?: 0L) + 1L
            }
            omittedByNode.clear()
            loadedSelectiveFrames.clear()
            clearPendingSelectiveFramesLocked()
            uncertainNodes.clear()
            invalidateProjection()
            deferredHistoryThroughSequence = 0L
        }
        return true
    }

    /**
     * Writes an atomic CRC32-validated checkpoint for the currently committed journal prefix.
     * Call on the IO worker. Does nothing if no checkpoint store is configured or if history
     * has not been hydrated yet.
     */
    fun writeCheckpoint(): Boolean = synchronized(writes) {
        val cpStore = checkpointStore ?: return@synchronized false
        val fileJournal = journal as? FileFlightJournal ?: return@synchronized false
        if (deferredHistoryThroughSequence > 0L) return@synchronized false
        val dirInfo = fileJournal.inspectDirectory()
        val seq = dirInfo.latestSequence
        if (!dirInfo.contiguous || seq <= 0L) return@synchronized false
        val tailCrc = fileJournal.frameCrc32(seq) ?: return@synchronized false
        val digest = computeFrameSizesDigest(dirInfo.frameSizes, seq)

        val checkpoint = synchronized(state) {
            if (pendingEvidence.isNotEmpty() || pendingWarnings.isNotEmpty() ||
                pendingGaps.isNotEmpty() || pendingDeliveries.isNotEmpty()
            ) {
                return@synchronized null
            }
            val selectedIds = linkedSetOf<String>()
            for ((node, list) in admittedByNode) {
                if (list.isEmpty()) continue
                val flightIds = flightIdsByNode[node].orEmpty()
                for (flightId in flightIds) {
                    val flight = actions.flights[flightId] ?: continue
                    if (flight.status == FlightStatus.VOIDED) continue
                    val eligibleForFlight = list.filter { flight.evidenceIssue(it) == null }
                    collectEssentialForTrack(eligibleForFlight, selectedIds)
                    collectEssentialForTrack(currentBinding(eligibleForFlight), selectedIds)
                    val windows = boundaryWindows[flightId].orEmpty()
                    for ((index, window) in windows.withIndex()) {
                        val next = windows.getOrNull(index + 1)
                        val windowFixes = list.filter {
                            (next == null || it.receivedAt < next.appliedAt) && window.flight.evidenceIssue(it) == null
                        }
                        collectEssentialForTrack(windowFixes, selectedIds)
                    }
                }
                actions.staged[node]?.let { since ->
                    val current = currentBinding(list)
                    collectEssentialForTrack(current.filter { it.intervalIssue(since, null, false) == null }, selectedIds)
                    current.lastOrNull()?.id?.let(selectedIds::add)
                }
                // Keep trailing observations and latest from current receiver for fast post-restart continuity.
                for (obs in list.takeLast(2)) {
                    selectedIds.add(obs.id)
                }
                list.lastOrNull { it.receiver == assignedReceiver }?.id?.let(selectedIds::add)
                // Always keep conflicting counterpart for any selected measurement timestamp so ties never split.
                val selectedMeasured = selectedIds.mapNotNull { evidence[it]?.observation?.measuredAt }.toHashSet()
                if (selectedMeasured.isNotEmpty()) {
                    for ((measured, group) in list.groupBy { it.measuredAt }) {
                        if (measured != null && measured in selectedMeasured && group.size > 1) {
                            val first = group.first()
                            val conflict = group.firstOrNull { it.conflictsWith(first) }
                            if (conflict != null) {
                                selectedIds.add(first.id)
                                selectedIds.add(conflict.id)
                            }
                            for (obs in group) {
                                if (obs.isOutside) selectedIds.add(obs.id)
                            }
                        }
                    }
                }
                // Keep any admitted observation lacking a committed frame sequence (defensive fallback).
                for (obs in list) {
                    if (obs.measuredAt != null && evidenceFrameSeq[obs.id] == null) {
                        selectedIds.add(obs.id)
                    }
                }
            }
            // Preserve chronological insertion order matching original journal.
            val orderedActive = evidence.values.filter { it.observation.id in selectedIds }
                .map { FlightJournalEntry.Evidence(it) }
            val activeOrderArr = LongArray(orderedActive.size) { i ->
                evidenceOrder[orderedActive[i].value.observation.id] ?: i.toLong()
            }
            // Build compact sorted (measuredAt -> frameSeq) index for omitted admitted observations.
            val omittedIndices = mutableListOf<OmittedNodeIndex>()
            for ((node, list) in admittedByNode) {
                val pairs = ArrayList<Pair<Long, Long>>()
                for (obs in list) {
                    val m = obs.measuredAt ?: continue
                    if (obs.id in selectedIds) continue
                    val fSeq = evidenceFrameSeq[obs.id] ?: continue
                    pairs.add(m to fSeq)
                }
                if (pairs.isNotEmpty()) {
                    pairs.sortWith(compareBy({ it.first }, { it.second }))
                    val times = LongArray(pairs.size)
                    val seqs = LongArray(pairs.size)
                    for (i in pairs.indices) {
                        times[i] = pairs[i].first
                        seqs[i] = pairs[i].second
                    }
                    omittedIndices.add(
                        OmittedNodeIndex(
                            node = node,
                            maxPreCheckpointReceivedAt = maxReceivedAtByNode[node] ?: 0L,
                            measuredAt = times,
                            frameSeqs = seqs,
                        ),
                    )
                }
            }
            // Retire every committed session up through this checkpoint, including the one active at save.
            val allRetired = buildSet {
                addAll(retiredSessions)
                session?.let(::add)
                lastDurableSessionState?.let(::add)
            }
            val latestDurableSession = session ?: lastDurableSessionState
            val lastAt = listOfNotNull(
                lastDurableAtState,
                accepted.values.maxOfOrNull { it.appliedAt },
                orderedActive.maxOfOrNull { it.value.observation.receivedAt },
                warnings.values.maxOfOrNull { it.detectedAt },
                gaps.values.maxOfOrNull { it.until ?: it.from },
                verifiedAt,
            ).maxOrNull()
            FlightCheckpoint(
                wave = config.wave,
                station = config.station,
                throughSequence = seq,
                tailFrameCrc32 = tailCrc,
                frameSizesDigest = digest,
                lastDurableAt = lastAt,
                lastDurableSession = latestDurableSession,
                assignedReceiver = assignedReceiver,
                retiredSessions = allRetired,
                actions = accepted.values.toList(),
                conflicts = conflicts.values.flatten().map { FlightJournalEntry.Conflict(it) },
                gaps = gaps.values.map { FlightJournalEntry.Gap(it) },
                warnings = warnings.values.map { FlightJournalEntry.Warning(it) },
                seen = seen.toSet(),
                activeEvidence = orderedActive,
                warningDeliveries = warningDeliveries.values.map { FlightJournalEntry.WarningDelivery(it) },
                activeEvidenceOrder = activeOrderArr,
                omittedNodeIndices = omittedIndices,
            )
        } ?: return@synchronized false
        cpStore.write(checkpoint)
    }

    /**
     * Selects the minimal observation IDs needed for [evaluateTrack] (and outside detection)
     * to produce identical decisions across ties, delayed fixes, and continuity breaks.
     */
    private fun collectEssentialForTrack(fixes: List<FlightObservation>, selectedIds: MutableSet<String>) {
        if (fixes.isEmpty()) return
        val measurements = fixes.groupBy { checkNotNull(it.measuredAt) }
        fun keepGroup(measured: Long) {
            val group = measurements.getValue(measured)
            val first = group.first()
            selectedIds.add(first.id)
            group.firstOrNull { it.conflictsWith(first) }?.let { selectedIds.add(it.id) }
            for (obs in group) {
                if (obs.isOutside) selectedIds.add(obs.id)
            }
        }
        val heard = mutableSetOf<Long>()
        var newestMeasurement: Long? = null
        var newestWitness: Long? = null
        var latest: FlightObservation? = null
        var historical: FlightObservation? = null
        var latestWasOutside = false
        var disputedAtLatest: Long? = null
        for (fix in fixes.sortedBy { it.receivedAt }) {
            val measured = checkNotNull(fix.measuredAt)
            if (!heard.add(measured)) continue
            val delayed = newestMeasurement?.let { measured < it } == true
            val group = measurements.getValue(measured)
            val isDisputed = group.any { it.conflictsWith(fix) }
            if (isDisputed) {
                val groupHasOutside = group.any { it.isOutside }
                if (!delayed || groupHasOutside || latestWasOutside) {
                    keepGroup(measured)
                    if (delayed && newestWitness != null) keepGroup(newestWitness)
                }
                if (!delayed) {
                    newestMeasurement = measured
                    newestWitness = measured
                    latest = null
                    latestWasOutside = false
                    disputedAtLatest = measured
                }
                continue
            }
            if (historical?.measuredAt?.let { measured > it } != false) historical = fix

            if (fix.isOutside) {
                if (delayed && newestWitness != null) keepGroup(newestWitness)
                latest?.id?.let(selectedIds::add)
                keepGroup(measured)
                if (delayed) continue
            } else if (delayed) {
                continue
            } else if (latestWasOutside || disputedAtLatest != null) {
                // Keep intervening inside points that break outside continuity or resolve disputes.
                keepGroup(measured)
            }
            newestMeasurement = measured
            newestWitness = measured
            latest = fix
            latestWasOutside = fix.isOutside
            disputedAtLatest = null
        }
        latest?.id?.let(selectedIds::add)
        historical?.id?.let(selectedIds::add)
        newestWitness?.let(::keepGroup)
        disputedAtLatest?.let(::keepGroup)
    }

    private fun updateLastDurableAt(at: Long) {
        lastDurableAtState = maxOf(lastDurableAtState ?: at, at)
    }

    private data class BoundaryWindow(val flight: FlightRecord, val appliedAt: Long)
    private data class TrackCacheKey(val flightId: String, val currentBindingOnly: Boolean)
    private data class TrackCacheEntry(
        var nodeVersion: Long,
        val projectionVersion: Long,
        var maxReceivedAt: Long,
        var maxMeasuredAt: Long?,
        var track: FixTrack,
        val seenMeasuredAt: MutableSet<Long>,
    )
    private data class OutsideWarningCacheEntry(
        val nodeVersion: Long,
        val projectionVersion: Long,
        val maxReceivedAt: Long,
        val lastWindowAppliedAt: Long,
        val templates: List<FlightWarning>,
    )

    private fun invalidateProjection() {
        projectionVersion++
        trackCache.clear()
        outsideWarningCache.clear()
    }

    private fun acceptCommitted(entry: FlightJournalEntry.Action, projection: FlightActions) {
        actions = projection
        accepted[entry.value.id] = entry
        when (entry.value.kind) {
            ActionKind.LAUNCH, ActionKind.CORRECT_LAUNCH, ActionKind.LAND, ActionKind.CORRECT_LANDING, ActionKind.VOID ->
                for (member in entry.value.members) {
                    val version = BoundaryWindow(projection.flights.getValue(member.flight), entry.appliedAt)
                    boundaryWindows.getOrPut(member.flight) { mutableListOf() }.add(version)
                    flightIdsByNode.getOrPut(member.node) { mutableSetOf() }.add(member.flight)
                }
            else -> Unit
        }
        invalidateProjection()
    }

    /**
     * Submit only an action already authorized at the application boundary.
     * Contents and successful retries are compared independently of the local import timestamp.
     */
    fun applyAuthorized(
        action: FlightAction,
        at: Long,
        authorizeLocalCommit: ((String?) -> String?)? = null,
    ): ActionResult = synchronized(writes) {
        val item = action.copy(
            selected = action.selected.toSet(), removed = action.removed.toSet(),
            members = action.members.toList(), parents = action.parents.toSet(),
        )
        if (item.wave != config.wave || item.authoredAt > at) {
            return@synchronized ActionResult(ApplyStatus.REJECTED, "Wrong wave or future author time")
        }
        val prior = synchronized(state) { accepted[item.id]?.value }
        if (prior == item) return@synchronized ActionResult(ApplyStatus.DUPLICATE)
        if (prior != null) {
            if (authorizeLocalCommit != null) {
                return@synchronized ActionResult(ApplyStatus.CONFLICT, "Action ID has different content")
            }
            val alreadyHeld = synchronized(state) { conflicts[item.id]?.contains(item) == true }
            if (alreadyHeld) return@synchronized ActionResult(ApplyStatus.CONFLICT, "Conflicting action already held")
            try {
                journal.append(listOf(FlightJournalEntry.Conflict(item)))
            } catch (error: IOException) {
                synchronized(state) { writeFault = error.message ?: "Could not commit conflict record" }
                return@synchronized ActionResult(ApplyStatus.STORAGE_FAULT, storageFault())
            }
            synchronized(state) { conflicts.getOrPut(item.id) { mutableListOf() }.add(item) }
            return@synchronized ActionResult(ApplyStatus.CONFLICT, "Action ID has different content")
        }
        val candidate = try {
            synchronized(state) { actions.withAction(item, excluded()) }
        } catch (error: IllegalArgumentException) {
            return@synchronized ActionResult(ApplyStatus.REJECTED, error.message)
        }
        val entry = FlightJournalEntry.Action(item, at)
        val batch = listOf(entry)
        // The journal write lock is already held. This is the last cancellable point.
        val denied = authorizeLocalCommit?.invoke(synchronized(state) { actions.revision })
        if (denied != null) {
            return@synchronized ActionResult(ApplyStatus.REJECTED, denied, retainPending = true)
        }

        val committed = try {
            journal.append(batch)
            entry
        } catch (error: IOException) {
            val recorded = if (authorizeLocalCommit != null) {
                try {
                    journal.read().entries.filterIsInstance<FlightJournalEntry.Action>()
                        .firstOrNull { it.value.id == item.id }
                } catch (_: IOException) {
                    null
                }
            } else null
            if (recorded?.value != item) {
                synchronized(state) { writeFault = error.message ?: "Action could not commit" }
                if (recorded != null) {
                    return@synchronized ActionResult(ApplyStatus.CONFLICT, "Action ID has different content")
                }
                return@synchronized ActionResult(ApplyStatus.STORAGE_FAULT, storageFault())
            }
            recorded
        }
        synchronized(state) {
            acceptCommitted(committed, candidate)
            updateLastDurableAt(committed.appliedAt)
            if (deferredHistoryThroughSequence > 0L) queueNeededFramesForAction(item)
            if (pendingEvidence.isEmpty()) writeFault = null
        }
        if (hasPendingSelectiveFrames) resolvePendingSelectiveFrames()
        ActionResult(ApplyStatus.COMMITTED)
    }

    /** The binding must already have been checked against the tablet's paired transport. */
    fun verifyReceiver(receiver: String, freshSession: String, at: Long, explicitReplacement: Boolean = false): Boolean =
        synchronized(writes) {
            val generation = synchronized(state) stateCheck@{
                if (!isNodeId(receiver) || freshSession.isBlank() || freshSession in retiredSessions) {
                    return@stateCheck null
                }
                if (receiver != assignedReceiver && !explicitReplacement) {
                    recordLinkGap(at)
                    loseLink(ReceiverState.WRONG_RECEIVER)
                    return@stateCheck null
                }
                if (receiver in actions.selection) return@stateCheck null
                if (session == freshSession && receiver == assignedReceiver) return@stateCheck linkVersion
                if (session != null) recordLinkGap(at)
                loseLink(ReceiverState.RECONNECTING)
                linkVersion
            } ?: return@synchronized false
            if (synchronized(state) { session == freshSession && receiver == assignedReceiver }) {
                return@synchronized true
            }
            val replacement = synchronized(state) { receiver != assignedReceiver }
            try {
                journal.append(listOf(FlightJournalEntry.Binding(config.wave, config.station, receiver, freshSession, at)))
            } catch (error: IOException) {
                synchronized(state) { writeFault = error.message ?: "Receiver binding could not commit" }
                return@synchronized false
            }
            val (succeeded, needResolve) = synchronized(state) {
                updateLastDurableAt(at)
                lastDurableSessionState = freshSession
                val receiverChanged = assignedReceiver != receiver
                assignedReceiver = receiver
                if (receiverChanged) {
                    invalidateProjection()
                    if (deferredHistoryThroughSequence > 0L) queueAllOmittedFrames()
                }
                if (generation != linkVersion) {
                    retiredSessions.add(freshSession)
                    false to (receiverChanged && hasPendingSelectiveFrames)
                } else {
                    gaps.replaceAll { id, gap ->
                        if (gap.until == null && gap.from <= at) {
                            gap.copy(until = at).also { pendingGaps[id] = it }
                        } else gap
                    }
                    session = freshSession
                    verifiedAt = at
                    receiverState = if (replacement) ReceiverState.VERIFIED_REPLACEMENT else ReceiverState.VERIFIED
                    coverageLostByOverflow = false
                    true to (receiverChanged && hasPendingSelectiveFrames)
                }
            }
            if (needResolve) resolvePendingSelectiveFrames()
            succeeded
        }

    fun receiverGap(at: Long, id: String = "link-$at") = synchronized(state) {
        recordLinkGap(at, id)
        loseLink(ReceiverState.RECONNECTING)
    }

    fun setAuthorityUncertain(value: Boolean) = synchronized(state) { authorityUncertain = value }

    fun setClockTrusted(value: Boolean, at: Long) = synchronized(state) {
        if (!value && trustedClock) untrustedSince = at
        if (value) untrustedSince = null
        trustedClock = value
    }

    private fun loseLink(next: ReceiverState) {
        session?.let { retiredSessions.add(it) }
        session = null
        verifiedAt = null
        linkVersion++
        receiverState = next
    }

    private fun recordLinkGap(at: Long, id: String = "link-$at") {
        if (gaps.values.none { it.cause == GapCause.LINK_DOWN && it.until == null }) {
            recordGap(FlightGap(id, at, GapCause.LINK_DOWN, assignedReceiver, session))
        }
    }

    private fun recordGap(gap: FlightGap) {
        if (gap.id !in gaps) {
            gaps[gap.id] = gap
            pendingGaps[gap.id] = gap
        }
    }

    /** Admit a callback at the app boundary without waiting for disk. The caller schedules flush. */
    fun observe(value: FlightObservation): FlightEvidence? = synchronized(state) {
        require(value.wave == config.wave && isNodeId(value.node) && value.id.isNotBlank()) { "Invalid observation identity" }
        val prior = evidence[value.id]
        if (prior != null) {
            if (prior.observation != value) {
                writeFault = "Observation ID ${value.id} reused with different content"
                coverageLostByOverflow = true
            }
            return@synchronized prior
        }
        if (pendingEvidence.size >= pendingEvidenceLimit) {
            if (!coverageLostByOverflow) {
                recordGap(FlightGap("overflow-${value.receivedAt}", value.receivedAt, GapCause.EVIDENCE_OVERFLOW,
                    assignedReceiver, session))
                loseLink(ReceiverState.RECONNECTING)
            }
            coverageLostByOverflow = true
            writeFault = "Pending evidence full at ${value.receivedAt}; observation ${value.id} was lost"
            return@synchronized null
        }
        val item = FlightEvidence(value, admissionIssue(value))
        if (value.id !in evidenceOrder) {
            evidenceOrder[value.id] = (1L shl 60) + (++liveOrderCounter)
        }
        if (deferredHistoryThroughSequence > 0L && item.issue == null && value.station == config.station) {
            queueNeededFramesForObservation(value, (deferredHistoryThroughSequence + 1L) shl 20)
        }
        addEvidence(item)
        pendingEvidence.add(value.id)
        item
    }

    fun discover(node: String) = synchronized(state) {
        if (isNodeId(node)) seen.add(node)
    }

    private fun addEvidence(item: FlightEvidence) {
        val observation = item.observation
        evidence[observation.id] = item
        byNode.getOrPut(observation.node) { mutableListOf() }.add(item)
        if (item.issue == null && observation.station == config.station) {
            val node = observation.node
            admittedByNode.getOrPut(node) { mutableListOf() }.add(observation)
            val oldVersion = nodeVersion[node] ?: 0L
            val newVersion = oldVersion + 1L
            nodeVersion[node] = newVersion
            val prevMaxRx = maxReceivedAtByNode[node]
            maxReceivedAtByNode[node] = if (prevMaxRx == null || observation.receivedAt > prevMaxRx) {
                observation.receivedAt
            } else prevMaxRx
            if (observation.isOutside) hasAnyOutsideByNode[node] = true
            updateTrackCachesOnAppend(observation, oldVersion, newVersion)
        }
        if (observation.station == config.station && item.issue !in setOf(
                EvidenceIssue.IMPORTED, EvidenceIssue.WRONG_RECEIVER, EvidenceIssue.RETIRED_SESSION,
                EvidenceIssue.NO_VERIFIED_SESSION,
            )
        ) {
            seen.add(observation.node)
        }
    }

    private fun updateTrackCachesOnAppend(fix: FlightObservation, oldVersion: Long, newVersion: Long) {
        val flightIds = flightIdsByNode[fix.node] ?: return
        val measured = fix.measuredAt ?: return
        for (flightId in flightIds) {
            val flight = actions.flights[flightId] ?: continue
            updateOneTrackCache(TrackCacheKey(flightId, false), flight, fix, measured, oldVersion, newVersion)
            updateOneTrackCache(TrackCacheKey(flightId, true), flight, fix, measured, oldVersion, newVersion)
        }
    }

    private fun updateOneTrackCache(
        key: TrackCacheKey,
        flight: FlightRecord,
        fix: FlightObservation,
        measured: Long,
        oldVersion: Long,
        newVersion: Long,
    ) {
        val entry = trackCache[key] ?: return
        if (entry.projectionVersion != projectionVersion || entry.nodeVersion != oldVersion) {
            trackCache.remove(key)
            return
        }
        if (fix.receivedAt < entry.maxReceivedAt) {
            trackCache.remove(key)
            return
        }
        val relevant = (!key.currentBindingOnly || fix.receiver == assignedReceiver) &&
            flight.evidenceIssue(fix) == null
        if (!relevant) {
            entry.nodeVersion = newVersion
            entry.maxReceivedAt = maxOf(entry.maxReceivedAt, fix.receivedAt)
            return
        }
        val prevMaxMeasured = entry.maxMeasuredAt
        if (prevMaxMeasured != null && (measured <= prevMaxMeasured || measured in entry.seenMeasuredAt)) {
            trackCache.remove(key)
            return
        }
        val previous = entry.track.latest
        val freshOnReceipt = fix.receivedAt - measured in 0..config.freshMs
        val continuesOutside = freshOnReceipt && previous?.isOutside == true &&
            fix.receiver == previous.receiver && fix.session == previous.session &&
            fix.receivedAt - checkNotNull(previous.measuredAt) in 0..config.freshMs
        val confirmed = freshOnReceipt && fix.isOutside && (continuesOutside || fix.point?.zone == PointZone.OUTSIDE_FAR)
        entry.seenMeasuredAt.add(measured)
        entry.maxMeasuredAt = measured
        entry.maxReceivedAt = fix.receivedAt
        entry.nodeVersion = newVersion
        entry.track = FixTrack(
            latest = fix,
            historical = fix,
            disputed = false,
            zone = fix.point?.zone,
            outsideConfirmed = confirmed,
            outsideDetections = emptyList(),
        )
    }

    private fun admissionIssue(fix: FlightObservation): EvidenceIssue? = when {
        fix.source == ObservationSource.IMPORTED || fix.station != config.station -> EvidenceIssue.IMPORTED
        fix.source == ObservationSource.CACHE -> EvidenceIssue.CACHE
        fix.node in excluded() -> EvidenceIssue.EXCLUDED
        fix.receiver != assignedReceiver -> EvidenceIssue.WRONG_RECEIVER
        fix.session in retiredSessions -> EvidenceIssue.RETIRED_SESSION
        session == null || fix.session != session || fix.receivedAt < checkNotNull(verifiedAt) ->
            EvidenceIssue.NO_VERIFIED_SESSION
        fix.source == ObservationSource.TELEMETRY -> EvidenceIssue.TELEMETRY
        fix.invalidGpsTime -> EvidenceIssue.INVALID_GPS_TIME
        fix.measuredAt == null -> EvidenceIssue.MISSING_GPS_TIME
        !trustedClock || fix.timeUncertaintyMs !in 0..86_400_000 ||
            fix.receiptUncertaintyMs !in 0..86_400_000 -> EvidenceIssue.CLOCK_UNCERTAIN
        fix.measuredAt > fix.receivedAt -> EvidenceIssue.FUTURE_AT_RECEIPT
        fix.point?.valid != true -> EvidenceIssue.INVALID_POINT
        else -> null
    }

    private fun excluded() = config.supportNodes + config.assignedReceiver + assignedReceiver

    /** Persists a prefix of queued evidence, warnings, gaps, and delivery outcomes. */
    fun flush(): Boolean = synchronized(writes) {
        val batch = synchronized(state) {
            val fixIds = pendingEvidence.toList()
            val warningIds = pendingWarnings.toList()
            val gapIds = pendingGaps.keys.toList()
            val deliveryIds = pendingDeliveries.toList()
            val records = fixIds.map {
                FlightJournalEntry.Evidence(evidence.getValue(it))
            } + warningIds.map { FlightJournalEntry.Warning(warnings.getValue(it)) } +
                gapIds.map { FlightJournalEntry.Gap(pendingGaps.getValue(it)) } +
                deliveryIds.map { FlightJournalEntry.WarningDelivery(warningDeliveries.getValue(it)) }
            PendingBatch(fixIds, warningIds, gapIds, deliveryIds, records)
        }
        if (batch.entries.isEmpty()) return@synchronized storageFault() == null
        try {
            journal.append(batch.entries)
        } catch (error: IOException) {
            synchronized(state) { writeFault = error.message ?: "Evidence or warnings could not commit" }
            return@synchronized false
        }
        synchronized(state) {
            val flushedSeq = (journal as? FileFlightJournal)?.currentSequence()
            if (flushedSeq != null && flushedSeq > 0L) {
                for ((idx, id) in batch.fixIds.withIndex()) {
                    evidenceFrameSeq[id] = flushedSeq
                    evidenceOrder[id] = frameOrder(flushedSeq, idx)
                }
            }
            for (entry in batch.entries) {
                when (entry) {
                    is FlightJournalEntry.Evidence ->
                        if (entry.value.observation.station == config.station) updateLastDurableAt(entry.value.observation.receivedAt)
                    is FlightJournalEntry.Warning -> updateLastDurableAt(entry.value.detectedAt)
                    is FlightJournalEntry.Gap -> updateLastDurableAt(entry.value.until ?: entry.value.from)
                    else -> Unit
                }
            }
            pendingEvidence.removeAll(batch.fixIds.toSet())
            pendingWarnings.removeAll(batch.warningIds.toSet())
            pendingGaps.keys.removeAll(batch.gapIds.toSet())
            pendingDeliveries.removeAll(batch.deliveryIds.toSet())
            if (!coverageLostByOverflow) writeFault = null
        }
        true
    }

    private data class PendingBatch(
        val fixIds: List<String>, val warningIds: List<WarningKey>, val gapIds: List<String>,
        val deliveryIds: List<WarningKey>, val entries: List<FlightJournalEntry>,
    )

    /** Records warning delivery outcome separately from detection; flushed durably via [flush]. */
    fun recordWarningDelivery(
        warning: FlightWarning,
        outcome: DeliveryOutcome,
        updatedAt: Long,
        postedAt: Long? = null,
        attempts: Int = 1,
        detail: String? = null,
    ) = synchronized(state) {
        val prev = warningDeliveries[warning.key]
        val record = FlightWarningDelivery(
            kind = warning.kind,
            flight = warning.member.flight,
            origin = warning.thresholdOrReceiptAt,
            observationId = warning.observation?.id,
            outcome = outcome,
            updatedAt = updatedAt,
            postedAt = postedAt ?: prev?.postedAt,
            attempts = attempts,
            detail = detail,
        )
        warningDeliveries[warning.key] = record
        pendingDeliveries.add(warning.key)
    }

    fun warningDelivery(warning: FlightWarning): FlightWarningDelivery? =
        synchronized(state) { warningDeliveries[warning.key] }

    fun warningDeliveries(): List<FlightWarningDelivery> =
        synchronized(state) { warningDeliveries.values.toList() }

    /** Warnings whose latest durable/in-memory delivery outcome is not POSTED (includes legacy warnings with no record). */
    fun undeliveredWarnings(): List<FlightWarning> = synchronized(state) {
        warnings.values.filter { warningDeliveries[it.key]?.outcome != DeliveryOutcome.POSTED }
    }

    fun hasPendingWrites(): Boolean = synchronized(state) {
        pendingEvidence.isNotEmpty() || pendingWarnings.isNotEmpty() ||
            pendingGaps.isNotEmpty() || pendingDeliveries.isNotEmpty()
    }

    fun reportStorageFault(detail: String) = synchronized(state) { writeFault = detail }

    fun storageFault(): String? = synchronized(state) { writeFault ?: recoveryFault }

    fun evidenceFor(node: String): List<FlightEvidence> {
        if (deferredHistoryThroughSequence > 0L) hydrateDeferredHistory()
        return synchronized(state) { byNode[node].orEmpty().toList() }
    }

    fun eligibility(flightId: String, observationId: String): EvidenceIssue? {
        if (deferredHistoryThroughSequence > 0L) hydrateDeferredHistory()
        return synchronized(state) {
            val flight = actions.flights.getValue(flightId)
            val item = evidence.getValue(observationId)
            require(flight.member.node == item.observation.node)
            item.issue ?: flight.evidenceIssue(item.observation)
        }
    }

    fun actionHistory(): List<FlightAction> = synchronized(state) { accepted.values.map { it.value } }

    private fun admitted(node: String, now: Long): List<FlightObservation> {
        val all = admittedByNode[node] ?: return emptyList()
        val maxRx = maxReceivedAtByNode[node] ?: return emptyList()
        return if (now >= maxRx) all else all.filter { it.receivedAt <= now }
    }

    private fun flightFixes(flight: FlightRecord, now: Long) = admitted(flight.member.node, now).filter {
        flight.evidenceIssue(it) == null
    }

    private fun currentBinding(fixes: List<FlightObservation>) = fixes.filter { it.receiver == assignedReceiver }

    private fun trackFor(flight: FlightRecord, now: Long, currentBindingOnly: Boolean): FixTrack {
        val node = flight.member.node
        val maxRx = maxReceivedAtByNode[node]
        if (maxRx == null) return FixTrack(null, null, false, null, false, emptyList())
        val nv = nodeVersion[node] ?: 0L
        val key = TrackCacheKey(flight.member.flight, currentBindingOnly)
        if (now >= maxRx) {
            val cached = trackCache[key]
            if (cached != null && cached.projectionVersion == projectionVersion && cached.nodeVersion == nv) {
                return cached.track
            }
        }
        val eligible = flightFixes(flight, now)
        val target = if (currentBindingOnly) currentBinding(eligible) else eligible
        val track = evaluateTrack(target, config.freshMs)
        if (now >= maxRx) {
            val seen = mutableSetOf<Long>()
            var maxMeasured: Long? = null
            for (fix in target) {
                val measured = checkNotNull(fix.measuredAt)
                seen.add(measured)
                if (maxMeasured == null || measured > maxMeasured) maxMeasured = measured
            }
            trackCache[key] = TrackCacheEntry(nv, projectionVersion, maxRx, maxMeasured, track, seen)
        }
        return track
    }

    private fun isFresh(fix: FlightObservation?, now: Long): Boolean =
        fix?.measuredAt?.let { now - it in 0..config.freshMs } == true

    private fun hasCoveragePoint(fix: FlightObservation?, now: Long): Boolean =
        fix != null && fix.session == session && verifiedAt?.let { since ->
            fix.receivedAt - fix.receiptUncertaintyMs >= since && fix.measuredAt!! - fix.timeUncertaintyMs >= since
        } == true && isFresh(fix, now)

    private fun readiness(now: Long): Map<String, MissingReadyReason> {
        val missing = linkedMapOf<String, MissingReadyReason>()
        for ((node, since) in actions.staged) {
            val current = currentBinding(admitted(node, now))
            val track = evaluateTrack(current.filter { it.intervalIssue(since, null, false) == null }, config.freshMs)
            val last = track.latest
            val reason = when {
                hasCoveragePoint(last, now) && trustedClock && storageFault() == null && !coverageLostByOverflow -> null
                last != null && !isFresh(last, now) -> MissingReadyReason.GPS_STALE
                last != null -> MissingReadyReason.COVERAGE_UNKNOWN
                track.disputed -> MissingReadyReason.GPS_UNAVAILABLE
                node !in seen -> MissingReadyReason.NEVER_HEARD_HERE
                current.isNotEmpty() -> MissingReadyReason.AWAITING_POST_SELECTION_FIX
                else -> MissingReadyReason.GPS_UNAVAILABLE
            }
            if (reason != null) missing[node] = reason
        }
        return missing
    }

    fun snapshot(now: Long): FlightSnapshot {
        if (hasPendingSelectiveFrames && !deferSelectiveReadsToCaller) resolvePendingSelectiveFrames()
        return synchronized(state) {
        val open = linkedSetOf<String>()
        val fresh = linkedSetOf<String>()
        val stale = linkedSetOf<String>()
        val noFix = linkedSetOf<String>()
        val unknown = linkedSetOf<String>()
        val inside = linkedSetOf<String>()
        val pending = linkedSetOf<String>()
        val confirmed = linkedSetOf<String>()
        val disputed = linkedSetOf<String>()
        val currentLast = linkedMapOf<String, FlightObservation>()
        val historicalLast = linkedMapOf<String, FlightObservation>()
        val fault = storageFault()
        val coverageAllowed = fault == null && !coverageLostByOverflow && trustedClock
        val allUncertainNodes = (uncertainNodes + pendingSelectiveFramesByNode.keys).toSet()
        val conflictNodes = conflicts.values.flatten().flatMap { action ->
            action.members.map { it.node } + action.selected + action.removed
        }.toSet()
        for ((flightId, flight) in actions.flights) {
            if (flight.status == FlightStatus.VOIDED) continue
            trackFor(flight, now, currentBindingOnly = false).historical?.let { historicalLast[flightId] = it }
            val track = trackFor(flight, now, currentBindingOnly = true)
            val last = track.latest
            if (last != null) currentLast[flightId] = last
            if (flight.status != FlightStatus.OPEN) continue
            val node = flight.member.node
            open.add(node)
            val freshFix = isFresh(last, now)
            if (last == null) noFix.add(node) else if (freshFix) fresh.add(node) else stale.add(node)
            if (track.disputed) disputed.add(node)
            if (!coverageAllowed || !hasCoveragePoint(last, now) || node in conflictNodes || node in allUncertainNodes) {
                unknown.add(node)
                continue
            }
            when (track.zone) {
                PointZone.INSIDE -> inside.add(node)
                PointZone.OUTSIDE_NEAR, PointZone.OUTSIDE_FAR ->
                    if (track.outsideConfirmed) confirmed.add(node) else pending.add(node)
                else -> Unit
            }
        }
        val missing = readiness(now)
        val coverage = when {
            session == null -> CoverageState.RECONNECTING
            unknown.isNotEmpty() -> CoverageState.AWAITING_NEW_FIX
            else -> CoverageState.CURRENT
        }
        FlightSnapshot(
            revision = actions.revision, recorder = actions.recorder,
            staged = actions.staged.keys.toSet(), ready = actions.staged.keys - missing.keys,
            missingReady = missing, open = open, fresh = fresh, stale = stale, noFix = noFix, locationUnknown = unknown,
            landed = actions.flights.values.filter { it.status == FlightStatus.LANDED }.map { it.member },
            retrieved = actions.flights.values.filter { it.status == FlightStatus.RETRIEVED }.map { it.member },
            otherNodes = seen - actions.selection - actions.deselected -
                actions.flights.values.map { it.member.node }.toSet() - excluded(),
            flights = actions.flights.toMap(), lastFixByFlight = currentLast, historyFixByFlight = historicalLast,
            outsidePending = pending, outsideConfirmed = confirmed, measuredInside = inside, disputed = disputed,
            conflicts = conflicts.mapValues { it.value.toList() },
            countDiscrepancy = actions.expectedCount?.minus(actions.selection.size) ?: 0,
            receiver = receiverState, coverage = coverage, gaps = gaps.values.toList(),
            allInside = open.isNotEmpty() && inside == open && actions.recorder == config.station &&
                conflicts.isEmpty() && allUncertainNodes.isEmpty() && !authorityUncertain && coverageAllowed &&
                actions.expectedCount?.let {
                    it == actions.selection.size
                } != false,
            clockTrusted = trustedClock, storageFault = fault,
            pendingEvidenceIds = pendingEvidence.map { evidence.getValue(it).observation.node }.toSet(),
            warningHistory = warnings.values.toList(),
            expectedCount = actions.expectedCount,
            selectedRoster = actions.selection.toSet(),
            uncertainNodes = allUncertainNodes,
        )
    }
    }

    /** Earliest logical warning transition, independent of the caller's BLE and persistence workers. */
    fun nextWakeAt(now: Long): Long? {
        if (hasPendingSelectiveFrames && !deferSelectiveReadsToCaller) resolvePendingSelectiveFrames()
        return synchronized(state) {
            candidates(now).asSequence().filterNot(::alreadyWarned).minOfOrNull { maxOf(now, it.eligibleAt) }
        }
    }

    /** Call after ingesting the events at this instant. Returned warnings have never been emitted here. */
    fun tick(now: Long): List<FlightWarning> {
        if (hasPendingSelectiveFrames && !deferSelectiveReadsToCaller) resolvePendingSelectiveFrames()
        return synchronized(state) {
            val added = mutableListOf<FlightWarning>()
            for (candidate in candidates(now)) {
                if (candidate.eligibleAt > now || alreadyWarned(candidate)) continue
                val reopened = recoveryTime
                val recovered = if (reopened != null && candidate.dueAt < reopened) {
                    candidate.copy(dueAt = reopened + config.warningWindowMs, originalDueAt = candidate.dueAt, resumedAt = reopened)
                } else candidate
                warnings[recovered.key] = recovered
                pendingWarnings.add(recovered.key)
                added.add(recovered)
            }
            recoveryTime = null
            added
        }
    }

    private fun alreadyWarned(candidate: FlightWarning): Boolean {
        if (candidate.key in warnings) return true
        if (candidate.kind != WarningKind.FIRST_OUTSIDE_PENDING && candidate.kind != WarningKind.HISTORICAL_OUTSIDE) {
            return false
        }
        val otherKind = if (candidate.kind == WarningKind.FIRST_OUTSIDE_PENDING) WarningKind.HISTORICAL_OUTSIDE
            else WarningKind.FIRST_OUTSIDE_PENDING
        return candidate.key.copy(kind = otherKind) in warnings
    }

    private fun candidates(now: Long): List<FlightWarning> {
        val result = mutableListOf<FlightWarning>()
        for (flight in actions.flights.values) {
            if (flight.member.node !in uncertainNodes &&
                flight.member.node !in pendingSelectiveFramesByNode &&
                hasAnyOutsideByNode[flight.member.node] == true
            ) {
                result += cachedOutsideWarnings(flight, now)
            }
            if (flight.status != FlightStatus.OPEN) continue
            val member = flight.member
            val last = trackFor(flight, now, currentBindingOnly = true).latest
            val launch = flight.launchAt
            if (launch == null) {
                val knownAt = accepted[flight.launchAction]?.appliedAt?.coerceAtLeast(flight.authoredAt)
                    ?: flight.authoredAt
                result.add(warning(WarningKind.LAUNCH_TIME_UNKNOWN, member, knownAt, knownAt, now))
            } else if (last != null) {
                val threshold = checkNotNull(last.measuredAt) + config.freshMs
                val onset = maxOf(threshold, last.receivedAt)
                result.add(warning(WarningKind.GPS_STALE, member, onset, maxOf(threshold + 1, last.receivedAt), now))
            } else {
                val threshold = launch + config.freshMs
                result.add(warning(WarningKind.NO_VALID_FIX, member, threshold, threshold + 1, now))
            }
            untrustedSince?.let { result.add(warning(WarningKind.CLOCK_CHECK, member, it, it, now)) }
        }
        return result
    }

    private fun cachedOutsideWarnings(flight: FlightRecord, now: Long): List<FlightWarning> {
        val node = flight.member.node
        val maxRx = maxReceivedAtByNode[node] ?: return emptyList()
        val windows = boundaryWindows[flight.member.flight] ?: return emptyList()
        val lastWindowAppliedAt = windows.lastOrNull()?.appliedAt ?: return emptyList()
        val nv = nodeVersion[node] ?: 0L
        if (now >= maxRx && now >= lastWindowAppliedAt) {
            val cached = outsideWarningCache[flight.member.flight]
            if (cached != null &&
                cached.projectionVersion == projectionVersion &&
                cached.nodeVersion == nv &&
                cached.maxReceivedAt == maxRx &&
                cached.lastWindowAppliedAt == lastWindowAppliedAt
            ) {
                return if (cached.templates.isEmpty()) emptyList() else cached.templates.map { it.copy(detectedAt = now) }
            }
        }
        val admitted = admitted(node, now)
        if (admitted.none { it.isOutside }) {
            if (now >= maxRx && now >= lastWindowAppliedAt) {
                outsideWarningCache[flight.member.flight] = OutsideWarningCacheEntry(
                    nv, projectionVersion, maxRx, lastWindowAppliedAt, emptyList(),
                )
            }
            return emptyList()
        }
        val computed = outsideWarnings(flight, admitted, now)
        if (now >= maxRx && now >= lastWindowAppliedAt) {
            outsideWarningCache[flight.member.flight] = OutsideWarningCacheEntry(
                nv, projectionVersion, maxRx, lastWindowAppliedAt, computed,
            )
        }
        return computed
    }

    private fun outsideWarnings(flight: FlightRecord, fixes: List<FlightObservation>, now: Long): List<FlightWarning> {
        val result = linkedMapOf<String, FlightWarning>()
        val windows = boundaryWindows.getValue(flight.member.flight)
        for ((index, window) in windows.withIndex()) {
            if (window.appliedAt > now) break
            val next = windows.getOrNull(index + 1)
            val previous = windows.getOrNull(index - 1)
            // Rebuild the interval known at each receipt. A committed end or correction
            // must not erase a detection that was eligible before that action took effect.
            val eligible = fixes.filter {
                (next == null || it.receivedAt < next.appliedAt) && window.flight.evidenceIssue(it) == null
            }
            val track = evaluateTrack(eligible, config.freshMs, associatedAt = window.appliedAt)
            for ((fix, historical) in track.outsideDetections) {
                if (fix.receivedAt < window.appliedAt && previous != null && previous.flight.evidenceIssue(fix) == null) {
                    continue
                }
                val kind = if (historical || flight.evidenceIssue(fix) != null) WarningKind.HISTORICAL_OUTSIDE
                    else WarningKind.FIRST_OUTSIDE_PENDING
                val onset = maxOf(fix.receivedAt, window.appliedAt)
                result.putIfAbsent(fix.id, warning(kind, flight.member, fix.receivedAt, onset, now, fix, deadlineBase = onset))
            }
        }
        return result.values.toList()
    }

    private fun warning(
        kind: WarningKind, member: FlightMember, origin: Long, eligible: Long, now: Long,
        item: FlightObservation? = null, deadlineBase: Long = origin,
    ) = FlightWarning(kind, member, origin, eligible, now, deadlineBase + config.warningWindowMs, item)
}
