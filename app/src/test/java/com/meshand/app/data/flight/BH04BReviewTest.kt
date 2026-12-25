package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FileFlightJournal
import com.meshand.app.ui.flights.FlightIntent
import com.meshand.app.ui.flights.LandingTime
import com.meshand.app.ui.flights.LaunchTime
import com.meshand.app.ui.flights.FlightsDisplayMapper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit.SECONDS

/** Independent review. Reuses BH-04B's synthetic radio setup, reopens all three file stores.
 * These are simulated interruption boundaries on the host JVM, not physical power cuts.
 */
class BH04BReviewTest {
    @get:Rule val files = TemporaryFolder()
    private val utc = Instant.parse("2027-01-15T12:00:00Z").toEpochMilli()
    private val a = "!00000001"
    private val b = "!00000002"
    private val station = "H01"
    private val wave = "bench"
    private val rx = "!0000f001"
    private val mac = "AA:BB:CC:DD:EE:01"

    private inner class Fixture {
        val directory = files.newFolder()
        val pending get() = FilePendingActionStore(directory)
        val waveDir = File(directory, WaveRegistry.waveKey(station, wave))
        val archiveRoot = File(waveDir, "pending-action-recovery")
        val marker = File(directory, "${WaveRegistry.waveKey(station, wave)}.pending-action")
        val journal get() = FileFlightJournal(waveDir)
        val config get() = FileWaveConfigStore(File(directory, "store/flight_wave_config.dat"))
        private var restarts = 0

        fun start(
            restart: Boolean = false,
            pendingStore: PendingActionStore = pending,
            pendingIo: Executor = Executor { it.run() },
        ) = Bench(journal, config, pendingStore, restart, wave, pendingIo, utc + if (restart) 5_000L * ++restarts else 0L)

        fun recordFirstLaunch() = start().use { it.oneInside() }
    }

    private inner class Bench(
        journal: FileFlightJournal,
        config: FileWaveConfigStore,
        pending: PendingActionStore,
        restart: Boolean,
        waveId: String,
        pendingIo: Executor,
        startUtc: Long = utc,
    ) : AutoCloseable {
        private val clock = FakeFlightClock(startUtc, 0)
        private val time = CalibratedClock(clock)
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val controller = FlightLogController(
            clock, scheduler, presenter, FlightJournalFactory { _, _ -> journal }, config,
            ioExecutor = DirectExecutorService(), calibratedClock = time,
        )
        val adapter = FlightsLiveAdapter(controller, pending, time, pendingIo)
        private var packet = 0L

        init {
            if (restart) controller.restoreSavedWaveIfPresent().join() else controller.activateWave(
                WaveActivationConfig(
                    waveId, station, ReceiverBinding(rx, mac, true), boundary = TestBoundaries.FIELD_A,
                    operatorId = "OP1", plannedRole = StationRole.RECORDER,
                ),
                confirmAuthority = true,
            ).join()
            adapter.syncWithControllerState(controller.state.value)
        }

        fun reconfirm() = controller.confirmAuthority(false, "OP1", StationRole.RECORDER, "")

        fun connect() = controller.onRadioEvent(
            RadioTransportEvent.Connected("token", "client", mac, true, rx, clock.wallMs, clock.monoMs),
        )

        fun fix(node: String = a) {
            scheduler.advanceBy(1_000)
            controller.onRadioEvent(RadioTransportEvent.PacketReceived(
                connectionToken = "token", clientInstanceId = "client", transportAddress = mac,
                packetId = ++packet, fromNodeId = node, kind = PacketKind.POSITION,
                latitude = TestBoundaries.INSIDE_LAT, longitude = TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = clock.wallMs / 1_000, receivedAtUtc = clock.wallMs,
                elapsedMs = clock.monoMs, isLiveSessionCallback = true,
            ))
            assertTrue(controller.flushNow().join())
        }

        fun oneInside() {
            connect()
            commit(FlightIntent.StageNodes(setOf(a, b)))
            submit(FlightIntent.ToggleTag(b))
            commit(FlightIntent.ConfirmLaunch(setOf(a)))
            submit(FlightIntent.ToggleTag(b))
            fix()
            assertTrue(display().showAllInside)
        }

        fun commit(intent: FlightIntent) = assertEquals(ApplyStatus.COMMITTED, submit(intent)?.status)
        fun submit(intent: FlightIntent) = adapter.dispatch(intent).get(5, SECONDS)
        fun display() = FlightsDisplayMapper.map(controller.state.value, clock.wallMs, adapter.state.value)
        fun launches() = controller.actionHistory().filter { it.kind == ActionKind.LAUNCH }
        override fun close() = controller.shutdown()
    }


    private val bad = byteArrayOf(1, 7, 4, 7, 9)
    private val notes = "Checked both tags with dispatch. Only tag 1 is airborne."

    private fun damaged(): Fixture = Fixture().also {
        it.recordFirstLaunch()
        it.marker.writeBytes(bad)
    }

