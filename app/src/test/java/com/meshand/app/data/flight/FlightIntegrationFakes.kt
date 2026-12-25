package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.FlightJournal
import com.meshand.app.domain.flightlog.FlightJournalEntry
import com.meshand.app.domain.flightlog.FlightJournalRead
import com.meshand.app.domain.flightlog.MemoryFlightJournal
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.model.LatLon
import java.io.IOException
import java.util.ArrayDeque
import java.util.PriorityQueue
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Test boundary matching the BH-02 fixture rectangle: lon [44.799, 44.801], lat [41.699, 41.701]. */
object TestBoundaries {
    val FIELD_A = GeofenceBoundary.Polygon(
        name = "field-A-r1",
        vertices = listOf(
            LatLon(41.699, 44.799),
            LatLon(41.699, 44.801),
            LatLon(41.701, 44.801),
            LatLon(41.701, 44.799),
        ),
        sha256 = "ba310e4806f68d4e4cb0cce76e4968d5cef8b7784921a3bba4709d517abc4c37",
    )
    const val INSIDE_LAT = 41.7
    const val INSIDE_LON = 44.8
    const val OUTSIDE_NEAR_LAT = 41.7
    const val OUTSIDE_NEAR_LON = 44.80105
    const val OUTSIDE_FAR_LAT = 41.7
    const val OUTSIDE_FAR_LON = 44.805
}

class FakeFlightClock(
    @Volatile var wallMs: Long = 1_800_000_000_000L, // 2027-01-15T08:00:00Z
    @Volatile var monoMs: Long = 10_000L,
) : FlightClock {
    override fun wallUtcMs(): Long = wallMs
    override fun elapsedMs(): Long = monoMs

    fun advanceBoth(deltaMs: Long) {
        wallMs += deltaMs
        monoMs += deltaMs
    }

    fun advanceToWallUtc(targetUtcMs: Long) {
        val delta = targetUtcMs - wallMs
        if (delta > 0) {
            wallMs = targetUtcMs
            monoMs += delta
        }
    }

    fun jumpWallOnly(deltaMs: Long) {
        wallMs += deltaMs
    }
}

class FakeDeadlineScheduler(private val clock: FakeFlightClock) : DeadlineScheduler {
    private data class WakeItem(val targetElapsedMs: Long, val seq: Long, val task: () -> Unit) {
        var cancelled = false
    }

    private val seq = AtomicLong(0L)
    private val queue = PriorityQueue<WakeItem>(compareBy({ it.targetElapsedMs }, { it.seq }))
    private val immediate = ArrayDeque<() -> Unit>()
    private var running = false
    private var shutdown = false

    override fun scheduleAtElapsed(targetElapsedMs: Long, task: () -> Unit): ScheduledWake {
        val item = WakeItem(targetElapsedMs, seq.incrementAndGet(), task)
        if (!shutdown) queue.add(item)
        return object : ScheduledWake {
            override fun cancel() {
                item.cancelled = true
            }
        }
    }

    override fun execute(task: () -> Unit) {
        if (shutdown) return
        immediate.addLast(task)
        drainImmediate()
    }

    fun drainImmediate() {
        if (running) return
        running = true
        try {
            while (immediate.isNotEmpty()) {
                immediate.removeFirst().invoke()
            }
        } finally {
            running = false
        }
    }

    fun advanceToElapsed(targetElapsedMs: Long, syncWall: Boolean = true) {
        drainImmediate()
        while (true) {
            val next = queue.peek() ?: break
            if (next.cancelled) {
                queue.poll()
                continue
            }
            if (next.targetElapsedMs > targetElapsedMs) break
            queue.poll()
            val delta = (next.targetElapsedMs - clock.monoMs).coerceAtLeast(0L)
            if (delta > 0L) {
                clock.monoMs += delta
                if (syncWall) clock.wallMs += delta
            }
            next.task.invoke()
            drainImmediate()
        }
        val remaining = (targetElapsedMs - clock.monoMs).coerceAtLeast(0L)
        if (remaining > 0L) {
            clock.monoMs += remaining
            if (syncWall) clock.wallMs += remaining
        }
        drainImmediate()
    }

    fun advanceBy(deltaMs: Long, syncWall: Boolean = true) {
        advanceToElapsed(clock.monoMs + deltaMs, syncWall = syncWall)
    }

    fun pendingWakeCount(): Int = queue.count { !it.cancelled }

