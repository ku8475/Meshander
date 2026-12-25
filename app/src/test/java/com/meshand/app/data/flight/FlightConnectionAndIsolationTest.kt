package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.CoverageState
import com.meshand.app.domain.flightlog.EvidenceIssue
import com.meshand.app.domain.flightlog.FlightAction
import com.meshand.app.domain.flightlog.FlightMember
import com.meshand.app.domain.flightlog.ObservationSource
import com.meshand.app.domain.flightlog.PointZone
import com.meshand.app.domain.flightlog.ReceiverState
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.meshtastic.proto.Data
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum
import org.meshtastic.proto.Position

/** Scenarios 1 & 2: startup/cache/wrong-radio isolation, reconnect same SDK client, boundary/discrepancy/hints. */
class FlightConnectionAndIsolationTest {
    private val rx1 = "!0000f001"
    private val rx2 = "!0000f002"
    private val mac1 = "AA:BB:CC:DD:EE:01"
    private val mac2 = "AA:BB:CC:DD:EE:02"
    private val t1 = "!00000001"
    private val t2 = "!00000002"
    private val baseUtc = 1_800_000_000_000L // 2027-01-15T08:00:00Z

    private fun newHarness(
        boundary: Boolean = true,
        expectedReceiver: String = rx1,
        expectedMac: String = mac1,
        requireBonded: Boolean = true,
        confirmAuthority: Boolean = true,
    ): Harness {
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val journal = ControllableFlightJournal()
        val store = InMemoryWaveConfigStore()
        val radio = FakeRadioSessionSource()
        val controller = FlightLogController(
            clock = clock,
            scheduler = scheduler,
            presenter = presenter,
            journalFactory = { _, _ -> journal },
            configStore = store,
            ioExecutor = DirectExecutorService(),
        )
        val dispatcher = RadioIngressDispatcher(radio, controller::onRadioEvent)
        dispatcher.start()
        val config = WaveActivationConfig(
            waveId = "wave-01",
            stationId = "H01",
            receiverBinding = ReceiverBinding(expectedReceiver, expectedMac, requireBonded),
            excludedNodeIds = setOf(rx1, rx2),
            boundary = if (boundary) TestBoundaries.FIELD_A else null,
            boundaryId = if (boundary) "field-A-r1" else null,
            alerts = AlertSettings(freshMs = 120_000L, visibleWithinMs = 5_000L, outsideMarginMeters = 20.0),
            speedHintThresholdMps = 10.0,
        )
        controller.activateWave(config, confirmAuthority = confirmAuthority).join()
        return Harness(clock, scheduler, presenter, journal, store, radio, controller, config)
    }

    private data class Harness(
        val clock: FakeFlightClock,
        val scheduler: FakeDeadlineScheduler,
        val presenter: FakeWarningPresenter,
        val journal: ControllableFlightJournal,
        val store: InMemoryWaveConfigStore,
        val radio: FakeRadioSessionSource,
        val controller: FlightLogController,
        val config: WaveActivationConfig,
    )

    private fun Harness.stageAndLaunch(tags: List<String> = listOf(t1, t2), expectedCount: Int = tags.size) {
        val stageAt = clock.wallMs
        assertEquals(
            ApplyStatus.COMMITTED,
            controller.applyAuthorizedAction(
                FlightAction(
                    id = "stage-1", wave = config.waveId, originStation = config.stationId,
                    authoredAt = stageAt, kind = ActionKind.STAGE, selected = tags.toSet(),
                    expectedCount = expectedCount,
                ),
                atUtc = stageAt,
            ).join().status,
        )
        val launchAt = stageAt + 100L
        clock.advanceToWallUtc(launchAt)
        assertEquals(
            ApplyStatus.COMMITTED,
            controller.applyAuthorizedAction(
                FlightAction(
                    id = "launch-1", wave = config.waveId, originStation = config.stationId,
                    authoredAt = launchAt, kind = ActionKind.LAUNCH,
                    members = tags.map { FlightMember(it, "f-$it") }, effectiveAt = launchAt,
                ),
                atUtc = launchAt,
            ).join().status,
        )
    }