    private fun Bench.resolve() = FlightIntent.ResolveUnreadableMarker(display().durableRevision, notes)

    private fun Bench.verifyGuard() {
        assertTrue(controller.state.value.authorityUncertain)
        reconfirm()
        connect()
        fix()
        val state = display()
        assertEquals(1, state.openCount)
        assertEquals(1, state.measuredInsideCount)
        assertTrue(state.pendingMarkerFault != null)
        assertFalse(state.showAllInside)
        assertEquals(ApplyStatus.REJECTED, submit(FlightIntent.SetExpectedCount(3))?.status)
        assertEquals(1, launches().size)
    }

    @Test fun orphanDecisionDoesNotUnlockOriginalAcrossTwoRestarts() {
        val fixture = damaged()
        // Interrupted after the decision file is written, before the marker is moved.
        val orphan = File(fixture.archiveRoot, "decision-incomplete")
        assertTrue(orphan.mkdirs())
        File(orphan, "decision.txt").writeText("Interrupted decision")
        repeat(2) {
            fixture.start(restart = true).use { it.verifyGuard() }
            assertArrayEquals(bad, fixture.marker.readBytes())
        }
        fixture.start(restart = true).use {
            it.verifyGuard()
            assertNull(it.submit(it.resolve()))
        }
        val saved = fixture.archiveRoot.walk().single { it.name == "marker.bin" }
        assertArrayEquals(bad, saved.readBytes())
        assertTrue(File(saved.parentFile, "decision.txt").readText().contains(notes))
        fixture.start(restart = true).use {
            it.reconfirm()
            assertNull(it.display().pendingMarkerFault)
            assertEquals(1, it.launches().size)
            it.commit(FlightIntent.SetExpectedCount(3))
        }
    }

    @Test fun responseLostAfterMovePreservesOneDecisionAndOneLaunch() {
        val f = damaged()
        val store = f.pending
        val afterMove = object : PendingActionStore by store {
            override fun archiveUnreadable(stationId: String, waveId: String, decision: PendingMarkerDecision) {
                store.archiveUnreadable(stationId, waveId, decision)
                throw IOException("Simulated loss after archive publication")
            }
        }
        f.start(true, afterMove).use {
            it.verifyGuard()
            assertEquals(ApplyStatus.STORAGE_FAULT, it.submit(it.resolve())?.status)
            assertFalse(it.display().showAllInside)
        }
        assertFalse(f.marker.exists())
        repeat(2) {
            f.start(true).use { r ->
                assertTrue(r.controller.state.value.authorityUncertain)
                r.reconfirm()
                r.connect()
                r.fix()
                assertNull(r.display().pendingMarkerFault)
                assertTrue(r.display().showAllInside)
                assertEquals(1, r.launches().size)
            }
        }
        val saved = f.archiveRoot.walk().single { it.name == "marker.bin" }
        assertArrayEquals(bad, saved.readBytes())
        assertTrue(File(saved.parentFile, "decision.txt").readText().contains(notes))
    }

    private class Worker : Executor {
        var holding = false
        val queue = java.util.ArrayDeque<Runnable>()
        override fun execute(command: Runnable) {
            if (holding) queue.addLast(command) else command.run()
        }
        fun release() {
            holding = false
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }

    @Test fun queuedRecoveryAbortsAfterAuthorityChangeEvenIfReconfirmed() {
        val f = damaged()
        val worker = Worker()
        f.start(true, pendingIo = worker).use {
            it.verifyGuard()
            worker.holding = true
            val result = it.adapter.dispatch(it.resolve())
            assertFalse(result.isDone)
            it.controller.confirmAuthority(true)
            it.reconfirm()
            worker.release()
            assertEquals(ApplyStatus.REJECTED, result.get(5, SECONDS)?.status)
            assertFalse(it.display().showAllInside)
            assertArrayEquals(bad, f.marker.readBytes())
            assertNull(it.submit(it.resolve()))
        }
    }

    @Test fun markerThatBecomesReadableCannotBeArchivedAsDamaged() {
        val f = Fixture()
        val store = f.pending
        val leftBehind = object : PendingActionStore by store {
            override fun clear(stationId: String, waveId: String) {
                throw IOException("Simulated cleanup failure")
            }
        }
        f.start().use { it.commit(FlightIntent.StageNodes(setOf(a))) }
        f.start(true, leftBehind).use {
            it.reconfirm()
            it.submit(FlightIntent.SelectEligible)
            it.commit(FlightIntent.ConfirmLaunch(setOf(a)))
        }
        val bytes = f.marker.readBytes()
        f.marker.writeBytes(bad)
        f.start(true).use {
            it.verifyGuard()
            f.marker.writeBytes(bytes)
            assertEquals(ApplyStatus.STORAGE_FAULT, it.submit(it.resolve())?.status)
            assertArrayEquals(bytes, f.marker.readBytes())
            it.submit(FlightIntent.RetryPendingMarkerRead)
            assertFalse(f.marker.exists())
            assertEquals(1, it.launches().size)
            assertNull(it.display().pendingMarkerFault)
        }
    }