    override fun shutdown() {
        shutdown = true
        queue.clear()
        immediate.clear()
    }
}

/** Deterministic single-threaded same-thread ExecutorService for unit tests. */
class DirectExecutorService : AbstractExecutorService() {
    @Volatile private var terminated = false
    override fun shutdown() { terminated = true }
    override fun shutdownNow(): MutableList<Runnable> { terminated = true; return mutableListOf() }
    override fun isShutdown(): Boolean = terminated
    override fun isTerminated(): Boolean = terminated
    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
    override fun execute(command: Runnable) {
        if (!terminated) command.run()
    }
}

class FakeRadioSessionSource : RadioSessionSource {
    private val listeners = CopyOnWriteArrayList<(RadioTransportEvent) -> Unit>()
    override fun addListener(listener: (RadioTransportEvent) -> Unit) { listeners.addIfAbsent(listener) }
    override fun removeListener(listener: (RadioTransportEvent) -> Unit) { listeners.remove(listener) }
    fun emit(event: RadioTransportEvent) {
        for (l in listeners) l(event)
    }
}

data class RecordedPresentation(
    val alert: PresentedAlert,
    val burstSnapshot: List<PresentedAlert>,
    val calledAtUtc: Long,
    val result: PresentResult,
)

class FakeWarningPresenter(
    private val clock: FlightClock,
    @Volatile var mode: NotificationPostState = NotificationPostState.POSTED,
) : WarningPresenter {
    val calls = CopyOnWriteArrayList<RecordedPresentation>()
    val byIncidentKey = LinkedHashMap<String, MutableList<RecordedPresentation>>()

    override fun present(alert: PresentedAlert, activeBurst: List<PresentedAlert>): PresentResult {
        val now = clock.wallUtcMs()
        val result = when (mode) {
            NotificationPostState.POSTED -> PresentResult(NotificationPostState.POSTED, postedAtUtc = now, detail = "fake posted")
            NotificationPostState.DISABLED_BY_USER -> PresentResult(NotificationPostState.DISABLED_BY_USER, detail = "disabled")
            NotificationPostState.PERMISSION_DENIED -> PresentResult(NotificationPostState.PERMISSION_DENIED, detail = "denied")
            NotificationPostState.POST_FAILED -> PresentResult(NotificationPostState.POST_FAILED, detail = "failed")
            NotificationPostState.PENDING -> PresentResult(NotificationPostState.PENDING)
        }
        val rec = RecordedPresentation(alert, activeBurst.toList(), now, result)
        calls.add(rec)
        synchronized(byIncidentKey) {
            byIncidentKey.getOrPut(alert.incidentKey) { mutableListOf() }.add(rec)
        }
        return result
    }

    fun uniqueIncidentKeys(): Set<String> = calls.map { it.alert.incidentKey }.toSet()
    fun callsForNode(nodeId: String): List<RecordedPresentation> = calls.filter { it.alert.warning.member.node == nodeId }
}

class InMemoryWaveConfigStore(initial: SavedWaveState? = null) : WaveConfigStore {
    @Volatile var saved: SavedWaveState? = initial
    override fun load(): SavedWaveState? = saved
    override fun save(state: SavedWaveState): Boolean {
        saved = state
        return true
    }
    override fun clear() {
        saved = null
    }
}

class ControllableFlightJournal(
    private val delegate: FlightJournal = MemoryFlightJournal(),
) : FlightJournal {
    @Volatile var failReads: Boolean = false
    @Volatile var failWrites: Boolean = false
    @Volatile var failureMessage: String = "simulated IO failure"
    @Volatile var blockLatch: CountDownLatch? = null
    @Volatile var writeEnteredLatch: CountDownLatch? = null
    val appendCalls = AtomicInteger(0)
    val appendedEntryCount = AtomicInteger(0)

    override fun read(): FlightJournalRead {
        if (failReads) return FlightJournalRead(emptyList(), faults = listOf(failureMessage), writable = false)
        return delegate.read()
    }

    override fun append(entries: List<FlightJournalEntry>) {
        appendCalls.incrementAndGet()
        writeEnteredLatch?.countDown()
        val latch = blockLatch
        if (latch != null) {
            try {
                latch.await(30, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("interrupted while waiting on write stall latch")
            }
        }
        if (failWrites) throw IOException(failureMessage)
        delegate.append(entries)
        appendedEntryCount.addAndGet(entries.size)
    }
}
