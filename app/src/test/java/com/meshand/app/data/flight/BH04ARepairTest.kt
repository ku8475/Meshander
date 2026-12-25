package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FileFlightCheckpointStore
import com.meshand.app.domain.flightlog.FileFlightJournal
import com.meshand.app.domain.flightlog.FlightJournal
import com.meshand.app.domain.flightlog.FlightJournalEntry
import com.meshand.app.domain.flightlog.MemoryFlightJournal
import com.meshand.app.domain.flightlog.PointZone
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.ui.flights.BoundaryDisplay
import com.meshand.app.ui.flights.FlightIntent
import com.meshand.app.ui.flights.FlightsDisplayMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

class BH04ARepairTest {
    @get:Rule val files = TemporaryFolder()
    private val utc = Instant.parse("2027-01-15T12:00:00Z").toEpochMilli()
    private val receiver = "!0000f001"
    private val mac = "AA:BB:CC:DD:EE:01"
    private val a = "!00000001"
    private val b = "!00000002"
    private val field = TestBoundaries.FIELD_A
    private val movedField = field.copy(vertices = field.vertices.map { it.copy(latitude = it.latitude + 1.0) })

    private inner class Bench(
        val journal: FlightJournal = MemoryFlightJournal(),
        val store: InMemoryWaveConfigStore = InMemoryWaveConfigStore(),
        val pending: PendingActionStore = InMemoryPendingActionStore(),
        boundary: GeofenceBoundary? = field,
        io: ExecutorService = DirectExecutorService(),
        pendingIo: Executor = Executor { it.run() },
        checkpoint: File? = null,
        restart: Boolean = false,
    ) : AutoCloseable {
        val clock = FakeFlightClock(utc + if (restart) 5_000L else 0L, 0L)
        val time = CalibratedClock(clock)
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val controller = FlightLogController(
            clock, scheduler, presenter, FlightJournalFactory { _, _ -> journal }, store,
            ioExecutor = io,
            calibratedClock = time,
            checkpointStoreFactory = checkpoint?.let { file -> { _, _ -> FileFlightCheckpointStore(file) } },
        )
        val adapter = FlightsLiveAdapter(controller, pending, time, pendingIo)
        private var packet = 0L

        init {
            if (restart) controller.restoreSavedWaveIfPresent().join() else controller.activateWave(
                WaveActivationConfig(
                    "bench", "H01", ReceiverBinding(receiver, mac, true),
                    boundary = boundary, operatorId = "OP1", plannedRole = StationRole.RECORDER,
                ),
                confirmAuthority = true,
            ).join()
            adapter.syncWithControllerState(controller.state.value)
        }

        fun connect() {
            controller.onRadioEvent(RadioTransportEvent.Connected(
                "token", "client", mac, true, receiver, clock.wallMs, clock.monoMs,
            ))
        }

        fun fix(node: String = a) {
            scheduler.advanceBy(1_000L)
            controller.onRadioEvent(RadioTransportEvent.PacketReceived(
                connectionToken = "token",
                clientInstanceId = "client",
                transportAddress = mac,
                packetId = ++packet,
                fromNodeId = node,
                kind = PacketKind.POSITION,
                latitude = TestBoundaries.INSIDE_LAT,
                longitude = TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = clock.wallMs / 1_000L,
                receivedAtUtc = clock.wallMs,
                elapsedMs = clock.monoMs,
                isLiveSessionCallback = true,
            ))
        }

        fun commit(intent: FlightIntent) {
            assertEquals(ApplyStatus.COMMITTED, adapter.dispatch(intent).get(5, SECONDS)?.status)
        }

        fun launchA() {
            commit(FlightIntent.StageNodes(setOf(a)))
            commit(FlightIntent.ConfirmLaunch(setOf(a)))
        }

        fun display() = FlightsDisplayMapper.map(controller.state.value, clock.wallMs, adapter.state.value)

        fun checkBoundary(row: BoundaryDisplay, inside: Int, allInside: Boolean) {
            if (allInside) assertTrue(controller.flushNow().join())
            val view = display()
            assertEquals(1, view.openCount)
            assertEquals(row, view.tags.single { it.id == a }.boundary)
            assertEquals(inside, view.measuredInsideCount)
            assertEquals(view.toString(), allInside, view.showAllInside)
            assertEquals(if (inside == 1) setOf(a) else emptySet<String>(), controller.state.value.snapshot?.measuredInside)
        }

        fun launches() = controller.actionHistory().filter { it.kind == ActionKind.LAUNCH }

        override fun close() = controller.shutdown()
    }