    @Test
    fun startupCacheWrongRadioUnbondedAndWrongMacGetZeroLocalCredit() {
        val h = newHarness()
        h.stageAndLaunch(listOf(t1, t2))

        // Cache snapshot before verification: discoverable only, zero live credit.
        h.radio.emit(
            RadioTransportEvent.CacheNodeObserved(
                clientInstanceId = "client-1", nodeId = t1, shortName = "T1", longName = "Tag 1",
                latitude = TestBoundaries.INSIDE_LAT, longitude = TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = h.clock.wallMs / 1000L, receivedAtUtc = h.clock.wallMs,
            ),
        )
        val afterCache = h.controller.state.value
        assertEquals(ReceiverState.RECONNECTING, afterCache.verification.receiverState)
        assertTrue(afterCache.snapshot!!.fresh.isEmpty())
        assertEquals(setOf(t1, t2), afterCache.snapshot.locationUnknown)
        assertFalse(afterCache.allInsideAllowed)

        // Wrong receiver node ID.
        h.clock.advanceBoth(1_000L)
        h.radio.emit(
            RadioTransportEvent.Connected("tok-wrong-node", "client-1", mac1, bonded = true, reportedOwnNodeId = rx2, h.clock.wallMs, h.clock.monoMs),
        )
        assertEquals(ReceiverState.WRONG_RECEIVER, h.controller.state.value.verification.receiverState)
        assertNull(h.controller.state.value.verification.activeSessionId)

        // Wrong transport MAC.
        h.clock.advanceBoth(1_000L)
        h.radio.emit(
            RadioTransportEvent.Connected("tok-wrong-mac", "client-2", mac2, bonded = true, reportedOwnNodeId = rx1, h.clock.wallMs, h.clock.monoMs),
        )
        assertEquals(ReceiverState.WRONG_RECEIVER, h.controller.state.value.verification.receiverState)
        assertNull(h.controller.state.value.verification.activeSessionId)

        // Unbonded device matching ID and MAC.
        h.clock.advanceBoth(1_000L)
        h.radio.emit(
            RadioTransportEvent.Connected("tok-unbonded", "client-3", mac1, bonded = false, reportedOwnNodeId = rx1, h.clock.wallMs, h.clock.monoMs),
        )
        assertEquals(ReceiverState.WRONG_RECEIVER, h.controller.state.value.verification.receiverState)
        assertNull(h.controller.state.value.verification.activeSessionId)

        // Packet during unverified state is rejected.
        h.radio.emit(
            RadioTransportEvent.PacketReceived(
                connectionToken = "tok-unbonded", clientInstanceId = "client-3", transportAddress = mac1,
                packetId = 10L, fromNodeId = t1, kind = PacketKind.POSITION,
                latitude = TestBoundaries.INSIDE_LAT, longitude = TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = h.clock.wallMs / 1000L, gpsFixRaw = (h.clock.wallMs / 1000L).toString(),
                receivedAtUtc = h.clock.wallMs, elapsedMs = h.clock.monoMs, isLiveSessionCallback = true,
            ),
        )
        assertTrue(h.controller.state.value.snapshot!!.fresh.isEmpty())

        // Now connect properly verified radio; one good packet measured AFTER verification restores ONLY its own tag (t1).
        h.clock.advanceBoth(1_000L)
        h.radio.emit(
            RadioTransportEvent.Connected("tok-good", "client-4", mac1, true, reportedOwnNodeId = rx1, h.clock.wallMs, h.clock.monoMs),
        )
        assertEquals(ReceiverState.VERIFIED, h.controller.state.value.verification.receiverState)
        assertNotNull(h.controller.state.value.verification.activeSessionId)

        h.clock.advanceBoth(1_000L)
        val fixSec = h.clock.wallMs / 1000L
        h.radio.emit(
            RadioTransportEvent.PacketReceived(
                connectionToken = "tok-good", clientInstanceId = "client-4", transportAddress = mac1,
                packetId = 11L, fromNodeId = t1, kind = PacketKind.POSITION,
                latitude = TestBoundaries.INSIDE_LAT, longitude = TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = fixSec, gpsFixRaw = fixSec.toString(),
                receivedAtUtc = h.clock.wallMs, elapsedMs = h.clock.monoMs, isLiveSessionCallback = true,
            ),
        )
        val snap = h.controller.state.value.snapshot!!
        assertEquals(setOf(t1), snap.fresh)
        assertEquals(setOf(t1), snap.measuredInside)
        assertEquals(setOf(t2), snap.locationUnknown)
        assertFalse(h.controller.state.value.allInsideAllowed)
    }

