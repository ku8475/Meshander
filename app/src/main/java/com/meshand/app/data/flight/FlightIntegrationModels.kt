package com.meshand.app.data.flight

import com.meshand.app.data.storage.StoreCodec
import com.meshand.app.domain.flightlog.CoverageState
import com.meshand.app.domain.flightlog.FlightJournal
import com.meshand.app.domain.flightlog.FlightSnapshot
import com.meshand.app.domain.flightlog.FlightWarning
import com.meshand.app.domain.flightlog.ReceiverState
import com.meshand.app.domain.geofence.GeofenceBoundary
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private val CANONICAL_NODE_ID = Regex("![0-9a-f]{8}")
private val BLUETOOTH_MAC_ADDRESS = Regex("[0-9A-F]{2}(:[0-9A-F]{2}){5}")

fun isCanonicalNodeId(value: String): Boolean =
    CANONICAL_NODE_ID.matches(value) && value !in setOf("!00000000", "!ffffffff")

fun isValidTransportAddress(value: String): Boolean {
    val normalized = value.trim().uppercase(Locale.US)
    return BLUETOOTH_MAC_ADDRESS.matches(normalized) &&
        normalized != "00:00:00:00:00:00" &&
        normalized != "FF:FF:FF:FF:FF:FF"
}

/** Expected physical Pocket V3 binding for one hill station tablet. */
data class ReceiverBinding(
    val expectedReceiverNodeId: String,
    val expectedTransportAddress: String,
    val requireBonded: Boolean = true,
) {
    val normalizedAddress: String = expectedTransportAddress.trim().uppercase(Locale.US)
    val hasValidTransportAddress: Boolean get() = isValidTransportAddress(normalizedAddress)

    init {
        require(isCanonicalNodeId(expectedReceiverNodeId)) {
            "Expected receiver node ID must be canonical lowercase 8-hex with '!': $expectedReceiverNodeId"
        }
    }
}

/** Per-wave timing and notification settings matching the BH-01 contract defaults. */
data class AlertSettings(
    val freshMs: Long = 120_000L,
    val visibleWithinMs: Long = 5_000L,
    val outsideMarginMeters: Double = 20.0,
    val notificationsEnabled: Boolean = true,
) {
    init {
        require(freshMs > 0 && visibleWithinMs > 0)
        require(outsideMarginMeters >= 0.0 && outsideMarginMeters.isFinite())
    }
}

/**
 * Journal flush batching policy for live evidence. Urgent transitions (outside fixes,
 * warnings, gaps, storage faults) flush immediately when [immediateOnUrgent] is true.
 * Actions and receiver verifications are always persisted synchronously on the IO worker
 * before reporting success.
 */
data class FlushPolicy(
    val maxBatchDelayMs: Long = 1_000L,
    val maxBatchEntries: Int = 16,
    val immediateOnUrgent: Boolean = true,
) {
    init {
        require(maxBatchDelayMs >= 0L && maxBatchEntries >= 1)
    }
}

enum class StationRole { RECORDER, OBSERVER }

/** Complete explicit activation parameters for one station and wave. Never hardcoded. */
data class WaveActivationConfig(
    val waveId: String,
    val stationId: String,
    val receiverBinding: ReceiverBinding,
    val excludedNodeIds: Set<String> = emptySet(),
    val boundary: GeofenceBoundary? = null,
    val boundaryId: String? = boundary?.name,
    val boundaryDigest: String? = null,
    val alerts: AlertSettings = AlertSettings(),
    val flushPolicy: FlushPolicy = FlushPolicy(),
    val pendingEvidenceLimit: Int = 2_048,
    val speedHintThresholdMps: Double = 12.0,
    val operatorId: String = "",
    val plannedRole: StationRole = StationRole.OBSERVER,
    val authorityTerm: String = "",
) {
    init {
        require(waveId.isNotBlank()) { "waveId must not be blank" }
        require(stationId.isNotBlank()) { "stationId must not be blank" }
        require(pendingEvidenceLimit > 0) { "pendingEvidenceLimit must be positive" }
    }
}

enum class PacketKind { POSITION, TELEMETRY, NODEINFO, OTHER }

/**
 * Single-ingress transport events captured at the radio callback boundary.
 * [connectionToken] is minted per verified connection and captured when the callback is registered,
 * so delayed packets and disconnects can never adopt a newer connection's identity.
 */