    private class QueueGate : AbstractExecutorService() {
        var held = false
        private var stopped = false
        private val waiting = ArrayDeque<Runnable>()
        override fun execute(task: Runnable) {
            if (held) waiting.addLast(task) else task.run()
        }
        fun release() {
            held = false
            while (waiting.isNotEmpty()) waiting.removeFirst().run()
        }
        override fun shutdown() { stopped = true }
        override fun shutdownNow(): MutableList<Runnable> {
            shutdown()
            return waiting.toMutableList().also { waiting.clear() }
        }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped
        override fun awaitTermination(timeout: Long, unit: java.util.concurrent.TimeUnit) = stopped
    }

    @Test fun sameNameWithChangedGeometryAndClearAreDeclinedForThisWave() {
        Bench().use { bench ->
            bench.connect()
            bench.launchA()
            bench.fix()
            bench.checkBoundary(BoundaryDisplay.INSIDE, 1, true)
            bench.controller.updateBoundary(movedField)
            bench.controller.updateBoundary(null)
            assertEquals(field, bench.store.saved?.config?.boundary)
            assertTrue(bench.controller.state.value.boundaryNotice.orEmpty().contains("Close this wave"))
            bench.fix()
            bench.checkBoundary(BoundaryDisplay.INSIDE, 1, true)
            bench.controller.updateBoundary(field)
            assertEquals(field.name, bench.controller.state.value.boundaryId)
            bench.checkBoundary(BoundaryDisplay.INSIDE, 1, true)
        }
    }

    @Test fun initialBoundaryIsSavedBeforeIncomingFixesUseIt() {
        val gate = QueueGate()
        Bench(boundary = null, io = gate).use { bench ->
            bench.connect()
            bench.launchA()
            bench.controller.updateBoundary(null)
            bench.fix()
            bench.checkBoundary(BoundaryDisplay.UNKNOWN, 0, false)
            gate.held = true
            bench.controller.updateBoundary(field)
            bench.fix()
            val unclassified = bench.controller.evidenceFor(a).last().observation
            assertEquals(PointZone.UNCLASSIFIED, unclassified.point?.zone)
            assertFalse(bench.controller.state.value.boundaryPresent)
            gate.release()
            assertEquals(field, bench.store.saved?.config?.boundary)
            bench.checkBoundary(BoundaryDisplay.UNKNOWN, 0, false)
            bench.fix()
            bench.checkBoundary(BoundaryDisplay.INSIDE, 1, true)
            assertEquals(PointZone.UNCLASSIFIED, bench.controller.evidenceFor(a)
                .first { it.observation.id == unclassified.id }.observation.point?.zone)
        }
    }

    @Test fun pinnedGeometryAndHistoricalEvidenceSurviveDamagedCheckpointFallback() {
        val dir = files.newFolder()
        val journal = FileFlightJournal(File(dir, "journal"))
        val checkpoint = File(dir, "checkpoint")
        val store = InMemoryWaveConfigStore()
        Bench(journal, store, checkpoint = checkpoint).use { bench ->
            bench.connect()
            bench.launchA()
            bench.fix()
            assertTrue(bench.controller.flushNow().join())
            assertTrue(bench.controller.writeCheckpointNow().join())
            bench.controller.updateBoundary(movedField)
        }
        checkpoint.writeText("damaged synthetic checkpoint")
        Bench(journal, store, checkpoint = checkpoint, restart = true).use { bench ->
            assertNotNull(bench.controller.state.value.startupMetrics.checkpointFallbackReason)
            bench.controller.confirmAuthority(false)
            bench.controller.updateBoundary(null)
            assertEquals(field, store.saved?.config?.boundary)
            assertTrue(bench.controller.evidenceFor(a).any { it.observation.point?.zone == PointZone.INSIDE })
            bench.checkBoundary(BoundaryDisplay.UNKNOWN, 0, false)
            bench.connect()
            bench.fix()
            bench.checkBoundary(BoundaryDisplay.INSIDE, 1, true)
        }
    }

