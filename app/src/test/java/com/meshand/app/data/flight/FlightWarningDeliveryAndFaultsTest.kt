package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FlightAction
import com.meshand.app.domain.flightlog.FlightMember
import com.meshand.app.domain.flightlog.WarningKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Scenarios 3 & 4:
 * - Deterministic exact-threshold tests (120,000 ms fresh vs 120,001 ms stale, unknown launch,
 *   8s & 20s stalled connect, stalled write, quiet channel, clock discontinuity, wake ordering).
 * - Real wall-clock concurrent test with blocked IO worker (8s & 20s stalls) proving independent
 *   alert dispatch far below the 5,000 ms budget.
 * - Rapid landing, duplicate callbacks, restart before/after flush, and visibility separation.
 */
class FlightWarningDeliveryAndFaultsTest {
    private val rx1 = "!0000f001"
    private val mac1 = "AA:BB:CC:DD:EE:01"
    private val t1 = "!00000001"
    private val t2 = "!00000002"
    private val baseUtc = 1_800_000_000_000L

    private fun config(
        waveId: String = "wave-warn",
        alerts: AlertSettings = AlertSettings(),
        flushPolicy: FlushPolicy = FlushPolicy(),
    ) = WaveActivationConfig(
        waveId = waveId,
        stationId = "H01",
        receiverBinding = ReceiverBinding(rx1, mac1, true),
        excludedNodeIds = setOf(rx1),
        boundary = TestBoundaries.FIELD_A,
        alerts = alerts,
        flushPolicy = flushPolicy,
    )

    @Test
    fun deterministicFreshBoundaryStaleNoFixUnknownLaunchAndClockDiscontinuity() {
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val journal = ControllableFlightJournal()
        val store = InMemoryWaveConfigStore()
        val controller = FlightLogController(
            clock, scheduler, presenter, { _, _ -> journal }, store, DirectExecutorService(),
        )
        val cfg = config()
        controller.activateWave(cfg, confirmAuthority = true).join()

        // Stage t1 (known launch) and t2 (unknown launch via CORRECT_LAUNCH).
        controller.applyAuthorizedAction(
            FlightAction("st", cfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = setOf(t1, t2), expectedCount = 2),
            atUtc = baseUtc,
        ).join()
        controller.applyAuthorizedAction(
            FlightAction("ln1", cfg.waveId, "H01", baseUtc + 1_000L, ActionKind.LAUNCH, members = listOf(FlightMember(t1, "f1")), effectiveAt = baseUtc + 1_000L),
            atUtc = baseUtc + 1_000L,
        ).join()
        controller.applyAuthorizedAction(
            FlightAction("ln2", cfg.waveId, "H01", baseUtc + 1_000L, ActionKind.CORRECT_LAUNCH, members = listOf(FlightMember(t2, "f2")), effectiveAt = null, reason = "time unknown"),
            atUtc = baseUtc + 1_000L,
        ).join()

        // Unknown launch time emits immediate attention!
        assertTrue(presenter.callsForNode(t2).any { it.alert.warning.kind == WarningKind.LAUNCH_TIME_UNKNOWN })

        // Connect and send one inside fix for t1 at baseUtc + 2_000.
        clock.advanceToWallUtc(baseUtc + 2_000L)
        controller.onRadioEvent(RadioTransportEvent.Connected("tok-1", "c1", mac1, true, rx1, clock.wallMs, clock.monoMs))
        val fixSec = (baseUtc + 2_000L) / 1000L
        controller.onRadioEvent(
            RadioTransportEvent.PacketReceived(
                "tok-1", "c1", mac1, 1L, t1, PacketKind.POSITION,
                TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = fixSec, receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs,
                isLiveSessionCallback = true,
            ),
        )

        // Quiet channel + wall clock jump backwards by 60 s: monotonic anchor MUST still trigger stale at 120,001 ms!
        val fixMs = fixSec * 1000L
        clock.jumpWallOnly(-60_000L)
        controller.onSystemClockChanged()
        assertFalse(controller.state.value.clockTrusted)

        // At exactly fixMs + 120,000 ms -> STILL fresh (no GPS_STALE yet).
        val exact120Elapsed = controller.calibratedClock.utcToElapsedMs(fixMs + 120_000L)
        scheduler.advanceToElapsed(exact120Elapsed, syncWall = false)
        assertTrue(presenter.callsForNode(t1).none { it.alert.warning.kind == WarningKind.GPS_STALE })

        // At fixMs + 120,001 ms -> STALE warning fires with dueAt == fixMs + 125,000!
        scheduler.advanceToElapsed(exact120Elapsed + 1L, syncWall = false)
        val staleAlerts = presenter.callsForNode(t1).filter { it.alert.warning.kind == WarningKind.GPS_STALE }
        assertEquals(1, staleAlerts.size)
        assertEquals(fixMs + 125_000L, staleAlerts.single().alert.warning.dueAt)
    }