sealed interface RadioTransportEvent {
    data class Connected(
        val connectionToken: String,
        val clientInstanceId: String,
        val transportAddress: String,
        val bonded: Boolean,
        val reportedOwnNodeId: String?,
        val receivedAtUtc: Long,
        val elapsedMs: Long,
    ) : RadioTransportEvent

    data class Disconnected(
        val connectionToken: String,
        val clientInstanceId: String,
        val transportAddress: String?,
        val reason: String,
        val receivedAtUtc: Long,
        val elapsedMs: Long,
    ) : RadioTransportEvent

    data class OwnNodeObserved(
        val connectionToken: String,
        val clientInstanceId: String,
        val transportAddress: String,
        val bonded: Boolean,
        val reportedOwnNodeId: String,
        val receivedAtUtc: Long,
        val elapsedMs: Long,
    ) : RadioTransportEvent

    data class PacketReceived(
        val connectionToken: String?,
        val clientInstanceId: String,
        val transportAddress: String?,
        val packetId: Long?,
        val fromNodeId: String,
        val kind: PacketKind,
        val latitude: Double? = null,
        val longitude: Double? = null,
        val altitude: Int? = null,
        val gpsFixTimeSec: Long? = null,
        val gpsFixRaw: String? = null,
        val gpsFixTimeInvalid: Boolean = false,
        val packetSendTimeSec: Long? = null,
        val rxTimeSec: Long? = null,
        val groundSpeedMps: Double? = null,
        val groundTrackDeg: Double? = null,
        val precisionBits: Int? = null,
        val rxSnr: Float? = null,
        val hopsAway: Int? = null,
        val receivedAtUtc: Long,
        val elapsedMs: Long,
        val isLiveSessionCallback: Boolean,
        val bufferedUncertain: Boolean = false,
    ) : RadioTransportEvent

    data class CacheNodeObserved(
        val clientInstanceId: String,
        val nodeId: String,
        val shortName: String? = null,
        val longName: String? = null,
        val latitude: Double? = null,
        val longitude: Double? = null,
        val gpsFixTimeSec: Long? = null,
        val receivedAtUtc: Long,
    ) : RadioTransportEvent
}

interface RadioSessionSource {
    fun addListener(listener: (RadioTransportEvent) -> Unit)
    fun removeListener(listener: (RadioTransportEvent) -> Unit)
}

/** Injectable clock separating wall UTC reference from monotonic elapsed scheduling. */
interface FlightClock {
    fun wallUtcMs(): Long
    fun elapsedMs(): Long
}

/** Production Android clock using System.currentTimeMillis() and SystemClock.elapsedRealtime(). */
object SystemFlightClock : FlightClock {
    override fun wallUtcMs(): Long = System.currentTimeMillis()
    override fun elapsedMs(): Long = android.os.SystemClock.elapsedRealtime()
}

data class ClockCalibration(
    val anchorUtcMs: Long,
    val anchorElapsedMs: Long,
    val uncertaintyMs: Long = 0L,
    val trusted: Boolean = true,
    val discontinuityDetectedAtUtc: Long? = null,
    val bootId: String? = null,
)

/**
 * Keeps a monotonic anchor for UTC deadline calculations so wall-clock jumps cannot silence
 * or delay already-established alert timers.
 */
