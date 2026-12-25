package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FileFlightCheckpointStore
import com.meshand.app.domain.flightlog.FileFlightJournal
import com.meshand.app.domain.flightlog.FlightAction
import com.meshand.app.domain.flightlog.FlightMember
import com.meshand.app.domain.flightlog.FlightObservation
import com.meshand.app.domain.flightlog.FlightPoint
import com.meshand.app.domain.flightlog.MemoryFlightJournal
import com.meshand.app.domain.flightlog.ObservationSource
import com.meshand.app.domain.flightlog.PointZone
import com.meshand.app.domain.flightlog.WarningKind
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.model.MeshNode
import com.meshand.app.ui.flights.BoundaryDisplay
import com.meshand.app.ui.flights.DeepLinkOutcome
import com.meshand.app.ui.flights.FixAge
import com.meshand.app.ui.flights.FlightDeepLinkRouter
import com.meshand.app.ui.flights.FlightIntent
import com.meshand.app.ui.flights.FlightNotificationTarget
import com.meshand.app.ui.flights.FlightSetupInput
import com.meshand.app.ui.flights.FlightSetupResult
import com.meshand.app.ui.flights.FlightSetupValidator
import com.meshand.app.ui.flights.FlightTarget
import com.meshand.app.ui.flights.FlightsDisplay
import com.meshand.app.ui.flights.FlightsDisplayMapper
import com.meshand.app.ui.flights.LandingTime
import com.meshand.app.ui.flights.LaunchTime
import com.meshand.app.ui.flights.TagPhase
import com.meshand.app.ui.flights.visibleKeysInViewport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant

/**
 * BH-04 end-to-end integration tests exercising the real [FlightLogController],
 * [FlightsLiveAdapter], [FlightsDisplayMapper], [FlightSetupValidator],
 * [FlightDeepLinkRouter], and [visibleKeysInViewport] with synthetic injected events.
 */
class BH04CReviewTest {
    @get:Rule val tmp = TemporaryFolder()

    private val baseUtc = Instant.parse("2027-01-15T12:00:00Z").toEpochMilli()
    private val rx1 = "!0000f001"
    private val rx2 = "!0000f002"
    private val support = "!0000f010"
    private val mac1 = "AA:BB:CC:DD:EE:01"
    private val mac2 = "AA:BB:CC:DD:EE:02"