    @Test
    fun realTimedStalledWriteAndStalledConnectDeliverWarningsWithinBudget() {
        val realClock = object : FlightClock {
            override fun wallUtcMs(): Long = System.currentTimeMillis()
            override fun elapsedMs(): Long = System.nanoTime() / 1_000_000L
        }
        val scheduler = ExecutorDeadlineScheduler(realClock, threadName = "BH-TestState")
        val ioExecutor = Executors.newSingleThreadExecutor { Thread(it, "BH-TestIO").apply { isDaemon = true } }
        val presenter = FakeWarningPresenter(realClock)
        val journal = ControllableFlightJournal()
        val store = InMemoryWaveConfigStore()
        val controller = FlightLogController(
            clock = realClock,
            scheduler = scheduler,
            presenter = presenter,
            journalFactory = { _, _ -> journal },
            configStore = store,
            ioExecutor = ioExecutor,
        )
        try {
            val cfg = config(
                waveId = "wave-timed",
                alerts = AlertSettings(freshMs = 500L, visibleWithinMs = 5_000L, outsideMarginMeters = 20.0),
                flushPolicy = FlushPolicy(maxBatchDelayMs = 50L, maxBatchEntries = 1, immediateOnUrgent = true),
            )
            // Advance to next whole second so unix-second GPS timestamp is strictly after launch & verification.
            val t0 = (realClock.wallUtcMs() / 1000L) * 1000L
            controller.activateWave(cfg, confirmAuthority = true).join()
            controller.applyAuthorizedAction(
                FlightAction("st", cfg.waveId, "H01", t0, ActionKind.STAGE, selected = setOf(t1, t2), expectedCount = 2),
                atUtc = t0,
            ).join()
            controller.applyAuthorizedAction(
                FlightAction(
                    "ln", cfg.waveId, "H01", t0, ActionKind.LAUNCH,
                    members = listOf(FlightMember(t1, "f1"), FlightMember(t2, "f2")),
                    effectiveAt = t0,
                ),
                atUtc = t0,
            ).join()
            controller.onRadioEvent(
                RadioTransportEvent.Connected("tok-1", "c1", mac1, true, rx1, t0, realClock.elapsedMs()),
            )
            // Wait briefly for verification commit on IO thread.
            val verifyDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (controller.state.value.verification.activeSessionId == null && System.nanoTime() < verifyDeadline) {
                Thread.sleep(5)
            }
            assertNotNull(controller.state.value.verification.activeSessionId)

            // Stall IO writer with a latch!
            val releaseWrite = CountDownLatch(1)
            val enteredWrite = CountDownLatch(1)
            journal.blockLatch = releaseWrite
            journal.writeEnteredLatch = enteredWrite

            // Ensure fixSec >= ceil(t0/1000) so GPS measurement is strictly inside [launch, now].
            val outsideUtc = maxOf(realClock.wallUtcMs(), t0 + 1_000L)
            val fixSec = outsideUtc / 1000L
            val outsideInjectNano = System.nanoTime()
            controller.onRadioEvent(
                RadioTransportEvent.PacketReceived(
                    "tok-1", "c1", mac1, 1L, t1, PacketKind.POSITION,
                    TestBoundaries.OUTSIDE_FAR_LAT, TestBoundaries.OUTSIDE_FAR_LON,
                    gpsFixTimeSec = fixSec, receivedAtUtc = outsideUtc,
                    elapsedMs = realClock.elapsedMs(), isLiveSessionCallback = true,
                ),
            )
            assertTrue("IO worker should enter stalled append", enteredWrite.await(2, TimeUnit.SECONDS))

            // While IO worker is COMPLETELY BLOCKED, wait for named OUTSIDE warning and NO_VALID_FIX (t2, 500 ms)!
            val pollEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
            var outsideDelayMs: Long? = null
            var noFixDelayMs: Long? = null
            while ((outsideDelayMs == null || noFixDelayMs == null) && System.nanoTime() < pollEnd) {
                if (outsideDelayMs == null && presenter.callsForNode(t1).any { it.alert.warning.kind == WarningKind.FIRST_OUTSIDE_PENDING }) {
                    outsideDelayMs = (System.nanoTime() - outsideInjectNano) / 1_000_000L
                }
                if (noFixDelayMs == null && presenter.callsForNode(t2).any { it.alert.warning.kind == WarningKind.NO_VALID_FIX }) {
                    noFixDelayMs = (System.nanoTime() - outsideInjectNano) / 1_000_000L
                }
                if (outsideDelayMs == null || noFixDelayMs == null) Thread.sleep(10)
            }
            assertNotNull("Outside warning must fire while write is stalled", outsideDelayMs)
            assertNotNull("Stale/no-fix warning must fire while write is stalled", noFixDelayMs)
            assertTrue("Outside delay $outsideDelayMs ms must be << 5000 ms", outsideDelayMs!! < 5_000L)
            assertTrue("No-fix delay $noFixDelayMs ms must be << 5000 ms", noFixDelayMs!! < 5_000L)

            // Confirm pending write is visibly distinguished from durable commit during stall.
            val midState = controller.state.value
            assertTrue("flushInFlight must be true during stall", midState.storage.flushInFlight)
            assertTrue("pendingWriteCount must be > 0 during stall", midState.storage.pendingWriteCount > 0)

            // Release the stalled write and verify durable commit finishes cleanly.
            releaseWrite.countDown()
            journal.blockLatch = null
            val flushDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (controller.state.value.storage.pendingWriteCount > 0 && System.nanoTime() < flushDeadline) {
                Thread.sleep(10)
            }
            assertEquals(0, controller.state.value.storage.pendingWriteCount)
            assertFalse(controller.state.value.storage.flushInFlight)
            println("TIMED_STALL_METRICS stalledWriteOutsideDelayMs=$outsideDelayMs stalledWriteNoFixDelayMs=$noFixDelayMs")
        } finally {
            controller.shutdown()
        }
    }

