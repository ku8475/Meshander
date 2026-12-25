package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.PointZone
import com.meshand.app.ui.flights.FlightIntent
import com.meshand.app.ui.flights.FlightsDisplay
import com.meshand.app.ui.flights.FlightsDisplayMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import com.meshand.app.domain.model.LatLon
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.AbstractExecutorService

/** Independent BH-04 checks using the submitted test rig. */
class BH04ReviewTest {

    private val baseUtc = Instant.parse("2027-01-15T12:00:00Z").toEpochMilli()
    private val rx1 = "!0000f001"
    private val rx2 = "!0000f002"
    private val support = "!0000f010"
    private val mac1 = "AA:BB:CC:DD:EE:01"

    private fun tagId(n: Int): String = "!" + n.toString(16).padStart(8, '0')

    private class Rig(
        val clock: FakeFlightClock,
        val scheduler: FakeDeadlineScheduler,
        val presenter: FakeWarningPresenter,
        val journal: ControllableFlightJournal,
        val configStore: InMemoryWaveConfigStore,
        val pendingStore: PendingActionStore,
        val controller: FlightLogController,
        val adapter: FlightsLiveAdapter,
    ) {
        fun sync() = adapter.syncWithControllerState(controller.state.value)
        fun display(nowUtcMs: Long = clock.wallMs): FlightsDisplay {
            sync()
            return FlightsDisplayMapper.map(controller.state.value, nowUtcMs, adapter.state.value)
        }
        fun connect(token: String, mac: String, rxId: String) {
            controller.onRadioEvent(
                RadioTransportEvent.Connected(token, "c1", mac, true, rxId, clock.wallMs, clock.monoMs),
            )
        }
        fun fix(
            token: String,
            mac: String,
            nodeId: String,
            pktId: Long,
            fixUtcMs: Long,
            lat: Double = TestBoundaries.INSIDE_LAT,
            lon: Double = TestBoundaries.INSIDE_LON,
            speedMps: Double? = null,
        ) {
            controller.onRadioEvent(
                RadioTransportEvent.PacketReceived(
                    connectionToken = token,
                    clientInstanceId = "c1",
                    transportAddress = mac,
                    packetId = pktId,
                    fromNodeId = nodeId,
                    kind = PacketKind.POSITION,
                    latitude = lat,
                    longitude = lon,
                    gpsFixTimeSec = fixUtcMs / 1_000L,
                    groundSpeedMps = speedMps,
                    receivedAtUtc = clock.wallMs,
                    elapsedMs = clock.monoMs,
                    isLiveSessionCallback = true,
                ),
            )
        }
        fun shutdown() = controller.shutdown()
    }

    private fun createRig(
        io: ExecutorService = DirectExecutorService(),
        station: String = "H01",
        wave: String = "wave-04",
        rx: String = rx1,
        mac: String = mac1,
        role: StationRole = StationRole.RECORDER,
        operator: String = "OP1",
        confirmAuthority: Boolean = true,
        startUtcMs: Long = baseUtc,
        journal: ControllableFlightJournal = ControllableFlightJournal(),
        pendingStore: PendingActionStore = InMemoryPendingActionStore(),
        configStore: InMemoryWaveConfigStore = InMemoryWaveConfigStore(),
    ): Rig {
        val clock = FakeFlightClock(wallMs = startUtcMs, monoMs = 0L)
        val calClock = CalibratedClock(clock)
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val controller = FlightLogController(
            clock = clock,
            scheduler = scheduler,
            presenter = presenter,
            journalFactory = { _, _ -> journal },
            configStore = configStore,
            ioExecutor = io,
            calibratedClock = calClock,
        )
        val adapter = FlightsLiveAdapter(controller, pendingStore, calClock)
        val cfg = WaveActivationConfig(
            waveId = wave,
            stationId = station,
            receiverBinding = ReceiverBinding(rx, mac, true),
            excludedNodeIds = setOf(rx1, rx2, support),
            boundary = TestBoundaries.FIELD_A,
            boundaryDigest = TestBoundaries.FIELD_A.sha256,
            operatorId = operator,
            plannedRole = role,
            authorityTerm = "term-H01-1",
        )
        controller.activateWave(cfg, confirmAuthority = confirmAuthority).join()
        adapter.syncWithControllerState(controller.state.value)
        return Rig(clock, scheduler, presenter, journal, configStore, pendingStore, controller, adapter)
    }

    private val ids = setOf(tagId(1))

    private fun prepare(r: Rig) {
        r.connect("t", mac1, rx1)
        assertEquals(ApplyStatus.COMMITTED, r.adapter.dispatch(FlightIntent.StageNodes(ids)).join()!!.status)
        assertEquals(1, r.controller.state.value.snapshot!!.expectedCount)
    }

    private fun withInsideFix(block: (Rig) -> Unit) {
        val r = createRig()
        try {
            prepare(r)
            assertEquals(ApplyStatus.COMMITTED, r.adapter.dispatch(FlightIntent.ConfirmLaunch(ids)).join()!!.status)
            r.scheduler.advanceBy(3_000L)
            r.fix("t", mac1, tagId(1), 1L, r.clock.wallMs)
            r.controller.flushNow().join()
            val before = r.display()
            assertEquals(1, before.freshCount)
            assertEquals(1, before.measuredInsideCount)
            assertTrue("Control must be all inside: $before", before.showAllInside)
            block(r)
        } finally { r.shutdown() }
    }