    @Test fun twoIndependentIncidentsKeepBothArchives() {
        val f = damaged()
        val second = byteArrayOf(3, 8, 5)
        for (bytes in listOf(bad, second)) {
            f.marker.writeBytes(bytes)
            f.start(true).use {
                it.verifyGuard()
                assertNull(it.submit(it.resolve()))
            }
        }
        val files = f.archiveRoot.walk().filter { it.name == "marker.bin" }.toList()
        assertEquals(2, files.size)
        assertEquals(setOf(bad.toList(), second.toList()), files.map { it.readBytes().toList() }.toSet())
        assertTrue(files.all { File(it.parentFile, "decision.txt").readText().contains(notes) })
    }

    @Test fun ninetyOpenFlightsSurviveArchiveAndReopen() {
        val f = Fixture()
        val ids = (1..90).map { "!" + it.toString(16).padStart(8, '0') }.toSet()
        f.start().use {
            it.commit(FlightIntent.StageNodes(ids))
            it.commit(FlightIntent.ConfirmLaunch(ids))
        }
        f.marker.writeBytes(bad)
        f.start(true).use {
            it.reconfirm()
            assertEquals(90, it.display().openCount)
            assertNull(it.submit(FlightIntent.ResolveUnreadableMarker(it.display().durableRevision,
                "Compared all 90 tags against the synthetic launch roster.")))
        }
        val decision = f.archiveRoot.walk().single { it.name == "decision.txt" }.readText()
        assertTrue(decision.contains("Open tags: " + ids.sorted().joinToString(", ")))
        f.start(true).use {
            assertEquals(ids, it.controller.state.value.snapshot!!.open)
            assertEquals(1, it.launches().size)
            assertNull(it.display().pendingMarkerFault)
        }
    }

    @Test fun groupMarkerPublishedBeforeJournalRetriesExactlyOnce() {
        val f = Fixture()
        val ids = (1..90).map { "!" + it.toString(16).padStart(8, '0') }.toSet()
        val store = f.pending
        val lostReturn = object : PendingActionStore by store {
            override fun save(pending: PendingOperatorAction): Boolean {
                val saved = store.save(pending)
                if (saved && pending.action.kind == ActionKind.LAUNCH) throw IOException("Lost save response")
                return saved
            }
        }
        f.start(pendingStore = lostReturn).use {
            it.commit(FlightIntent.StageNodes(ids))
            assertEquals(ApplyStatus.STORAGE_FAULT, it.submit(FlightIntent.ConfirmLaunch(ids))?.status)
            assertEquals(0, it.display().openCount)
            assertEquals(ids, it.display().pendingActionReview!!.tagIds.toSet())
        }
        val original = f.pending.load(station, wave)!!.action
        f.start(true).use {
            assertEquals(0, it.display().openCount)
            assertEquals(ApplyStatus.REJECTED, it.submit(FlightIntent.RetryLaunch)?.status)
            it.reconfirm()
            it.commit(FlightIntent.RetryLaunch)
            assertEquals(listOf(original), it.launches())
            assertFalse(f.marker.exists())
        }
        f.start(true).use {
            assertEquals(ids, it.controller.state.value.snapshot!!.open)
            assertEquals(listOf(original), it.launches())
            assertNull(it.display().pendingActionReview)
        }
    }

    @Test fun landRetrieveAndReuseAfterArchiveKeepSeparateFlightIdentities() {
        val f = damaged()
        val first = f.start(true).use {
            it.verifyGuard()
            assertNull(it.submit(it.resolve()))
            val target = it.display().tags.single { row -> row.id == a && row.isOpen }.target!!
            it.commit(FlightIntent.RecordLanding(target, LandingTime.Range(
                Instant.ofEpochMilli(utc + 2_000), Instant.ofEpochMilli(utc + 4_000))))
            it.commit(FlightIntent.RecordRetrieval(target))
            it.commit(FlightIntent.Restage(target))
            target
        }
        f.start(true).use {
            it.reconfirm()
            it.submit(FlightIntent.ToggleTag(a))
            it.commit(FlightIntent.ConfirmLaunch(setOf(a)))
            val row = it.display().tags.single { row -> row.isOpen }
            assertTrue(row.target!!.flightId != first.flightId)
            assertNull(row.fix)
            assertEquals(ApplyStatus.REJECTED, it.submit(FlightIntent.RecordLanding(first))?.status)
            it.commit(FlightIntent.RecordMissedDeparture(b, LaunchTime.Unknown, "witnessed after restart"))
        }
        f.start(true).use {
            assertEquals(setOf(a, b), it.controller.state.value.snapshot!!.open)
            assertEquals(LaunchTime.Unknown, it.display().tags.single { row -> row.id == b }.launchTime)
            assertFalse(it.display().showAllInside)
        }
    }
}
