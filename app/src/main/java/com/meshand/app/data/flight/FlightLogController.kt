package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionResult
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.CoverageState
import com.meshand.app.domain.flightlog.DeliveryOutcome
import com.meshand.app.domain.flightlog.FlightAction
import com.meshand.app.domain.flightlog.FlightCheckpointStore
import com.meshand.app.domain.flightlog.FlightEvidence
import com.meshand.app.domain.flightlog.FlightLog
import com.meshand.app.domain.flightlog.FlightLogConfig
import com.meshand.app.domain.flightlog.FlightSnapshot
import com.meshand.app.domain.flightlog.FlightWarning
import com.meshand.app.domain.flightlog.PointZone
import com.meshand.app.domain.flightlog.ReceiverState
import com.meshand.app.domain.geofence.GeofenceBoundary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates one [FlightLog] per station and wave across two isolated execution lanes:
 *
 * - **State & deadline lane ([scheduler]):** single-threaded, non-blocking. Owns transport
 *   session correlation, packet admission, warning ticks, monotonic wake rescheduling,
 *   presenter dispatch, and detached [FlightControllerState] publication.
 * - **IO lane ([ioExecutor]):** single-threaded. Owns journal open/replay, checkpoint IO,
 *   history hydration, synchronous action/binding commits, config persistence, and flushes.
 */
