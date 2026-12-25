package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FileFlightJournal
import com.meshand.app.domain.flightlog.FlightAction
import com.meshand.app.domain.flightlog.FlightMember
import com.meshand.app.domain.flightlog.ObservationSource
import com.meshand.app.domain.flightlog.ReceiverState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * BH-03A focused production integration edge-case regressions:
 * - RadioIngressTracker handle provenance & buffered quarantine (missing / ambiguous rx_time)
 * - Activation while already connected (valid & wrong radio)
 * - Disconnect or bond loss during stalled verifyReceiver write (stale callback rejected)
 * - Replacement save failure & FileWaveConfigStore atomic preservation
 * - Repeated & absent packet IDs across cold restarts
 * - Writes arriving during in-flight flush
 * - Close (`deactivateWave`) during a failed write
 */
class FlightProductionEdgeCasesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val rx1 = "!0000f001"
    private val rx2 = "!0000f002"
    private val mac1 = "AA:BB:CC:DD:EE:01"
    private val mac2 = "AA:BB:CC:DD:EE:02"
    private val t1 = "!00000001"
    private val baseUtc = 1_800_000_000_000L

    private fun cfg(waveId: String = "edge") = WaveActivationConfig(
        waveId = waveId,
        stationId = "H01",
        receiverBinding = ReceiverBinding(rx1, mac1, true),
        excludedNodeIds = setOf(rx1, rx2),
        boundary = TestBoundaries.FIELD_A,
    )

    @Test
    fun radioIngressTrackerQuarantinesRetiredMissingRxTimeAndAmbiguousPackets() {
        val tracker = RadioIngressTracker("client-shared", mac1, postConnectDrainWindowMs = 1_500L)
        val h1 = tracker.onConnected(connectedAtUtc = baseUtc, connectedAtElapsedMs = 0L)
        val h2 = tracker.onConnected(connectedAtUtc = baseUtc + 5_000L, connectedAtElapsedMs = 5_000L)
        assertTrue(h1.retired)
        assertFalse(h2.retired)

        // Delayed packet carrying old handle h1 stays pinned to h1.token and quarantined.
        val delayed = tracker.classifyPacket(h1, rxTimeSec = (baseUtc + 6_000L) / 1000L, gpsFixTimeSec = (baseUtc + 6_000L) / 1000L, elapsedMs = 6_000L)
        assertEquals(h1.token, delayed.handle?.token)
        assertTrue(delayed.bufferedUncertain)

        // Missing rx_time during initial 1.5 s post-connect drain window -> quarantined!
        val drainMissing = tracker.capturePacket(rxTimeSec = null, gpsFixTimeSec = (baseUtc + 5_500L) / 1000L, elapsedMs = 5_500L)
        assertTrue(drainMissing.bufferedUncertain)

        // Ambiguous rx_time on connect second with pre-connect GPS fix -> quarantined!
        val ambiguous = tracker.capturePacket(rxTimeSec = (baseUtc + 5_000L) / 1000L, gpsFixTimeSec = (baseUtc + 4_000L) / 1000L, elapsedMs = 5_200L)
        assertTrue(ambiguous.bufferedUncertain)

        // Genuine live packet after drain window with fresh fix -> admitted live!
        val live = tracker.capturePacket(rxTimeSec = (baseUtc + 7_000L) / 1000L, gpsFixTimeSec = (baseUtc + 7_000L) / 1000L, elapsedMs = 7_000L)
        assertEquals(h2.token, live.handle?.token)
        assertFalse(live.bufferedUncertain)
        assertTrue(live.isLiveSessionCallback)
    }

    @Test
    fun activationWhileAlreadyConnectedVerifiesValidAndRejectsWrongRadio() {
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val sched = FakeDeadlineScheduler(clock)
        val ctrl = FlightLogController(
            clock, sched, FakeWarningPresenter(clock),
            { _, _ -> ControllableFlightJournal() }, InMemoryWaveConfigStore(), DirectExecutorService(),
        )
        // Valid radio already connected BEFORE wave activation.
        ctrl.onRadioEvent(RadioTransportEvent.Connected("pre-tok", "c1", mac1, true, rx1, baseUtc, 0L))
        ctrl.activateWave(cfg("pre-ok"), confirmAuthority = true).join()
        sched.drainImmediate()
        assertEquals(ReceiverState.VERIFIED, ctrl.state.value.verification.receiverState)
        assertNotNull(ctrl.state.value.verification.activeSessionId)

        // Wrong radio connected BEFORE a new wave activation.
        val clock2 = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val sched2 = FakeDeadlineScheduler(clock2)
        val ctrl2 = FlightLogController(
            clock2, sched2, FakeWarningPresenter(clock2),
            { _, _ -> ControllableFlightJournal() }, InMemoryWaveConfigStore(), DirectExecutorService(),
        )
        ctrl2.onRadioEvent(RadioTransportEvent.Connected("pre-wrong", "c1", mac2, true, rx2, baseUtc, 0L))
        ctrl2.activateWave(cfg("pre-bad"), confirmAuthority = true).join()
        sched2.drainImmediate()
        assertEquals(ReceiverState.WRONG_RECEIVER, ctrl2.state.value.verification.receiverState)
        assertNull(ctrl2.state.value.verification.activeSessionId)
    }

    @Test
    fun disconnectOrBondLossDuringStalledVerificationCannotConfirmRevokedBinding() {
        val realClock = object : FlightClock {
            override fun wallUtcMs(): Long = System.currentTimeMillis()
            override fun elapsedMs(): Long = System.nanoTime() / 1_000_000L
        }
        val scheduler = ExecutorDeadlineScheduler(realClock, threadName = "BH-EdgeState")
        val io = Executors.newSingleThreadExecutor { Thread(it, "BH-EdgeIO").apply { isDaemon = true } }
        val journal = ControllableFlightJournal()
        val ctrl = FlightLogController(
            realClock, scheduler, FakeWarningPresenter(realClock),
            { _, _ -> journal }, InMemoryWaveConfigStore(), io,
        )
        try {
            ctrl.activateWave(cfg("stall-verify"), confirmAuthority = true).join()
            // Stall verifyReceiver journal append!
            val release = CountDownLatch(1)
            val entered = CountDownLatch(1)
            journal.blockLatch = release
            journal.writeEnteredLatch = entered

            val now = realClock.wallUtcMs()
            ctrl.onRadioEvent(RadioTransportEvent.Connected("tok-stall", "c1", mac1, true, rx1, now, realClock.elapsedMs()))
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            // Bond loss happens WHILE verifyReceiver write is stalled on disk!
            ctrl.onRadioEvent(RadioTransportEvent.OwnNodeObserved("tok-stall", "c1", mac1, false, rx1, now + 50, realClock.elapsedMs()))
            release.countDown()
            journal.blockLatch = null
            Thread.sleep(200)

            assertNull("Stale verification completion must NOT confirm revoked binding", ctrl.state.value.verification.activeSessionId)
            assertEquals(ReceiverState.WRONG_RECEIVER, ctrl.state.value.verification.receiverState)
        } finally {
            ctrl.shutdown()
        }
    }

    @Test
    fun replacementSaveFailurePreservesPriorConfigAndFileWaveConfigStoreIsAtomic() {
        val dir = tmp.newFolder()
        val cfgFile = File(dir, "wave.cfg")
        val realStore = FileWaveConfigStore(cfgFile)
        val initialCfg = cfg("rep-save")
        assertTrue(realStore.save(SavedWaveState(initialCfg, baseUtc)))
        val originalBytes = cfgFile.readText()

        // Failing store wrapper preserves real file and rejects replacement.
        var failSaves = false
        val store = object : WaveConfigStore {
            override fun load() = realStore.load()
            override fun save(state: SavedWaveState) = if (failSaves) false else realStore.save(state)
            override fun clear() = realStore.clear()
        }
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val ctrl = FlightLogController(
            clock, FakeDeadlineScheduler(clock), FakeWarningPresenter(clock),
            { _, _ -> ControllableFlightJournal() }, store, DirectExecutorService(),
        )
        ctrl.activateWave(initialCfg, confirmAuthority = true).join()
        ctrl.onRadioEvent(RadioTransportEvent.Connected("t1", "c1", mac1, true, rx1, baseUtc, 0L))

        failSaves = true
        assertFalse(ctrl.replaceExpectedReceiver(ReceiverBinding(rx2, mac2, true), "op", "swap").join())
        assertEquals(rx1, ctrl.state.value.verification.expectedReceiverNodeId)
        assertNotNull(ctrl.state.value.storage.fault)
        assertFalse(ctrl.state.value.allInsideAllowed)
        assertEquals(originalBytes, cfgFile.readText())

        // Replacement receiver must NOT be credited after failed replacement save.
        clock.advanceBoth(1_000L)
        ctrl.onRadioEvent(RadioTransportEvent.Connected("t2", "c1", mac2, true, rx2, clock.wallMs, clock.monoMs))
        assertNull(ctrl.state.value.verification.activeSessionId)
    }

    @Test
    fun repeatedAndAbsentPacketIdsAcrossColdRestartsNeverCollide() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val store = InMemoryWaveConfigStore()
        val cCfg = cfg("pkt-ids")

        val clock1 = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val ctrl1 = FlightLogController(clock1, FakeDeadlineScheduler(clock1), FakeWarningPresenter(clock1), { _, _ -> FileFlightJournal(jDir) }, store, DirectExecutorService())
        ctrl1.activateWave(cCfg, confirmAuthority = true).join()
        ctrl1.applyAuthorizedAction(FlightAction("s", cCfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1), baseUtc).join()
        ctrl1.applyAuthorizedAction(FlightAction("l", cCfg.waveId, "H01", baseUtc, ActionKind.LAUNCH, members = listOf(FlightMember(t1, "f1")), effectiveAt = baseUtc), baseUtc).join()
        clock1.advanceBoth(1_000L)
        ctrl1.onRadioEvent(RadioTransportEvent.Connected("t1", "c1", mac1, true, rx1, clock1.wallMs, clock1.monoMs))
        // packetId = 42 AND packetId = null
        for (pid in listOf(42L, null)) {
            clock1.advanceBoth(1_000L)
            ctrl1.onRadioEvent(RadioTransportEvent.PacketReceived("t1", "c1", mac1, pid, t1, PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, gpsFixTimeSec = clock1.wallMs / 1000L, receivedAtUtc = clock1.wallMs, elapsedMs = clock1.monoMs, isLiveSessionCallback = true))
        }
        assertTrue(ctrl1.flushNow().join())
        ctrl1.shutdown()

        // Cold restart: send exact same packetId = 42 AND null again!
        val clock2 = FakeFlightClock(wallMs = baseUtc + 10_000L, monoMs = 0L)
        val ctrl2 = FlightLogController(clock2, FakeDeadlineScheduler(clock2), FakeWarningPresenter(clock2), { _, _ -> FileFlightJournal(jDir) }, store, DirectExecutorService())
        ctrl2.restoreSavedWaveIfPresent().join()
        clock2.advanceBoth(1_000L)
        ctrl2.onRadioEvent(RadioTransportEvent.Connected("t2", "c1", mac1, true, rx1, clock2.wallMs, clock2.monoMs))
        for (pid in listOf(42L, null)) {
            clock2.advanceBoth(1_000L)
            ctrl2.onRadioEvent(RadioTransportEvent.PacketReceived("t2", "c1", mac1, pid, t1, PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, gpsFixTimeSec = clock2.wallMs / 1000L, receivedAtUtc = clock2.wallMs, elapsedMs = clock2.monoMs, isLiveSessionCallback = true))
        }
        assertNull(ctrl2.state.value.storage.fault)
        assertTrue(ctrl2.flushNow().join())
        assertEquals(4, ctrl2.evidenceFor(t1).size)
    }

    @Test
    fun writesDuringInFlightFlushAndCloseDuringFailedWritePreserveAllEvidence() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val fileJournal = FileFlightJournal(jDir)
        val journal = ControllableFlightJournal(fileJournal)
        val store = InMemoryWaveConfigStore()
        val cCfg = cfg("close-fail")
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val ctrl = FlightLogController(clock, FakeDeadlineScheduler(clock), FakeWarningPresenter(clock), { _, _ -> journal }, store, DirectExecutorService())
        ctrl.activateWave(cCfg, confirmAuthority = true).join()
        ctrl.applyAuthorizedAction(FlightAction("s", cCfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1), baseUtc).join()
        ctrl.applyAuthorizedAction(FlightAction("l", cCfg.waveId, "H01", baseUtc, ActionKind.LAUNCH, members = listOf(FlightMember(t1, "f1")), effectiveAt = baseUtc), baseUtc).join()
        clock.advanceBoth(1_000L)
        ctrl.onRadioEvent(RadioTransportEvent.Connected("t1", "c1", mac1, true, rx1, clock.wallMs, clock.monoMs))
        clock.advanceBoth(1_000L)
        ctrl.onRadioEvent(RadioTransportEvent.PacketReceived("t1", "c1", mac1, 1L, t1, PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, gpsFixTimeSec = clock.wallMs / 1000L, receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs, isLiveSessionCallback = true))

        // Fail write during deactivateWave(): config MUST survive and fault MUST remain visible!
        journal.failWrites = true
        assertFalse(ctrl.deactivateWave().join())
        assertNotNull("Config must NOT be erased when close drain fails", store.load())
        assertNotNull(ctrl.state.value.storage.fault)
        assertFalse(ctrl.state.value.allInsideAllowed)

        // Restore storage and retry deactivateWave(): drains all points and clears config cleanly!
        journal.failWrites = false
        assertTrue(ctrl.deactivateWave().join())
        assertNull(store.load())

        val reopened = FlightLogController(clock, FakeDeadlineScheduler(clock), FakeWarningPresenter(clock), { _, _ -> FileFlightJournal(jDir) }, store, DirectExecutorService())
        reopened.restoreWave(cCfg, resumedAtUtc = clock.wallMs + 1_000L).join()
        assertEquals(1, reopened.evidenceFor(t1).size)
        assertEquals(ObservationSource.LIVE, reopened.evidenceFor(t1).single().observation.source)
    }

    @Test
    fun midFlushWritesAreScheduledAndDrainedWithoutStranding() {
        val realClock = object : FlightClock {
            override fun wallUtcMs(): Long = System.currentTimeMillis()
            override fun elapsedMs(): Long = System.nanoTime() / 1_000_000L
        }
        val sched = ExecutorDeadlineScheduler(realClock, threadName = "BH-MidFlushState")
        val io = Executors.newSingleThreadExecutor { Thread(it, "BH-MidFlushIO").apply { isDaemon = true } }
        val journal = ControllableFlightJournal()
        val cCfg = cfg("mid-flush").copy(flushPolicy = FlushPolicy(maxBatchDelayMs = 50L, maxBatchEntries = 10, immediateOnUrgent = true))
        val ctrl = FlightLogController(realClock, sched, FakeWarningPresenter(realClock), { _, _ -> journal }, InMemoryWaveConfigStore(), io)
        try {
            ctrl.activateWave(cCfg, confirmAuthority = true).join()
            val t0 = (realClock.wallUtcMs() / 1000L) * 1000L
            ctrl.applyAuthorizedAction(FlightAction("s", cCfg.waveId, "H01", t0, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1), t0).join()
            ctrl.applyAuthorizedAction(FlightAction("l", cCfg.waveId, "H01", t0, ActionKind.LAUNCH, members = listOf(FlightMember(t1, "f1")), effectiveAt = t0), t0).join()
            ctrl.onRadioEvent(RadioTransportEvent.Connected("t1", "c1", mac1, true, rx1, t0, realClock.elapsedMs()))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (ctrl.state.value.verification.activeSessionId == null && System.nanoTime() < deadline) Thread.sleep(5)

            // Block first flush.
            val release = CountDownLatch(1)
            val entered = CountDownLatch(1)
            journal.blockLatch = release
            journal.writeEnteredLatch = entered
            val fixUtc = maxOf(realClock.wallUtcMs(), t0 + 1_000L)
            ctrl.onRadioEvent(RadioTransportEvent.PacketReceived("t1", "c1", mac1, 1L, t1, PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, gpsFixTimeSec = fixUtc / 1000L, receivedAtUtc = fixUtc, elapsedMs = realClock.elapsedMs(), isLiveSessionCallback = true))
            ctrl.flushNow()
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            // Inject a second routine packet while the first flush is actively blocked!
            ctrl.onRadioEvent(RadioTransportEvent.PacketReceived("t1", "c1", mac1, 2L, t1, PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, gpsFixTimeSec = (fixUtc + 1_000L) / 1000L, receivedAtUtc = fixUtc + 1_000L, elapsedMs = realClock.elapsedMs(), isLiveSessionCallback = true))
            release.countDown()
            journal.blockLatch = null

            val drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (ctrl.state.value.storage.pendingWriteCount > 0 && System.nanoTime() < drainDeadline) Thread.sleep(10)
            assertEquals("Mid-flush write must drain cleanly", 0, ctrl.state.value.storage.pendingWriteCount)
            assertEquals(2, ctrl.evidenceFor(t1).size)
        } finally {
            ctrl.shutdown()
        }
    }
}