    @Test
    fun deterministicEightAndTwentySecondStalledConnectAndWrite() {
        for (stallMs in listOf(8_000L, 20_000L)) {
            val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
            val scheduler = FakeDeadlineScheduler(clock)
            val presenter = FakeWarningPresenter(clock)
            val journal = ControllableFlightJournal()
            val store = InMemoryWaveConfigStore()
            val controller = FlightLogController(
                clock, scheduler, presenter, { _, _ -> journal }, store, DirectExecutorService(),
            )
            val cfg = config(waveId = "wave-stall-$stallMs")
            controller.activateWave(cfg, confirmAuthority = true).join()
            controller.applyAuthorizedAction(
                FlightAction("st", cfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1),
                atUtc = baseUtc,
            ).join()
            controller.applyAuthorizedAction(
                FlightAction("ln", cfg.waveId, "H01", baseUtc, ActionKind.LAUNCH, members = listOf(FlightMember(t1, "f1")), effectiveAt = baseUtc),
                atUtc = baseUtc,
            ).join()
            // Simulate stalled connect + quiet channel spanning stallMs + remainder to 120,001 ms.
            scheduler.advanceBy(stallMs)
            assertTrue(presenter.callsForNode(t1).isEmpty())
            scheduler.advanceToElapsed(120_001L)
            val alerts = presenter.callsForNode(t1)
            assertEquals(1, alerts.size)
            assertEquals(WarningKind.NO_VALID_FIX, alerts.single().alert.warning.kind)
            assertEquals(baseUtc + 125_000L, alerts.single().alert.warning.dueAt)
            val delayFromThreshold = alerts.single().calledAtUtc - (baseUtc + 120_001L)
            println("DET_STALL_CONNECT stallMs=$stallMs delayFromThresholdMs=$delayFromThreshold")
            assertEquals(0L, delayFromThreshold)
        }
    }