    @Test fun sameBoundaryControl() = withInsideFix { r ->
        r.controller.updateBoundary(TestBoundaries.FIELD_A, boundaryDigest = TestBoundaries.FIELD_A.sha256)
        assertTrue(r.display().showAllInside)
    }

    @Test fun changedBoundaryCannotInheritInside() = withInsideFix { r ->
        val b = TestBoundaries.FIELD_A.copy(
            name = "field-B-r1", sha256 = "b".repeat(64),
            vertices = listOf(LatLon(42.699,44.799), LatLon(42.699,44.801),
                LatLon(42.701,44.801), LatLon(42.701,44.799)),
        )
        assertEquals(PointZone.OUTSIDE_FAR, BoundaryClassifier.classifyPoint(
            TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, b, 20.0)!!.zone)
        r.controller.updateBoundary(b, b.name, b.sha256)
        val display = r.display()
        assertEquals(1, display.openCount)
        val id = r.controller.state.value.boundaryId
        if (id == b.name) {
            assertFalse("All inside persisted under field B, measuredInside=" + display.measuredInsideCount,
                display.showAllInside)
            assertEquals(0, display.measuredInsideCount)
        } else {
            assertEquals("If a change is declined, keep the original boundary", TestBoundaries.FIELD_A.name, id)
        }
    }

    private class Gate : AbstractExecutorService() {
        var hold = false
        private val queued = java.util.ArrayDeque<Runnable>()
        private var done = false
        override fun shutdown() { done = true }
        override fun shutdownNow(): MutableList<Runnable> { done = true; return mutableListOf() }
        override fun isShutdown() = done
        override fun isTerminated() = done
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
        override fun execute(command: Runnable) { if (hold) queued.addLast(command) else command.run() }
        fun drain() {
            hold = false
            while (queued.isNotEmpty()) queued.removeFirst().run()
        }
    }

    private fun queuedLaunch(revoke: Boolean) {
        val gate = Gate()
        val r = createRig(io = gate)
        try {
            prepare(r)
            gate.hold = true
            val future = r.adapter.dispatch(FlightIntent.ConfirmLaunch(ids))
            assertFalse(future.isDone)
            assertFalse(r.controller.actionHistory().any { it.kind == ActionKind.LAUNCH })
            if (revoke) {
                r.controller.confirmAuthority(uncertain = true)
                assertTrue(r.controller.state.value.authorityUncertain)
            }
            gate.drain()
            val status = future.get(5, TimeUnit.SECONDS)?.status
            val count = r.controller.actionHistory().count { it.kind == ActionKind.LAUNCH }
            assertEquals("Queued launch, revoke=$revoke status=$status", if (revoke) 0 else 1, count)
            assertEquals(if (revoke) 0 else 1, r.display().openCount)
            assertEquals(!revoke, status == ApplyStatus.COMMITTED)
        } finally { gate.drain(); r.shutdown() }
    }

    @Test fun queuedLaunchControl() = queuedLaunch(false)
    @Test fun queuedLaunchMustRespectAuthorityWithdrawal() = queuedLaunch(true)

    private fun retry(changeOperator: Boolean, changeTerm: Boolean) {
        val r = createRig()
        try {
            prepare(r)
            r.journal.failWrites = true
            assertEquals(ApplyStatus.STORAGE_FAULT, r.adapter.dispatch(FlightIntent.ConfirmLaunch(ids)).join()!!.status)
            val old = r.adapter.state.value.retryableAction!!.action
            assertEquals(0, r.display().openCount)
            r.journal.failWrites = false
            if (changeOperator) r.controller.confirmAuthority(false, "OP2", StationRole.RECORDER, old.term)
            if (changeTerm) r.controller.confirmAuthority(false, "OP1", StationRole.RECORDER, "new-term")
            r.sync()
            if (changeOperator) assertEquals("OP2", r.controller.state.value.operatorId)
            if (changeTerm) assertEquals("new-term", r.controller.state.value.authorityTerm)
            val status = r.adapter.dispatch(FlightIntent.RetryLaunch).join()?.status
            val launches = r.controller.actionHistory().filter { it.kind == ActionKind.LAUNCH }
            if (changeOperator || changeTerm) {
                assertTrue("Retry status=$status committed under " + launches.map { it.operator to it.term },
                    launches.isEmpty())
                assertEquals(0, r.display().openCount)
                assertFalse(status == ApplyStatus.COMMITTED)
            } else {
                assertEquals(ApplyStatus.COMMITTED, status)
                assertEquals(listOf(old), launches)
                assertEquals(1, r.display().openCount)
            }
        } finally { r.shutdown() }
    }

    @Test fun sameRecorderRetryControl() = retry(false, false)
    @Test fun retryMustRespectChangedOperator() = retry(true, false)
    @Test fun retryMustRespectChangedTerm() = retry(false, true)
}
