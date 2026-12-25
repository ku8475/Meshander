package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ActionResult
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FlightAction
import com.meshand.app.domain.flightlog.FlightMember
import com.meshand.app.domain.flightlog.FlightStatus
import com.meshand.app.ui.flights.FlightIntent
import com.meshand.app.ui.flights.FlightTarget
import com.meshand.app.ui.flights.LandingTime
import com.meshand.app.ui.flights.LaunchTime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

const val MAX_SIMULTANEOUS_OPEN_TAGS = 90

data class PendingMarkerFault(val detail: String, val unreadable: Boolean = false)

/**
 * UI-adjacent coordinator state separated from durable [FlightControllerState] so draft departure
 * subsets and in-flight/retryable commits never optimistically mutate committed flight counts.
 */
data class FlightsAdapterState(
    val draftDepartureIds: Set<String> = emptySet(),
    val draftExpectedCount: Int? = null,
    val draftNewStageIds: Set<String> = emptySet(),
    val inFlightAction: PendingOperatorAction? = null,
    val retryableAction: PendingOperatorAction? = null,
    val lastError: String? = null,
    val reconciliationNotice: String? = null,
    val loadingPendingAction: Boolean = false,
    val resolvingPendingMarker: Boolean = false,
    val retryMarkerSaved: Boolean = false,
    val markerFault: PendingMarkerFault? = null,
    val waveInstance: Long? = null,
) {
    val writingPendingAction: Boolean get() = inFlightAction != null || resolvingPendingMarker
    val hasPendingCommit: Boolean get() = writingPendingAction || loadingPendingAction
    val hasRetryableAction: Boolean get() = retryableAction != null
    val hasRetryableLaunch: Boolean get() = retryableAction?.action?.kind == ActionKind.LAUNCH
}

/**
 * Guarded production adapter between [FlightIntent]s and [FlightLogController].
 *
 * Enforces authority, station/wave/revision/flight/operator identity, excluded IDs, the 90-tag
 * simultaneous open operating limit, single-flight concurrency, exact action ID preservation across
 * retries, and post-fault / post-restart journal reconciliation at the commit boundary.
 */
