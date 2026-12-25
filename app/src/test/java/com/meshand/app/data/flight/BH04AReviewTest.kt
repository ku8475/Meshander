package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FileFlightCheckpointStore
import com.meshand.app.domain.flightlog.FlightJournal
import com.meshand.app.domain.flightlog.MemoryFlightJournal
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.ui.flights.FlightIntent
import com.meshand.app.ui.flights.FlightsDisplayMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit.SECONDS

/** Independent operator-state checks using the BH-04A bench and real display mapper. */
class BH04AReviewTest {
    @get:Rule val files = TemporaryFolder()
    private val utc = Instant.parse("2027-01-15T12:00:00Z").toEpochMilli()
    private val receiver = "!0000f001"
    private val mac = "AA:BB:CC:DD:EE:01"
    private val a = "!00000001"
    private val b = "!00000002"
    private val field = TestBoundaries.FIELD_A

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

        fun display() = FlightsDisplayMapper.map(controller.state.value, clock.wallMs, adapter.state.value)

        fun launches() = controller.actionHistory().filter { it.kind == ActionKind.LAUNCH }

        override fun close() = controller.shutdown()
    }

    private fun Bench.oneInside() {
        connect()
        commit(FlightIntent.StageNodes(setOf(a, b)))
        adapter.dispatch(FlightIntent.ToggleTag(b)).join()
        commit(FlightIntent.ConfirmLaunch(setOf(a)))
        adapter.dispatch(FlightIntent.ToggleTag(b)).join()
        fix()
        assertTrue(controller.flushNow().join())
        assertEquals(setOf(b), adapter.state.value.draftDepartureIds)
        assertEquals(1, display().measuredInsideCount)
        assertEquals(1, display().openCount)
    }

    private fun Bench.failSecondLaunch() {
        val result = adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(b))).get(5, SECONDS)
        assertEquals(ApplyStatus.STORAGE_FAULT, result?.status)
        assertEquals(1, launches().size)
        assertEquals(1, display().openCount)
        assertTrue(display().departures.retryAvailable)
        assertEquals(setOf(b), adapter.state.value.draftDepartureIds)
    }

    private fun Bench.expectCaution() {
        val view = display()
        assertEquals(1, view.openCount)
        assertEquals(1, view.measuredInsideCount)
        assertFalse("All inside with unresolved launch. retry=" + view.departures.retryAvailable +
            " storageFault=" + view.storageFault + " pendingWrites=" + view.pendingWrites,
            view.showAllInside)
    }

    @Test fun successfulSecondLaunchControl() {
        Bench().use { r ->
            r.oneInside()
            r.commit(FlightIntent.ConfirmLaunch(setOf(b)))
            assertEquals(2, r.display().openCount)
            assertFalse(r.display().showAllInside)
            r.fix(b)
            assertTrue(r.controller.flushNow().join())
            assertTrue(r.display().showAllInside)
        }
    }

    private class FailMarker(
        val store: PendingActionStore = InMemoryPendingActionStore(),
    ) : PendingActionStore by store {
        override fun save(pending: PendingOperatorAction): Boolean =
            pending.action.members.none { it.node == "!00000002" } && store.save(pending)
    }

    @Test fun failedMarkerCannotLeaveAllInside() {
        Bench(pending = FailMarker()).use { r ->
            r.oneInside()
            r.failSecondLaunch()
            r.expectCaution()
        }
    }

    private fun restartAfterFailure(corrupt: Boolean, check: (Bench, File, ByteArray) -> Unit) {
        val directory = files.newFolder()
        val pending = FilePendingActionStore(directory)
        val journal = ControllableFlightJournal()
        val store = InMemoryWaveConfigStore()
        val original = Bench(journal, store, pending).use { r ->
            r.oneInside()
            journal.failWrites = true
            r.failSecondLaunch()
            r.adapter.state.value.retryableAction!!
        }
        journal.failWrites = false
        assertEquals(original, pending.load("H01", "bench"))
        val file = directory.listFiles()!!.single { it.name.endsWith(".pending-action") }
        if (corrupt) {
            val bytes = file.readBytes()
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            file.writeBytes(bytes)
        }
        val savedBytes = file.readBytes()
        Bench(journal, store, FilePendingActionStore(directory), restart = true).use { r ->
            assertTrue(r.controller.state.value.authorityUncertain)
            r.controller.confirmAuthority(false, "OP1", StationRole.RECORDER, "")
            r.connect()
            r.fix()
            assertTrue(r.controller.flushNow().join())
            r.adapter.syncWithControllerState(r.controller.state.value)
            assertEquals(1, r.launches().size)
            if (!corrupt) assertEquals(original, r.adapter.state.value.retryableAction)
            check(r, directory, savedBytes)
        }
    }

    @Test fun validMarkerRetryControl() = restartAfterFailure(false) { r, _, _ ->
        val original = r.adapter.state.value.retryableAction!!.action
        r.commit(FlightIntent.RetryLaunch)
        assertEquals(2, r.display().openCount)
        assertEquals(original, r.launches().last())
        assertFalse(r.display().departures.retryAvailable)
    }

    @Test fun restoredPendingLaunchCannotLeaveAllInside() = restartAfterFailure(false) { r, _, _ ->
        r.expectCaution()
    }

    @Test fun explicitDiscardControl() = restartAfterFailure(false) { r, _, _ ->
        r.adapter.dispatch(FlightIntent.DiscardPendingAction).get(5, SECONDS)
        assertEquals(1, r.display().openCount)
        assertEquals(1, r.launches().size)
        assertFalse(r.display().departures.retryAvailable)
        assertTrue(r.pending.load("H01", "bench") == null)
    }

    @Test fun unaffectedDeadlineControl() = restartAfterFailure(true) { r, _, _ ->
        val before = r.presenter.callsForNode(a).size
        r.scheduler.advanceBy(120_001L)
        assertTrue(r.presenter.callsForNode(a).size > before)
        assertEquals(1, r.display().openCount)
        assertEquals(0, r.display().freshCount)
    }

    @Test fun corruptMarkerMustBeVisible() = restartAfterFailure(true) { r, _, _ ->
        val view = r.display()
        assertTrue("CRC failure was treated as an empty slot. allInside=" + view.showAllInside,
            view.storageFault != null || view.loadError != null || view.departures.error != null)
        r.expectCaution()
    }

    @Test fun corruptMarkerCannotBeSilentlyOverwritten() = restartAfterFailure(true) { r, directory, bytes ->
        val result = r.adapter.dispatch(FlightIntent.SetExpectedCount(3)).get(5, SECONDS)
        assertTrue("Damaged marker replaced or deleted. Amendment result=" + result?.status,
            directory.walkTopDown().any { it.isFile && it.readBytes().contentEquals(bytes) })
        assertFalse("New amendment committed while a damaged marker was unresolved",
            result?.status == ApplyStatus.COMMITTED)
        assertEquals(2, r.controller.state.value.snapshot!!.expectedCount)
    }
}