class CalibratedClock(
    private val clock: FlightClock,
    private val discontinuityThresholdMs: Long = 2_000L,
    initialUncertaintyMs: Long = 0L,
    bootId: String? = null,
) {
    @Volatile
    private var state = ClockCalibration(
        anchorUtcMs = clock.wallUtcMs(),
        anchorElapsedMs = clock.elapsedMs(),
        uncertaintyMs = initialUncertaintyMs.coerceAtLeast(0L),
        trusted = true,
        bootId = bootId,
    )

    val calibration: ClockCalibration get() = state
    val trusted: Boolean get() = state.trusted
    val uncertaintyMs: Long get() = state.uncertaintyMs

    fun nowElapsedMs(): Long = clock.elapsedMs()

    /** Calibrated UTC millisecond time derived from the established monotonic anchor. */
    fun nowUtcMs(): Long {
        val snap = state
        return snap.anchorUtcMs + (clock.elapsedMs() - snap.anchorElapsedMs)
    }

    /** Converts a UTC deadline into monotonic elapsed milliseconds on the existing anchor. */
    fun utcToElapsedMs(targetUtcMs: Long): Long {
        val snap = state
        return snap.anchorElapsedMs + (targetUtcMs - snap.anchorUtcMs)
    }

    /** Returns true if a wall-clock discontinuity was newly detected without moving the anchor. */
    @Synchronized
    fun checkDiscontinuity(): Boolean {
        val snap = state
        val projected = snap.anchorUtcMs + (clock.elapsedMs() - snap.anchorElapsedMs)
        val wall = clock.wallUtcMs()
        if (abs(wall - projected) > discontinuityThresholdMs) {
            if (snap.trusted) {
                state = snap.copy(trusted = false, discontinuityDetectedAtUtc = projected)
                return true
            }
        }
        return false
    }

    @Synchronized
    fun markUntrusted(atUtcMs: Long = nowUtcMs()) {
        val snap = state
        if (snap.trusted) {
            state = snap.copy(trusted = false, discontinuityDetectedAtUtc = atUtcMs)
        }
    }

    @Synchronized
    fun calibrate(referenceUtcMs: Long, uncertaintyMs: Long = 0L, bootId: String? = state.bootId) {
        state = ClockCalibration(
            anchorUtcMs = referenceUtcMs,
            anchorElapsedMs = clock.elapsedMs(),
            uncertaintyMs = uncertaintyMs.coerceAtLeast(0L),
            trusted = true,
            discontinuityDetectedAtUtc = null,
            bootId = bootId,
        )
    }
}

interface ScheduledWake {
    fun cancel()
}

/** Dedicated lane for serialized state transitions and monotonic deadline wakes. */
interface DeadlineScheduler {
    fun scheduleAtElapsed(targetElapsedMs: Long, task: () -> Unit): ScheduledWake
    fun execute(task: () -> Unit)
    fun shutdown()
}

class ExecutorDeadlineScheduler(
    private val clock: FlightClock,
    threadName: String = "BH-FlightState",
) : DeadlineScheduler {
    private val executor: ScheduledExecutorService = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, threadName).apply { isDaemon = true }
    }.apply {
        removeOnCancelPolicy = true
    }

    override fun scheduleAtElapsed(targetElapsedMs: Long, task: () -> Unit): ScheduledWake {
        val delayMs = (targetElapsedMs - clock.elapsedMs()).coerceAtLeast(0L)
        val future: ScheduledFuture<*> = executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        return object : ScheduledWake {
            override fun cancel() {
                future.cancel(false)
            }
        }
    }

    override fun execute(task: () -> Unit) {
        if (!executor.isShutdown) {
            executor.execute(task)
        }
    }

    override fun shutdown() {
        executor.shutdownNow()
    }
}

enum class WaveLifecycleState { INACTIVE, RESTORING, ACTIVE }

enum class NotificationPostState { PENDING, POSTED, DISABLED_BY_USER, PERMISSION_DENIED, POST_FAILED }

data class PresentedAlert(
    val incidentKey: String,
    val waveId: String,
    val stationId: String,
    val warning: FlightWarning,
    val displayName: String,
    val title: String,
    val detail: String,
    val isHistorical: Boolean,
)

data class PresentResult(
    val state: NotificationPostState,
    val postedAtUtc: Long? = null,
    val detail: String? = null,
)

interface WarningPresenter {
    fun present(alert: PresentedAlert, activeBurst: List<PresentedAlert>): PresentResult
    fun clear(incidentKey: String) {}
}

/** Tracks alert dispatch and actual screen visibility separately. */
data class AlertDeliveryRecord(
    val incidentKey: String,
    val warning: FlightWarning,
    val displayName: String,
    val isHistorical: Boolean,
    val eligibleAtUtc: Long,
    val detectedAtUtc: Long,
    val dueAtUtc: Long,
    val originalDueAtUtc: Long?,
    val resumedAtUtc: Long?,
    val postState: NotificationPostState,
    val postedAtUtc: Long? = null,
    val postDetail: String? = null,
    val firstVisibleAtUtc: Long? = null,
    val visibilitySource: String? = null,
    val postAttempts: Int = 0,
) {
    val isVisibilityConfirmed: Boolean get() = firstVisibleAtUtc != null
    val deliveryPending: Boolean get() = postState != NotificationPostState.POSTED
}

data class AgreementStatus(
    val lastVerifiedRevision: String? = null,
    val lastVerifiedAtUtc: Long? = null,
    val currentAgreementKnown: Boolean = false,
    val mismatchDetail: String? = null,
)