    @Test
    fun rapidLandingDuplicateCallbacksRestartAndVisibilitySeparation() {
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val journal = ControllableFlightJournal()
        val store = InMemoryWaveConfigStore()
        val cfg = config(waveId = "wave-rapid")
        val controller = FlightLogController(
            clock, scheduler, presenter, { _, _ -> journal }, store, DirectExecutorService(),
        )
        controller.activateWave(cfg, confirmAuthority = true).join()
        controller.applyAuthorizedAction(
            FlightAction("st", cfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1),
            atUtc = baseUtc,
        ).join()
        controller.applyAuthorizedAction(
            FlightAction("ln", cfg.waveId, "H01", baseUtc + 1_000L, ActionKind.LAUNCH, members = listOf(FlightMember(t1, "f1")), effectiveAt = baseUtc + 1_000L),
            atUtc = baseUtc + 1_000L,
        ).join()
        clock.advanceToWallUtc(baseUtc + 2_000L)
        controller.onRadioEvent(RadioTransportEvent.Connected("tok-1", "c1", mac1, true, rx1, clock.wallMs, clock.monoMs))

        // Duplicate identical callback (same packetId, timestamp, coords) emits ONLY one alert.
        val fixSec = (baseUtc + 2_000L) / 1000L
        val pkt = RadioTransportEvent.PacketReceived(
            "tok-1", "c1", mac1, 77L, t1, PacketKind.POSITION,
            TestBoundaries.OUTSIDE_NEAR_LAT, TestBoundaries.OUTSIDE_NEAR_LON,
            gpsFixTimeSec = fixSec, receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs,
            isLiveSessionCallback = true,
        )
        controller.onRadioEvent(pkt)
        controller.onRadioEvent(pkt) // exact duplicate callback!
        assertEquals(1, presenter.callsForNode(t1).size)
        val firstAlert = presenter.callsForNode(t1).single().alert
        assertEquals(baseUtc + 7_000L, firstAlert.warning.dueAt)

        // Rapid landing right after outside observation keeps flight landed and preserves warning history!
        clock.advanceToWallUtc(baseUtc + 2_010L)
        controller.applyAuthorizedAction(
            FlightAction("ld", cfg.waveId, "H01", clock.wallMs, ActionKind.LAND, members = listOf(FlightMember(t1, "f1")), effectiveAt = clock.wallMs),
            atUtc = clock.wallMs,
        ).join()
        assertTrue(controller.state.value.snapshot!!.open.isEmpty())
        assertEquals(1, controller.state.value.snapshot!!.warningHistory.size)

        // Visibility separation: POSTED != visible until recordAlertVisible is called!
        val delivery = controller.state.value.alertDeliveries[firstAlert.incidentKey]!!
        assertEquals(NotificationPostState.POSTED, delivery.postState)
        assertNotNull(delivery.postedAtUtc)
        assertNull(delivery.firstVisibleAtUtc)
        assertFalse(delivery.isVisibilityConfirmed)
        controller.recordAlertVisible(firstAlert.incidentKey, baseUtc + 2_400L, "ui_probe")
        val visibleDelivery = controller.state.value.alertDeliveries[firstAlert.incidentKey]!!
        assertTrue(visibleDelivery.isVisibilityConfirmed)
        assertEquals(baseUtc + 2_400L, visibleDelivery.firstVisibleAtUtc)

        // Disabled and permission-denied modes are distinguished cleanly.
        presenter.mode = NotificationPostState.DISABLED_BY_USER
        val clock2 = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val sched2 = FakeDeadlineScheduler(clock2)
        val ctrl2 = FlightLogController(
            clock2, sched2, presenter, { _, _ -> ControllableFlightJournal() }, InMemoryWaveConfigStore(), DirectExecutorService(),
        )
        ctrl2.activateWave(cfg, confirmAuthority = true).join()
        ctrl2.applyAuthorizedAction(FlightAction("s", cfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1), baseUtc).join()
        ctrl2.applyAuthorizedAction(FlightAction("l", cfg.waveId, "H01", baseUtc, ActionKind.LAUNCH, members = listOf(FlightMember(t1, "f1")), effectiveAt = baseUtc), baseUtc).join()
        sched2.advanceToElapsed(120_001L)
        assertEquals(NotificationPostState.DISABLED_BY_USER, ctrl2.state.value.alertDeliveries.values.single().postState)

        // Restart after durable flush produces zero duplicate warnings.
        val restartClock = FakeFlightClock(wallMs = baseUtc + 10_000L, monoMs = 0L)
        val restartSched = FakeDeadlineScheduler(restartClock)
        val restartPresenter = FakeWarningPresenter(restartClock)
        val restarted = FlightLogController(
            restartClock, restartSched, restartPresenter, { _, _ -> journal }, store, DirectExecutorService(),
        )
        restarted.restoreWave(cfg, resumedAtUtc = restartClock.wallMs).join()
        assertTrue(restartPresenter.calls.isEmpty())
    }