class FlightsLiveAdapter(
    private val controller: FlightLogController,
    private val pendingStore: PendingActionStore,
    private val clock: CalibratedClock,
    private val pendingIo: Executor = Executor { it.run() },
) {
    private val lock = Any()
    private val _state = MutableStateFlow(FlightsAdapterState(waveInstance = -1L))
    val state: StateFlow<FlightsAdapterState> = _state.asStateFlow()

    private data class WaveInstance(val station: String, val wave: String, val instance: Long)

    private var activeWave: WaveInstance? = null
    private var reconciledWave: WaveInstance? = null

    fun canCommitActions(controllerState: FlightControllerState): Boolean =
        checkAuthorityError(controllerState) == null && !_state.value.hasPendingCommit &&
            !_state.value.hasRetryableAction && _state.value.markerFault == null

    /** Reconciles adapter draft and pending state whenever the active wave changes. */
    fun syncWithControllerState(controllerState: FlightControllerState) {
        val waveToLoad = synchronized(lock) {
            if (controllerState.waveInstance != controller.state.value.waveInstance) return
            val station = controllerState.stationId
            val wave = controllerState.waveId
            if (controllerState.lifecycle == WaveLifecycleState.INACTIVE || station == null || wave == null) {
                if (activeWave != null) {
                    activeWave = null
                    reconciledWave = null
                    _state.value = FlightsAdapterState(waveInstance = -1L)
                }
                return
            }
            val key = WaveInstance(station, wave, controllerState.waveInstance)
            if (activeWave != key) {
                activeWave = key
                reconciledWave = null
                _state.value = FlightsAdapterState(waveInstance = key.instance, loadingPendingAction = true)
            }

            val needsLoad = controllerState.lifecycle == WaveLifecycleState.ACTIVE &&
                !controllerState.recoveryInProgress && reconciledWave != key
            if (needsLoad) {
                reconciledWave = key
                _state.value = _state.value.copy(loadingPendingAction = true)
            }

            val snap = controllerState.snapshot
            val current = _state.value
            if (snap != null) {
                val frozen = current.inFlightAction ?: current.retryableAction
                val departures = if (frozen?.action?.kind == ActionKind.LAUNCH) {
                    departureIds(frozen)
                } else {
                    current.draftDepartureIds.intersect(snap.staged)
                }
                val preStage = if (snap.revision == null && snap.staged.isEmpty()) {
                    current.draftNewStageIds
                } else emptySet()
                if (departures != current.draftDepartureIds || preStage != current.draftNewStageIds) {
                    _state.value = current.copy(draftDepartureIds = departures, draftNewStageIds = preStage)
                }
            }
            key.takeIf { needsLoad }
        }
        waveToLoad?.let { key -> pendingIo.execute { restorePending(key) } }
    }

    private fun readMarker(station: String, wave: String): PendingMarkerRead =
        try {
            pendingStore.read(station, wave)
        } catch (_: Exception) {
            PendingMarkerRead.Unreadable("Could not read the saved action marker.")
        }

    private fun restorePending(key: WaveInstance): ActionResult? {
        val restored = readMarker(key.station, key.wave)
        val pending = (restored as? PendingMarkerRead.Saved)?.pending
        if (controller.state.value.waveInstance != key.instance) return null
        val known = pending?.let { journalOutcome(it, key.instance) }
        val cleanupError = if (known?.status == ApplyStatus.DUPLICATE) clearMarker(pending) else null
        return synchronized(lock) {
            if (activeWave != key || controller.state.value.waveInstance != key.instance) return null
            val current = _state.value.copy(loadingPendingAction = false)
            _state.value = when {
                restored is PendingMarkerRead.Unreadable -> current.copy(
                    markerFault = PendingMarkerFault(restored.detail, unreadable = true),
                )
                pending == null -> current.copy(markerFault = null, retryMarkerSaved = false, lastError = null)
                known?.status == ApplyStatus.DUPLICATE -> current.copy(
                    markerFault = cleanupError,
                    retryableAction = current.retryableAction?.takeUnless { it == pending },
                    retryMarkerSaved = false,
                    lastError = null,
                    reconciliationNotice = "Reconciled: ${pending.action.id} was already committed in the journal.",
                )
                current.retryableAction != null && current.retryableAction != pending -> current.copy(
                    markerFault = PendingMarkerFault("The saved marker differs from the action awaiting review."),
                )
                else -> current.copy(
                    retryableAction = pending,
                    retryMarkerSaved = true,
                    markerFault = null,
                    draftDepartureIds = if (pending.action.kind == ActionKind.LAUNCH) departureIds(pending)
                        else current.draftDepartureIds,
                    lastError = known?.detail ?: "Unconfirmed action ${pending.action.id} restored. Review it before retrying.",
                )
            }
            _state.value.markerFault?.let { ActionResult(ApplyStatus.STORAGE_FAULT, it.detail) }
        }
    }

    private fun departureIds(pending: PendingOperatorAction): Set<String> =
        pending.action.members.mapTo(LinkedHashSet()) { it.node }

    fun clearNotices() {
        synchronized(lock) {
            _state.value = _state.value.copy(lastError = null, reconciliationNotice = null)
        }
    }

    /** Dispatches a UI [FlightIntent] through all commit-boundary guards. */
    fun dispatch(intent: FlightIntent): CompletableFuture<ActionResult?> {
        val controllerState = controller.state.value
        syncWithControllerState(controllerState)
        if (_state.value.loadingPendingAction) return setError("Checking for a saved pending action.")

        return when (intent) {
            is FlightIntent.ToggleTag -> handleToggleTag(intent.nodeId, controllerState)
            FlightIntent.SelectEligible -> handleSelectEligible(controllerState)
            FlightIntent.ClearSelection -> handleClearSelection()
            is FlightIntent.DiscardPendingAction -> handleDiscardPending(controllerState)
            FlightIntent.RetryLaunch -> retryPendingAction(controllerState)
            FlightIntent.RetryPendingMarkerRead -> retryMarkerRead(controllerState)
            is FlightIntent.ResolveUnreadableMarker -> resolveUnreadableMarker(intent, controllerState)
            is FlightIntent.AddKnownTag -> handleAddKnownTag(intent.nodeId, controllerState)
            is FlightIntent.StageNodes -> handleStageNodes(intent.nodeIds, controllerState)
            is FlightIntent.RemoveStagedTag -> handleRemoveStaged(intent.nodeId, controllerState)
            is FlightIntent.SetExpectedCount -> handleSetExpectedCount(intent.count, controllerState)
            is FlightIntent.ConfirmLaunch -> handleConfirmLaunch(intent.nodeIds, controllerState)
            is FlightIntent.RecordLanding -> handleRecordLanding(intent.target, intent.time, intent.reason, controllerState)
            is FlightIntent.CorrectLanding -> handleCorrectLanding(intent.target, intent.time, intent.reason, controllerState)
            is FlightIntent.RecordRetrieval -> handleRecordRetrieval(intent.target, controllerState)
            is FlightIntent.Restage -> handleRestage(intent.target, controllerState)
            is FlightIntent.CorrectLaunch -> handleCorrectLaunch(intent.target, intent.time, intent.reason, controllerState)
            is FlightIntent.RecordMissedDeparture -> handleMissedDeparture(intent.nodeId, intent.time, intent.reason, controllerState)
            is FlightIntent.VoidLaunch -> handleVoidLaunch(intent.target, intent.reason, controllerState)
        }
    }

    private fun handleToggleTag(nodeId: String, cs: FlightControllerState): CompletableFuture<ActionResult?> {
        synchronized(lock) {
            val current = _state.value
            if (current.inFlightAction != null || current.retryableAction != null) {
                return CompletableFuture.completedFuture(null)
            }
            val snap = cs.snapshot ?: return CompletableFuture.completedFuture(null)
            if (nodeId !in snap.staged) {
                _state.value = current.copy(lastError = "Only committed staged tags can be toggled for departure.")
                return CompletableFuture.completedFuture(null)
            }
            val next = if (nodeId in current.draftDepartureIds) {
                current.draftDepartureIds - nodeId
            } else {
                current.draftDepartureIds + nodeId
            }
            _state.value = current.copy(draftDepartureIds = next, lastError = null)
        }
        return CompletableFuture.completedFuture(null)
    }

    private fun handleSelectEligible(cs: FlightControllerState): CompletableFuture<ActionResult?> {
        synchronized(lock) {
            val current = _state.value
            if (current.inFlightAction != null || current.retryableAction != null) {
                return CompletableFuture.completedFuture(null)
            }
            val snap = cs.snapshot ?: return CompletableFuture.completedFuture(null)
            _state.value = current.copy(draftDepartureIds = snap.staged.toSet(), lastError = null)
        }
        return CompletableFuture.completedFuture(null)
    }

    private fun handleClearSelection(): CompletableFuture<ActionResult?> {
        synchronized(lock) {
            val current = _state.value
            if (current.inFlightAction != null || current.retryableAction != null) {
                return CompletableFuture.completedFuture(null)
            }
            _state.value = current.copy(draftDepartureIds = emptySet(), lastError = null)
        }
        return CompletableFuture.completedFuture(null)
    }

    private fun handleDiscardPending(cs: FlightControllerState): CompletableFuture<ActionResult?> {
        val pending = synchronized(lock) {
            val current = _state.value
            if (current.hasPendingCommit) {
                return CompletableFuture.completedFuture(rejected("Wait for the pending action operation to finish."))
            }
            if (activeWave?.instance != cs.waveInstance) return setError("Active flight wave changed.")
            if (current.markerFault != null) return setError("Review the saved action marker first.")
            val existing = current.retryableAction ?: return CompletableFuture.completedFuture(null)
            _state.value = current.copy(inFlightAction = existing, retryableAction = null)
            existing
        }
        val out = CompletableFuture<ActionResult?>()
        pendingIo.execute {
            val error = clearMarker(pending)
            synchronized(lock) {
                val current = _state.value
                if (activeWave?.instance == cs.waveInstance && current.inFlightAction === pending) {
                    _state.value = current.copy(
                        inFlightAction = null,
                        retryableAction = pending.takeIf { error != null },
                        retryMarkerSaved = error != null && current.retryMarkerSaved,
                        markerFault = error,
                        draftDepartureIds = if (error != null) current.draftDepartureIds else
                            controller.state.value.snapshot?.staged.orEmpty().intersect(current.draftDepartureIds),
                        lastError = null,
                        reconciliationNotice = if (error == null) "Discarded unconfirmed action ${pending.action.id}." else null,
                    )
                }
            }
            out.complete(error?.let { ActionResult(ApplyStatus.STORAGE_FAULT, it.detail) })
        }
        return out
    }

    private fun retryMarkerRead(cs: FlightControllerState): CompletableFuture<ActionResult?> {
        val key = synchronized(lock) {
            val current = _state.value
            val wave = activeWave?.takeIf { it.instance == cs.waveInstance }
                ?: return setError("Active flight wave changed.")
            if (current.hasPendingCommit || current.markerFault == null) {
                return setError("There is no saved marker fault ready for a read retry.")
            }
            _state.value = current.copy(loadingPendingAction = true, lastError = null)
            wave
        }
        val out = CompletableFuture<ActionResult?>()
        pendingIo.execute { out.complete(restorePending(key)) }
        return out
    }

    private fun resolveUnreadableMarker(
        intent: FlightIntent.ResolveUnreadableMarker,
        cs: FlightControllerState,
    ): CompletableFuture<ActionResult?> {
        val reason = intent.reason.trim()
        if (reason.isEmpty() || reason.length > 1_000) return setError("Enter recovery notes of 1–1000 characters.")
        checkAuthorityError(cs)?.let { return setError(it) }
        val snapshot = cs.snapshot ?: return setError("Flight projection unavailable.")
        if (cs.storage.fault != null || snapshot.revision != intent.reviewedRevision) {
            return setError("Check the durable log and review the current revision before resolving the marker.")
        }
        val key = synchronized(lock) {
            val current = _state.value
            val wave = activeWave?.takeIf { it.instance == cs.waveInstance }
                ?: return setError("Active flight wave changed.")
            if (current.hasPendingCommit || current.markerFault?.unreadable != true) {
                return setError("There is no unreadable marker ready for recovery.")
            }
            _state.value = current.copy(resolvingPendingMarker = true, lastError = null)
            wave
        }
        val out = CompletableFuture<ActionResult?>()
        pendingIo.execute {
            val latest = controller.state.value
            val term = effectiveTerm(cs, key.station)
            val outcome = when {
                latest.waveInstance != key.instance || checkAuthorityError(latest) != null ||
                    latest.authorityGeneration != cs.authorityGeneration ||
                    latest.operatorId != cs.operatorId || term != effectiveTerm(latest, key.station) ||
                    latest.storage.fault != null || latest.snapshot?.revision != snapshot.revision ->
                    rejected("Wave, recorder or durable revision changed. Review the marker again.")
                else -> try {
                    pendingStore.archiveUnreadable(
                        key.station, key.wave, PendingMarkerDecision(
                            cs.operatorId.orEmpty().trim(), term, clock.nowUtcMs(), snapshot.revision,
                            snapshot.open, reason,
                        ),
                    )
                    null
                } catch (_: Exception) {
                    ActionResult(ApplyStatus.STORAGE_FAULT, "Could not archive the marker. Retry the read or resolve it again.")
                }
            }
            synchronized(lock) {
                val current = _state.value
                if (activeWave == key && controller.state.value.waveInstance == key.instance) {
                    _state.value = current.copy(
                        resolvingPendingMarker = false,
                        markerFault = current.markerFault.takeIf { outcome != null },
                        retryMarkerSaved = outcome != null && current.retryMarkerSaved,
                        lastError = outcome?.detail,
                        reconciliationNotice = if (outcome == null) {
                            "Damaged marker archived with the recovery decision. Durable flights preserved."
                        } else null,
                    )
                }
            }
            out.complete(outcome)
        }
        return out
    }

    private fun handleAddKnownTag(rawId: String, cs: FlightControllerState): CompletableFuture<ActionResult?> {
        val normalized = rawId.trim().lowercase(Locale.ROOT)
        if (!isCanonicalNodeId(normalized)) {
            return setError("Enter a canonical 8-digit hex node ID such as !000000ab.")
        }
        val excluded = excludedSet(cs)
        if (normalized in excluded) {
            return setError("$normalized is excluded (receiver or support node).")
        }
        return handleStageNodes(setOf(normalized), cs)
    }

    private fun handleStageNodes(rawNodeIds: Set<String>, cs: FlightControllerState): CompletableFuture<ActionResult?> {
        val normalized = rawNodeIds.mapTo(LinkedHashSet()) { it.trim().lowercase(Locale.ROOT) }
        if (normalized.isEmpty()) return setError("Select at least one tag to stage.")
        if (normalized.any { !isCanonicalNodeId(it) }) {
            return setError("All staged IDs must be canonical lowercase 8-hex with '!'.")
        }
        val excluded = excludedSet(cs)
        val forbidden = normalized.filter { it in excluded }
        if (forbidden.isNotEmpty()) {
            return setError("Excluded receiver/support node(s) cannot be staged: ${forbidden.joinToString(", ")}.")
        }
        val snap = cs.snapshot ?: return setError("Flight wave is not active.")
        val authorityErr = checkAuthorityError(cs)
        if (authorityErr != null) return setError(authorityErr)

        val alreadyActiveOrClosed = normalized.filter { node ->
            snap.flights.values.any { it.member.node == node && it.status != FlightStatus.VOIDED }
        }
        if (alreadyActiveOrClosed.isNotEmpty()) {
            return setError("Use flight detail to recover or re-stage: ${alreadyActiveOrClosed.joinToString(", ")}.")
        }
        val alreadyStaged = normalized.intersect(snap.staged)
        val toAdd = normalized - snap.staged
        if (toAdd.isEmpty()) {
            synchronized(lock) {
                val cur = _state.value
                if (cur.inFlightAction == null && cur.retryableAction == null) {
                    _state.value = cur.copy(draftDepartureIds = cur.draftDepartureIds + alreadyStaged, lastError = null)
                }
            }
            return CompletableFuture.completedFuture(null)
        }
        val projectedRoster = snap.selectedRoster + toAdd
        val openCount = snap.open.size
        if (openCount + (snap.staged.size + toAdd.size) > MAX_SIMULTANEOUS_OPEN_TAGS && projectedRoster.size > MAX_SIMULTANEOUS_OPEN_TAGS) {
            return setError("Wave limit is $MAX_SIMULTANEOUS_OPEN_TAGS tags ($openCount open, ${snap.staged.size} staged, ${toAdd.size} new).")
        }
        if (snap.open.size + toAdd.size > MAX_SIMULTANEOUS_OPEN_TAGS) {
            return setError("Cannot stage beyond the $MAX_SIMULTANEOUS_OPEN_TAGS-tag limit ($openCount already open).")
        }

        val nowUtc = clock.nowUtcMs()
        val isInitialStage = snap.revision == null && snap.staged.isEmpty() && snap.flights.isEmpty()
        val expected = if (isInitialStage) {
            _state.value.draftExpectedCount ?: toAdd.size
        } else {
            null
        }
        val action = buildAction(
            cs = cs,
            kind = if (isInitialStage) ActionKind.STAGE else ActionKind.AMEND,
            authoredAt = nowUtc,
            selected = toAdd,
            expectedCount = expected,
        ) ?: return setError("Unable to construct staging action.")
        return submitAction(action, snap.revision, cs) { committed ->
            if (committed) {
                synchronized(lock) {
                    val cur = _state.value
                    _state.value = cur.copy(
                        draftDepartureIds = cur.draftDepartureIds + toAdd + alreadyStaged,
                        draftNewStageIds = emptySet(),
                        draftExpectedCount = null,
                    )
                }
            }
        }
    }

    private fun handleRemoveStaged(nodeId: String, cs: FlightControllerState): CompletableFuture<ActionResult?> {
        val snap = cs.snapshot ?: return setError("Flight wave is not active.")
        if (nodeId !in snap.staged) return setError("$nodeId is not currently staged.")
        val nowUtc = clock.nowUtcMs()
        val action = buildAction(
            cs = cs,
            kind = ActionKind.AMEND,
            authoredAt = nowUtc,
            removed = setOf(nodeId),
        ) ?: return setError("Unable to construct amendment action.")
        return submitAction(action, snap.revision, cs) { committed ->
            if (committed) {
                synchronized(lock) {
                    val cur = _state.value
                    _state.value = cur.copy(draftDepartureIds = cur.draftDepartureIds - nodeId)
                }
            }
        }
    }

    private fun handleSetExpectedCount(count: Int, cs: FlightControllerState): CompletableFuture<ActionResult?> {
        if (count !in 0..MAX_SIMULTANEOUS_OPEN_TAGS) {
            return setError("Expected tag count must be between 0 and $MAX_SIMULTANEOUS_OPEN_TAGS.")
        }
        val snap = cs.snapshot ?: return setError("Flight wave is not active.")
        if (snap.revision == null && snap.staged.isEmpty() && snap.flights.isEmpty()) {
            synchronized(lock) {
                _state.value = _state.value.copy(draftExpectedCount = count, lastError = null)
            }
            return CompletableFuture.completedFuture(null)
        }
        if (snap.expectedCount == count) return CompletableFuture.completedFuture(null)
        val authorityErr = checkAuthorityError(cs)
        if (authorityErr != null) return setError(authorityErr)
        val nowUtc = clock.nowUtcMs()
        val action = buildAction(
            cs = cs,
            kind = ActionKind.AMEND,
            authoredAt = nowUtc,
            expectedCount = count,
        ) ?: return setError("Unable to construct expected-count amendment.")
        return submitAction(action, snap.revision, cs)
    }

    private fun handleConfirmLaunch(nodeIds: Set<String>, cs: FlightControllerState): CompletableFuture<ActionResult?> {
        val currentDraft = synchronized(lock) { _state.value.draftDepartureIds }
        val snap = cs.snapshot ?: return setError("Flight wave is not active.")
        if (nodeIds.isEmpty()) return setError("Select at least one staged tag to launch.")
        if (nodeIds != currentDraft) {
            return setError("Displayed departure set changed before confirmation. Review and try again.")
        }
        if (!nodeIds.all { it in snap.staged }) {
            return setError("Every launched tag must be committed in Staged.")
        }
        if (snap.open.size + nodeIds.size > MAX_SIMULTANEOUS_OPEN_TAGS) {
            return setError("Launch blocked: ${snap.open.size} open + ${nodeIds.size} selected exceeds the $MAX_SIMULTANEOUS_OPEN_TAGS-tag limit.")
        }
        val nowUtc = clock.nowUtcMs()
        val seq = nextSequence(cs)
        val waveId = cs.waveId ?: return setError("Missing wave ID.")
        val stationId = cs.stationId ?: return setError("Missing station ID.")
        val actionId = "$waveId/$stationId/a$seq"
        val sortedIds = nodeIds.sorted()
        val members = sortedIds.map { FlightMember(it, "$actionId/$it") }
        val action = buildAction(
            cs = cs,
            kind = ActionKind.LAUNCH,
            authoredAt = nowUtc,
            actionIdOverride = actionId,
            sequenceOverride = seq,
            members = members,
            effectiveAt = nowUtc,
        ) ?: return setError("Unable to construct launch action.")
        return submitAction(action, snap.revision, cs) { committed ->
            if (committed) {
                synchronized(lock) {
                    val cur = _state.value
                    _state.value = cur.copy(draftDepartureIds = cur.draftDepartureIds - nodeIds)
                }
            }
        }
    }

    private fun handleRecordLanding(
        target: FlightTarget,
        time: LandingTime,
        reason: String?,
        cs: FlightControllerState,
    ): CompletableFuture<ActionResult?> {
        val nowUtc = clock.nowUtcMs()
        val (effectiveAt, latestEndAt, err) = resolveLandingTime(time, nowUtc)
        if (err != null) return setError(err)
        val snap = cs.snapshot ?: return setError("Flight wave is not active.")
        val action = buildAction(
            cs = cs,
            kind = ActionKind.LAND,
            authoredAt = nowUtc,
            members = listOf(FlightMember(target.nodeId, target.flightId)),
            effectiveAt = effectiveAt,
            latestEndAt = latestEndAt,
            reason = reason?.trim()?.takeIf { it.isNotEmpty() },
        ) ?: return setError("Unable to construct landing action.")
        return submitAction(action, snap.revision, cs)
    }

    private fun handleCorrectLanding(
        target: FlightTarget,
        time: LandingTime,
        reason: String,
        cs: FlightControllerState,
    ): CompletableFuture<ActionResult?> {
        val cleanReason = reason.trim()
        if (cleanReason.isEmpty()) return setError("Landing correction requires a reason.")
        val nowUtc = clock.nowUtcMs()
        val (effectiveAt, latestEndAt, err) = resolveLandingTime(time, nowUtc)
        if (err != null) return setError(err)
        val snap = cs.snapshot ?: return setError("Flight wave is not active.")
        val existing = snap.flights[target.flightId]
            ?: return setError("Unknown flight ${target.flightId}.")
        val action = buildAction(
            cs = cs,
            kind = ActionKind.CORRECT_LANDING,
            authoredAt = nowUtc,
            members = listOf(FlightMember(target.nodeId, target.flightId)),
            effectiveAt = effectiveAt,
            latestEndAt = latestEndAt,
            reason = cleanReason,
            targetAction = existing.endAction,
        ) ?: return setError("Unable to construct landing correction.")
        return submitAction(action, snap.revision, cs)
    }

    private fun handleRecordRetrieval(target: FlightTarget, cs: FlightControllerState): CompletableFuture<ActionResult?> {
        val nowUtc = clock.nowUtcMs()
        val snap = cs.snapshot ?: return setError("Flight wave is not active.")
        val action = buildAction(
            cs = cs,
            kind = ActionKind.RETRIEVE,
            authoredAt = nowUtc,
            members = listOf(FlightMember(target.nodeId, target.flightId)),
        ) ?: return setError("Unable to construct retrieval action.")
        return submitAction(action, snap.revision, cs)
    }

    private fun handleRestage(target: FlightTarget, cs: FlightControllerState): CompletableFuture<ActionResult?> {
        val nowUtc = clock.nowUtcMs()
        val snap = cs.snapshot ?: return setError("Flight wave is not active.")
        val latest = snap.flights.values.lastOrNull {
            it.member.node == target.nodeId && it.status != FlightStatus.VOIDED
        }
        if (latest == null || latest.member.flight != target.flightId || latest.status != FlightStatus.RETRIEVED) {
            return setError("Only the latest retrieved flight can be re-staged.")
        }
        if (snap.open.size + 1 > MAX_SIMULTANEOUS_OPEN_TAGS) {
            return setError("Cannot re-stage beyond the $MAX_SIMULTANEOUS_OPEN_TAGS-tag limit.")
        }
        val action = buildAction(
            cs = cs,
            kind = ActionKind.RESTAGE,
            authoredAt = nowUtc,
            selected = setOf(target.nodeId),
        ) ?: return setError("Unable to construct re-stage action.")
        return submitAction(action, snap.revision, cs) { committed ->
            if (committed) {
                synchronized(lock) {
                    val cur = _state.value
                    _state.value = cur.copy(draftDepartureIds = cur.draftDepartureIds + target.nodeId)
                }
            }
        }
    }

    private fun handleCorrectLaunch(
        target: FlightTarget,
        time: LaunchTime,
        reason: String,
        cs: FlightControllerState,
    ): CompletableFuture<ActionResult?> {
        val cleanReason = reason.trim()
        if (cleanReason.isEmpty()) return setError("Launch correction requires a reason.")
        val nowUtc = clock.nowUtcMs()
        val effectiveAt = when (time) {
            is LaunchTime.Known -> {
                val ms = time.at.toEpochMilli()
                if (ms > nowUtc) return setError("Launch time cannot be in the future.")
                ms
            }
            LaunchTime.Unknown -> null
        }
        val snap = cs.snapshot ?: return setError("Flight wave is not active.")
        val existing = snap.flights[target.flightId]
            ?: return setError("Unknown flight ${target.flightId}.")
        val action = buildAction(
            cs = cs,
            kind = ActionKind.CORRECT_LAUNCH,
            authoredAt = nowUtc,
            members = listOf(FlightMember(target.nodeId, target.flightId)),
            effectiveAt = effectiveAt,
            reason = cleanReason,
            targetAction = existing.launchAction,
        ) ?: return setError("Unable to construct launch correction.")
        return submitAction(action, snap.revision, cs)
    }

    private fun handleMissedDeparture(
        rawNodeId: String,
        time: LaunchTime,
        reason: String,
        cs: FlightControllerState,
    ): CompletableFuture<ActionResult?> {
        val nodeId = rawNodeId.trim().lowercase(Locale.ROOT)
        if (!isCanonicalNodeId(nodeId)) return setError("Enter a canonical 8-digit hex node ID such as !000000ab.")
        if (nodeId in excludedSet(cs)) return setError("$nodeId is excluded (receiver or support node).")
        val cleanReason = reason.trim()
        if (cleanReason.isEmpty()) return setError("Missed departure requires a reason.")
        val nowUtc = clock.nowUtcMs()
        val effectiveAt = when (time) {
            is LaunchTime.Known -> {
                val ms = time.at.toEpochMilli()
                if (ms > nowUtc) return setError("Departure time cannot be in the future.")
                ms
            }
            LaunchTime.Unknown -> null
        }
        val snap = cs.snapshot ?: return setError("Flight wave is not active.")
        if (snap.open.size + 1 > MAX_SIMULTANEOUS_OPEN_TAGS) {
            return setError("Cannot record missed departure: $MAX_SIMULTANEOUS_OPEN_TAGS-tag open limit reached.")
        }
        val seq = nextSequence(cs)
        val waveId = cs.waveId ?: return setError("Missing wave ID.")
        val stationId = cs.stationId ?: return setError("Missing station ID.")
        val actionId = "$waveId/$stationId/a$seq"
        val action = buildAction(
            cs = cs,
            kind = ActionKind.CORRECT_LAUNCH,
            authoredAt = nowUtc,
            actionIdOverride = actionId,
            sequenceOverride = seq,
            members = listOf(FlightMember(nodeId, "$actionId/$nodeId")),
            effectiveAt = effectiveAt,
            reason = cleanReason,
        ) ?: return setError("Unable to construct missed departure action.")
        return submitAction(action, snap.revision, cs) { committed ->
            if (committed) {
                synchronized(lock) {
                    val cur = _state.value
                    _state.value = cur.copy(draftDepartureIds = cur.draftDepartureIds - nodeId)
                }
            }
        }
    }

    private fun handleVoidLaunch(
        target: FlightTarget,
        reason: String,
        cs: FlightControllerState,
    ): CompletableFuture<ActionResult?> {
        val cleanReason = reason.trim()
        if (cleanReason.isEmpty()) return setError("Void launch requires a reason.")
        val nowUtc = clock.nowUtcMs()
        val snap = cs.snapshot ?: return setError("Flight wave is not active.")
        val existing = snap.flights[target.flightId]
            ?: return setError("Unknown flight ${target.flightId}.")
        val action = buildAction(
            cs = cs,
            kind = ActionKind.VOID,
            authoredAt = nowUtc,
            members = listOf(FlightMember(target.nodeId, target.flightId)),
            reason = cleanReason,
            targetAction = existing.launchAction,
        ) ?: return setError("Unable to construct void action.")
        return submitAction(action, snap.revision, cs)
    }

    /** Retries the exact action, even if the journal already includes it under an older authority. */
    private fun retryPendingAction(cs: FlightControllerState): CompletableFuture<ActionResult?> {
        val pending = _state.value.retryableAction ?: return CompletableFuture.completedFuture(null)
        return submitPending(pending, cs, retrying = true) { committed ->
            if (committed && pending.action.kind == ActionKind.LAUNCH) {
                val current = _state.value
                _state.value = current.copy(draftDepartureIds = current.draftDepartureIds - departureIds(pending))
            }
        }
    }

    private fun submitAction(
        action: FlightAction,
        expectedRevision: String?,
        cs: FlightControllerState,
        onDone: (Boolean) -> Unit = {},
    ): CompletableFuture<ActionResult?> =
        submitPending(PendingOperatorAction(action, expectedRevision, clock.nowUtcMs()), cs, onDone = onDone)

    private fun submitPending(
        pending: PendingOperatorAction,
        cs: FlightControllerState,
        retrying: Boolean = false,
        onDone: (Boolean) -> Unit,
    ): CompletableFuture<ActionResult?> {
        val action = pending.action
        if (!retrying) {
            revalidateAction(action, pending.expectedRevision, cs)?.let { return setError(it) }
        }
        val previousMarkerSaved = synchronized(lock) {
            val current = _state.value
            if (activeWave?.instance != cs.waveInstance) return setError("Active flight wave changed.")
            if (current.hasPendingCommit) return setError("A pending action operation is already in progress.")
            if (current.markerFault != null) return setError("Review the saved action marker before making changes.")
            if (retrying && current.retryableAction !== pending) return setError("Pending action changed. Review it before retrying.")
            if (!retrying && current.retryableAction != null) {
                return setError("Resolve or retry pending action ${current.retryableAction.action.id} first.")
            }
            if (action.kind == ActionKind.LAUNCH && current.draftDepartureIds != departureIds(pending)) {
                return setError("Displayed departure set changed. Review it before confirming.")
            }
            _state.value = current.copy(
                inFlightAction = pending,
                retryableAction = null,
                lastError = null,
                reconciliationNotice = null,
            )
            retrying && current.retryMarkerSaved
        }

        val out = CompletableFuture<ActionResult?>()
        pendingIo.execute {
            val known = journalOutcome(pending, cs.waveInstance)
            val invalid = if (known == null) revalidateAction(action, pending.expectedRevision, cs) else null
            val preliminary = known ?: invalid?.let { ActionResult(ApplyStatus.REJECTED, it, retainPending = retrying) }
            if (preliminary != null) {
                finishPending(pending, cs.waveInstance, preliminary, previousMarkerSaved, onDone, out)
                return@execute
            }
            if (!runCatching { pendingStore.save(pending) }.getOrDefault(false)) {
                val marker = readMarker(action.originStation, action.wave)
                val fault = when (marker) {
                    is PendingMarkerRead.Unreadable -> PendingMarkerFault(marker.detail, unreadable = true)
                    is PendingMarkerRead.Saved -> if (marker.pending != pending) {
                        PendingMarkerFault("The saved marker differs from the action awaiting review.")
                    } else null
                    PendingMarkerRead.Absent -> null
                }
                finishPending(
                    pending, cs.waveInstance,
                    ActionResult(ApplyStatus.STORAGE_FAULT, "Could not save the pending action marker. Action was not submitted."),
                    marker == PendingMarkerRead.Saved(pending), onDone, out, fault,
                )
                return@execute
            }
            controller.applyLocalAction(pending, cs, maxOf(clock.nowUtcMs(), action.authoredAt)) { current ->
                revalidateAction(action, pending.expectedRevision, current)
            }.whenComplete { result, error ->
                pendingIo.execute {
                    val outcome = if (error != null || result.status == ApplyStatus.STORAGE_FAULT) {
                        val reconciled = journalOutcome(pending, cs.waveInstance)
                        if (reconciled?.status == ApplyStatus.DUPLICATE) {
                            ActionResult(ApplyStatus.COMMITTED, "Journal confirmed the action after a write fault.")
                        } else reconciled ?: ActionResult(
                            ApplyStatus.STORAGE_FAULT, error?.message ?: result?.detail ?: "Action write failed.",
                        )
                    } else if (retrying && result.status == ApplyStatus.REJECTED) {
                        result.copy(retainPending = true)
                    } else result
                    finishPending(pending, cs.waveInstance, outcome, true, onDone, out)
                }
            }
        }
        return out
    }

    private fun journalOutcome(pending: PendingOperatorAction, instance: Long): ActionResult? {
        val match = controller.state.value.let { current ->
            if (current.waveInstance != instance || current.waveId != pending.action.wave ||
                current.stationId != pending.action.originStation
            ) return null
            controller.actionHistory().firstOrNull { it.id == pending.action.id }
        }
        if (controller.state.value.waveInstance != instance) return null
        return when {
            match == pending.action -> ActionResult(ApplyStatus.DUPLICATE, "Action was already committed in the journal.")
            match != null -> ActionResult(ApplyStatus.CONFLICT, "Action ID ${pending.action.id} has different content in the journal.")
            else -> null
        }
    }

    private fun clearMarker(pending: PendingOperatorAction): PendingMarkerFault? = try {
        val action = pending.action
        when (val marker = readMarker(action.originStation, action.wave)) {
            PendingMarkerRead.Absent -> null
            is PendingMarkerRead.Unreadable -> PendingMarkerFault(marker.detail, unreadable = true)
            is PendingMarkerRead.Saved -> {
                if (marker.pending != pending) {
                    PendingMarkerFault("A different saved action marker was found during cleanup.")
                } else {
                    pendingStore.clear(action.originStation, action.wave)
                    null
                }
            }
        }
    } catch (_: Exception) {
        PendingMarkerFault("Could not remove saved action marker ${pending.action.id}.")
    }

    private fun finishPending(
        pending: PendingOperatorAction,
        instance: Long,
        result: ActionResult,
        markerSaved: Boolean,
        onDone: (Boolean) -> Unit,
        out: CompletableFuture<ActionResult?>,
        markerFault: PendingMarkerFault? = null,
    ) {
        val committed = result.status == ApplyStatus.COMMITTED || result.status == ApplyStatus.DUPLICATE
        val retain = result.retainPending || result.status in setOf(ApplyStatus.STORAGE_FAULT, ApplyStatus.CONFLICT)
        val cleanupError = if (retain) null else clearMarker(pending)
        synchronized(lock) {
            val current = _state.value
            if (activeWave?.instance == instance && current.inFlightAction === pending) {
                _state.value = current.copy(
                    inFlightAction = null,
                    retryableAction = pending.takeIf { retain || cleanupError != null && !committed },
                    retryMarkerSaved = markerSaved && (retain || cleanupError != null && !committed),
                    markerFault = markerFault ?: cleanupError,
                    lastError = if (committed) null else result.detail ?: "Action was not saved.",
                    reconciliationNotice = result.detail.takeIf { committed },
                )
                onDone(committed)
            }
        }
        out.complete(result)
    }

    /** Independent commit-boundary validator checking every contract rule. */
    fun revalidateAction(
        action: FlightAction,
        expectedRevision: String?,
        cs: FlightControllerState,
    ): String? {
        val authorityErr = checkAuthorityError(cs)
        if (authorityErr != null) return authorityErr
        val snap = cs.snapshot ?: return "Flight projection unavailable."
        if (action.wave != cs.waveId) return "Action wave ${action.wave} does not match active wave ${cs.waveId}."
        if (action.originStation != cs.stationId) return "Action station ${action.originStation} does not match local station ${cs.stationId}."
        if (action.operator != cs.operatorId?.trim()) return "Recorder operator changed. Review or discard the original action."
        if (action.term != effectiveTerm(cs, action.originStation)) {
            return "Recorder term changed. Review or discard the original action."
        }
        if (action.parents != setOfNotNull(expectedRevision)) return "Action has a different causal revision."
        if (expectedRevision != snap.revision) {
            return "Stale revision (${expectedRevision ?: "none"} != ${snap.revision ?: "none"}). Review current state and retry."
        }
        val excluded = excludedSet(cs)
        val referencedIds = action.selected + action.removed + action.members.map { it.node }
        if (referencedIds.any { !isCanonicalNodeId(it) }) {
            return "Action contains an invalid node ID."
        }
        val excludedHit = referencedIds.intersect(excluded)
        if (excludedHit.isNotEmpty()) {
            return "Excluded receiver/support node(s) cannot participate: ${excludedHit.joinToString(", ")}."
        }
        if (action.effectiveAt != null && action.effectiveAt > action.authoredAt) {
            return "Effective time cannot be in the future."
        }
        if (action.latestEndAt != null) {
            val start = action.effectiveAt ?: return "Range landing requires an earliest end time."
            if (action.latestEndAt < start || action.latestEndAt > action.authoredAt) {
                return "Landing range is invalid."
            }
        }
        return when (action.kind) {
            ActionKind.STAGE -> {
                if (action.selected.isEmpty()) return "Select at least one tag to stage."
                if (action.selected.size > MAX_SIMULTANEOUS_OPEN_TAGS) {
                    return "Cannot stage more than $MAX_SIMULTANEOUS_OPEN_TAGS tags."
                }
                null
            }
            ActionKind.AMEND -> {
                val added = action.selected
                if (snap.open.size + added.size > MAX_SIMULTANEOUS_OPEN_TAGS) {
                    return "Cannot exceed $MAX_SIMULTANEOUS_OPEN_TAGS simultaneous tags."
                }
                if (action.removed.any { it !in snap.staged }) {
                    return "Only currently staged tags can be removed."
                }
                if (added.any { it in snap.selectedRoster }) {
                    return "One or more tags are already on the roster."
                }
                if (action.expectedCount != null && action.expectedCount !in 0..MAX_SIMULTANEOUS_OPEN_TAGS) {
                    return "Expected count must be between 0 and $MAX_SIMULTANEOUS_OPEN_TAGS."
                }
                null
            }
            ActionKind.LAUNCH -> {
                if (action.members.isEmpty()) return "Select at least one tag to launch."
                if (action.members.distinctBy { it.node }.size != action.members.size) {
                    return "Duplicate tag in launch group."
                }
                if (action.members.any { it.node !in snap.staged }) {
                    return "One or more tags are no longer staged."
                }
                if (snap.open.size + action.members.size > MAX_SIMULTANEOUS_OPEN_TAGS) {
                    return "Launch exceeds $MAX_SIMULTANEOUS_OPEN_TAGS simultaneous open flights (${snap.open.size} open, ${action.members.size} departing)."
                }
                null
            }
            ActionKind.LAND -> {
                val member = action.members.singleOrNull() ?: return "Landing must target one flight."
                val flight = snap.flights[member.flight] ?: return "Flight ${member.flight} does not exist."
                if (flight.member != member || flight.status != FlightStatus.OPEN) {
                    return "Flight ${member.flight} is not open."
                }
                if (action.effectiveAt != null && flight.launchAt != null && action.effectiveAt < flight.launchAt) {
                    return "Landing time cannot precede launch time."
                }
                null
            }
            ActionKind.CORRECT_LANDING -> {
                if (action.reason.isNullOrBlank()) return "Landing correction requires a reason."
                val member = action.members.singleOrNull() ?: return "Correction must target one flight."
                val flight = snap.flights[member.flight] ?: return "Flight ${member.flight} does not exist."
                if (flight.member != member || flight.status !in setOf(FlightStatus.LANDED, FlightStatus.RETRIEVED)) {
                    return "Flight ${member.flight} is not landed or retrieved."
                }
                if (action.targetAction != flight.endAction) {
                    return "Stale landing correction target."
                }
                if (action.effectiveAt != null && flight.launchAt != null && action.effectiveAt < flight.launchAt) {
                    return "Landing time cannot precede launch time."
                }
                val end = action.latestEndAt ?: action.effectiveAt
                if (flight.retrievedAt != null && (end == null || end > flight.retrievedAt)) {
                    return "Corrected landing time must precede retrieval."
                }
                null
            }
            ActionKind.RETRIEVE -> {
                val member = action.members.singleOrNull() ?: return "Retrieval must target one flight."
                val flight = snap.flights[member.flight] ?: return "Flight ${member.flight} does not exist."
                if (flight.member != member || flight.status != FlightStatus.LANDED) {
                    return "Confirm landing before retrieval."
                }
                null
            }
            ActionKind.RESTAGE -> {
                val node = action.selected.singleOrNull() ?: return "Re-stage must target one tag."
                if (node in snap.staged) return "$node is already staged."
                val latest = snap.flights.values.lastOrNull {
                    it.member.node == node && it.status != FlightStatus.VOIDED
                }
                if (latest?.status != FlightStatus.RETRIEVED) return "Retrieve before re-staging."
                if (snap.open.size + 1 > MAX_SIMULTANEOUS_OPEN_TAGS) {
                    return "Cannot exceed $MAX_SIMULTANEOUS_OPEN_TAGS simultaneous tags."
                }
                null
            }
            ActionKind.CORRECT_LAUNCH -> {
                if (action.reason.isNullOrBlank()) return "Launch correction requires a reason."
                val member = action.members.singleOrNull() ?: return "Correction must target one flight."
                val existing = snap.flights[member.flight]
                if (existing != null) {
                    if (existing.member != member || existing.status == FlightStatus.VOIDED) {
                        return "Flight ${member.flight} cannot be corrected."
                    }
                    if (action.targetAction != existing.launchAction) {
                        return "Stale launch correction target."
                    }
                    if (existing.endAt != null && action.effectiveAt != null && existing.endAt < action.effectiveAt) {
                        return "Corrected launch time cannot follow landing."
                    }
                } else {
                    if (snap.open.size + 1 > MAX_SIMULTANEOUS_OPEN_TAGS) {
                        return "Missed departure exceeds $MAX_SIMULTANEOUS_OPEN_TAGS open flights."
                    }
                    val hasOpen = snap.flights.values.any { it.member.node == member.node && it.status == FlightStatus.OPEN }
                    if (hasOpen) return "${member.node} already has an open flight."
                }
                null
            }
            ActionKind.VOID -> {
                if (action.reason.isNullOrBlank()) return "Void launch requires a reason."
                val member = action.members.singleOrNull() ?: return "Void must target exactly one flight."
                val flight = snap.flights[member.flight] ?: return "Flight ${member.flight} does not exist."
                if (flight.member != member || flight.status != FlightStatus.OPEN) {
                    return "Only an open flight can be voided."
                }
                if (action.targetAction != flight.launchAction) {
                    return "Stale void target."
                }
                null
            }
            ActionKind.AUTHORITY -> if (action.reason.isNullOrBlank()) "Authority action requires a reason." else null
        }
    }

    private fun checkAuthorityError(cs: FlightControllerState): String? {
        if (cs.lifecycle != WaveLifecycleState.ACTIVE || cs.closing) return "Flight wave is not active."
        if (cs.recoveryInProgress) return "Recovery is still in progress."
        if (cs.authorityUncertain) return "Authority is unconfirmed. Confirm recorder role before making changes."
        if (cs.operatorId.isNullOrBlank()) return "Operator identity is required before committing actions."
        val station = cs.stationId ?: return "Local station is not configured."
        val recorder = cs.snapshot?.recorder
        if (cs.plannedRole != StationRole.RECORDER) return "Station $station is configured as observer."
        if (recorder != null && recorder != station) {
            return "Actions denied: recorder is $recorder, not $station."
        }
        return null
    }

    private fun effectiveTerm(cs: FlightControllerState, stationId: String): String =
        cs.authorityTerm?.trim()?.takeIf { it.isNotEmpty() } ?: "term-$stationId-1"

    private fun excludedSet(cs: FlightControllerState): Set<String> = buildSet {
        addAll(cs.excludedNodeIds)
        cs.verification.expectedReceiverNodeId?.let(::add)
    }

    private fun nextSequence(cs: FlightControllerState): Long {
        val stationId = cs.stationId
        val fromHistory = controller.actionHistory()
            .filter { it.originStation == stationId }
            .mapNotNull { it.sequence }
            .maxOrNull() ?: 0L
        val fromHistoryIds = controller.actionHistory()
            .filter { it.originStation == stationId }
            .mapNotNull { it.id.substringAfterLast("/a", "").toLongOrNull() }
            .maxOrNull() ?: 0L
        val fromPending = _state.value.retryableAction?.action?.sequence ?: 0L
        return maxOf(fromHistory, fromHistoryIds, fromPending) + 1L
    }

    private fun buildAction(
        cs: FlightControllerState,
        kind: ActionKind,
        authoredAt: Long,
        selected: Set<String> = emptySet(),
        removed: Set<String> = emptySet(),
        members: List<FlightMember> = emptyList(),
        effectiveAt: Long? = null,
        latestEndAt: Long? = null,
        expectedCount: Int? = null,
        reason: String? = null,
        targetAction: String? = null,
        actionIdOverride: String? = null,
        sequenceOverride: Long? = null,
    ): FlightAction? {
        val waveId = cs.waveId ?: return null
        val stationId = cs.stationId ?: return null
        val operatorId = cs.operatorId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val seq = sequenceOverride ?: nextSequence(cs)
        val id = actionIdOverride ?: "$waveId/$stationId/a$seq"
        val parentRev = cs.snapshot?.revision
        val term = effectiveTerm(cs, stationId)
        return FlightAction(
            id = id,
            wave = waveId,
            originStation = stationId,
            authoredAt = authoredAt,
            kind = kind,
            selected = selected,
            removed = removed,
            members = members,
            effectiveAt = effectiveAt,
            reason = reason,
            expectedCount = expectedCount,
            latestEndAt = latestEndAt,
            receiver = cs.verification.expectedReceiverNodeId,
            operator = operatorId,
            term = term,
            sequence = seq,
            parents = setOfNotNull(parentRev),
            targetAction = targetAction,
        )
    }

    private fun resolveLandingTime(time: LandingTime, nowUtc: Long): Triple<Long?, Long?, String?> = when (time) {
        LandingTime.AtNow -> Triple(nowUtc, null, null)
        is LandingTime.Known -> {
            val ms = time.at.toEpochMilli()
            if (ms > nowUtc) Triple(null, null, "Landing time cannot be in the future.")
            else Triple(ms, null, null)
        }
        is LandingTime.Range -> {
            val earliest = time.earliest.toEpochMilli()
            val latest = time.latest.toEpochMilli()
            when {
                earliest > latest -> Triple(null, null, "Earliest landing time must be at or before latest.")
                latest > nowUtc -> Triple(null, null, "Landing time range cannot extend into the future.")
                else -> Triple(earliest, latest, null)
            }
        }
        LandingTime.Unknown -> Triple(null, null, null)
    }

    private fun setError(message: String): CompletableFuture<ActionResult?> {
        synchronized(lock) {
            _state.value = _state.value.copy(lastError = message)
        }
        return CompletableFuture.completedFuture(rejected(message))
    }

    private fun rejected(message: String) = ActionResult(ApplyStatus.REJECTED, message)
}