    @Test
    fun reconnectWithSameSdkClientIsolatesOldPacketsAndDelayedDisconnect() {
        val h = newHarness()
        h.stageAndLaunch(listOf(t1))

        // Session 1 on client-shared.
        h.clock.advanceBoth(1_000L)
        h.radio.emit(
            RadioTransportEvent.Connected("tok-1", "client-shared", mac1, true, rx1, h.clock.wallMs, h.clock.monoMs),
        )
        val s1 = h.controller.state.value.verification.activeSessionId!!
        h.clock.advanceBoth(1_000L)
        h.radio.emit(
            RadioTransportEvent.PacketReceived(
                connectionToken = "tok-1", clientInstanceId = "client-shared", transportAddress = mac1,
                packetId = 1L, fromNodeId = t1, kind = PacketKind.POSITION,
                latitude = TestBoundaries.INSIDE_LAT, longitude = TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = h.clock.wallMs / 1000L, gpsFixRaw = (h.clock.wallMs / 1000L).toString(),
                receivedAtUtc = h.clock.wallMs, elapsedMs = h.clock.monoMs, isLiveSessionCallback = true,
            ),
        )
        assertTrue(h.controller.state.value.allInsideAllowed)

        // SDK auto-reconnects reusing the EXACT SAME clientInstanceId, minting tok-2.
        h.clock.advanceBoth(2_000L)
        h.radio.emit(
            RadioTransportEvent.Connected("tok-2", "client-shared", mac1, true, rx1, h.clock.wallMs, h.clock.monoMs),
        )
        val s2 = h.controller.state.value.verification.activeSessionId!!
        assertNotEquals(s1, s2)

        // Fresh-by-age coexists with unknown coverage until a new post-reconnect fix arrives.
        val snapDuringAwait = h.controller.state.value.snapshot!!
        assertEquals(setOf(t1), snapDuringAwait.fresh)
        assertEquals(setOf(t1), snapDuringAwait.locationUnknown)
        assertEquals(CoverageState.AWAITING_NEW_FIX, snapDuringAwait.coverage)
        assertFalse(h.controller.state.value.allInsideAllowed)

        // Delayed packet carrying old token tok-1 MUST be rejected as RETIRED_SESSION.
        h.clock.advanceBoth(1_000L)
        h.radio.emit(
            RadioTransportEvent.PacketReceived(
                connectionToken = "tok-1", clientInstanceId = "client-shared", transportAddress = mac1,
                packetId = 2L, fromNodeId = t1, kind = PacketKind.POSITION,
                latitude = TestBoundaries.OUTSIDE_FAR_LAT, longitude = TestBoundaries.OUTSIDE_FAR_LON,
                gpsFixTimeSec = h.clock.wallMs / 1000L, gpsFixRaw = (h.clock.wallMs / 1000L).toString(),
                receivedAtUtc = h.clock.wallMs, elapsedMs = h.clock.monoMs, isLiveSessionCallback = true,
            ),
        )
        assertTrue(
            h.controller.evidenceFor(t1).any { it.issue == EvidenceIssue.RETIRED_SESSION },
        )
        assertTrue(h.controller.state.value.activeAlerts.isEmpty())

        // Delayed disconnect carrying old token tok-1 MUST NOT close new session s2.
        h.radio.emit(
            RadioTransportEvent.Disconnected("tok-1", "client-shared", mac1, "delayed close", h.clock.wallMs, h.clock.monoMs),
        )
        assertEquals(s2, h.controller.state.value.verification.activeSessionId)
        assertEquals(ReceiverState.VERIFIED, h.controller.state.value.verification.receiverState)

        // Pre-connect buffered packet on tok-2 (rx_time before verifiedAtUtc) is quarantined as CACHE.
        val preVerifySec = (h.clock.wallMs - 10_000L) / 1000L
        h.radio.emit(
            RadioTransportEvent.PacketReceived(
                connectionToken = "tok-2", clientInstanceId = "client-shared", transportAddress = mac1,
                packetId = 3L, fromNodeId = t1, kind = PacketKind.POSITION,
                latitude = TestBoundaries.INSIDE_LAT, longitude = TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = h.clock.wallMs / 1000L, rxTimeSec = preVerifySec,
                receivedAtUtc = h.clock.wallMs, elapsedMs = h.clock.monoMs, isLiveSessionCallback = true,
            ),
        )
        assertEquals(1, h.controller.state.value.verification.quarantinedBufferedCount)
        assertEquals(setOf(t1), h.controller.state.value.snapshot!!.locationUnknown)
        assertTrue(h.controller.evidenceFor(t1).any { it.observation.source == ObservationSource.CACHE })

        // Genuine new live fix on tok-2 restores coverage!
        h.clock.advanceBoth(1_000L)
        h.radio.emit(
            RadioTransportEvent.PacketReceived(
                connectionToken = "tok-2", clientInstanceId = "client-shared", transportAddress = mac1,
                packetId = 4L, fromNodeId = t1, kind = PacketKind.POSITION,
                latitude = TestBoundaries.INSIDE_LAT, longitude = TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = h.clock.wallMs / 1000L, rxTimeSec = h.clock.wallMs / 1000L,
                receivedAtUtc = h.clock.wallMs, elapsedMs = h.clock.monoMs, isLiveSessionCallback = true,
            ),
        )
        assertEquals(CoverageState.CURRENT, h.controller.state.value.coverage)
        assertTrue(h.controller.state.value.allInsideAllowed)
    }