data class VerificationStatus(
    val receiverState: ReceiverState = ReceiverState.RECONNECTING,
    val expectedReceiverNodeId: String? = null,
    val expectedTransportAddress: String? = null,
    val activeSessionId: String? = null,
    val connectedTransportAddress: String? = null,
    val connectedNodeId: String? = null,
    val connectedBonded: Boolean = false,
    val verifiedAtUtc: Long? = null,
    val rejectionReason: String? = null,
    val quarantinedBufferedCount: Int = 0,
)

data class StorageStatus(
    val fault: String? = null,
    val pendingEvidenceNodeIds: Set<String> = emptySet(),
    val pendingWriteCount: Int = 0,
    val flushInFlight: Boolean = false,
    val lastDurableCommitUtc: Long? = null,
    val overflowOccurred: Boolean = false,
    val droppedOverflowCount: Int = 0,
    val droppedOutsideOverflowCount: Int = 0,
)

/** Startup timing breakdown separating service start, replay, overdue eval, dispatch and visibility. */
data class StartupMetrics(
    val serviceStartUtc: Long? = null,
    val serviceStartElapsedMs: Long? = null,
    val replayStartUtc: Long? = null,
    val replayStartElapsedMs: Long? = null,
    val replayEndUtc: Long? = null,
    val replayEndElapsedMs: Long? = null,
    val overdueCalculatedUtc: Long? = null,
    val overdueCalculatedElapsedMs: Long? = null,
    val notificationDispatchedUtc: Long? = null,
    val notificationDispatchedElapsedMs: Long? = null,
    val firstVisibleUtc: Long? = null,
    val firstVisibleElapsedMs: Long? = null,
    val catchUpBudgetMissed: Boolean = false,
    val replayWallMs: Long? = null,
    val overdueCalculatedWallMs: Long? = null,
    val firstOverdueDispatchedUtc: Long? = null,
    val firstOverdueDispatchedWallMs: Long? = null,
    val lastOverdueDispatchedUtc: Long? = null,
    val lastOverdueDispatchedWallMs: Long? = null,
    val recoveredFromCheckpoint: Boolean = false,
    val historyHydrated: Boolean = true,
    val checkpointFallbackReason: String? = null,
    val selectiveFramesLoaded: Int = 0,
    val configLoadStartUtc: Long? = null,
    val configLoadEndUtc: Long? = null,
    val configLoadWallMs: Long? = null,
    val serviceStartToReplayEndWallMs: Long? = null,
    val historyHydratedUtc: Long? = null,
    val historyHydratedWallMs: Long? = null,
) {
    val replayDurationMs: Long?
        get() = if (replayStartElapsedMs != null && replayEndElapsedMs != null) {
            replayEndElapsedMs - replayStartElapsedMs
        } else null

    val startupToOverdueMs: Long?
        get() = if (serviceStartElapsedMs != null && overdueCalculatedElapsedMs != null) {
            overdueCalculatedElapsedMs - serviceStartElapsedMs
        } else null

    val startupToDispatchMs: Long?
        get() = if (serviceStartElapsedMs != null && notificationDispatchedElapsedMs != null) {
            notificationDispatchedElapsedMs - serviceStartElapsedMs
        } else null
}

/** UI hint only: speed never commits a launch. */
data class SpeedTakeoffHint(
    val nodeId: String,
    val speedMps: Double,
    val measuredAtUtc: Long,
    val receivedAtUtc: Long,
)

/** Detached observable state for the future Flights screen and monitoring service. */
data class FlightControllerState(
    val lifecycle: WaveLifecycleState = WaveLifecycleState.INACTIVE,
    val waveId: String? = null,
    val stationId: String? = null,
    val boundaryId: String? = null,
    val boundaryDigest: String? = null,
    val boundaryPresent: Boolean = false,
    val recoveryInProgress: Boolean = false,
    val recoveryDetail: String? = null,
    val snapshot: FlightSnapshot? = null,
    val coverage: CoverageState = CoverageState.RECONNECTING,
    val verification: VerificationStatus = VerificationStatus(),
    val agreement: AgreementStatus = AgreementStatus(),
    val storage: StorageStatus = StorageStatus(),
    val authorityUncertain: Boolean = true,
    val clockTrusted: Boolean = true,
    val clockUncertaintyMs: Long = 0L,
    val allInsideAllowed: Boolean = false,
    val signedCountDiscrepancy: Int = 0,
    val activeAlerts: List<PresentedAlert> = emptyList(),
    val alertDeliveries: Map<String, AlertDeliveryRecord> = emptyMap(),
    val pendingDeliveryAlertKeys: Set<String> = emptySet(),
    val speedHints: Map<String, SpeedTakeoffHint> = emptyMap(),
    val labelsByNode: Map<String, String> = emptyMap(),
    val startupMetrics: StartupMetrics = StartupMetrics(),
    val lastEvaluatedAtUtc: Long? = null,
    val nextWakeAtUtc: Long? = null,
    val lastFlushAtUtc: Long? = null,
    val notificationsEnabled: Boolean = true,
    val operatorId: String? = null,
    val plannedRole: StationRole = StationRole.OBSERVER,
    val authorityTerm: String? = null,
    val excludedNodeIds: Set<String> = emptySet(),
    val alertSettings: AlertSettings = AlertSettings(),
    val selectiveResolutionPending: Boolean = false,
    val waveInstance: Long = 0L,
    val authorityGeneration: Long = 0L,
    val closing: Boolean = false,
    val boundaryNotice: String? = null,
)