class FlightLogController(
    private val clock: FlightClock,
    private val scheduler: DeadlineScheduler,
    private val presenter: WarningPresenter,
    private val journalFactory: FlightJournalFactory,
    private val configStore: WaveConfigStore,
    private val ioExecutor: ExecutorService = defaultIoExecutor(),
    private val logger: FlightLogger = NOOP_FLIGHT_LOGGER,
    val calibratedClock: CalibratedClock = CalibratedClock(clock),
    private val checkpointStoreFactory: ((waveId: String, stationId: String) -> FlightCheckpointStore)? = null,
    private val checkpointIntervalFlushes: Int = DEFAULT_CHECKPOINT_INTERVAL_FLUSHES,
    private val maxDeliveryRetries: Int = DEFAULT_MAX_DELIVERY_RETRIES,
    private val deliveryRetryDelaysMs: List<Long> = DEFAULT_DELIVERY_RETRY_DELAYS_MS,
    private val selectiveReadExecutor: ExecutorService = defaultSelectiveReadExecutor(),
) {
    private val _state = MutableStateFlow(FlightControllerState())
    val state: StateFlow<FlightControllerState> = _state.asStateFlow()

    private val shutdownFlag = AtomicBoolean(false)
    /** Process-unique suffix preventing session/observation/gap ID collisions across restarts. */
    private val runtimeId = UUID.randomUUID().toString().replace("-", "").take(12)
    private val sessionSeq = AtomicLong(0L)
    private val observationSeq = AtomicLong(0L)
    private val gapSeq = AtomicLong(0L)

    // ── Lane-1 state (only accessed on scheduler thread) ───────────────────
    private var lifecycle: WaveLifecycleState = WaveLifecycleState.INACTIVE
    private var activeConfig: WaveActivationConfig? = null
    private var activeLog: FlightLog? = null
    private var recoveryInProgress = false
    private var recoveryDetail: String? = null
    private var closingInProgress = false
    private var authorityUncertain = true
    // Advanced before a permission transition. The final read on the write worker orders
    // the start of an append against that transition without holding a lock across disk I/O.
    private val authorityGeneration = AtomicLong()
    private var waveInstance = 0L
    private var boundaryNotice: String? = null
    private var boundaryInstallInProgress = false
    private var receiverReplacementInProgress = false
    private var configStorageFault: String? = null
    private var configRecoveryFault: String? = null

    private var startupLoadGeneration = 0L
    private var activeStartupLoadId: Long? = null
    private var startupPendingConnection: PendingConnection? = null
    private val startupRetiredTokens = HashSet<String>()

    private var activeConnectionToken: String? = null
    private var activeVerifiedSession: String? = null
    private var activeVerifiedReceiver: String? = null
    private var activeVerifiedAddress: String? = null
    private var activeVerifiedAtUtc: Long? = null
    private var activeVerificationGen: Long? = null
    private var verificationGeneration = 0L

    private var connectedTransportAddress: String? = null
    private var connectedNodeId: String? = null
    private var connectedBonded: Boolean = false
    private var verificationRejectionReason: String? = null
    private var approvedReplacement: ApprovedReplacement? = null
    private var quarantinedBufferedCount: Int = 0
    private var pendingConnection: PendingConnection? = null
    private var observedTransport: PendingConnection? = null

    private val tokenToSession = HashMap<String, String>()
    private val tokenToReceiver = HashMap<String, String>()
    private val tokenToAddress = HashMap<String, String>()
    private val retiredTokens = HashSet<String>()

    private var wakeGeneration = 0L
    private var scheduledWake: ScheduledWake? = null
    private var nextWakeAtUtc: Long? = null

    private var flushInFlight = false
    private var flushRequestedWhileInFlight = false
    private var selectiveResolveInFlight = false
    private val pendingFlushWaiters = mutableListOf<CompletableFuture<Boolean>>()
    private val pendingCloseWaiters = mutableListOf<CompletableFuture<Boolean>>()
    private var pendingFlushWake: ScheduledWake? = null
    private var pendingFlushScheduled = false
    private var pendingWriteCount = 0
    private var flushesSinceCheckpoint = 0
    private var lastDurableCommitUtc: Long? = null
    private var lastFlushAtUtc: Long? = null
    private var overflowOccurred = false
    private var droppedOverflowCount = 0
    private var droppedOutsideOverflowCount = 0

    private var agreement = AgreementStatus()
    private var startupMetrics = StartupMetrics()
    private val labelsByNode = LinkedHashMap<String, String>()
    private val speedHints = LinkedHashMap<String, SpeedTakeoffHint>()
    private val activeAlertsByKey = LinkedHashMap<String, PresentedAlert>()
    private val alertDeliveries = LinkedHashMap<String, AlertDeliveryRecord>()
    private val deliveryRetryWakes = HashMap<String, ScheduledWake>()
    private val sessionRetryCount = HashMap<String, Int>()

    private data class ApprovedReplacement(
        val waveId: String,
        val stationId: String,
        val binding: ReceiverBinding,
        val operatorId: String,
        val reason: String,
    ) {
        fun matches(config: WaveActivationConfig, candidate: ReceiverBinding): Boolean =
            waveId == config.waveId && stationId == config.stationId && binding == candidate
    }

    private data class PacketDedupeKey(val token: String?, val fromNodeId: String, val packetId: Long)
    private data class SeenPacketMeta(
        val observationId: String,
        val receivedAtUtc: Long,
        val gpsFixTimeSec: Long?,
        val latitude: Double?,
        val longitude: Double?,
    )
    private val seenPackets = object : LinkedHashMap<PacketDedupeKey, SeenPacketMeta>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PacketDedupeKey, SeenPacketMeta>): Boolean =
            size > MAX_SEEN_PACKETS
    }

    private data class PendingConnection(
        val token: String,
        val clientInstanceId: String,
        val address: String,
        val bonded: Boolean,
        val ownNodeId: String?,
        val receivedAtUtc: Long,
    )

    val isWaveActive: Boolean
        get() = _state.value.lifecycle != WaveLifecycleState.INACTIVE

    val activeTrackedNodeIds: Set<String>
        get() {
            val snap = _state.value.snapshot ?: return emptySet()
            return snap.staged + snap.open + snap.landed.map { it.node }
        }

    // ── Lifecycle: activation, restore, service resume, close ──────────────

    /**
     * Explicitly activates a wave. Never defaults either tablet to a confirmed recorder:
     * [confirmAuthority] defaults to false so authority remains uncertain until confirmed.
     */
    fun activateWave(
        config: WaveActivationConfig,
        confirmAuthority: Boolean = false,
        saveConfig: Boolean = true,
    ): CompletableFuture<FlightControllerState> {
        val future = CompletableFuture<FlightControllerState>()
        val startUtc = calibratedClock.nowUtcMs()
        val startElapsed = calibratedClock.nowElapsedMs()
        val startNano = System.nanoTime()
        runOnState {
            activeStartupLoadId = null
            startupPendingConnection = null
            startupRetiredTokens.clear()
            if (!config.receiverBinding.hasValidTransportAddress) {
                val faultMsg = "Invalid or missing paired transport address for ${config.receiverBinding.expectedReceiverNodeId}"
                configStorageFault = faultMsg
                recoveryDetail = faultMsg
                val rejected = publishState(startUtc)
                future.complete(rejected)
                return@runOnState
            }
            val startActivation = {
                resetWaveState(config, authorityIsUncertain = !confirmAuthority)
                lifecycle = WaveLifecycleState.RESTORING
                recoveryInProgress = true
                recoveryDetail = "Opening journal for ${config.waveId}…"
                startupMetrics = StartupMetrics(
                    serviceStartUtc = startUtc,
                    serviceStartElapsedMs = startElapsed,
                )
                publishState(startUtc)
                openJournalAsync(
                    config = config,
                    resumedAtUtc = null,
                    unobservedFromUtc = null,
                    confirmAuthority = confirmAuthority,
                    saveConfig = saveConfig,
                    serviceStartUtc = startUtc,
                    serviceStartElapsedMs = startElapsed,
                    serviceStartNano = startNano,
                    isRecovery = false,
                    onComplete = future,
                )
            }
            if (activeLog != null && lifecycle != WaveLifecycleState.INACTIVE) {
                drainAndCloseCurrentWave { drained ->
                    if (!drained) {
                        future.complete(_state.value)
                    } else {
                        startActivation()
                    }
                }
            } else {
                startActivation()
            }
        }
        return future
    }

    /**
     * Restores a previously persisted wave without claiming a verified radio link or confirmed
     * authority. Records a process-unobserved gap and evaluates overdue warnings before admitting
     * any live radio fixes.
     */
    fun restoreWave(
        config: WaveActivationConfig,
        resumedAtUtc: Long = calibratedClock.nowUtcMs(),
        serviceStartElapsedMs: Long = calibratedClock.nowElapsedMs(),
        unobservedFromUtc: Long? = null,
        configFault: String? = null,
    ): CompletableFuture<FlightControllerState> {
        val future = CompletableFuture<FlightControllerState>()
        val startNano = System.nanoTime()
        runOnState {
            activeStartupLoadId = null
            startupPendingConnection = null
            startupRetiredTokens.clear()
            restoreWaveOnState(
                config = config,
                resumedAtUtc = resumedAtUtc,
                serviceStartElapsedMs = serviceStartElapsedMs,
                unobservedFromUtc = unobservedFromUtc,
                serviceStartNano = startNano,
                configLoadStartUtc = null,
                configLoadEndUtc = null,
                configLoadWallMs = null,
                configFault = configFault,
                carriedConnection = null,
                carriedRetiredTokens = emptySet(),
                future = future,
            )
        }
        return future
    }

    private fun restoreWaveOnState(
        config: WaveActivationConfig,
        resumedAtUtc: Long,
        serviceStartElapsedMs: Long,
        unobservedFromUtc: Long?,
        serviceStartNano: Long,
        configLoadStartUtc: Long?,
        configLoadEndUtc: Long?,
        configLoadWallMs: Long?,
        configFault: String?,
        carriedConnection: PendingConnection?,
        carriedRetiredTokens: Set<String>,
        future: CompletableFuture<FlightControllerState>,
    ) {
        val effectiveConfigFault = configFault ?: if (!config.receiverBinding.hasValidTransportAddress) {
            "Incomplete or invalid paired transport binding; explicit operator rebind required"
        } else null
        resetWaveState(config, authorityIsUncertain = true)
        configRecoveryFault = effectiveConfigFault
        retiredTokens.addAll(carriedRetiredTokens)
        if (carriedConnection != null && carriedConnection.token !in retiredTokens) {
            pendingConnection = carriedConnection
        }
        lifecycle = WaveLifecycleState.RESTORING
        recoveryInProgress = true
        recoveryDetail = effectiveConfigFault ?: "Recovering ${config.waveId} from local journal…"
        startupMetrics = StartupMetrics(
            serviceStartUtc = resumedAtUtc,
            serviceStartElapsedMs = serviceStartElapsedMs,
            configLoadStartUtc = configLoadStartUtc,
            configLoadEndUtc = configLoadEndUtc,
            configLoadWallMs = configLoadWallMs,
        )
        publishState(resumedAtUtc)
        openJournalAsync(
            config = config,
            resumedAtUtc = resumedAtUtc,
            unobservedFromUtc = unobservedFromUtc,
            confirmAuthority = false,
            saveConfig = false,
            serviceStartUtc = resumedAtUtc,
            serviceStartElapsedMs = serviceStartElapsedMs,
            serviceStartNano = serviceStartNano,
            isRecovery = true,
            onComplete = future,
        )
    }

    /** Restores a saved wave from [configStore] only if one was previously activated and saved. */
    fun restoreSavedWaveIfPresent(
        serviceStartUtc: Long = calibratedClock.nowUtcMs(),
        serviceStartElapsedMs: Long = calibratedClock.nowElapsedMs(),
    ): CompletableFuture<FlightControllerState?> {
        val future = CompletableFuture<FlightControllerState?>()
        if (shutdownFlag.get()) {
            future.complete(null)
            return future
        }
        // Capture service start BEFORE saved-config I/O.
        val serviceStartNano = System.nanoTime()
        val loadId = CompletableFuture<Long>()
        runOnState {
            val id = ++startupLoadGeneration
            activeStartupLoadId = id
            startupPendingConnection = null
            startupRetiredTokens.clear()
            loadId.complete(id)
        }
        loadId.thenAccept { myLoadId ->
            if (shutdownFlag.get()) {
                future.complete(null)
                return@thenAccept
            }
            ioExecutor.execute {
                val configLoadStartUtc = calibratedClock.nowUtcMs()
                val configLoadStartNano = System.nanoTime()
                val saved = configStore.load()
                val configLoadEndUtc = calibratedClock.nowUtcMs()
                val configLoadWallMs = (System.nanoTime() - configLoadStartNano) / 1_000_000L
                runOnState {
                    if (activeStartupLoadId != myLoadId) {
                        future.complete(if (lifecycle != WaveLifecycleState.INACTIVE) _state.value else null)
                        return@runOnState
                    }
                    val carriedConn = startupPendingConnection
                    val carriedRetired = startupRetiredTokens.toSet()
                    activeStartupLoadId = null
                    startupPendingConnection = null
                    startupRetiredTokens.clear()
                    if (saved == null) {
                        future.complete(null)
                        return@runOnState
                    }
                    val restoreFuture = CompletableFuture<FlightControllerState>()
                    restoreFuture.whenComplete { state, err ->
                        if (err != null) future.completeExceptionally(err) else future.complete(state)
                    }
                    restoreWaveOnState(
                        config = saved.config,
                        resumedAtUtc = serviceStartUtc,
                        serviceStartElapsedMs = serviceStartElapsedMs,
                        unobservedFromUtc = saved.lastKnownActivityUtc,
                        serviceStartNano = serviceStartNano,
                        configLoadStartUtc = configLoadStartUtc,
                        configLoadEndUtc = configLoadEndUtc,
                        configLoadWallMs = configLoadWallMs,
                        configFault = saved.configFault,
                        carriedConnection = carriedConn,
                        carriedRetiredTokens = carriedRetired,
                        future = restoreFuture,
                    )
                }
            }
        }
        return future
    }

    /** Called by the Android foreground service on resume (non-blocking). */
    fun onServiceResumed() {
        val nowUtc = calibratedClock.nowUtcMs()
        val nowElapsed = calibratedClock.nowElapsedMs()
        runOnState {
            if (lifecycle == WaveLifecycleState.INACTIVE) {
                restoreSavedWaveIfPresent(nowUtc, nowElapsed)
            } else {
                // Active wave already running: evaluate normally without mislabeling on-time alerts as recovery misses.
                tickAndDeliver(nowUtc, isRecovery = false, recoveryStartNano = null)
                retryPendingDeliveriesOnState()
                rescheduleWake(nowUtc)
                publishState(nowUtc)
            }
        }
    }

    /** Retries any active warnings whose delivery outcome is still pending (failed, disabled, or denied). */
    fun retryPendingDeliveries() {
        runOnState {
            retryPendingDeliveriesOnState()
            publishState(calibratedClock.nowUtcMs())
        }
    }

    /**
     * Drains all accepted pending evidence, gaps, and warnings before clearing the restart config
     * and closing the active wave. Runs disk I/O strictly on [ioExecutor], never blocking [scheduler].
     * On flush failure, retains the wave, pending evidence, restart config, and surfaces a storage fault.
     */
    fun deactivateWave(): CompletableFuture<Boolean> {
        val future = CompletableFuture<Boolean>()
        runOnState {
            if (lifecycle == WaveLifecycleState.INACTIVE && activeLog == null) {
                ioExecutor.execute { configStore.clear() }
                future.complete(true)
                return@runOnState
            }
            pendingCloseWaiters.add(future)
            if (closingInProgress) return@runOnState
            drainAndCloseCurrentWave { }
        }
        return future
    }

    private fun drainAndCloseCurrentWave(onResult: (Boolean) -> Unit) {
        val log = activeLog
        if (log == null) {
            ioExecutor.execute { configStore.clear() }
            finishClearWave()
            val waiters = pendingCloseWaiters.toList()
            pendingCloseWaiters.clear()
            waiters.forEach { it.complete(true) }
            onResult(true)
            return
        }
        authorityGeneration.incrementAndGet()
        closingInProgress = true
        // Keep scheduledWake armed while close drain is pending so slow/failed closes never silence warnings.
        pendingFlushWake?.cancel()
        pendingFlushWake = null
        pendingFlushScheduled = false
        verificationGeneration++
        activeVerificationGen = null
        val token = activeConnectionToken
        if (token != null) {
            retireToken(token, calibratedClock.nowUtcMs(), flushImmediately = false)
        }
        publishState(calibratedClock.nowUtcMs())

        runCloseDrainAttempt(log, onResult)
    }

    private fun runCloseDrainAttempt(log: FlightLog, onResult: (Boolean) -> Unit) {
        ioExecutor.execute {
            val ok = try {
                val flushed = log.flush()
                if (flushed && log.isHistoryHydrated) {
                    log.writeCheckpoint()
                }
                flushed
            } catch (e: Exception) {
                logger.log('E', "Failed draining writes while closing wave", e)
                log.reportStorageFault(e.message ?: "Flush failed while closing wave")
                false
            }
            if (!ok) {
                runOnState {
                    if (activeLog !== log) {
                        val waiters = pendingCloseWaiters.toList()
                        pendingCloseWaiters.clear()
                        waiters.forEach { it.complete(false) }
                        onResult(false)
                        return@runOnState
                    }
                    closingInProgress = false
                    // Evaluate anything already due and rearm the next deadline without requiring another packet/UI action.
                    val nowUtc = calibratedClock.nowUtcMs()
                    logger.log('E', "Refusing to clear wave config after failed drain flush", null)
                    tickAndDeliver(nowUtc, isRecovery = false, recoveryStartNano = null)
                    rescheduleWake(nowUtc)
                    publishState(nowUtc)
                    val waiters = pendingCloseWaiters.toList()
                    pendingCloseWaiters.clear()
                    waiters.forEach { it.complete(false) }
                    onResult(false)
                }
                return@execute
            }
            // If a warning fired during a slow close, drain it too before clearing the wave.
            if (log.hasPendingWrites()) {
                runOnState {
                    if (activeLog === log && closingInProgress) {
                        runCloseDrainAttempt(log, onResult)
                    } else {
                        val waiters = pendingCloseWaiters.toList()
                        pendingCloseWaiters.clear()
                        waiters.forEach { it.complete(false) }
                        onResult(false)
                    }
                }
                return@execute
            }
            configStore.clear()
            runOnState {
                if (activeLog !== log) {
                    val waiters = pendingCloseWaiters.toList()
                    pendingCloseWaiters.clear()
                    waiters.forEach { it.complete(true) }
                    onResult(true)
                    return@runOnState
                }
                pendingWriteCount = 0
                lastDurableCommitUtc = calibratedClock.nowUtcMs()
                finishClearWave()
                publishState(calibratedClock.nowUtcMs())
                val waiters = pendingCloseWaiters.toList()
                pendingCloseWaiters.clear()
                waiters.forEach { it.complete(true) }
                onResult(true)
            }
        }
    }

    private fun scheduleSelectiveResolutionIfNeeded(log: FlightLog) {
        if (selectiveResolveInFlight || shutdownFlag.get() || selectiveReadExecutor.isShutdown) return
        selectiveResolveInFlight = true
        selectiveReadExecutor.execute {
            try {
                log.resolvePendingSelectiveFrames()
            } catch (e: Exception) {
                logger.log('E', "Selective frame resolution failed", e)
                log.reportStorageFault(e.message ?: "Selective frame resolution failed")
            }
            runOnState {
                selectiveResolveInFlight = false
                if (activeLog !== log || lifecycle != WaveLifecycleState.ACTIVE) return@runOnState
                val nowUtc = calibratedClock.nowUtcMs()
                tickAndDeliver(nowUtc, isRecovery = false, recoveryStartNano = null)
                rescheduleWake(nowUtc)
                if (log.hasPendingSelectiveReads()) {
                    scheduleSelectiveResolutionIfNeeded(log)
                }
                publishState(nowUtc)
            }
        }
    }

    private fun finishClearWave() {
        authorityGeneration.incrementAndGet()
        boundaryNotice = null
        boundaryInstallInProgress = false
        receiverReplacementInProgress = false
        scheduledWake?.cancel()
        scheduledWake = null
        pendingFlushWake?.cancel()
        pendingFlushWake = null
        pendingFlushScheduled = false
        wakeGeneration++
        verificationGeneration++
        activeVerificationGen = null
        activeConfig = null
        activeLog = null
        lifecycle = WaveLifecycleState.INACTIVE
        recoveryInProgress = false
        recoveryDetail = null
        closingInProgress = false
        selectiveResolveInFlight = false
        configStorageFault = null
        configRecoveryFault = null
        approvedReplacement = null
        cancelAllDeliveryRetries()
        activeAlertsByKey.clear()
        alertDeliveries.clear()
        speedHints.clear()
        activeVerifiedSession = null
        activeVerifiedReceiver = null
        activeVerifiedAddress = null
        activeVerifiedAtUtc = null
        activeConnectionToken = null
        connectedTransportAddress = null
        connectedNodeId = null
        connectedBonded = false
        verificationRejectionReason = null
        pendingConnection = null
        tokenToSession.clear()
        tokenToReceiver.clear()
        tokenToAddress.clear()
        retiredTokens.clear()
        seenPackets.clear()
        pendingWriteCount = 0
        flushesSinceCheckpoint = 0
        overflowOccurred = false
        droppedOverflowCount = 0
        droppedOutsideOverflowCount = 0
    }

    // ── Single-ingress radio transport handler ─────────────────────────────

    fun onRadioEvent(event: RadioTransportEvent) {
        runOnState {
            when (event) {
                is RadioTransportEvent.Connected -> handleConnected(event)
                is RadioTransportEvent.Disconnected -> handleDisconnected(event)
                is RadioTransportEvent.OwnNodeObserved -> handleOwnNode(event)
                is RadioTransportEvent.PacketReceived -> handlePacket(event)
                is RadioTransportEvent.CacheNodeObserved -> handleCacheNode(event)
            }
        }
    }

    private fun handleConnected(event: RadioTransportEvent.Connected) {
        val normalizedAddr = event.transportAddress.trim().uppercase()
        observedTransport = PendingConnection(
            token = event.connectionToken,
            clientInstanceId = event.clientInstanceId,
            address = normalizedAddr,
            bonded = event.bonded,
            ownNodeId = event.reportedOwnNodeId,
            receivedAtUtc = event.receivedAtUtc,
        )
        if (lifecycle == WaveLifecycleState.INACTIVE) {
            if (activeStartupLoadId != null) {
                val prev = startupPendingConnection
                if (prev != null && prev.token != event.connectionToken) {
                    startupRetiredTokens.add(prev.token)
                }
                if (event.connectionToken !in startupRetiredTokens) {
                    startupPendingConnection = observedTransport
                }
            }
            return
        }
        if (closingInProgress) return
        if (lifecycle == WaveLifecycleState.RESTORING) {
            val prev = pendingConnection
            if (prev != null && prev.token != event.connectionToken) {
                retiredTokens.add(prev.token)
            }
            if (event.connectionToken !in retiredTokens) {
                pendingConnection = observedTransport
            }
            return
        }
        val previous = activeConnectionToken
        if (previous != null && previous != event.connectionToken) {
            retireToken(previous, event.receivedAtUtc, flushImmediately = true)
        }
        activeConnectionToken = event.connectionToken
        connectedTransportAddress = normalizedAddr
        connectedBonded = event.bonded
        connectedNodeId = event.reportedOwnNodeId
        verificationRejectionReason = null
        // Any new connection requires fresh verification before admitting live observations.
        revokeActiveVerification()
        if (event.reportedOwnNodeId != null) {
            evaluateBindingForActiveToken(
                token = event.connectionToken,
                address = normalizedAddr,
                bonded = event.bonded,
                reportedNodeId = event.reportedOwnNodeId,
                atUtc = event.receivedAtUtc,
            )
        } else {
            publishState(calibratedClock.nowUtcMs())
        }
    }

    private fun handleOwnNode(event: RadioTransportEvent.OwnNodeObserved) {
        val normalizedAddr = event.transportAddress.trim().uppercase()
        val obs = observedTransport
        if (obs != null && obs.token == event.connectionToken) {
            observedTransport = obs.copy(
                address = normalizedAddr,
                bonded = event.bonded,
                ownNodeId = event.reportedOwnNodeId,
            )
        }
        if (lifecycle == WaveLifecycleState.INACTIVE) {
            if (activeStartupLoadId != null && event.connectionToken !in startupRetiredTokens) {
                val pending = startupPendingConnection
                if (pending != null && pending.token == event.connectionToken) {
                    startupPendingConnection = pending.copy(
                        address = normalizedAddr,
                        ownNodeId = event.reportedOwnNodeId,
                        bonded = event.bonded,
                    )
                }
            }
            return
        }
        if (closingInProgress) return
        if (lifecycle == WaveLifecycleState.RESTORING) {
            if (event.connectionToken in retiredTokens) return
            val pending = pendingConnection
            if (pending != null && pending.token == event.connectionToken) {
                pendingConnection = pending.copy(
                    address = normalizedAddr,
                    ownNodeId = event.reportedOwnNodeId,
                    bonded = event.bonded,
                )
            }
            return
        }
        if (event.connectionToken in retiredTokens || event.connectionToken != activeConnectionToken) {
            return
        }
        connectedNodeId = event.reportedOwnNodeId
        connectedTransportAddress = normalizedAddr
        connectedBonded = event.bonded

        // ALWAYS recheck the complete binding on every identity/bond update!
        val config = activeConfig ?: return
        val log = activeLog ?: return
        val mismatch = bindingMismatchReason(config.receiverBinding, normalizedAddr, event.bonded, event.reportedOwnNodeId)
        if (mismatch != null) {
            rejectConnection(log, event.connectionToken, event.reportedOwnNodeId, mismatch, event.receivedAtUtc)
            return
        }
        val alreadyVerifiedSame = activeVerifiedSession != null &&
            activeVerifiedReceiver == event.reportedOwnNodeId &&
            activeVerifiedAddress == normalizedAddr &&
            tokenToSession[event.connectionToken] == activeVerifiedSession
        if (!alreadyVerifiedSame) {
            evaluateBindingForActiveToken(
                token = event.connectionToken,
                address = normalizedAddr,
                bonded = event.bonded,
                reportedNodeId = event.reportedOwnNodeId,
                atUtc = event.receivedAtUtc,
            )
        }
    }

    private fun bindingMismatchReason(
        binding: ReceiverBinding,
        normalizedAddress: String,
        bonded: Boolean,
        reportedNodeId: String,
    ): String? = when {
        !binding.hasValidTransportAddress ->
            "Incomplete or invalid paired transport binding (${binding.expectedTransportAddress.ifBlank { "missing" }}); explicit operator rebind required"
        !isValidTransportAddress(normalizedAddress) || normalizedAddress != binding.normalizedAddress ->
            "Transport address mismatch ($normalizedAddress != ${binding.normalizedAddress})"
        binding.requireBonded && !bonded ->
            "Bluetooth device is not bonded"
        reportedNodeId != binding.expectedReceiverNodeId ->
            "Wrong receiver node ID ($reportedNodeId != ${binding.expectedReceiverNodeId})"
        else -> null
    }

    private fun evaluateBindingForActiveToken(
        token: String,
        address: String,
        bonded: Boolean,
        reportedNodeId: String,
        atUtc: Long,
    ) {
        val config = activeConfig ?: return
        val log = activeLog ?: return
        val binding = config.receiverBinding
        val normalizedAddr = address.trim().uppercase()

        val mismatch = bindingMismatchReason(binding, normalizedAddr, bonded, reportedNodeId)
        if (mismatch != null) {
            rejectConnection(log, token, reportedNodeId, mismatch, atUtc)
            return
        }

        val explicitReplacement = approvedReplacement?.matches(config, binding) == true
        val freshSession = "${config.waveId}/${config.stationId}/s-$runtimeId-${sessionSeq.incrementAndGet()}"
        val myGen = ++verificationGeneration
        activeVerificationGen = myGen
        tokenToSession[token] = freshSession
        tokenToReceiver[token] = reportedNodeId
        tokenToAddress[token] = normalizedAddr
        verificationRejectionReason = null
        publishState(calibratedClock.nowUtcMs())

        ioExecutor.execute {
            val ok = try {
                log.verifyReceiver(
                    receiver = reportedNodeId,
                    freshSession = freshSession,
                    at = atUtc,
                    explicitReplacement = explicitReplacement,
                )
            } catch (e: Exception) {
                logger.log('E', "Receiver verification failed", e)
                false
            }
            runOnState {
                if (activeLog !== log) return@runOnState
                if (!ok) {
                    if (activeConnectionToken == token && myGen == activeVerificationGen) {
                        verificationRejectionReason = log.storageFault() ?: "Receiver verification rejected"
                        activeVerificationGen = null
                    }
                    publishState(calibratedClock.nowUtcMs())
                    return@runOnState
                }
                // Guard against stale verification callbacks completing after disconnect, bond loss, or replacement!
                if (myGen != activeVerificationGen || token in retiredTokens || activeConnectionToken != token) {
                    log.receiverGap(calibratedClock.nowUtcMs(), nextGapId(calibratedClock.nowUtcMs()))
                    requestUrgentFlush()
                    publishState(calibratedClock.nowUtcMs())
                    return@runOnState
                }
                activeVerifiedSession = freshSession
                activeVerifiedReceiver = reportedNodeId
                activeVerifiedAddress = normalizedAddr
                activeVerifiedAtUtc = atUtc
                approvedReplacement = null
                verificationRejectionReason = null
                lastDurableCommitUtc = atUtc
                val nowUtc = calibratedClock.nowUtcMs()
                tickAndDeliver(nowUtc, isRecovery = false, recoveryStartNano = null)
                rescheduleWake(nowUtc)
                publishState(nowUtc)
            }
        }
    }

    private fun rejectConnection(
        log: FlightLog,
        token: String,
        reportedNodeId: String,
        reason: String,
        atUtc: Long,
    ) {
        logger.log('W', "Rejected receiver connection $token: $reason", null)
        verificationRejectionReason = reason
        revokeActiveVerification()
        tokenToReceiver[token] = reportedNodeId
        log.receiverGap(atUtc, nextGapId(atUtc))
        requestUrgentFlush()
        if (isCanonicalNodeId(reportedNodeId) && reportedNodeId != activeConfig?.receiverBinding?.expectedReceiverNodeId) {
            ioExecutor.execute {
                try {
                    log.verifyReceiver(reportedNodeId, "wrong-$runtimeId-$token", atUtc, explicitReplacement = false)
                } catch (_: Exception) {
                }
                runOnState {
                    if (activeLog === log) publishState(calibratedClock.nowUtcMs())
                }
            }
        }
        val nowUtc = calibratedClock.nowUtcMs()
        tickAndDeliver(nowUtc, isRecovery = false, recoveryStartNano = null)
        rescheduleWake(nowUtc)
        publishState(nowUtc)
    }

    private fun handleDisconnected(event: RadioTransportEvent.Disconnected) {
        if (observedTransport?.token == event.connectionToken) {
            observedTransport = null
        }
        if (lifecycle == WaveLifecycleState.INACTIVE) {
            if (activeStartupLoadId != null) {
                startupRetiredTokens.add(event.connectionToken)
                if (startupPendingConnection?.token == event.connectionToken) {
                    startupPendingConnection = null
                }
            }
            return
        }
        if (lifecycle == WaveLifecycleState.RESTORING) {
            retiredTokens.add(event.connectionToken)
            if (pendingConnection?.token == event.connectionToken) {
                pendingConnection = null
            }
            return
        }
        // Stale/delayed disconnect from an older connection MUST NOT close a newer session.
        if (event.connectionToken != activeConnectionToken) {
            logger.log('D', "Ignored stale disconnect for token=${event.connectionToken} (active=$activeConnectionToken)", null)
            return
        }
        retireToken(event.connectionToken, event.receivedAtUtc, flushImmediately = true)
        connectedTransportAddress = null
        connectedNodeId = null
        connectedBonded = false
        val nowUtc = calibratedClock.nowUtcMs()
        tickAndDeliver(nowUtc, isRecovery = false, recoveryStartNano = null)
        rescheduleWake(nowUtc)
        publishState(nowUtc)
    }

    private fun retireToken(token: String, atUtc: Long, flushImmediately: Boolean) {
        retiredTokens.add(token)
        if (activeConnectionToken == token) {
            activeConnectionToken = null
            revokeActiveVerification()
        }
        activeLog?.receiverGap(atUtc, nextGapId(atUtc))
        if (flushImmediately) requestUrgentFlush()
    }

    private fun revokeActiveVerification() {
        verificationGeneration++
        activeVerificationGen = null
        activeVerifiedSession = null
        activeVerifiedReceiver = null
        activeVerifiedAddress = null
        activeVerifiedAtUtc = null
    }

    private fun handlePacket(event: RadioTransportEvent.PacketReceived) {
        if (lifecycle != WaveLifecycleState.ACTIVE || closingInProgress) return
        val config = activeConfig ?: return
        val log = activeLog ?: return
        if (!isCanonicalNodeId(event.fromNodeId)) return

        val token = event.connectionToken
        val eventAddr = event.transportAddress?.trim()?.uppercase()
        val expectedAddr = config.receiverBinding.normalizedAddress
        val transportMatches = config.receiverBinding.hasValidTransportAddress &&
            eventAddr != null &&
            isValidTransportAddress(eventAddr) &&
            eventAddr == expectedAddr &&
            activeVerifiedAddress != null &&
            eventAddr == activeVerifiedAddress

        val (resolvedReceiver, resolvedSession) = when {
            !transportMatches ->
                null to null
            token != null && token in retiredTokens ->
                tokenToReceiver[token] to tokenToSession[token]
            token != null && token == activeConnectionToken && activeVerifiedSession != null ->
                activeVerifiedReceiver to activeVerifiedSession
            else ->
                token?.let { tokenToReceiver[it] ?: connectedNodeId } to null
        }

        val quarantineBuffered = event.bufferedUncertain || (
            token != null &&
                token == activeConnectionToken &&
                activeVerifiedAtUtc != null &&
                event.rxTimeSec != null &&
                (event.rxTimeSec * 1_000L) + 1_000L < activeVerifiedAtUtc!!
            )
        if (quarantineBuffered) {
            quarantinedBufferedCount++
        }

        val obsId = resolveObservationId(config, token, event)
        val isExactDuplicate = obsId.second
        val observation = MeshtasticFlightMapper.toFlightObservation(
            observationId = obsId.first,
            waveId = config.waveId,
            stationId = config.stationId,
            receiverNodeId = resolvedReceiver,
            sessionId = resolvedSession,
            event = event,
            boundary = config.boundary,
            outsideMarginMeters = config.alerts.outsideMarginMeters,
            timeUncertaintyMs = calibratedClock.uncertaintyMs,
            receiptUncertaintyMs = calibratedClock.uncertaintyMs,
            quarantineBuffered = quarantineBuffered,
        )

        val admitted = log.observe(observation)
        if (admitted == null) {
            overflowOccurred = true
            droppedOverflowCount++
            if (observation.point?.zone in setOf(PointZone.OUTSIDE_NEAR, PointZone.OUTSIDE_FAR)) {
                droppedOutsideOverflowCount++
            }
            logger.log('E', "Pending evidence queue full; dropped ${observation.id}", null)
            requestUrgentFlush()
        } else if (!isExactDuplicate) {
            pendingWriteCount++
        }

        // Speed is a hint only: never opens or closes a flight.
        if (admitted?.issue == null && event.groundSpeedMps != null &&
            event.groundSpeedMps >= config.speedHintThresholdMps && observation.measuredAt != null
        ) {
            val snap = log.snapshot(event.receivedAtUtc)
            if (event.fromNodeId in snap.staged) {
                speedHints[event.fromNodeId] = SpeedTakeoffHint(
                    nodeId = event.fromNodeId,
                    speedMps = event.groundSpeedMps,
                    measuredAtUtc = observation.measuredAt,
                    receivedAtUtc = event.receivedAtUtc,
                )
            }
        }

        val nowUtc = maxOf(calibratedClock.nowUtcMs(), event.receivedAtUtc)
        val newWarnings = tickAndDeliver(nowUtc, isRecovery = false, recoveryStartNano = null)
        rescheduleWake(nowUtc)
        if (log.hasPendingSelectiveReads()) {
            scheduleSelectiveResolutionIfNeeded(log)
        }

        val isOutside = observation.point?.zone in setOf(PointZone.OUTSIDE_NEAR, PointZone.OUTSIDE_FAR)
        if (config.flushPolicy.immediateOnUrgent && (
                isOutside || newWarnings.isNotEmpty() || pendingWriteCount >= config.flushPolicy.maxBatchEntries
                )
        ) {
            requestUrgentFlush()
        } else if (pendingWriteCount > 0) {
            scheduleDeferredFlush(config.flushPolicy.maxBatchDelayMs)
        }
        publishState(nowUtc)
    }

    /** Returns Pair(observationId, isExactDuplicateCallback). */
    private fun resolveObservationId(
        config: WaveActivationConfig,
        token: String?,
        event: RadioTransportEvent.PacketReceived,
    ): Pair<String, Boolean> {
        val packetId = event.packetId
        if (packetId != null) {
            val key = PacketDedupeKey(token, event.fromNodeId, packetId)
            val prev = seenPackets[key]
            if (prev != null) {
                val exactSame = prev.receivedAtUtc == event.receivedAtUtc &&
                    prev.gpsFixTimeSec == event.gpsFixTimeSec &&
                    prev.latitude == event.latitude &&
                    prev.longitude == event.longitude
                if (exactSame) {
                    return prev.observationId to true
                }
                val retransmitId = "${config.waveId}/${config.stationId}/p-$packetId-$runtimeId-r${observationSeq.incrementAndGet()}"
                return retransmitId to false
            }
            val newId = "${config.waveId}/${config.stationId}/p-$packetId-$runtimeId-${observationSeq.incrementAndGet()}"
            seenPackets[key] = SeenPacketMeta(
                observationId = newId,
                receivedAtUtc = event.receivedAtUtc,
                gpsFixTimeSec = event.gpsFixTimeSec,
                latitude = event.latitude,
                longitude = event.longitude,
            )
            return newId to false
        }
        return "${config.waveId}/${config.stationId}/o-$runtimeId-${observationSeq.incrementAndGet()}" to false
    }

    private fun handleCacheNode(event: RadioTransportEvent.CacheNodeObserved) {
        if (lifecycle == WaveLifecycleState.INACTIVE) return
        val label = event.longName?.takeIf { it.isNotBlank() } ?: event.shortName?.takeIf { it.isNotBlank() }
        if (label != null && isCanonicalNodeId(event.nodeId)) {
            labelsByNode[event.nodeId] = label
        }
        if (isCanonicalNodeId(event.nodeId)) {
            activeLog?.discover(event.nodeId)
            publishState(calibratedClock.nowUtcMs())
        }
    }

    // ── Operator / UI integration points ───────────────────────────────────

    fun updateLabels(labels: Map<String, String>) {
        runOnState {
            labelsByNode.putAll(labels.filterKeys(::isCanonicalNodeId))
            publishState(calibratedClock.nowUtcMs())
        }
    }

    /** Internal ingest path for already verified action events and mirror history. */
    fun applyAuthorizedAction(
        action: FlightAction,
        atUtc: Long? = null,
    ): CompletableFuture<ActionResult> = enqueueAction(action, atUtc)

    internal fun applyLocalAction(
        pending: PendingOperatorAction,
        submittedFrom: FlightControllerState,
        atUtc: Long,
        validate: (FlightControllerState) -> String?,
    ): CompletableFuture<ActionResult> = enqueueAction(pending.action, atUtc) { currentRevision ->
        val current = _state.value
        when {
            current.waveInstance != submittedFrom.waveInstance || current.closing ->
                "Flight wave closed or changed before the action write."
            currentRevision != pending.expectedRevision ->
                "Flight revision changed before the action write. Review the original action."
            else -> validate(current) ?: if (
                authorityGeneration.get() != submittedFrom.authorityGeneration || shutdownFlag.get()
            ) {
                "Recorder confirmation changed before the action write. Review the original action."
            } else null
        }
    }

    private fun enqueueAction(
        action: FlightAction,
        atUtc: Long?,
        authorizeLocalCommit: ((String?) -> String?)? = null,
    ): CompletableFuture<ActionResult> {
        val future = CompletableFuture<ActionResult>()
        runOnState {
            val log = activeLog
            if (lifecycle != WaveLifecycleState.ACTIVE || log == null || closingInProgress) {
                future.complete(ActionResult(
                    ApplyStatus.REJECTED, "No active flight wave", retainPending = authorizeLocalCommit != null,
                ))
                return@runOnState
            }
            val effectiveNow = atUtc ?: calibratedClock.nowUtcMs()
            ioExecutor.execute {
                val result = try {
                    log.applyAuthorized(action, effectiveNow, authorizeLocalCommit)
                } catch (e: Exception) {
                    logger.log('E', "applyAuthorized failed for ${action.id}", e)
                    ActionResult(ApplyStatus.STORAGE_FAULT, e.message ?: "Action write failed")
                }
                runOnState {
                    if (activeLog === log) {
                        if (result.status == ApplyStatus.COMMITTED) {
                            lastDurableCommitUtc = effectiveNow
                            if (action.members.isNotEmpty()) {
                                action.members.forEach { speedHints.remove(it.node) }
                            }
                        }
                        val tickNow = maxOf(calibratedClock.nowUtcMs(), effectiveNow)
                        tickAndDeliver(tickNow, isRecovery = false, recoveryStartNano = null)
                        rescheduleWake(tickNow)
                        publishState(tickNow)
                        if (result.status == ApplyStatus.COMMITTED) {
                            persistConfigAsync(tickNow)
                        }
                    }
                    future.complete(result)
                }
            }
        }
        return future
    }

    fun confirmAuthority(
        uncertain: Boolean,
        operatorId: String? = null,
        role: StationRole? = null,
        term: String? = null,
    ) {
        runOnState {
            val config = activeConfig
            val updated = config?.copy(
                operatorId = operatorId?.trim() ?: config.operatorId,
                plannedRole = role ?: config.plannedRole,
                authorityTerm = term?.trim() ?: config.authorityTerm,
            )
            if (updated != config || authorityUncertain != uncertain) authorityGeneration.incrementAndGet()
            if (updated != config) activeConfig = updated
            authorityUncertain = uncertain
            activeLog?.setAuthorityUncertain(uncertain)
            val nowUtc = calibratedClock.nowUtcMs()
            publishState(nowUtc)
            if (updated != config) persistConfigAsync(nowUtc)
        }
    }

    fun updateNotificationsEnabled(enabled: Boolean) {
        runOnState {
            val config = activeConfig ?: return@runOnState
            activeConfig = config.copy(alerts = config.alerts.copy(notificationsEnabled = enabled))
            val nowUtc = calibratedClock.nowUtcMs()
            persistConfigAsync(nowUtc)
            if (enabled) retryPendingDeliveriesOnState()
            publishState(nowUtc)
        }
    }

    fun replaceExpectedReceiver(
        newBinding: ReceiverBinding,
        operatorId: String,
        reason: String,
    ): CompletableFuture<Boolean> {
        val future = CompletableFuture<Boolean>()
        if (operatorId.isBlank() || reason.isBlank() || !newBinding.hasValidTransportAddress) {
            future.complete(false)
            return future
        }
        runOnState {
            val config = activeConfig
            val log = activeLog
            if (config == null || log == null || lifecycle != WaveLifecycleState.ACTIVE ||
                closingInProgress || boundaryInstallInProgress || receiverReplacementInProgress
            ) {
                future.complete(false)
                return@runOnState
            }
            val nowUtc = calibratedClock.nowUtcMs()
            val updated = config.copy(receiverBinding = newBinding)
            // Persist replacement config before adopting the new receiver.
            receiverReplacementInProgress = true
            ioExecutor.execute {
                val saved = try {
                    configStore.save(SavedWaveState(updated, nowUtc))
                } catch (e: Exception) {
                    logger.log('E', "Failed to save receiver replacement", e)
                    false
                }
                runOnState {
                    if (activeLog === log) receiverReplacementInProgress = false
                    if (activeLog !== log || activeConfig !== config) {
                        future.complete(false)
                        return@runOnState
                    }
                    if (!saved) {
                        configStorageFault = "Failed to save receiver replacement configuration"
                        log.reportStorageFault(configStorageFault!!)
                        publishState(calibratedClock.nowUtcMs())
                        future.complete(false)
                        return@runOnState
                    }
                    configStorageFault = null
                    configRecoveryFault = null
                    recoveryDetail = null
                    authorityGeneration.incrementAndGet()
                    activeConfig = updated
                    approvedReplacement = ApprovedReplacement(config.waveId, config.stationId, newBinding, operatorId, reason)
                    verificationRejectionReason = null
                    revokeActiveVerification()
                    log.receiverGap(nowUtc, nextGapId(nowUtc))
                    requestUrgentFlush()
                    val token = activeConnectionToken
                    val addr = connectedTransportAddress
                    val node = connectedNodeId
                    if (token != null && addr != null && node != null) {
                        evaluateBindingForActiveToken(token, addr, connectedBonded, node, calibratedClock.nowUtcMs())
                    }
                    publishState(calibratedClock.nowUtcMs())
                    future.complete(true)
                }
            }
        }
        return future
    }

    fun updateBoundary(
        boundary: GeofenceBoundary?,
        boundaryId: String? = boundary?.name,
        boundaryDigest: String? = null,
    ) {
        runOnState {
            val config = activeConfig ?: return@runOnState
            val log = activeLog ?: return@runOnState
            if (lifecycle != WaveLifecycleState.ACTIVE || closingInProgress) return@runOnState
            val activeName = config.boundaryId ?: config.boundary?.name
            val nowUtc = calibratedClock.nowUtcMs()
            when {
                boundaryInstallInProgress -> return@runOnState
                receiverReplacementInProgress -> {
                    boundaryNotice = "Receiver replacement is saving. Sync the boundary again when it finishes."
                    publishState(nowUtc)
                }
                sameBoundaryGeometry(config.boundary, boundary) -> {
                    boundaryNotice = if (activeName == null) "This wave has no boundary." else
                        "Active wave boundary: $activeName."
                    publishState(nowUtc)
                }
                config.boundary != null -> {
                    boundaryNotice = "Active wave boundary: $activeName. Close this wave and activate a new wave to change or clear it."
                    publishState(nowUtc)
                }
                boundary != null -> {
                    val detached = if (boundary is GeofenceBoundary.Polygon) {
                        boundary.copy(vertices = boundary.vertices.toList())
                    } else boundary
                    val installed = config.copy(
                        boundary = detached,
                        boundaryId = boundaryId ?: detached.name,
                        boundaryDigest = boundaryDigest,
                    )
                    boundaryInstallInProgress = true
                    boundaryNotice = "Saving wave boundary…"
                    publishState(nowUtc)
                    ioExecutor.execute {
                        val saved = try {
                            configStore.save(SavedWaveState(installed, nowUtc))
                        } catch (e: Exception) {
                            logger.log('E', "Failed to save initial wave boundary", e)
                            false
                        }
                        runOnState {
                            if (activeLog !== log) return@runOnState
                            boundaryInstallInProgress = false
                            val current = activeConfig ?: return@runOnState
                            if (saved) {
                                activeConfig = current.copy(
                                    boundary = installed.boundary,
                                    boundaryId = installed.boundaryId,
                                    boundaryDigest = installed.boundaryDigest,
                                )
                                boundaryNotice = "Active wave boundary: ${installed.boundaryId}."
                            } else {
                                boundaryNotice = "Could not save the boundary. This wave still has no boundary."
                            }
                            val completedAt = calibratedClock.nowUtcMs()
                            if (!closingInProgress && current != config) persistConfigAsync(completedAt)
                            publishState(completedAt)
                        }
                    }
                }
            }
        }
    }

    private fun sameBoundaryGeometry(active: GeofenceBoundary?, incoming: GeofenceBoundary?): Boolean =
        when (active) {
            null -> incoming == null
            is GeofenceBoundary.Polygon ->
                incoming is GeofenceBoundary.Polygon && active.vertices == incoming.vertices
            is GeofenceBoundary.Circle ->
                incoming is GeofenceBoundary.Circle &&
                    active.center == incoming.center && active.radiusMeters == incoming.radiusMeters
        }

    fun updateAgreement(
        lastVerifiedRevision: String?,
        lastVerifiedAtUtc: Long?,
        currentAgreementKnown: Boolean,
        mismatchDetail: String? = null,
    ) {
        runOnState {
            agreement = AgreementStatus(
                lastVerifiedRevision = lastVerifiedRevision,
                lastVerifiedAtUtc = lastVerifiedAtUtc,
                currentAgreementKnown = currentAgreementKnown,
                mismatchDetail = mismatchDetail,
            )
            publishState(calibratedClock.nowUtcMs())
        }
    }

    /** Records actual on-screen visibility separately from notification posting callbacks. */
    fun recordAlertVisible(incidentKey: String, visibleAtUtc: Long, source: String) {
        runOnState {
            val existing = alertDeliveries[incidentKey] ?: return@runOnState
            if (existing.firstVisibleAtUtc == null) {
                alertDeliveries[incidentKey] = existing.copy(
                    firstVisibleAtUtc = visibleAtUtc,
                    visibilitySource = source,
                )
            }
            if (startupMetrics.firstVisibleUtc == null) {
                startupMetrics = startupMetrics.copy(
                    firstVisibleUtc = visibleAtUtc,
                    firstVisibleElapsedMs = calibratedClock.nowElapsedMs(),
                )
            }
            publishState(calibratedClock.nowUtcMs())
        }
    }

    fun onSystemClockChanged() {
        runOnState {
            if (calibratedClock.checkDiscontinuity()) {
                val atUtc = calibratedClock.calibration.discontinuityDetectedAtUtc ?: calibratedClock.nowUtcMs()
                activeLog?.setClockTrusted(false, atUtc)
                tickAndDeliver(atUtc, isRecovery = false, recoveryStartNano = null)
                rescheduleWake(atUtc)
                publishState(atUtc)
            }
        }
    }

    fun calibrateClock(referenceUtcMs: Long, uncertaintyMs: Long = 0L) {
        runOnState {
            calibratedClock.calibrate(referenceUtcMs, uncertaintyMs)
            activeLog?.setClockTrusted(true, referenceUtcMs)
            tickAndDeliver(referenceUtcMs, isRecovery = false, recoveryStartNano = null)
            rescheduleWake(referenceUtcMs)
            publishState(referenceUtcMs)
        }
    }

    fun flushNow(): CompletableFuture<Boolean> {
        val future = CompletableFuture<Boolean>()
        runOnState {
            val log = activeLog
            if (log == null) {
                future.complete(true)
                return@runOnState
            }
            executeFlush(log, future)
        }
        return future
    }

    fun writeCheckpointNow(): CompletableFuture<Boolean> {
        val future = CompletableFuture<Boolean>()
        runOnState {
            val log = activeLog
            if (log == null) {
                future.complete(false)
                return@runOnState
            }
            ioExecutor.execute {
                val ok = try {
                    log.writeCheckpoint()
                } catch (_: Exception) {
                    false
                }
                future.complete(ok)
            }
        }
        return future
    }

    fun evidenceFor(nodeId: String): List<FlightEvidence> =
        activeLog?.evidenceFor(nodeId).orEmpty()

    fun actionHistory(): List<FlightAction> =
        activeLog?.actionHistory().orEmpty()

    fun snapshotNow(nowUtc: Long = calibratedClock.nowUtcMs()): FlightSnapshot? =
        activeLog?.snapshot(nowUtc)

    fun shutdown() {
        if (!shutdownFlag.compareAndSet(false, true)) return
        scheduledWake?.cancel()
        pendingFlushWake?.cancel()
        scheduler.shutdown()
        ioExecutor.shutdownNow()
        selectiveReadExecutor.shutdownNow()
    }

    // ── Internal scheduling, flush, and delivery helpers ───────────────────

    private fun openJournalAsync(
        config: WaveActivationConfig,
        resumedAtUtc: Long?,
        unobservedFromUtc: Long?,
        confirmAuthority: Boolean,
        saveConfig: Boolean,
        serviceStartUtc: Long,
        serviceStartElapsedMs: Long,
        serviceStartNano: Long,
        isRecovery: Boolean,
        onComplete: CompletableFuture<FlightControllerState>,
    ) {
        val flightConfig = FlightLogConfig(
            wave = config.waveId,
            station = config.stationId,
            assignedReceiver = config.receiverBinding.expectedReceiverNodeId,
            supportNodes = config.excludedNodeIds + config.receiverBinding.expectedReceiverNodeId,
            freshMs = config.alerts.freshMs,
            warningWindowMs = config.alerts.visibleWithinMs,
        )
        ioExecutor.execute {
            val replayStartUtc = calibratedClock.nowUtcMs()
            val replayStartElapsed = calibratedClock.nowElapsedMs()
            val replayStartNano = System.nanoTime()
            try {
                if (saveConfig) {
                    val saved = configStore.save(SavedWaveState(config, resumedAtUtc ?: replayStartUtc))
                    if (!saved) {
                        val faultMsg = "Failed to save wave restart configuration"
                        runOnState {
                            if (activeConfig === config) {
                                lifecycle = WaveLifecycleState.INACTIVE
                                activeConfig = null
                                activeLog = null
                                recoveryInProgress = false
                                configStorageFault = faultMsg
                                recoveryDetail = faultMsg
                                val failedState = publishState(calibratedClock.nowUtcMs())
                                onComplete.complete(failedState)
                            } else {
                                onComplete.complete(_state.value)
                            }
                        }
                        return@execute
                    }
                }
                val journal = journalFactory.open(config.waveId, config.stationId)
                val cpStore = checkpointStoreFactory?.invoke(config.waveId, config.stationId)
                val log = FlightLog(
                    config = flightConfig,
                    journal = journal,
                    resumedAt = resumedAtUtc,
                    pendingEvidenceLimit = config.pendingEvidenceLimit,
                    unobservedFrom = unobservedFromUtc,
                    checkpointStore = cpStore,
                    deferSelectiveReadsToCaller = true,
                )
                val replayEndUtc = calibratedClock.nowUtcMs()
                val replayEndElapsed = calibratedClock.nowElapsedMs()
                val replayWallMs = (System.nanoTime() - replayStartNano) / 1_000_000L
                runOnState {
                    if (activeConfig !== config) {
                        onComplete.complete(_state.value)
                        return@runOnState
                    }
                    activeLog = log
                    configStorageFault = null
                    log.setAuthorityUncertain(!confirmAuthority)
                    log.setClockTrusted(calibratedClock.trusted, resumedAtUtc ?: replayEndUtc)
                    lifecycle = WaveLifecycleState.ACTIVE
                    recoveryInProgress = false
                    recoveryDetail = configRecoveryFault
                    startupMetrics = startupMetrics.copy(
                        serviceStartUtc = serviceStartUtc,
                        serviceStartElapsedMs = serviceStartElapsedMs,
                        replayStartUtc = replayStartUtc,
                        replayStartElapsedMs = replayStartElapsed,
                        replayEndUtc = replayEndUtc,
                        replayEndElapsedMs = replayEndElapsed,
                        replayWallMs = replayWallMs,
                        serviceStartToReplayEndWallMs = (System.nanoTime() - serviceStartNano) / 1_000_000L,
                        recoveredFromCheckpoint = log.recoveredFromCheckpoint,
                        historyHydrated = log.isHistoryHydrated,
                        checkpointFallbackReason = log.checkpointFallbackReason,
                        selectiveFramesLoaded = log.selectiveFramesLoadedOnRecovery,
                    )
                    val evalUtc = resumedAtUtc ?: maxOf(calibratedClock.nowUtcMs(), replayEndUtc)
                    restoreSavedDeliveriesAndRetry(log, config, evalUtc, isRecovery, serviceStartNano)
                    tickAndDeliver(evalUtc, isRecovery = isRecovery, recoveryStartNano = serviceStartNano)
                    rescheduleWake(evalUtc)
                    // Apply a live transport that arrived during config read/restore (or pre-existing on fresh activation).
                    val connToApply = pendingConnection ?: if (!isRecovery) observedTransport else null
                    pendingConnection = null
                    if (connToApply != null && connToApply.token !in retiredTokens) {
                        handleConnected(
                            RadioTransportEvent.Connected(
                                connectionToken = connToApply.token,
                                clientInstanceId = connToApply.clientInstanceId,
                                transportAddress = connToApply.address,
                                bonded = connToApply.bonded,
                                reportedOwnNodeId = connToApply.ownNodeId,
                                receivedAtUtc = maxOf(connToApply.receivedAtUtc, evalUtc),
                                elapsedMs = calibratedClock.nowElapsedMs(),
                            ),
                        )
                    }
                    if (resumedAtUtc != null) {
                        requestUrgentFlush()
                    }
                    // Hydrate raw historical frames in the background AFTER overdue alerts are dispatched.
                    if (!log.isHistoryHydrated) {
                        ioExecutor.execute {
                            log.hydrateDeferredHistory()
                            val hydratedUtc = calibratedClock.nowUtcMs()
                            val hydratedWallMs = (System.nanoTime() - serviceStartNano) / 1_000_000L
                            runOnState {
                                if (activeLog === log) {
                                    startupMetrics = startupMetrics.copy(
                                        historyHydrated = log.isHistoryHydrated,
                                        historyHydratedUtc = hydratedUtc,
                                        historyHydratedWallMs = hydratedWallMs,
                                    )
                                    val nowUtc = calibratedClock.nowUtcMs()
                                    tickAndDeliver(nowUtc, isRecovery = false, recoveryStartNano = null)
                                    rescheduleWake(nowUtc)
                                    publishState(nowUtc)
                                }
                            }
                        }
                    }
                    if (log.hasPendingSelectiveReads()) {
                        scheduleSelectiveResolutionIfNeeded(log)
                    }
                    val published = publishState(evalUtc)
                    onComplete.complete(published)
                }
            } catch (e: Exception) {
                logger.log('E', "Failed to open flight journal for ${config.waveId}", e)
                runOnState {
                    if (activeConfig === config) {
                        recoveryInProgress = false
                        recoveryDetail = "Journal open failed: ${e.message ?: e::class.simpleName}"
                        publishState(calibratedClock.nowUtcMs())
                    }
                    onComplete.completeExceptionally(e)
                }
            }
        }
    }

    private fun tickAndDeliver(
        nowUtc: Long,
        isRecovery: Boolean,
        recoveryStartNano: Long?,
    ): List<FlightWarning> {
        val log = activeLog ?: return emptyList()
        val config = activeConfig ?: return emptyList()
        val warnings = log.tick(nowUtc)
        val overdueUtc = calibratedClock.nowUtcMs()
        val overdueElapsed = calibratedClock.nowElapsedMs()
        val overdueWallMs = recoveryStartNano?.let { (System.nanoTime() - it) / 1_000_000L }

        if (isRecovery && startupMetrics.overdueCalculatedUtc == null) {
            startupMetrics = startupMetrics.copy(
                overdueCalculatedUtc = overdueUtc,
                overdueCalculatedElapsedMs = overdueElapsed,
                overdueCalculatedWallMs = overdueWallMs,
            )
        }
        if (warnings.isEmpty()) {
            if (isRecovery && startupMetrics.firstOverdueDispatchedUtc == null) {
                val replayExceeded = (startupMetrics.serviceStartToReplayEndWallMs ?: startupMetrics.replayWallMs ?: 0L) >
                    config.alerts.visibleWithinMs
                val elapsedExceeded = startupMetrics.serviceStartElapsedMs?.let {
                    (overdueElapsed - it) > config.alerts.visibleWithinMs
                } == true
                startupMetrics = startupMetrics.copy(
                    catchUpBudgetMissed = startupMetrics.catchUpBudgetMissed || replayExceeded || elapsedExceeded,
                )
            }
            return emptyList()
        }

        presentAndRecordWarnings(warnings, isRecovery = isRecovery, recoveryStartNano = recoveryStartNano)
        return warnings
    }

    private fun restoreSavedDeliveriesAndRetry(
        log: FlightLog,
        config: WaveActivationConfig,
        evalUtc: Long,
        isRecovery: Boolean,
        serviceStartNano: Long,
    ) {
        val snap = log.snapshot(evalUtc)
        val excluded = config.excludedNodeIds + config.receiverBinding.expectedReceiverNodeId
        val savedByWarning = log.warningDeliveries().associateBy {
            "${it.kind.name}|${it.flight}|${it.origin}|${it.observationId ?: ""}"
        }
        val toRetry = mutableListOf<FlightWarning>()
        for (warning in snap.warningHistory) {
            val alert = FlightWarningFormatter.format(
                waveId = config.waveId,
                stationId = config.stationId,
                warning = warning,
                labels = labelsByNode,
                excluded = excluded,
            )
            activeAlertsByKey[alert.incidentKey] = alert
            val savedKey = "${warning.kind.name}|${warning.member.flight}|${warning.thresholdOrReceiptAt}|${warning.observation?.id ?: ""}"
            val saved = savedByWarning[savedKey]
            val postState = saved?.outcome?.let(::toNotificationPostState) ?: NotificationPostState.PENDING
            alertDeliveries[alert.incidentKey] = AlertDeliveryRecord(
                incidentKey = alert.incidentKey,
                warning = warning,
                displayName = alert.displayName,
                isHistorical = alert.isHistorical,
                eligibleAtUtc = warning.eligibleAt,
                detectedAtUtc = warning.detectedAt,
                dueAtUtc = warning.dueAt,
                originalDueAtUtc = warning.originalDueAt,
                resumedAtUtc = warning.resumedAt,
                postState = postState,
                postedAtUtc = saved?.postedAt,
                postDetail = saved?.detail,
                firstVisibleAtUtc = null,
                visibilitySource = null,
                postAttempts = saved?.attempts ?: 0,
            )
            if (postState != NotificationPostState.POSTED) {
                toRetry.add(warning)
            }
        }
        if (toRetry.isNotEmpty()) {
            presentAndRecordWarnings(toRetry, isRecovery = isRecovery, recoveryStartNano = serviceStartNano)
        }
    }

    private fun retryPendingDeliveriesOnState() {
        val pending = alertDeliveries.values
            .filter { it.deliveryPending }
            .map { it.warning }
        if (pending.isNotEmpty()) {
            presentAndRecordWarnings(pending, isRecovery = false, recoveryStartNano = null)
        }
    }

    private fun presentAndRecordWarnings(
        warnings: List<FlightWarning>,
        isRecovery: Boolean,
        recoveryStartNano: Long?,
    ) {
        val log = activeLog ?: return
        val config = activeConfig ?: return
        val excluded = config.excludedNodeIds + config.receiverBinding.expectedReceiverNodeId
        val presentedNow = warnings.map { warning ->
            val alert = FlightWarningFormatter.format(
                waveId = config.waveId,
                stationId = config.stationId,
                warning = warning,
                labels = labelsByNode,
                excluded = excluded,
            )
            activeAlertsByKey[alert.incidentKey] = alert
            alert
        }
        val activeBurst = activeAlertsByKey.values.toList()
        var firstDispatchUtc: Long? = null
        var firstDispatchElapsed: Long? = null
        var firstDispatchWallMs: Long? = null
        var lastDispatchUtc: Long? = null
        var lastDispatchWallMs: Long? = null
        for (alert in presentedNow) {
            val result = if (!config.alerts.notificationsEnabled) {
                PresentResult(NotificationPostState.DISABLED_BY_USER, detail = "Wave notifications disabled")
            } else {
                try {
                    presenter.present(alert, activeBurst)
                } catch (e: Exception) {
                    logger.log('E', "Warning presenter failed for ${alert.incidentKey}", e)
                    PresentResult(NotificationPostState.POST_FAILED, detail = e.message ?: e::class.simpleName)
                }
            }
            val nowPostUtc = result.postedAtUtc ?: calibratedClock.nowUtcMs()
            val nowPostWallMs = recoveryStartNano?.let { (System.nanoTime() - it) / 1_000_000L }
            if (firstDispatchUtc == null) {
                firstDispatchUtc = nowPostUtc
                firstDispatchElapsed = calibratedClock.nowElapsedMs()
                firstDispatchWallMs = nowPostWallMs
            }
            lastDispatchUtc = nowPostUtc
            lastDispatchWallMs = nowPostWallMs

            val prev = alertDeliveries[alert.incidentKey]
            val newAttempts = (prev?.postAttempts ?: 0) + 1
            alertDeliveries[alert.incidentKey] = AlertDeliveryRecord(
                incidentKey = alert.incidentKey,
                warning = alert.warning,
                displayName = alert.displayName,
                isHistorical = alert.isHistorical,
                eligibleAtUtc = alert.warning.eligibleAt,
                detectedAtUtc = alert.warning.detectedAt,
                dueAtUtc = alert.warning.dueAt,
                originalDueAtUtc = alert.warning.originalDueAt,
                resumedAtUtc = alert.warning.resumedAt,
                postState = result.state,
                postedAtUtc = result.postedAtUtc ?: prev?.postedAtUtc,
                postDetail = result.detail,
                firstVisibleAtUtc = prev?.firstVisibleAtUtc,
                visibilitySource = prev?.visibilitySource,
                postAttempts = newAttempts,
            )
            log.recordWarningDelivery(
                warning = alert.warning,
                outcome = toDeliveryOutcome(result.state),
                updatedAt = nowPostUtc,
                postedAt = result.postedAtUtc,
                attempts = newAttempts,
                detail = result.detail,
            )
            if (result.state == NotificationPostState.POST_FAILED) {
                scheduleBoundedDeliveryRetry(log, alert.incidentKey)
            } else {
                deliveryRetryWakes.remove(alert.incidentKey)?.cancel()
                sessionRetryCount.remove(alert.incidentKey)
            }
        }
        // Only recovery ticks may mark catchUpBudgetMissed!
        if (isRecovery) {
            val startElapsed = startupMetrics.serviceStartElapsedMs
            val elapsedMissed = startElapsed != null && firstDispatchElapsed != null &&
                (firstDispatchElapsed - startElapsed) > config.alerts.visibleWithinMs
            val wallMissed = (lastDispatchWallMs ?: 0L) > config.alerts.visibleWithinMs ||
                (startupMetrics.serviceStartToReplayEndWallMs ?: startupMetrics.replayWallMs ?: 0L) >
                    config.alerts.visibleWithinMs
            startupMetrics = startupMetrics.copy(
                notificationDispatchedUtc = startupMetrics.notificationDispatchedUtc ?: firstDispatchUtc,
                notificationDispatchedElapsedMs = startupMetrics.notificationDispatchedElapsedMs ?: firstDispatchElapsed,
                firstOverdueDispatchedUtc = startupMetrics.firstOverdueDispatchedUtc ?: firstDispatchUtc,
                firstOverdueDispatchedWallMs = startupMetrics.firstOverdueDispatchedWallMs ?: firstDispatchWallMs,
                lastOverdueDispatchedUtc = lastDispatchUtc,
                lastOverdueDispatchedWallMs = lastDispatchWallMs,
                catchUpBudgetMissed = startupMetrics.catchUpBudgetMissed || elapsedMissed || wallMissed,
            )
        } else if (startupMetrics.notificationDispatchedUtc == null) {
            startupMetrics = startupMetrics.copy(
                notificationDispatchedUtc = firstDispatchUtc,
                notificationDispatchedElapsedMs = firstDispatchElapsed,
            )
        }
        pendingWriteCount += warnings.size
        requestUrgentFlush()
    }

    private fun scheduleBoundedDeliveryRetry(log: FlightLog, incidentKey: String) {
        val attemptsSoFar = sessionRetryCount[incidentKey] ?: 0
        if (attemptsSoFar >= maxDeliveryRetries || deliveryRetryDelaysMs.isEmpty()) return
        val delayMs = deliveryRetryDelaysMs[attemptsSoFar.coerceAtMost(deliveryRetryDelaysMs.lastIndex)]
        sessionRetryCount[incidentKey] = attemptsSoFar + 1
        deliveryRetryWakes.remove(incidentKey)?.cancel()
        val targetElapsed = calibratedClock.nowElapsedMs() + delayMs.coerceAtLeast(0L)
        deliveryRetryWakes[incidentKey] = scheduler.scheduleAtElapsed(targetElapsed) {
            deliveryRetryWakes.remove(incidentKey)
            if (activeLog !== log || lifecycle != WaveLifecycleState.ACTIVE) return@scheduleAtElapsed
            val existing = alertDeliveries[incidentKey] ?: return@scheduleAtElapsed
            if (existing.postState != NotificationPostState.POST_FAILED) return@scheduleAtElapsed
            presentAndRecordWarnings(listOf(existing.warning), isRecovery = false, recoveryStartNano = null)
            publishState(calibratedClock.nowUtcMs())
        }
    }

    private fun cancelAllDeliveryRetries() {
        deliveryRetryWakes.values.forEach { it.cancel() }
        deliveryRetryWakes.clear()
        sessionRetryCount.clear()
    }

    private fun toDeliveryOutcome(state: NotificationPostState): DeliveryOutcome = when (state) {
        NotificationPostState.PENDING -> DeliveryOutcome.PENDING
        NotificationPostState.POSTED -> DeliveryOutcome.POSTED
        NotificationPostState.DISABLED_BY_USER -> DeliveryOutcome.DISABLED_BY_USER
        NotificationPostState.PERMISSION_DENIED -> DeliveryOutcome.PERMISSION_DENIED
        NotificationPostState.POST_FAILED -> DeliveryOutcome.POST_FAILED
    }

    private fun toNotificationPostState(outcome: DeliveryOutcome): NotificationPostState = when (outcome) {
        DeliveryOutcome.PENDING -> NotificationPostState.PENDING
        DeliveryOutcome.POSTED -> NotificationPostState.POSTED
        DeliveryOutcome.DISABLED_BY_USER -> NotificationPostState.DISABLED_BY_USER
        DeliveryOutcome.PERMISSION_DENIED -> NotificationPostState.PERMISSION_DENIED
        DeliveryOutcome.POST_FAILED -> NotificationPostState.POST_FAILED
    }

    private fun rescheduleWake(nowUtc: Long) {
        val log = activeLog ?: return
        val nextUtc = log.nextWakeAt(nowUtc)
        nextWakeAtUtc = nextUtc
        val generation = ++wakeGeneration
        scheduledWake?.cancel()
        scheduledWake = null
        if (nextUtc == null) return
        val targetElapsed = calibratedClock.utcToElapsedMs(nextUtc)
        scheduledWake = scheduler.scheduleAtElapsed(targetElapsed) {
            if (generation != wakeGeneration || activeLog !== log || lifecycle != WaveLifecycleState.ACTIVE) return@scheduleAtElapsed
            val wakeNow = maxOf(calibratedClock.nowUtcMs(), nextUtc)
            tickAndDeliver(wakeNow, isRecovery = false, recoveryStartNano = null)
            rescheduleWake(wakeNow)
            publishState(wakeNow)
        }
    }

    private fun scheduleDeferredFlush(delayMs: Long) {
        if (pendingFlushScheduled || flushInFlight || closingInProgress) return
        pendingFlushScheduled = true
        val target = calibratedClock.nowElapsedMs() + delayMs.coerceAtLeast(0L)
        pendingFlushWake?.cancel()
        pendingFlushWake = scheduler.scheduleAtElapsed(target) {
            pendingFlushScheduled = false
            pendingFlushWake = null
            val log = activeLog ?: return@scheduleAtElapsed
            executeFlush(log, null)
        }
    }

    private fun requestUrgentFlush() {
        val log = activeLog ?: return
        pendingFlushWake?.cancel()
        pendingFlushWake = null
        pendingFlushScheduled = false
        if (flushInFlight) {
            flushRequestedWhileInFlight = true
            return
        }
        executeFlush(log, null)
    }

    private fun executeFlush(log: FlightLog, waiter: CompletableFuture<Boolean>?) {
        if (waiter != null) pendingFlushWaiters.add(waiter)
        if (flushInFlight) {
            flushRequestedWhileInFlight = true
            return
        }
        val batchCount = pendingWriteCount
        flushInFlight = true
        flushRequestedWhileInFlight = false
        val currentWaiters = pendingFlushWaiters.toList()
        pendingFlushWaiters.clear()
        publishState(calibratedClock.nowUtcMs())
        ioExecutor.execute {
            val ok = try {
                log.flush()
            } catch (e: Exception) {
                logger.log('E', "Journal flush failed", e)
                log.reportStorageFault(e.message ?: "Journal flush failed")
                false
            }
            var wroteCheckpoint = false
            if (ok && checkpointStoreFactory != null && log.isHistoryHydrated &&
                flushesSinceCheckpoint + 1 >= checkpointIntervalFlushes
            ) {
                wroteCheckpoint = try {
                    log.writeCheckpoint()
                } catch (_: Exception) {
                    false
                }
            }
            val doneUtc = calibratedClock.nowUtcMs()
            runOnState {
                if (activeLog !== log) {
                    currentWaiters.forEach { it.complete(ok) }
                    pendingFlushWaiters.forEach { it.complete(ok) }
                    pendingFlushWaiters.clear()
                    return@runOnState
                }
                flushInFlight = false
                lastFlushAtUtc = doneUtc
                if (ok) {
                    pendingWriteCount = (pendingWriteCount - batchCount).coerceAtLeast(0)
                    lastDurableCommitUtc = doneUtc
                    flushesSinceCheckpoint = if (wroteCheckpoint) 0 else flushesSinceCheckpoint + 1
                }
                val rerun = flushRequestedWhileInFlight && activeLog === log && !closingInProgress
                flushRequestedWhileInFlight = false
                publishState(doneUtc)
                if (rerun) {
                    executeFlush(log, null)
                    currentWaiters.forEach { it.complete(ok) }
                } else {
                    // Never strand routine writes that arrived while the previous flush was in flight!
                    if (ok && pendingWriteCount > 0 && !closingInProgress) {
                        activeConfig?.flushPolicy?.maxBatchDelayMs?.let(::scheduleDeferredFlush)
                    }
                    currentWaiters.forEach { it.complete(ok) }
                    pendingFlushWaiters.forEach { it.complete(ok) }
                    pendingFlushWaiters.clear()
                }
            }
        }
    }

    private fun persistConfigAsync(activityUtc: Long) {
        if (boundaryInstallInProgress) return
        val config = activeConfig ?: return
        val log = activeLog
        ioExecutor.execute {
            val saved = configStore.save(SavedWaveState(config, activityUtc))
            runOnState {
                if (activeConfig !== config) return@runOnState
                if (!saved) {
                    configStorageFault = "Failed to save wave restart configuration"
                    log?.reportStorageFault(configStorageFault!!)
                    publishState(calibratedClock.nowUtcMs())
                } else if (configStorageFault != null) {
                    configStorageFault = null
                    publishState(calibratedClock.nowUtcMs())
                }
            }
        }
    }

    private fun resetWaveState(config: WaveActivationConfig, authorityIsUncertain: Boolean) {
        authorityGeneration.incrementAndGet()
        waveInstance++
        boundaryNotice = null
        boundaryInstallInProgress = false
        receiverReplacementInProgress = false
        scheduledWake?.cancel()
        scheduledWake = null
        pendingFlushWake?.cancel()
        pendingFlushWake = null
        pendingFlushScheduled = false
        wakeGeneration++
        verificationGeneration++
        activeVerificationGen = null
        activeConfig = config
        activeLog = null
        closingInProgress = false
        selectiveResolveInFlight = false
        configStorageFault = null
        configRecoveryFault = null
        approvedReplacement = null
        authorityUncertain = authorityIsUncertain
        activeConnectionToken = null
        activeVerifiedSession = null
        activeVerifiedReceiver = null
        activeVerifiedAddress = null
        activeVerifiedAtUtc = null
        connectedTransportAddress = null
        connectedNodeId = null
        connectedBonded = false
        verificationRejectionReason = null
        quarantinedBufferedCount = 0
        pendingConnection = null
        tokenToSession.clear()
        tokenToReceiver.clear()
        tokenToAddress.clear()
        retiredTokens.clear()
        seenPackets.clear()
        cancelAllDeliveryRetries()
        activeAlertsByKey.clear()
        alertDeliveries.clear()
        speedHints.clear()
        agreement = AgreementStatus()
        flushInFlight = false
        flushRequestedWhileInFlight = false
        selectiveResolveInFlight = false
        pendingFlushWaiters.forEach { it.complete(false) }
        pendingFlushWaiters.clear()
        pendingCloseWaiters.forEach { it.complete(false) }
        pendingCloseWaiters.clear()
        pendingWriteCount = 0
        flushesSinceCheckpoint = 0
        lastDurableCommitUtc = null
        lastFlushAtUtc = null
        overflowOccurred = false
        droppedOverflowCount = 0
        droppedOutsideOverflowCount = 0
    }

    private fun publishState(nowUtc: Long): FlightControllerState {
        val config = activeConfig
        val snap = activeLog?.snapshot(nowUtc)
        val effectiveReceiverState = when {
            verificationRejectionReason != null && activeVerifiedSession == null -> ReceiverState.WRONG_RECEIVER
            snap != null -> snap.receiver
            else -> ReceiverState.RECONNECTING
        }
        val verification = VerificationStatus(
            receiverState = effectiveReceiverState,
            expectedReceiverNodeId = config?.receiverBinding?.expectedReceiverNodeId,
            expectedTransportAddress = config?.receiverBinding?.normalizedAddress,
            activeSessionId = activeVerifiedSession,
            connectedTransportAddress = connectedTransportAddress,
            connectedNodeId = connectedNodeId,
            connectedBonded = connectedBonded,
            verifiedAtUtc = activeVerifiedAtUtc,
            rejectionReason = verificationRejectionReason ?: if (activeVerifiedSession == null) configRecoveryFault else null,
            quarantinedBufferedCount = quarantinedBufferedCount,
        )
        val combinedFault = configStorageFault ?: configRecoveryFault ?: snap?.storageFault ?: activeLog?.storageFault()
        val storage = StorageStatus(
            fault = combinedFault,
            pendingEvidenceNodeIds = snap?.pendingEvidenceIds.orEmpty(),
            pendingWriteCount = pendingWriteCount,
            flushInFlight = flushInFlight,
            lastDurableCommitUtc = lastDurableCommitUtc,
            overflowOccurred = overflowOccurred,
            droppedOverflowCount = droppedOverflowCount,
            droppedOutsideOverflowCount = droppedOutsideOverflowCount,
        )
        val boundaryPresent = config?.boundary != null
        val allInsideAllowed = !recoveryInProgress &&
            !closingInProgress &&
            boundaryPresent &&
            !authorityUncertain &&
            storage.fault == null &&
            !overflowOccurred &&
            snap?.allInside == true

        val next = FlightControllerState(
            lifecycle = lifecycle,
            waveId = config?.waveId,
            stationId = config?.stationId,
            boundaryId = config?.boundaryId,
            boundaryDigest = config?.boundaryDigest,
            boundaryPresent = boundaryPresent,
            recoveryInProgress = recoveryInProgress,
            recoveryDetail = recoveryDetail,
            snapshot = snap,
            coverage = snap?.coverage ?: CoverageState.RECONNECTING,
            verification = verification,
            agreement = agreement,
            storage = storage,
            authorityUncertain = authorityUncertain,
            clockTrusted = calibratedClock.trusted,
            clockUncertaintyMs = calibratedClock.uncertaintyMs,
            allInsideAllowed = allInsideAllowed,
            signedCountDiscrepancy = snap?.countDiscrepancy ?: 0,
            activeAlerts = activeAlertsByKey.values.toList(),
            alertDeliveries = alertDeliveries.toMap(),
            pendingDeliveryAlertKeys = alertDeliveries.filterValues { it.deliveryPending }.keys.toSet(),
            speedHints = speedHints.toMap(),
            labelsByNode = labelsByNode.toMap(),
            startupMetrics = startupMetrics,
            lastEvaluatedAtUtc = nowUtc,
            nextWakeAtUtc = nextWakeAtUtc,
            lastFlushAtUtc = lastFlushAtUtc,
            notificationsEnabled = config?.alerts?.notificationsEnabled ?: true,
            operatorId = config?.operatorId?.takeIf { it.isNotBlank() },
            plannedRole = config?.plannedRole ?: StationRole.OBSERVER,
            authorityTerm = config?.authorityTerm?.takeIf { it.isNotBlank() },
            excludedNodeIds = config?.excludedNodeIds.orEmpty(),
            alertSettings = config?.alerts ?: AlertSettings(),
            selectiveResolutionPending = activeLog?.hasPendingSelectiveReads() == true,
            waveInstance = waveInstance,
            authorityGeneration = authorityGeneration.get(),
            closing = closingInProgress,
            boundaryNotice = boundaryNotice,
        )
        _state.value = next
        return next
    }

    private fun runOnState(task: () -> Unit) {
        if (!shutdownFlag.get()) {
            scheduler.execute(task)
        }
    }

    private fun nextGapId(atUtc: Long): String = "link-$atUtc-$runtimeId-${gapSeq.incrementAndGet()}"

    companion object {
        private const val MAX_SEEN_PACKETS = 8_192
        const val DEFAULT_CHECKPOINT_INTERVAL_FLUSHES = 64
        const val DEFAULT_MAX_DELIVERY_RETRIES = 3
        val DEFAULT_DELIVERY_RETRY_DELAYS_MS: List<Long> = listOf(1_000L, 2_000L, 4_000L)

        fun defaultIoExecutor(): ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "BH-FlightIO").apply { isDaemon = true }
        }

        fun defaultSelectiveReadExecutor(): ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "BH-FlightSelRead").apply { isDaemon = true }
        }
    }
}