    @Test fun queuedNonLaunchEditStopsAfterRevokeThenReconfirm() {
        val gate = QueueGate()
        Bench(io = gate).use { bench ->
            bench.commit(FlightIntent.StageNodes(setOf(a)))
            gate.held = true
            val edit = bench.adapter.dispatch(FlightIntent.SetExpectedCount(2))
            assertFalse(edit.isDone)
            bench.controller.confirmAuthority(true)
            bench.controller.confirmAuthority(false)
            gate.release()
            assertEquals(ApplyStatus.REJECTED, edit.get(5, SECONDS)?.status)
            assertEquals(1, bench.controller.actionHistory().size)
            val frozen = bench.adapter.state.value.retryableAction!!.action
            bench.commit(FlightIntent.RetryLaunch)
            assertEquals(frozen, bench.controller.actionHistory().last())
            assertEquals(2, bench.controller.state.value.snapshot?.expectedCount)
        }
    }

    @Test fun queuedEditChecksCurrentWaveAndRevision() {
        val gate = QueueGate()
        Bench(io = gate).use { bench ->
            bench.commit(FlightIntent.StageNodes(setOf(a)))
            val stage = bench.controller.actionHistory().single()
            gate.held = true
            val mirrored = stage.copy(
                id = "mirror-amend",
                kind = ActionKind.AMEND,
                sequence = 2,
                selected = setOf(b),
                expectedCount = null,
                parents = setOf(stage.id),
            )
            val mirror = bench.controller.applyAuthorizedAction(mirrored)
            val edit = bench.adapter.dispatch(FlightIntent.SetExpectedCount(2))
            gate.release()
            assertEquals(ApplyStatus.COMMITTED, mirror.join().status)
            assertEquals(ApplyStatus.REJECTED, edit.join()?.status)
            assertEquals(setOf(a, b), bench.controller.state.value.snapshot?.staged)
            assertEquals(listOf(stage, mirrored), bench.controller.actionHistory())
            bench.adapter.dispatch(FlightIntent.DiscardPendingAction).join()
            gate.held = true
            val beforeClose = bench.adapter.dispatch(FlightIntent.SetExpectedCount(3))
            val closed = bench.controller.deactivateWave()
            gate.release()
            assertEquals(ApplyStatus.REJECTED, beforeClose.join()?.status)
            assertTrue(closed.join())
            assertEquals(listOf(stage, mirrored), bench.journal.read().entries
                .filterIsInstance<FlightJournalEntry.Action>().map { it.value })
        }
    }

