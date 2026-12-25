package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FlightJournalEntry
import com.meshand.app.domain.flightlog.MemoryFlightJournal
import com.meshand.app.ui.flights.FlightIntent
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
import java.nio.ByteBuffer
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.NANOSECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.zip.CRC32

class BH04BPendingMarkerRecoveryTest {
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
        val pending = FilePendingActionStore(directory)
        val marker = File(directory, "${WaveRegistry.waveKey(station, wave)}.pending-action")
        val journal = MemoryFlightJournal()
        val config = InMemoryWaveConfigStore()
        private var restarts = 0

        fun start(
            restart: Boolean = false,
            pendingStore: PendingActionStore = pending,
            pendingIo: Executor = Executor { it.run() },
        ) = Bench(journal, config, pendingStore, restart, wave, pendingIo, utc + if (restart) 5_000L * ++restarts else 0L)

        fun recordFirstLaunch() = start().use { it.oneInside() }
    }

    private inner class Bench(
        journal: MemoryFlightJournal,
        config: InMemoryWaveConfigStore,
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

    @Test fun failedSaveIsVisibleWithoutCountingAsAWriteOrFlight() {
        val fixture = Fixture()
        var fail = true
        val pending = object : PendingActionStore by fixture.pending {
            override fun save(pending: PendingOperatorAction): Boolean =
                !(fail && pending.action.kind == ActionKind.LAUNCH && pending.action.members.any { it.node == b }) &&
                    fixture.pending.save(pending)
        }
        fixture.start(pendingStore = pending).use { bench ->
            bench.oneInside()
            assertEquals(ApplyStatus.STORAGE_FAULT, bench.submit(FlightIntent.ConfirmLaunch(setOf(b)))?.status)
            val original = bench.adapter.state.value.retryableAction!!.action
            bench.adapter.clearNotices()
            bench.fix()
            val display = bench.display()
            assertEquals(1, display.openCount)
            assertEquals(1, display.measuredInsideCount)
            assertEquals(0, display.pendingWrites)
            assertFalse(display.showAllInside)
            val review = requireNotNull(display.pendingActionReview)
            assertEquals(listOf(b), review.tagIds)
            assertTrue(review.markerStatus.contains("only in memory"))
            assertEquals(ApplyStatus.REJECTED, bench.submit(FlightIntent.SetExpectedCount(3))?.status)
            fail = false
            bench.commit(FlightIntent.RetryLaunch)
            assertEquals(original, bench.launches().last())
            assertNull(bench.display().pendingActionReview)
        }
    }

    @Test fun shortMarkerPersistsAcrossTwoRestartsAndLeavesAnotherWaveUsable() {
        val fixture = Fixture()
        fixture.recordFirstLaunch()
        val bytes = byteArrayOf(1, 2, 3)
        fixture.marker.writeBytes(bytes)
        val original = fixture.journal.read().entries.filterIsInstance<FlightJournalEntry.Action>().last().value
        assertFalse(fixture.pending.save(PendingOperatorAction(original, original.parents.single(), utc)))
        assertTrue(runCatching { fixture.pending.clear(station, wave) }.isFailure)
        repeat(2) {
            fixture.start(restart = true).use { bench ->
                bench.reconfirm()
                bench.connect()
                val observations = fixture.journal.read().entries.count { it is FlightJournalEntry.Evidence }
                bench.fix()
                assertTrue(fixture.journal.read().entries.count { it is FlightJournalEntry.Evidence } > observations)
                bench.adapter.clearNotices()
                val display = bench.display()
                assertEquals(1, display.openCount)
                assertEquals(1, display.measuredInsideCount)
                assertEquals(0, display.pendingWrites)
                assertFalse(display.showAllInside)
                assertFalse(display.actionsEnabled)
                assertTrue(display.pendingMarkerFault.orEmpty().contains("length"))
                assertEquals(ApplyStatus.REJECTED, bench.submit(FlightIntent.SetExpectedCount(3))?.status)
                assertArrayEquals(bytes, fixture.marker.readBytes())
            }
        }
        Bench(MemoryFlightJournal(), InMemoryWaveConfigStore(), fixture.pending, false, "other-wave", Executor { it.run() }).use {
            it.oneInside()
            it.commit(FlightIntent.SetExpectedCount(3))
        }
        assertArrayEquals(bytes, fixture.marker.readBytes())
    }

    @Test fun failedArchiveLeavesMarkerFaultAndExistingFlightIntact() {
        val fixture = Fixture()
        fixture.recordFirstLaunch()
        assertTrue(fixture.marker.mkdir())
        fixture.start(restart = true).use { bench ->
            bench.reconfirm()
            bench.connect()
            bench.fix()
            val resolve = FlightIntent.ResolveUnreadableMarker(bench.display().durableRevision, "Checked actual departures.")
            assertEquals(ApplyStatus.STORAGE_FAULT, bench.submit(resolve)?.status)
            assertTrue(fixture.marker.isDirectory)
            assertEquals(1, bench.display().openCount)
            assertFalse(bench.display().showAllInside)
            assertFalse(bench.display().actionsEnabled)
            assertEquals(0, bench.display().pendingWrites)
        }
    }

    @Test fun checksumValidUnsupportedVersionWrongIdentityAndTrailingDataAreUnreadable() {
        val fixture = Fixture()
        fixture.start().use { bench ->
            bench.oneInside()
            val action = bench.launches().single()
            val pending = PendingOperatorAction(action, action.parents.single(), utc)
            assertTrue(fixture.pending.save(pending))
        }
        val valid = fixture.marker.readBytes().dropLast(4).toByteArray()
        fun writePayload(bytes: ByteArray) {
            val crc = CRC32().apply { update(bytes) }
            fixture.marker.writeBytes(bytes + ByteBuffer.allocate(4).putInt(crc.value.toInt()).array())
        }
        writePayload(valid.copyOf().also { ByteBuffer.wrap(it).putInt(0x42480402) })
        assertTrue((fixture.pending.read(station, wave) as PendingMarkerRead.Unreadable).detail.contains("version"))
        writePayload(valid + byteArrayOf(0))
        assertTrue((fixture.pending.read(station, wave) as PendingMarkerRead.Unreadable).detail.contains("contents"))
        writePayload(valid)
        val otherWave = File(fixture.directory, "${WaveRegistry.waveKey(station, "other")}.pending-action")
        fixture.marker.copyTo(otherWave)
        assertTrue((fixture.pending.read(station, "other") as PendingMarkerRead.Unreadable).detail.contains("station or wave"))
    }

    @Test fun blockedReadAllowsEvidenceAndAnotherTagsDeadlineThenCanBeRetried() {
        val fixture = Fixture()
        fixture.recordFirstLaunch()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val pending = object : PendingActionStore by fixture.pending {
            override fun read(stationId: String, waveId: String): PendingMarkerRead {
                if (started.count != 0L) {
                    started.countDown()
                    check(release.await(5, SECONDS))
                    throw IOException("Injected marker I/O failure")
                }
                return fixture.pending.read(stationId, waveId)
            }
        }
        try {
            fixture.start(restart = true, pendingStore = pending, pendingIo = worker).use { bench ->
                assertTrue(started.await(5, SECONDS))
                bench.reconfirm()
                bench.connect()
                val observations = fixture.journal.read().entries.count { it is FlightJournalEntry.Evidence }
                bench.fix()
                assertTrue(fixture.journal.read().entries.count { it is FlightJournalEntry.Evidence } > observations)
                assertTrue(bench.display().checkingPendingMarker)
                assertEquals(0, bench.display().pendingWrites)
                assertFalse(bench.display().showAllInside)
                assertEquals(ApplyStatus.REJECTED, bench.submit(FlightIntent.SetExpectedCount(3))?.status)
                val before = bench.presenter.callsForNode(a).size
                val start = System.nanoTime()
                bench.scheduler.advanceBy(120_001)
                val dispatchMs = NANOSECONDS.toMillis(System.nanoTime() - start)
                assertTrue(bench.presenter.callsForNode(a).size > before)
                assertTrue(bench.display().checkingPendingMarker)
                assertTrue(bench.controller.evidenceFor(a).isNotEmpty())
                println("BH04B_MARKER_READ_FAKE_DISPATCH elapsedMs=$dispatchMs")
                release.countDown()
                worker.submit {}.get(5, SECONDS)
                bench.adapter.clearNotices()
                assertTrue(bench.display().pendingMarkerFault.orEmpty().contains("read"))
                assertFalse(bench.display().actionsEnabled)
                assertNull(bench.submit(FlightIntent.RetryPendingMarkerRead))
                assertNull(bench.display().pendingMarkerFault)
                bench.fix()
                assertTrue(bench.display().showAllInside)
                bench.commit(FlightIntent.SetExpectedCount(3))
            }
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun failedCleanupRemainsVisibleAndReadRetryDoesNotRecommit() {
        val fixture = Fixture()
        var failClear = false
        val pending = object : PendingActionStore by fixture.pending {
            override fun clear(stationId: String, waveId: String) {
                if (failClear) throw IOException("Injected cleanup failure")
                fixture.pending.clear(stationId, waveId)
            }
        }
        fixture.start(pendingStore = pending).use { bench ->
            bench.oneInside()
            failClear = true
            bench.commit(FlightIntent.ConfirmLaunch(setOf(b)))
            bench.fix(b)
            bench.adapter.clearNotices()
            assertEquals(2, bench.display().openCount)
            assertFalse(bench.display().showAllInside)
            assertFalse(bench.display().departures.retryAvailable)
            assertTrue(bench.display().pendingMarkerFault.orEmpty().contains("remove"))
            assertTrue(fixture.marker.isFile)
            assertEquals(ApplyStatus.REJECTED, bench.submit(FlightIntent.SetExpectedCount(3))?.status)
            assertEquals(ApplyStatus.STORAGE_FAULT, bench.submit(FlightIntent.RetryPendingMarkerRead)?.status)
            failClear = false
            assertNull(bench.submit(FlightIntent.RetryPendingMarkerRead))
            assertEquals(2, bench.launches().size)
            assertFalse(fixture.marker.exists())
            assertTrue(bench.display().showAllInside)
        }
    }

    @Test fun explicitRecoveryKeepsDamagedCommittedMarkerAndJournalAcrossRestart() {
        val fixture = Fixture()
        val committed = fixture.start().use { bench ->
            bench.oneInside()
            bench.launches().single().also {
                assertTrue(fixture.pending.save(PendingOperatorAction(it, it.parents.single(), utc)))
            }
        }
        val bytes = fixture.marker.readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        fixture.marker.writeBytes(bytes)
        val recovery = "Confirmed the first tag departed and the second stayed on the ground."
        fixture.start(restart = true).use { bench ->
            val revision = bench.display().durableRevision
            val resolve = FlightIntent.ResolveUnreadableMarker(revision, recovery)
            assertEquals(ApplyStatus.REJECTED, bench.submit(resolve)?.status)
            bench.reconfirm()
            bench.connect()
            bench.fix()
            assertEquals(1, bench.display().openCount)
            assertTrue(bench.display().canArchivePendingMarker)
            assertFalse(bench.display().showAllInside)
            assertEquals(ApplyStatus.REJECTED, bench.submit(resolve.copy(reviewedRevision = "wrong"))?.status)
            assertArrayEquals(bytes, fixture.marker.readBytes())
            assertNull(bench.submit(resolve))
            assertTrue(bench.display().showAllInside)
            assertEquals(listOf(committed), bench.launches())
        }
        assertFalse(fixture.marker.exists())
        val archive = fixture.directory.walkTopDown().single { it.name == "marker.bin" }
        assertArrayEquals(bytes, archive.readBytes())
        val audit = File(archive.parentFile, "decision.txt").readText()
        assertTrue(audit.contains(recovery))
        assertTrue(audit.contains("Recorder: OP1"))
        assertTrue(audit.contains("Durable revision: ${committed.id}"))
        assertTrue(audit.contains("Open tags: $a"))
        fixture.start(restart = true).use { bench ->
            bench.reconfirm()
            bench.connect()
            bench.fix()
            assertTrue(bench.display().showAllInside)
            assertNull(bench.display().pendingMarkerFault)
            assertEquals(listOf(committed), bench.launches())
            bench.commit(FlightIntent.SetExpectedCount(3))
        }
        assertArrayEquals(bytes, archive.readBytes())
    }
}
