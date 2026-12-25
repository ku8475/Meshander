package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FileFlightJournal
import com.meshand.app.domain.flightlog.FlightAction
import com.meshand.app.domain.flightlog.FlightMember
import com.meshand.app.domain.flightlog.GapCause
import com.meshand.app.domain.flightlog.WarningKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Scenario 6:
 * - Sustained 64,800 incremental observations (90 tags × 720 cycles) through the real
 *   FlightLogController + FileFlightJournal + FlushPolicy + WarningPresenter, followed by
 *   cold reopen timing breakdown and simultaneous 90-tag expiration burst.
 * - Bounded pending evidence queue overflow under storage fault, with explicit gap & recovery.
 */
class FlightSustainedVolumeTest {
    @get:Rule val tmp = TemporaryFolder()
    private val rx1 = "!0000f001"
    private val mac1 = "AA:BB:CC:DD:EE:01"
    private val tags = (1..90).map { "!" + it.toString(16).padStart(8, '0') }
    private val baseUtc = 1_800_000_000_000L

    @Test
    fun sustained64800ObservationsThroughControllerAndSimultaneous90TagExpiry() {
        val dir = tmp.newFolder()
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val store = InMemoryWaveConfigStore()
        val controller = FlightLogController(
            clock = clock,
            scheduler = scheduler,
            presenter = presenter,
            journalFactory = { _, _ -> FileFlightJournal(dir) },
            configStore = store,
            ioExecutor = DirectExecutorService(),
        )
        val cfg = WaveActivationConfig(
            waveId = "wave-vol",
            stationId = "H01",
            receiverBinding = ReceiverBinding(rx1, mac1, true),
            excludedNodeIds = setOf(rx1),
            boundary = TestBoundaries.FIELD_A,
            flushPolicy = FlushPolicy(maxBatchDelayMs = 60_000L, maxBatchEntries = 90, immediateOnUrgent = true),
        )
        controller.activateWave(cfg, confirmAuthority = true).join()
        assertEquals(
            ApplyStatus.COMMITTED,
            controller.applyAuthorizedAction(
                FlightAction("s", cfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = tags.toSet(), expectedCount = 90),
                atUtc = baseUtc,
            ).join().status,
        )
        assertEquals(
            ApplyStatus.COMMITTED,
            controller.applyAuthorizedAction(
                FlightAction("l", cfg.waveId, "H01", baseUtc + 1_000L, ActionKind.LAUNCH, members = tags.map { FlightMember(it, "f-$it") }, effectiveAt = baseUtc + 1_000L),
                atUtc = baseUtc + 1_000L,
            ).join().status,
        )
        clock.advanceToWallUtc(baseUtc + 1_500L)
        controller.onRadioEvent(RadioTransportEvent.Connected("tok-1", "c1", mac1, true, rx1, clock.wallMs, clock.monoMs))

        var maxPacketNs = 0L
        var maxBacklog = 0
        var packetSeq = 0L
        val ingestStartNs = System.nanoTime()
        for (cycle in 0 until 720) {
            val cycleUtc = baseUtc + 2_000L + cycle * 60_000L
            clock.advanceToWallUtc(cycleUtc)
            for (node in tags) {
                val pStart = System.nanoTime()
                controller.onRadioEvent(
                    RadioTransportEvent.PacketReceived(
                        "tok-1", "c1", mac1, ++packetSeq, node, PacketKind.POSITION,
                        TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                        gpsFixTimeSec = cycleUtc / 1000L, receivedAtUtc = cycleUtc, elapsedMs = clock.monoMs,
                        isLiveSessionCallback = true,
                    ),
                )
                val pDur = System.nanoTime() - pStart
                if (pDur > maxPacketNs) maxPacketNs = pDur
                val backlog = controller.state.value.storage.pendingWriteCount
                if (backlog > maxBacklog) maxBacklog = backlog
            }
        }
        val ingestMs = (System.nanoTime() - ingestStartNs) / 1_000_000L
        assertTrue(controller.flushNow().join())
        val frames = dir.listFiles()?.count { it.extension == "frame" } ?: 0
        val bytes = dir.listFiles()?.sumOf { it.length() } ?: 0L

        // Cold reopen with real wall-clock measurement!
        val lastFixUtc = ((baseUtc + 2_000L + 719L * 60_000L) / 1000L) * 1000L
        val resumeUtc = lastFixUtc + 500L
        val rClock = FakeFlightClock(wallMs = resumeUtc, monoMs = 0L)
        val rSched = FakeDeadlineScheduler(rClock)
        val rPresenter = FakeWarningPresenter(rClock)
        val rStartNs = System.nanoTime()
        val restored = FlightLogController(
            clock = rClock,
            scheduler = rSched,
            presenter = rPresenter,
            journalFactory = { _, _ -> FileFlightJournal(dir) },
            configStore = store,
            ioExecutor = DirectExecutorService(),
        )
        val rState = restored.restoreWave(cfg, resumedAtUtc = resumeUtc, serviceStartElapsedMs = 0L).join()
        val reopenTotalMs = (System.nanoTime() - rStartNs) / 1_000_000L
        assertEquals(64_800, tags.sumOf { restored.evidenceFor(it).size })
        assertEquals(90, rState.snapshot!!.fresh.size)
        assertEquals(90, rState.snapshot.locationUnknown.size)
        assertFalse(rState.allInsideAllowed)

        // Simultaneous 90-tag expiration at lastFixUtc + 120,001 ms.
        val burstStartNs = System.nanoTime()
        rSched.advanceToElapsed(119_501L)
        val burstMs = (System.nanoTime() - burstStartNs) / 1_000_000L
        assertEquals(90, rPresenter.calls.size)
        assertEquals(tags.toSet(), rPresenter.calls.map { it.alert.warning.member.node }.toSet())
        assertTrue(rPresenter.calls.all { it.alert.warning.kind == WarningKind.GPS_STALE })
        assertTrue(rPresenter.calls.all { it.alert.warning.dueAt == lastFixUtc + 125_000L })
        assertEquals(90, restored.state.value.activeAlerts.size)
        val summary = FlightWarningFormatter.formatBurstSummary(restored.state.value.activeAlerts)
        assertTrue(tags.all { summary.contains(it) })

        val sm = rState.startupMetrics
        println(
            "VOLUME_METRICS frames=$frames bytes=$bytes ingestMs=$ingestMs maxPacketMs=${maxPacketNs / 1_000_000.0} " +
                "maxBacklog=$maxBacklog reopenTotalMs=$reopenTotalMs replayMs=${sm.replayDurationMs} " +
                "startupToOverdueMs=${sm.startupToOverdueMs} catchUpMissed=${sm.catchUpBudgetMissed} burst90Ms=$burstMs",
        )
    }