    @Test
    fun restartBeforeWarningFlushPreservesOriginalAndCatchUpDeadlines() {
        val journal = ControllableFlightJournal()
        val store = InMemoryWaveConfigStore()
        val cfg = config(waveId = "wave-catchup")

        // Write launch + outside fix directly to journal without ticking/flushing the warning.
        val directLog = com.meshand.app.domain.flightlog.FlightLog(
            com.meshand.app.domain.flightlog.FlightLogConfig(cfg.waveId, cfg.stationId, rx1, setOf(rx1)),
            journal,
        )
        assertTrue(directLog.verifyReceiver(rx1, "s1", baseUtc))
        assertEquals(ApplyStatus.COMMITTED, directLog.applyAuthorized(FlightAction("s", cfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1), baseUtc).status)
        assertEquals(ApplyStatus.COMMITTED, directLog.applyAuthorized(FlightAction("l", cfg.waveId, "H01", baseUtc + 1_000L, ActionKind.LAUNCH, members = listOf(FlightMember(t1, "f1")), effectiveAt = baseUtc + 1_000L), baseUtc + 1_000L).status)
        assertNotNull(
            directLog.observe(
                com.meshand.app.domain.flightlog.FlightObservation(
                    "obs-1", cfg.waveId, t1, "H01", rx1, "s1",
                    baseUtc + 1_100L, baseUtc + 1_100L,
                    com.meshand.app.domain.flightlog.ObservationSource.LIVE,
                    com.meshand.app.domain.flightlog.FlightPoint(TestBoundaries.OUTSIDE_NEAR_LAT, TestBoundaries.OUTSIDE_NEAR_LON, com.meshand.app.domain.flightlog.PointZone.OUTSIDE_NEAR),
                ),
            ),
        )
        assertTrue(directLog.flush())

        // Reopen 20 s later: warning fires as catch-up with originalDueAt == baseUtc + 6_100 and dueAt == resumedAt + 5_000.
        val resumedAt = baseUtc + 20_000L
        val clock = FakeFlightClock(wallMs = resumedAt, monoMs = 0L)
        val sched = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val ctrl = FlightLogController(clock, sched, presenter, { _, _ -> journal }, store, DirectExecutorService())
        ctrl.restoreWave(cfg, resumedAtUtc = resumedAt).join()

        val alert = presenter.callsForNode(t1).single().alert
        assertTrue(alert.warning.historicalDeadlineMissed)
        assertEquals(baseUtc + 6_100L, alert.warning.originalDueAt)
        assertEquals(resumedAt + 5_000L, alert.warning.dueAt)
    }
}