    private fun tagId(n: Int): String = "!" + n.toString(16).padStart(8, '0')
    private fun tagLabel(n: Int): String = "T" + n.toString().padStart(3, '0')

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
        fun display(nowUtcMs: Long = clock.wallMs, discoveredNodes: List<MeshNode> = emptyList()): FlightsDisplay {
            sync()
            return FlightsDisplayMapper.map(controller.state.value, nowUtcMs, adapter.state.value, discoveredNodes)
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
        boundary: GeofenceBoundary? = TestBoundaries.FIELD_A,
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
            ioExecutor = DirectExecutorService(),
            calibratedClock = calClock,
        )
        val adapter = FlightsLiveAdapter(controller, pendingStore, calClock)
        val cfg = WaveActivationConfig(
            waveId = wave,
            stationId = station,
            receiverBinding = ReceiverBinding(rx, mac, true),
            excludedNodeIds = setOf(rx1, rx2, support),
            boundary = boundary,
            operatorId = operator,
            plannedRole = role,
        )
        controller.activateWave(cfg, confirmAuthority = confirmAuthority).join()
        adapter.syncWithControllerState(controller.state.value)
        return Rig(clock, scheduler, presenter, journal, configStore, pendingStore, controller, adapter)
    }

    private fun discovered(id: String, label: String, ownRadio: Boolean = false) = MeshNode(
        id = id.drop(1).toLong(16),
        shortName = label,
        longName = null,
        latitude = null,
        longitude = null,
        altitude = null,
        batteryLevel = null,
        snr = null,
        hopsAway = null,
        lastSeen = null,
        isOwnNode = ownRadio,
    )

    private fun onStation(observer: Boolean = false, block: (Rig) -> Unit) {
        val rig = if (observer) createRig(station="H02",rx=rx2,mac=mac2,role=StationRole.OBSERVER,confirmAuthority=false)
                  else createRig()
        try {
            if (observer) rig.connect("b",mac2,rx2) else rig.connect("a",mac1,rx1)
            block(rig)
        } finally { rig.shutdown() }
    }
    private fun nodes(n: Int) = (1..n).map { discovered(tagId(it),tagLabel(it)) }

    @Test fun exactNinetyAndLateDiscovery() = onStation { r ->
        val shown = r.display(discoveredNodes=nodes(90))
        val ids = (1..90).map(::tagId).toSet()
        val frozen = checkNotNull(shown.departures.reviewStageGroup(ids,shown.durableRevision))
        val changed = r.display(discoveredNodes=nodes(91).reversed())
        val commit = checkNotNull(frozen.confirmation(changed))
        assertEquals(ids,commit.nodeIds)
        assertEquals(ApplyStatus.COMMITTED,r.adapter.dispatch(commit).join()!!.status)
        assertEquals(0,r.display().openCount)
        assertEquals(90,r.display().stagedCount)
        assertEquals(ids,r.controller.actionHistory().single().selected)
    }

    @Test fun ninetyOneNeverSavesAPrefix() = onStation { r ->
        val shown = r.display(discoveredNodes=nodes(91))
        val ids = (1..91).map(::tagId).toSet()
        val command = shown.departures.reviewStageGroup(ids,shown.durableRevision)?.confirmation(shown)
        if (command!=null) assertNotEquals(ApplyStatus.COMMITTED,r.adapter.dispatch(command).join()?.status)
        assertTrue(r.controller.actionHistory().isEmpty())
        assertEquals(0,r.display().stagedCount)
    }

    @Test fun replaceSelectedTagAtSameCountAndChangeExpectedCount() = onStation { r ->
        val before = r.display(discoveredNodes=nodes(2))
        val review = checkNotNull(before.departures.reviewStageGroup(setOf(tagId(1),tagId(2)),before.durableRevision))
        val replaced = r.display(discoveredNodes=nodes(3).drop(1))
        assertNull(review.confirmation(replaced))
        r.adapter.dispatch(FlightIntent.SetExpectedCount(5)).join()
        assertNull(review.confirmation(r.display(discoveredNodes=nodes(2))))
    }

    @Test fun revokedRecorderCannotConfirmStaleReview() = onStation { r ->
        val before = r.display(discoveredNodes=nodes(2))
        val review = checkNotNull(before.departures.reviewStageGroup(setOf(tagId(1)),before.durableRevision))
        val stale = checkNotNull(review.confirmation(before))
        r.controller.confirmAuthority(true)
        assertNull(review.confirmation(r.display(discoveredNodes=nodes(2))))
        assertNotEquals(ApplyStatus.COMMITTED,r.adapter.dispatch(stale).join()?.status)
        assertTrue(r.controller.actionHistory().isEmpty())
    }

    @Test fun configuredSupportCannotEnterByKnownIdOrMixedGroup() = onStation { r ->
        for (blocked in listOf(rx1,rx2,support)) {
            r.adapter.dispatch(FlightIntent.AddKnownTag(blocked)).join()
            r.adapter.dispatch(FlightIntent.StageNodes(setOf(blocked,tagId(1)))).join()
            assertTrue(r.controller.actionHistory().isEmpty())
        }
        r.adapter.dispatch(FlightIntent.AddKnownTag(tagId(1))).join()
        assertEquals(1,r.display().stagedCount)
        assertEquals(0,r.display().openCount)
    }

    @Test fun observerRejectsDirectAttemptsEvenWithLiveGps() = onStation(true) { r ->
        r.scheduler.advanceBy(1000L)
        r.fix("b",mac2,tagId(1),1L,r.clock.wallMs)
        assertTrue(r.controller.flushNow().join())
        r.adapter.dispatch(FlightIntent.StageNodes(setOf(tagId(1)))).join()
        r.adapter.dispatch(FlightIntent.AddKnownTag(tagId(1))).join()
        r.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(tagId(1)))).join()
        val display = r.display(discoveredNodes=nodes(2))
        assertTrue(display.flightListMissing)
        assertFalse(display.showAllInside)
        assertTrue(r.controller.actionHistory().isEmpty())
    }
}