    @Test
    fun boundedOverflowDuringStorageFaultRecordsGapAndRecovers() {
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val journal = ControllableFlightJournal()
        val store = InMemoryWaveConfigStore()
        val cfg = WaveActivationConfig(
            waveId = "wave-overflow",
            stationId = "H01",
            receiverBinding = ReceiverBinding(rx1, mac1, true),
            excludedNodeIds = setOf(rx1),
            boundary = TestBoundaries.FIELD_A,
            pendingEvidenceLimit = 5,
            flushPolicy = FlushPolicy(maxBatchDelayMs = 60_000L, maxBatchEntries = 100, immediateOnUrgent = true),
        )
        val controller = FlightLogController(
            clock, scheduler, presenter, { _, _ -> journal }, store, DirectExecutorService(),
        )
        controller.activateWave(cfg, confirmAuthority = true).join()
        val t1 = tags[0]
        controller.applyAuthorizedAction(FlightAction("s", cfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1), baseUtc).join()
        controller.applyAuthorizedAction(FlightAction("l", cfg.waveId, "H01", baseUtc, ActionKind.LAUNCH, members = listOf(FlightMember(t1, "f1")), effectiveAt = baseUtc), baseUtc).join()
        clock.advanceBoth(1_000L)
        controller.onRadioEvent(RadioTransportEvent.Connected("tok-1", "c1", mac1, true, rx1, clock.wallMs, clock.monoMs))

        // Fail disk writes and exceed pendingEvidenceLimit = 5.
        journal.failWrites = true
        for (i in 1..7) {
            clock.advanceBoth(1_000L)
            controller.onRadioEvent(
                RadioTransportEvent.PacketReceived(
                    "tok-1", "c1", mac1, i.toLong(), t1, PacketKind.POSITION,
                    TestBoundaries.OUTSIDE_NEAR_LAT, TestBoundaries.OUTSIDE_NEAR_LON,
                    gpsFixTimeSec = clock.wallMs / 1000L, receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs,
                    isLiveSessionCallback = true,
                ),
            )
        }
        val faultState = controller.state.value
        assertTrue(faultState.storage.overflowOccurred)
        assertTrue(faultState.storage.droppedOverflowCount >= 1)
        assertTrue(faultState.storage.fault != null)
        assertFalse(faultState.allInsideAllowed)
        assertTrue(faultState.snapshot!!.gaps.any { it.cause == GapCause.EVIDENCE_OVERFLOW })

        // Recover storage, reconnect with fresh session, flush, send new good fix.
        journal.failWrites = false
        clock.advanceBoth(1_000L)
        controller.onRadioEvent(RadioTransportEvent.Connected("tok-2", "c1", mac1, true, rx1, clock.wallMs, clock.monoMs))
        assertTrue(controller.flushNow().join())
        controller.onRadioEvent(
            RadioTransportEvent.PacketReceived(
                "tok-2", "c1", mac1, 99L, t1, PacketKind.POSITION,
                TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = clock.wallMs / 1000L, receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs,
                isLiveSessionCallback = true,
            ),
        )
        assertTrue(controller.state.value.storage.fault == null)
        assertEquals(setOf(t1), controller.state.value.snapshot!!.measuredInside)
    }
}