/** Lists persisted station/wave journal directories to prevent accidental wave ID reuse offline. */
interface WaveRegistry {
    fun listExistingWaveKeys(): Set<String>
    fun waveExists(stationId: String, waveId: String): Boolean =
        waveKey(stationId, waveId) in listExistingWaveKeys()

    companion object {
        fun sanitize(value: String): String = value.replace(Regex("[^A-Za-z0-9._-]"), "_")
        fun waveKey(stationId: String, waveId: String): String = "${sanitize(stationId)}_${sanitize(waveId)}"
    }
}

class FileWaveRegistry(private val wavesDir: File) : WaveRegistry {
    override fun listExistingWaveKeys(): Set<String> {
        val entries = wavesDir.listFiles() ?: return emptySet()
        return entries.mapNotNullTo(LinkedHashSet()) { file ->
            when {
                file.isDirectory -> file.name
                file.isFile && file.name.endsWith(".checkpoint") -> file.name.removeSuffix(".checkpoint")
                else -> null
            }
        }
    }
}

fun interface FlightJournalFactory {
    fun open(waveId: String, stationId: String): FlightJournal
}

data class SavedWaveState(
    val config: WaveActivationConfig,
    val lastKnownActivityUtc: Long? = null,
    val configFault: String? = null,
)

interface WaveConfigStore {
    fun load(): SavedWaveState?
    fun save(state: SavedWaveState): Boolean
    fun clear()
}