    @Test
    fun packetSendTimeNeverSubstitutesForGpsTimestamp() {
        val posPayload = Position.ADAPTER.encode(
            Position.build {
                latitude_i(417_000_000)
                longitude_i(448_000_000)
                time(1_800_000_010) // send time ONLY, no timestamp!
            },
        )
        val packet = MeshPacket.build {
            from(1)
            id(99)
            decoded(Data.build { portnum(PortNum.POSITION_APP); payload(posPayload.toByteString()) })
        }
        val ev = MeshtasticFlightMapper.toPacketReceived(
            packet = packet, connectionToken = "t", clientInstanceId = "c", transportAddress = mac1,
            receivedAtUtc = baseUtc + 10_000L, elapsedMs = 10_000L, isLiveSessionCallback = true,
        )!!
        assertNull(ev.gpsFixTimeSec)
        assertEquals(1_800_000_010L, ev.packetSendTimeSec)
        val obs = MeshtasticFlightMapper.toFlightObservation(
            "o1", "wave-01", "H01", rx1, "s1", ev, TestBoundaries.FIELD_A, 20.0,
        )
        assertNull(obs.measuredAt)
    }

    @Test
    fun missingBoundarySignedDiscrepancySpeedHintAndExplicitReplacement() {
        // Missing boundary -> UNCLASSIFIED, never defaults to INSIDE.
        val noBoundary = newHarness(boundary = false)
        noBoundary.stageAndLaunch(listOf(t1), expectedCount = 2) // short by 1 (+1 discrepancy)
        assertEquals(1, noBoundary.controller.state.value.signedCountDiscrepancy)
        noBoundary.clock.advanceBoth(1_000L)
        noBoundary.radio.emit(RadioTransportEvent.Connected("tok-a", "c1", mac1, true, rx1, noBoundary.clock.wallMs, noBoundary.clock.monoMs))
        noBoundary.radio.emit(
            RadioTransportEvent.PacketReceived(
                "tok-a", "c1", mac1, 1L, t1, PacketKind.POSITION,
                TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = noBoundary.clock.wallMs / 1000L, receivedAtUtc = noBoundary.clock.wallMs,
                elapsedMs = noBoundary.clock.monoMs, isLiveSessionCallback = true,
            ),
        )
        assertEquals(PointZone.UNCLASSIFIED, noBoundary.controller.evidenceFor(t1).last().observation.point?.zone)
        assertFalse(noBoundary.controller.state.value.allInsideAllowed)

        // Excess selection -> negative signed discrepancy (-1) blocks allInsideAllowed.
        val excess = newHarness(boundary = true)
        excess.stageAndLaunch(listOf(t1, t2), expectedCount = 1)
        assertEquals(-1, excess.controller.state.value.signedCountDiscrepancy)
        excess.clock.advanceBoth(1_000L)
        excess.radio.emit(RadioTransportEvent.Connected("tok-b", "c1", mac1, true, rx1, excess.clock.wallMs, excess.clock.monoMs))
        for ((idx, id) in listOf(t1, t2).withIndex()) {
            excess.radio.emit(
                RadioTransportEvent.PacketReceived(
                    "tok-b", "c1", mac1, idx.toLong() + 1L, id, PacketKind.POSITION,
                    TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                    gpsFixTimeSec = excess.clock.wallMs / 1000L, receivedAtUtc = excess.clock.wallMs,
                    elapsedMs = excess.clock.monoMs, isLiveSessionCallback = true,
                ),
            )
        }
        assertFalse(excess.controller.state.value.allInsideAllowed)

        // Speed hint on staged tag records UI hint ONLY — NEVER launches!
        val hint = newHarness(boundary = true)
        val stageAt = hint.clock.wallMs
        hint.controller.applyAuthorizedAction(
            FlightAction("s", "wave-01", "H01", stageAt, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1),
            atUtc = stageAt,
        ).join()
        hint.clock.advanceBoth(1_000L)
        hint.radio.emit(RadioTransportEvent.Connected("tok-h", "c1", mac1, true, rx1, hint.clock.wallMs, hint.clock.monoMs))
        hint.radio.emit(
            RadioTransportEvent.PacketReceived(
                "tok-h", "c1", mac1, 1L, t1, PacketKind.POSITION,
                TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                gpsFixTimeSec = hint.clock.wallMs / 1000L, groundSpeedMps = 18.0,
                receivedAtUtc = hint.clock.wallMs, elapsedMs = hint.clock.monoMs, isLiveSessionCallback = true,
            ),
        )
        assertTrue(hint.controller.state.value.snapshot!!.open.isEmpty())
        assertEquals(setOf(t1), hint.controller.state.value.snapshot!!.staged)
        assertEquals(18.0, hint.controller.state.value.speedHints[t1]!!.speedMps, 1e-6)

        // Explicit operator replacement accepts new receiver node & address.
        assertTrue(
            hint.controller.replaceExpectedReceiver(
                ReceiverBinding("!0000f009", "11:22:33:44:55:66", requireBonded = true),
                operatorId = "OP1",
                reason = "Primary Pocket V3 battery swap",
            ).join(),
        )
        hint.clock.advanceBoth(1_000L)
        hint.radio.emit(RadioTransportEvent.Connected("tok-rep", "c2", "11:22:33:44:55:66", true, "!0000f009", hint.clock.wallMs, hint.clock.monoMs))
        assertEquals(ReceiverState.VERIFIED_REPLACEMENT, hint.controller.state.value.verification.receiverState)
    }
}