    @Test fun exactActionSurvivesProcessRestartAndDefaultTermReconfirmation() {
        val pending = FilePendingActionStore(files.newFolder())
        val journal = ControllableFlightJournal()
        val store = InMemoryWaveConfigStore()
        val original = Bench(journal, store, pending).use { bench ->
            bench.commit(FlightIntent.StageNodes(setOf(a)))
            journal.failWrites = true
            val lost = bench.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(a))).join()
            assertEquals(ApplyStatus.STORAGE_FAULT, lost?.status)
            bench.adapter.state.value.retryableAction!!
        }
        journal.failWrites = false
        Bench(journal, store, pending, restart = true).use { bench ->
            assertEquals(original, bench.adapter.state.value.retryableAction)
            assertEquals(ApplyStatus.REJECTED, bench.adapter.dispatch(FlightIntent.RetryLaunch).join()?.status)
            assertTrue(bench.launches().isEmpty())
            bench.controller.confirmAuthority(false, "OP1", StationRole.RECORDER, "")
            bench.commit(FlightIntent.RetryLaunch)
            assertEquals(listOf(original.action), bench.launches())
            assertNull(pending.load("H01", "bench"))
        }
    }

    @Test fun durableLaunchIsReportedOnceWhenAppendReportsAnErrorAfterPublication() {
        val delegate = MemoryFlightJournal()
        val gate = QueueGate()
        var withdrawDuringAppend: () -> Unit = {}
        val journal = object : FlightJournal by delegate {
            override fun append(entries: List<FlightJournalEntry>) {
                val launch = entries.any { it is FlightJournalEntry.Action && it.value.kind == ActionKind.LAUNCH }
                if (launch) withdrawDuringAppend()
                delegate.append(entries)
                if (launch) throw IOException("Callback failed after publication")
            }
        }
        Bench(journal, io = gate).use { bench ->
            withdrawDuringAppend = { bench.controller.confirmAuthority(true) }
            bench.commit(FlightIntent.StageNodes(setOf(a)))
            gate.held = true
            val write = bench.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(a)))
            gate.release()
            assertTrue(bench.controller.state.value.authorityUncertain)
            assertEquals(ApplyStatus.COMMITTED, write.get(5, SECONDS)?.status)
            assertEquals(1, bench.launches().size)
            assertEquals(1, bench.display().openCount)
            assertEquals(1, journal.read().entries.filterIsInstance<FlightJournalEntry.Action>()
                .count { it.value.kind == ActionKind.LAUNCH })
            assertNull(bench.pending.load("H01", "bench"))
            assertNull(bench.adapter.dispatch(FlightIntent.RetryLaunch).join())
        }
    }

    @Test fun exactAlreadyCommittedMarkerReconcilesUnderUnconfirmedAuthorityButConflictStays() {
        val pending = FilePendingActionStore(files.newFolder())
        val journal = MemoryFlightJournal()
        val store = InMemoryWaveConfigStore()
        val committed = Bench(journal, store, pending).use { bench ->
            bench.launchA()
            bench.launches().single()
        }
        val duplicate = PendingOperatorAction(committed, committed.parents.single(), utc)
        assertTrue(pending.save(duplicate))
        Bench(journal, store, pending, restart = true).use { bench ->
            assertTrue(bench.controller.state.value.authorityUncertain)
            assertEquals(listOf(committed), bench.launches())
            assertNull(pending.load("H01", "bench"))
            assertTrue(bench.adapter.state.value.reconciliationNotice.orEmpty().contains("already committed"))
        }
        val conflict = duplicate.copy(action = duplicate.action.copy(operator = "OP9"))
        assertTrue(pending.save(conflict))
        Bench(journal, store, pending, restart = true).use { bench ->
            assertEquals(conflict, bench.adapter.state.value.retryableAction)
            assertEquals(ApplyStatus.CONFLICT, bench.adapter.dispatch(FlightIntent.RetryLaunch).join()?.status)
            assertEquals(listOf(committed), bench.launches())
            assertEquals(conflict, pending.load("H01", "bench"))
        }
    }

    @Test fun blockedMarkerSaveFreezesGroupWithoutBlockingAnIndependentDeadline() {
        for (markerSucceeds in listOf(true, false)) {
            val worker = Executors.newSingleThreadExecutor()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val delegate = InMemoryPendingActionStore()
            val store = object : PendingActionStore by delegate {
                override fun save(pending: PendingOperatorAction): Boolean {
                    if (pending.action.kind != ActionKind.LAUNCH || pending.action.members.none { it.node == b }) {
                        return delegate.save(pending)
                    }
                    entered.countDown()
                    check(release.await(5, SECONDS))
                    return markerSucceeds && delegate.save(pending)
                }
            }
            try {
                Bench(pending = store, pendingIo = worker).use { bench ->
                    worker.submit {}.get(5, SECONDS)
                    bench.connect()
                    bench.commit(FlightIntent.StageNodes(setOf(a, b)))
                    bench.adapter.dispatch(FlightIntent.ToggleTag(b)).join()
                    bench.commit(FlightIntent.ConfirmLaunch(setOf(a)))
                    bench.adapter.dispatch(FlightIntent.SelectEligible).join()
                    val departure = FlightIntent.ConfirmLaunch(setOf(b))
                    val writing = bench.adapter.dispatch(departure)
                    assertTrue(entered.await(5, SECONDS))
                    assertFalse(writing.isDone)
                    assertEquals(setOf(b), bench.adapter.state.value.draftDepartureIds)
                    assertEquals(ApplyStatus.REJECTED, bench.adapter.dispatch(departure).get(5, SECONDS)?.status)
                    bench.scheduler.advanceBy(120_001L)
                    assertTrue(bench.presenter.callsForNode(a).isNotEmpty())
                    bench.controller.confirmAuthority(true)
                    release.countDown()
                    assertEquals(
                        if (markerSucceeds) ApplyStatus.REJECTED else ApplyStatus.STORAGE_FAULT,
                        writing.get(5, SECONDS)?.status,
                    )
                    assertEquals(listOf(a), bench.launches().flatMap { it.members }.map { it.node })
                    assertEquals(setOf(b), bench.adapter.state.value.draftDepartureIds)
                    assertNotNull(bench.adapter.state.value.retryableAction)
                }
            } finally {
                release.countDown()
                worker.shutdownNow()
            }
        }
    }
}