/** Atomic plain-text config store for resuming the station's saved wave (never stores secrets). */
class FileWaveConfigStore(private val file: File) : WaveConfigStore {
    @Synchronized
    override fun load(): SavedWaveState? {
        if (!file.isFile) return null
        return try {
            val map = linkedMapOf<String, String>()
            val boundaryLines = mutableListOf<String>()
            var inBoundary = false
            for (line in file.readLines(Charsets.UTF_8)) {
                if (inBoundary) {
                    boundaryLines.add(line)
                    continue
                }
                if (line == "---BOUNDARY---") {
                    inBoundary = true
                    continue
                }
                val eq = line.indexOf('=')
                if (eq > 0) map[line.substring(0, eq)] = line.substring(eq + 1)
            }
            val waveId = map["waveId"]?.takeIf { it.isNotBlank() } ?: return null
            val stationId = map["stationId"]?.takeIf { it.isNotBlank() } ?: return null
            val expectedNode = map["expectedReceiverNodeId"]?.takeIf(::isCanonicalNodeId) ?: return null
            val hasAddrKey = "expectedTransportAddress" in map
            val rawAddr = map["expectedTransportAddress"].orEmpty()
            val configFault = when {
                !hasAddrKey -> "Incomplete saved receiver binding: missing expectedTransportAddress"
                rawAddr.isBlank() -> "Incomplete saved receiver binding: blank expectedTransportAddress"
                !isValidTransportAddress(rawAddr) -> "Incomplete saved receiver binding: invalid expectedTransportAddress '$rawAddr'"
                else -> null
            }
            val expectedAddr = if (configFault == null) rawAddr else ""
            val requireBonded = map["requireBonded"]?.toBooleanStrictOrNull() ?: true
            val excluded = map["excludedNodeIds"]
                ?.split(',')
                ?.map { it.trim() }
                ?.filter(::isCanonicalNodeId)
                ?.toSet()
                .orEmpty()
            val boundary = if (boundaryLines.isNotEmpty()) {
                StoreCodec.decodeGeofence(boundaryLines.joinToString("\n"))
            } else null
            val config = WaveActivationConfig(
                waveId = waveId,
                stationId = stationId,
                receiverBinding = ReceiverBinding(expectedNode, expectedAddr, requireBonded),
                excludedNodeIds = excluded,
                boundary = boundary,
                boundaryId = map["boundaryId"]?.takeIf { it.isNotEmpty() },
                boundaryDigest = map["boundaryDigest"]?.takeIf { it.isNotEmpty() },
                alerts = AlertSettings(
                    freshMs = map["freshMs"]?.toLongOrNull() ?: 120_000L,
                    visibleWithinMs = map["visibleWithinMs"]?.toLongOrNull() ?: 5_000L,
                    outsideMarginMeters = map["outsideMarginMeters"]?.toDoubleOrNull() ?: 20.0,
                    notificationsEnabled = map["notificationsEnabled"]?.toBooleanStrictOrNull() ?: true,
                ),
                flushPolicy = FlushPolicy(
                    maxBatchDelayMs = map["maxBatchDelayMs"]?.toLongOrNull() ?: 1_000L,
                    maxBatchEntries = map["maxBatchEntries"]?.toIntOrNull() ?: 16,
                    immediateOnUrgent = map["immediateOnUrgent"]?.toBooleanStrictOrNull() ?: true,
                ),
                pendingEvidenceLimit = map["pendingEvidenceLimit"]?.toIntOrNull() ?: 2_048,
                speedHintThresholdMps = map["speedHintThresholdMps"]?.toDoubleOrNull() ?: 12.0,
                operatorId = map["operatorId"].orEmpty(),
                plannedRole = map["plannedRole"]?.let { raw ->
                    StationRole.entries.firstOrNull { it.name == raw }
                } ?: StationRole.OBSERVER,
                authorityTerm = map["authorityTerm"].orEmpty(),
            )
            SavedWaveState(config, map["lastKnownActivityUtc"]?.toLongOrNull(), configFault = configFault)
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    override fun save(state: SavedWaveState): Boolean {
        val c = state.config
        val content = buildString {
            appendLine("v=1")
            appendLine("waveId=${c.waveId}")
            appendLine("stationId=${c.stationId}")
            appendLine("expectedReceiverNodeId=${c.receiverBinding.expectedReceiverNodeId}")
            appendLine("expectedTransportAddress=${c.receiverBinding.normalizedAddress}")
            appendLine("requireBonded=${c.receiverBinding.requireBonded}")
            appendLine("excludedNodeIds=${c.excludedNodeIds.sorted().joinToString(",")}")
            appendLine("boundaryId=${c.boundaryId.orEmpty()}")
            appendLine("boundaryDigest=${c.boundaryDigest.orEmpty()}")
            appendLine("freshMs=${c.alerts.freshMs}")
            appendLine("visibleWithinMs=${c.alerts.visibleWithinMs}")
            appendLine("outsideMarginMeters=${c.alerts.outsideMarginMeters}")
            appendLine("notificationsEnabled=${c.alerts.notificationsEnabled}")
            appendLine("maxBatchDelayMs=${c.flushPolicy.maxBatchDelayMs}")
            appendLine("maxBatchEntries=${c.flushPolicy.maxBatchEntries}")
            appendLine("immediateOnUrgent=${c.flushPolicy.immediateOnUrgent}")
            appendLine("pendingEvidenceLimit=${c.pendingEvidenceLimit}")
            appendLine("speedHintThresholdMps=${c.speedHintThresholdMps}")
            appendLine("operatorId=${c.operatorId}")
            appendLine("plannedRole=${c.plannedRole.name}")
            appendLine("authorityTerm=${c.authorityTerm}")
            appendLine("lastKnownActivityUtc=${state.lastKnownActivityUtc?.toString().orEmpty()}")
            if (c.boundary != null) {
                appendLine("---BOUNDARY---")
                append(StoreCodec.encodeGeofence(c.boundary))
            }
        }
        return try {
            val parent = file.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                throw IOException("Cannot create config directory")
            }
            val tmp = File(parent, "${file.name}.${UUID.randomUUID()}.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            // Replace atomically without ever deleting the prior good file first.
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    override fun clear() {
        if (file.exists()) file.delete()
    }
}

fun interface FlightLogger {
    fun log(level: Char, message: String, error: Throwable?)
}

internal val NOOP_FLIGHT_LOGGER = FlightLogger { _, _, _ -> }
