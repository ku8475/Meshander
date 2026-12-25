package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FileFlightJournal
import com.meshand.app.domain.flightlog.FlightAction
import com.meshand.app.domain.flightlog.FlightMember
import com.meshand.app.domain.flightlog.GapCause
import com.meshand.app.domain.flightlog.ReceiverState
import com.meshand.app.domain.flightlog.WarningKind
import com.meshand.app.domain.geofence.BreachEvent
import com.meshand.app.domain.geofence.PositionFix
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

/**
 * Scenarios 5 & 7:
 * - Two tablets (H01 & H02) with independent evidence: Case 02 (10 open, 9 vs 10 fresh)
 *   and Case 16 (90 open, 88 fresh on both; H02 T090 never fixed).
 * - Legacy mode without active wave vs duplicate suppression inside active wave.
 * - Offline cold reopen never silently restores verified link or grants authority.
 */
class FlightTwoStationAndLegacyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val rx1 = "!0000f001"
    private val rx2 = "!0000f002"
    private val mac1 = "AA:BB:CC:DD:EE:01"
    private val mac2 = "AA:BB:CC:DD:EE:02"
    private val baseUtc = Instant.parse("2027-01-15T12:00:00Z").toEpochMilli()

    private class StationRig(
        val stationId: String,
        val rx: String,
        val mac: String,
        val dir: File,
        val clock: FakeFlightClock,
    ) {
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val radio = FakeRadioSessionSource()
        val store = FileWaveConfigStore(File(dir, "wave.cfg"))
        val controller = FlightLogController(
            clock = clock,
            scheduler = scheduler,
            presenter = presenter,
            journalFactory = { _, _ -> FileFlightJournal(File(dir, "journal")) },
            configStore = store,
            ioExecutor = DirectExecutorService(),
        )
        val dispatcher = RadioIngressDispatcher(radio, controller::onRadioEvent).also { it.start() }
    }

    private fun setupStation(stationId: String, rx: String, mac: String, waveId: String, tags: List<String>, startUtc: Long): StationRig {
        val clock = FakeFlightClock(wallMs = startUtc, monoMs = 0L)
        val rig = StationRig(stationId, rx, mac, tmp.newFolder(), clock)
        val cfg = WaveActivationConfig(
            waveId = waveId,
            stationId = stationId,
            receiverBinding = ReceiverBinding(rx, mac, true),
            excludedNodeIds = setOf(rx1, rx2),
            boundary = TestBoundaries.FIELD_A,
        )
        rig.controller.activateWave(cfg, confirmAuthority = (stationId == "H01")).join()
        rig.controller.applyAuthorizedAction(
            FlightAction("stage-1", waveId, "H01", startUtc, ActionKind.STAGE, selected = tags.toSet(), expectedCount = tags.size),
            atUtc = startUtc,
        ).join()
        rig.controller.applyAuthorizedAction(
            FlightAction("launch-1", waveId, "H01", startUtc + 30_000L, ActionKind.LAUNCH, members = tags.map { FlightMember(it, "f-$it") }, effectiveAt = startUtc + 30_000L),
            atUtc = startUtc + 30_000L,
        ).join()
        clock.advanceToWallUtc(startUtc + 31_000L)
        rig.radio.emit(RadioTransportEvent.Connected("tok-$stationId-1", "client-1", mac, true, rx, clock.wallMs, clock.monoMs))
        return rig
    }

    @Test
    fun twoTabletsCase02TenOpenNineFreshOnH01TenOnH02() {
        val tags = (1..10).map { "!" + it.toString(16).padStart(8, '0') }
        val h01 = setupStation("H01", rx1, mac1, "case-02", tags, baseUtc)
        val h02 = setupStation("H02", rx2, mac2, "case-02", tags, baseUtc)

        // At 12:00:35Z all 10 tags heard on both stations.
        val fix1Utc = baseUtc + 35_000L
        h01.clock.advanceToWallUtc(fix1Utc)
        h02.clock.advanceToWallUtc(fix1Utc)
        for ((idx, id) in tags.withIndex()) {
            val ev1 = RadioTransportEvent.PacketReceived(
                "tok-H01-1", "client-1", mac1, idx.toLong() + 1L, id, PacketKind.POSITION,
                TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = fix1Utc / 1000L, receivedAtUtc = fix1Utc, elapsedMs = h01.clock.monoMs,
                isLiveSessionCallback = true,
            )
            val ev2 = ev1.copy(connectionToken = "tok-H02-1", transportAddress = mac2, elapsedMs = h02.clock.monoMs)
            h01.radio.emit(ev1)
            h02.radio.emit(ev2)
        }

        // At 12:02:35Z H02 hears all 10; H01 misses T007 (!00000007).
        val fix2Utc = baseUtc + 155_000L
        h01.scheduler.advanceBy(120_000L)
        h02.scheduler.advanceBy(120_000L)
        val t007 = "!00000007"
        for ((idx, id) in tags.withIndex()) {
            val ev2 = RadioTransportEvent.PacketReceived(
                "tok-H02-1", "client-1", mac2, idx.toLong() + 100L, id, PacketKind.POSITION,
                TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = fix2Utc / 1000L, receivedAtUtc = fix2Utc, elapsedMs = h02.clock.monoMs,
                isLiveSessionCallback = true,
            )
            h02.radio.emit(ev2)
            if (id != t007) {
                h01.radio.emit(ev2.copy(connectionToken = "tok-H01-1", transportAddress = mac1, elapsedMs = h01.clock.monoMs))
            }
        }

        // Advance 1,000 ms to 12:02:36Z (1 ms past T007's 120,000 ms threshold on H01).
        h01.scheduler.advanceBy(1_000L)
        h02.scheduler.advanceBy(1_000L)

        val s1 = h01.controller.state.value.snapshot!!
        val s2 = h02.controller.state.value.snapshot!!
        assertEquals(10, s1.open.size)
        assertEquals(9, s1.fresh.size)
        assertEquals(setOf(t007), s1.stale)
        assertFalse(h01.controller.state.value.allInsideAllowed)
        assertTrue(h01.presenter.callsForNode(t007).any { it.alert.warning.kind == WarningKind.GPS_STALE })

        assertEquals(10, s2.open.size)
        assertEquals(10, s2.fresh.size)
        assertTrue(s2.stale.isEmpty())
        assertTrue(h02.presenter.calls.isEmpty())
    }

    @Test
    fun twoTabletsCase16NinetyOpenEightyEightFreshOnlyH02NeverFixedT090() {
        val tags = (1..90).map { "!" + it.toString(16).padStart(8, '0') }
        val t007 = "!00000007"
        val t090 = "!0000005a"
        val h01 = setupStation("H01", rx1, mac1, "case-16", tags, baseUtc)
        val h02 = setupStation("H02", rx2, mac2, "case-16", tags, baseUtc)

        val fix1Utc = baseUtc + 35_000L
        h01.clock.advanceToWallUtc(fix1Utc)
        h02.clock.advanceToWallUtc(fix1Utc)
        for ((idx, id) in tags.withIndex()) {
            h01.radio.emit(
                RadioTransportEvent.PacketReceived(
                    "tok-H01-1", "client-1", mac1, idx.toLong() + 1L, id, PacketKind.POSITION,
                    TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                    gpsFixTimeSec = fix1Utc / 1000L, receivedAtUtc = fix1Utc, elapsedMs = h01.clock.monoMs,
                    isLiveSessionCallback = true,
                ),
            )
            if (id != t090) { // H02 NEVER hears a fix for T090!
                h02.radio.emit(
                    RadioTransportEvent.PacketReceived(
                        "tok-H02-1", "client-1", mac2, idx.toLong() + 1L, id, PacketKind.POSITION,
                        TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                        gpsFixTimeSec = fix1Utc / 1000L, receivedAtUtc = fix1Utc, elapsedMs = h02.clock.monoMs,
                        isLiveSessionCallback = true,
                    ),
                )
            }
        }

        val fix2Utc = baseUtc + 155_000L
        h01.scheduler.advanceBy(120_000L)
        h02.scheduler.advanceBy(120_000L)
        for ((idx, id) in tags.withIndex()) {
            if (id != t007 && id != t090) {
                val ev1 = RadioTransportEvent.PacketReceived(
                    "tok-H01-1", "client-1", mac1, idx.toLong() + 200L, id, PacketKind.POSITION,
                    TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                    gpsFixTimeSec = fix2Utc / 1000L, receivedAtUtc = fix2Utc, elapsedMs = h01.clock.monoMs,
                    isLiveSessionCallback = true,
                )
                h01.radio.emit(ev1)
                h02.radio.emit(ev1.copy(connectionToken = "tok-H02-1", transportAddress = mac2, elapsedMs = h02.clock.monoMs))
            }
        }
        h01.scheduler.advanceBy(1_000L)
        h02.scheduler.advanceBy(1_000L)

        val s1 = h01.controller.state.value.snapshot!!
        val s2 = h02.controller.state.value.snapshot!!
        assertEquals(90, s1.open.size)
        assertEquals(88, s1.fresh.size)
        assertEquals(setOf(t007, t090), s1.stale)
        assertTrue(s1.noFix.isEmpty())

        assertEquals(90, s2.open.size)
        assertEquals(88, s2.fresh.size)
        assertEquals(setOf(t007), s2.stale)
        assertEquals(setOf(t090), s2.noFix)
        assertTrue(h02.presenter.callsForNode(t090).any { it.alert.warning.kind == WarningKind.NO_VALID_FIX })
    }

    @Test
    fun legacyModeWorksOutsideWaveAndSuppressesDuplicatesInsideWave() {
        val t1 = "!00000001"
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val radio = FakeRadioSessionSource()
        val controller = FlightLogController(
            clock, scheduler, presenter, { _, _ -> ControllableFlightJournal() },
            InMemoryWaveConfigStore(), DirectExecutorService(),
        )
        val legacyEvents = mutableListOf<Pair<BreachEvent, Boolean>>()
        val legacyBridge = LegacyGeofenceBridge(
            isFlightWaveActive = { controller.isWaveActive },
            onLegacyBreach = { ev, pending -> legacyEvents.add(ev to pending) },
        )
        legacyBridge.setBoundary(TestBoundaries.FIELD_A)
        val dispatcher = RadioIngressDispatcher(radio, controller::onRadioEvent, legacyBridge::onFix)
        dispatcher.start()

        // Outside an active wave: legacy receives fixes and posts once (no flight warnings).
        radio.emit(
            RadioTransportEvent.PacketReceived(
                "legacy-tok", "c1", mac1, 1L, t1, PacketKind.POSITION,
                TestBoundaries.OUTSIDE_FAR_LAT, TestBoundaries.OUTSIDE_FAR_LON,
                gpsFixTimeSec = baseUtc / 1000L, receivedAtUtc = baseUtc, elapsedMs = 0L,
                isLiveSessionCallback = true,
            ),
        )
        assertEquals(1, legacyEvents.size)
        assertTrue(presenter.calls.isEmpty())

        // Activate wave: flight warning posts ONCE and legacy duplicate is suppressed!
        val cfg = WaveActivationConfig("wave-dup", "H01", ReceiverBinding(rx1, mac1, true), setOf(rx1), TestBoundaries.FIELD_A)
        controller.activateWave(cfg, confirmAuthority = true).join()
        controller.applyAuthorizedAction(FlightAction("s", cfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1), baseUtc).join()
        controller.applyAuthorizedAction(FlightAction("l", cfg.waveId, "H01", baseUtc, ActionKind.LAUNCH, members = listOf(FlightMember(t1, "f1")), effectiveAt = baseUtc), baseUtc).join()
        clock.advanceBoth(1_000L)
        radio.emit(RadioTransportEvent.Connected("tok-w", "c1", mac1, true, rx1, clock.wallMs, clock.monoMs))
        radio.emit(
            RadioTransportEvent.PacketReceived(
                "tok-w", "c1", mac1, 2L, t1, PacketKind.POSITION,
                TestBoundaries.OUTSIDE_FAR_LAT, TestBoundaries.OUTSIDE_FAR_LON,
                gpsFixTimeSec = clock.wallMs / 1000L, receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs,
                isLiveSessionCallback = true,
            ),
        )
        assertEquals("Legacy must not duplicate active wave warnings", 1, legacyEvents.size)
        assertEquals("Flight warning must fire once", 1, presenter.callsForNode(t1).size)
    }

    @Test
    fun offlineColdReopenNeverRestoresVerifiedLinkOrAuthority() {
        val dir = tmp.newFolder()
        val tags = listOf("!00000001")
        val clock1 = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val rig1 = StationRig("H01", rx1, mac1, dir, clock1)
        val cfg = WaveActivationConfig("wave-cold", "H01", ReceiverBinding(rx1, mac1, true), setOf(rx1), TestBoundaries.FIELD_A)
        rig1.controller.activateWave(cfg, confirmAuthority = true).join()
        rig1.controller.applyAuthorizedAction(FlightAction("s", cfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = tags.toSet(), expectedCount = 1), baseUtc).join()
        rig1.controller.applyAuthorizedAction(FlightAction("l", cfg.waveId, "H01", baseUtc, ActionKind.LAUNCH, members = listOf(FlightMember(tags[0], "f1")), effectiveAt = baseUtc), baseUtc).join()
        rig1.radio.emit(RadioTransportEvent.Connected("tok-1", "c1", mac1, true, rx1, baseUtc, 0L))
        assertEquals(ReceiverState.VERIFIED, rig1.controller.state.value.verification.receiverState)
        assertFalse(rig1.controller.state.value.authorityUncertain)
        assertTrue(rig1.controller.flushNow().join())
        rig1.controller.shutdown()

        // Cold reopen offline from disk config + journal.
        val clock2 = FakeFlightClock(wallMs = baseUtc + 30_000L, monoMs = 5_000L)
        val rig2 = StationRig("H01", rx1, mac1, dir, clock2)
        val restored = rig2.controller.restoreSavedWaveIfPresent().join()!!
        assertEquals(ReceiverState.RECONNECTING, restored.verification.receiverState)
        assertNull(restored.verification.activeSessionId)
        assertTrue("Cold reopen MUST leave authority uncertain", restored.authorityUncertain)
        assertFalse(restored.allInsideAllowed)
        assertTrue(restored.snapshot!!.gaps.any { it.cause == GapCause.PROCESS_UNOBSERVED })
        assertTrue(restored.startupMetrics.replayEndElapsedMs != null)
        assertTrue(restored.startupMetrics.overdueCalculatedElapsedMs != null)
    }
}
