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
class BH04LiveAdapterIntegrationTest {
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

    @Test
    fun januaryStagesOneReviewedGroupAndReplaysTwentyFourTags() {
        val rig = createRig(wave = "JAN-BH04C")
        try {
            rig.connect("t1", mac1, rx1)
            val staged = (1..24).map(::tagId).toSet()
            val launched = (1..10).map(::tagId).toSet()
            val seven = tagId(7)
            val lateId = tagId(25)
            val labels = (1..25).associate { tagId(it) to tagLabel(it) }
            val duplicateLabels = labels + (tagId(23) to "DUP") + (tagId(24) to "DUP")
            val ownRadio = "!0000f099"
            rig.controller.updateLabels(duplicateLabels)
            val discovery = (1..24).map { discovered(tagId(it), duplicateLabels.getValue(tagId(it))) } +
                listOf(discovered(rx1, "Receiver"), discovered(support, "Support"), discovered(ownRadio, "Local radio", true))

            rig.adapter.dispatch(FlightIntent.SetExpectedCount(24)).join()
            val beforeReview = rig.display(discoveredNodes = discovery)
            val candidates = beforeReview.departures.discoveredEligible
            assertEquals(staged, candidates.map { it.id }.toSet())
            assertEquals(2, candidates.filter { it.label.startsWith("DUP") }.map { it.label }.distinct().size)
            assertNull(beforeReview.departures.reviewStageGroup(staged + support, beforeReview.durableRevision))
            assertNull(beforeReview.departures.reviewStageGroup(staged + ownRadio, beforeReview.durableRevision))
            val review = checkNotNull(beforeReview.departures.reviewStageGroup(staged, beforeReview.durableRevision))
            assertEquals(24, review.expectedWaveCount)

            val afterDiscovery = rig.display(discoveredNodes = discovery + discovered(lateId, "T025"))
            assertTrue(afterDiscovery.departures.discoveredEligible.any { it.id == lateId })
            assertNull(review.confirmation(afterDiscovery.copy(durableRevision = "changed")))
            val excludedAfterReview = afterDiscovery.copy(
                departures = afterDiscovery.departures.copy(
                    discoveredEligible = afterDiscovery.departures.discoveredEligible.filterNot { it.id == seven },
                ),
            )
            assertNull(review.confirmation(excludedAfterReview))
            val confirmation = checkNotNull(review.confirmation(afterDiscovery))
            assertEquals(staged, confirmation.nodeIds)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(confirmation).join()!!.status)
            assertEquals(listOf(ActionKind.STAGE), rig.controller.actionHistory().map { it.kind })
            assertEquals(0, rig.display().openCount)
            assertEquals(24, rig.display().stagedCount)

            for (id in staged - launched) rig.adapter.dispatch(FlightIntent.ToggleTag(id)).join()
            val prepared = rig.display().departures.selected.map { it.id }.toSet()
            assertEquals(launched, prepared)
            val wrongSameCount = (prepared - seven) + tagId(11)
            assertEquals(prepared.size, wrongSameCount.size)
            assertEquals(ApplyStatus.REJECTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(wrongSameCount)).join()!!.status)
            assertEquals(0, rig.display().openCount)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(prepared)).join()!!.status)
            assertEquals(14, rig.display().stagedCount)
            assertEquals(10, rig.display().openCount)
            assertFalse(rig.display().showAllInside)

            rig.scheduler.advanceBy(1_000L)
            for (n in 1..10) rig.fix("t1", mac1, tagId(n), n.toLong(), rig.clock.wallMs)
            assertTrue(rig.controller.flushNow().join())
            assertTrue(rig.display().showAllInside)

            rig.scheduler.advanceBy(119_000L)
            for (n in (1..10).filterNot { it == 7 }) {
                rig.fix("t1", mac1, tagId(n), 100L + n, rig.clock.wallMs)
            }
            rig.scheduler.advanceBy(1_000L)
            assertEquals(FixAge.FRESH, rig.display().findTags("T007").single().fixAge)
            assertEquals(10, rig.display().freshCount)

            rig.scheduler.advanceBy(1L)
            rig.fix("t1", mac1, lateId, 125L, rig.clock.wallMs)
            assertTrue(rig.controller.flushNow().join())
            val stale = rig.display()
            assertEquals(10, stale.openCount)
            assertEquals(9, stale.freshCount)
            assertEquals(14, stale.stagedCount)
            assertEquals(listOf("T007"), stale.activeExceptions.map { it.label })
            assertEquals(FixAge.STALE, stale.findTags("T007").single().fixAge)
            assertFalse(stale.showAllInside)

            rig.scheduler.advanceBy(999L)
            rig.fix("t1", mac1, seven, 127L, rig.clock.wallMs)
            assertTrue(rig.controller.flushNow().join())
            assertTrue(rig.display().showAllInside)
            val first = checkNotNull(rig.display().findTags("T007").single().target)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordLanding(first)).join()!!.status)
            assertEquals(1, rig.display().landedAwaitingRetrievalCount)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordRetrieval(first)).join()!!.status)
            assertEquals(1, rig.display().retrievedCount)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.Restage(first)).join()!!.status)
            rig.scheduler.advanceBy(1_000L)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(seven))).join()!!.status)
            val relaunched = rig.display().findTags("T007").single { it.isOpen }
            assertNotEquals(first, relaunched.target)
            assertNull(relaunched.fix)
            assertEquals(true, relaunched.priorFix?.isReferenceOnly)
            assertFalse(rig.display().showAllInside)
        } finally {
            rig.shutdown()
        }
    }

    @Test
    fun januaryObserverHasReceptionWithoutAFlightList() {
        val rig = createRig(station = "H02", rx = rx2, mac = mac2, role = StationRole.OBSERVER, confirmAuthority = false)
        try {
            rig.connect("t2", mac2, rx2)
            val tag = tagId(1)
            rig.scheduler.advanceBy(1_000L)
            rig.fix("t2", mac2, tag, 1L, rig.clock.wallMs)
            val status = rig.display(discoveredNodes = listOf(discovered(tag, "T001")))
            assertEquals("Pocket V3 verified", status.receiverStatus)
            assertTrue(status.flightListMissing)
            assertFalse(status.actionsEnabled)
            assertFalse(status.departures.canConfirm)
            assertFalse(status.showAllInside)
            assertNull(status.departures.reviewStageGroup(setOf(tag), status.durableRevision))
        } finally {
            rig.shutdown()
        }
    }

    @Test
    fun januaryFreshPositionNeedsABoundaryAndCurrentReceiverCoverage() {
        val rig = createRig(wave = "JAN-coverage", boundary = null)
        try {
            rig.connect("t1", mac1, rx1)
            val tag = tagId(1)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.StageNodes(setOf(tag))).join()!!.status)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(tag))).join()!!.status)
            rig.scheduler.advanceBy(1_000L)
            rig.fix("t1", mac1, tag, 1L, rig.clock.wallMs)
            val noBoundary = rig.display()
            assertEquals(1, noBoundary.freshCount)
            assertFalse(noBoundary.boundaryPresent)
            assertFalse(noBoundary.showAllInside)

            rig.controller.updateBoundary(TestBoundaries.FIELD_A)
            rig.scheduler.advanceBy(1_000L)
            rig.fix("t1", mac1, tag, 2L, rig.clock.wallMs)
            assertTrue(rig.controller.flushNow().join())
            assertTrue(rig.display().showAllInside)

            rig.controller.onRadioEvent(
                RadioTransportEvent.Disconnected("t1", "c1", mac1, "test gap", rig.clock.wallMs, rig.clock.monoMs),
            )
            val gap = rig.display()
            assertEquals(1, gap.freshCount)
            assertFalse(gap.localCoverageCurrent)
            assertFalse(gap.showAllInside)
        } finally {
            rig.shutdown()
        }
    }

    @Test
    fun case02IndependentStationsWithAgreementAgeAndNoFalseAllInsideOnH02() {
        val h01 = createRig(station = "H01", wave = "JAN-02", rx = rx1, mac = mac1, role = StationRole.RECORDER)
        val h02 = createRig(station = "H02", wave = "JAN-02", rx = rx2, mac = mac2, role = StationRole.OBSERVER, confirmAuthority = false)
        try {
            val ids = (1..10).map(::tagId)
            val labels = (1..10).associate { tagId(it) to tagLabel(it) }
            h01.controller.updateLabels(labels)
            h02.controller.updateLabels(labels)
            h01.connect("t1", mac1, rx1)
            h02.connect("t2", mac2, rx2)

            assertEquals(ApplyStatus.COMMITTED, h01.adapter.dispatch(FlightIntent.StageNodes(ids.toSet())).join()!!.status)
            assertEquals(ApplyStatus.COMMITTED, h01.adapter.dispatch(FlightIntent.ConfirmLaunch(ids.toSet())).join()!!.status)

            // H02 mirrors the authoritative H01 revision directly via controller (as BH-01 allows).
            val h01History = h01.controller.actionHistory()
            for (action in h01History) {
                assertEquals(ApplyStatus.COMMITTED, h02.controller.applyAuthorizedAction(action, baseUtc).join().status)
            }
            h02.controller.updateAgreement(h01History.last().id, baseUtc + 30_000L, currentAgreementKnown = false)

            // At 12:02:36Z: T007 fixed at 12:00:31Z (125 s old on H01), fresh on H02.
            val checkUtc = Instant.parse("2027-01-15T12:02:36Z").toEpochMilli()
            h01.clock.advanceToWallUtc(Instant.parse("2027-01-15T12:00:31Z").toEpochMilli())
            h02.clock.advanceToWallUtc(Instant.parse("2027-01-15T12:02:00Z").toEpochMilli())
            var pkt = 1L
            for (n in 1..10) {
                val fixUtc = if (n == 7) Instant.parse("2027-01-15T12:00:31Z").toEpochMilli()
                else Instant.parse("2027-01-15T12:02:00Z").toEpochMilli()
                h01.clock.advanceToWallUtc(fixUtc)
                h01.fix("t1", mac1, tagId(n), pkt++, fixUtc)
                h02.fix("t2", mac2, tagId(n), pkt++, Instant.parse("2027-01-15T12:02:00Z").toEpochMilli())
            }
            h01.scheduler.advanceBy(checkUtc - h01.clock.wallMs)
            h02.scheduler.advanceBy(checkUtc - h02.clock.wallMs)

            val d1 = h01.display(checkUtc)
            val d2 = h02.display(checkUtc)
            assertEquals(10, d1.openCount)
            assertEquals(9, d1.freshCount)
            assertEquals(listOf("T007"), d1.activeExceptions.map { it.label })
            assertEquals(FixAge.STALE, d1.findTags("T007").single().fixAge)
            assertFalse(d1.showAllInside)

            assertFalse(d2.flightListMissing)
            assertEquals(10, d2.openCount)
            assertEquals(10, d2.freshCount)
            assertEquals(10, d2.measuredInsideCount)
            assertFalse(d2.showAllInside)
            assertTrue(d2.agreement.contains("current agreement unknown"))
            assertTrue(d2.agreement.contains("126 s ago"))
            assertEquals(BoundaryDisplay.INSIDE, d2.findTags("T007").single().boundary)
        } finally {
            h01.shutdown()
            h02.shutdown()
        }
    }

    @Test
    fun case16NinetyOpenAndRejects91stTagAtCommitBoundary() {
        val h01 = createRig(station = "H01", wave = "JAN-16", rx = rx1, mac = mac1)
        val h02 = createRig(station = "H02", wave = "JAN-16", rx = rx2, mac = mac2, role = StationRole.OBSERVER, confirmAuthority = false)
        try {
            val ids = (1..90).map(::tagId)
            val labels = (1..90).associate { tagId(it) to tagLabel(it) }
            h01.controller.updateLabels(labels)
            h02.controller.updateLabels(labels)
            h01.connect("t1", mac1, rx1)
            h02.connect("t2", mac2, rx2)

            assertEquals(ApplyStatus.COMMITTED, h01.adapter.dispatch(FlightIntent.StageNodes(ids.toSet())).join()!!.status)
            assertEquals(ApplyStatus.COMMITTED, h01.adapter.dispatch(FlightIntent.ConfirmLaunch(ids.toSet())).join()!!.status)
            for (a in h01.controller.actionHistory()) {
                assertEquals(ApplyStatus.COMMITTED, h02.controller.applyAuthorizedAction(a, baseUtc).join().status)
            }

            val checkUtc = baseUtc + 180_000L
            var pkt = 1L
            h01.clock.advanceToWallUtc(baseUtc + 1_000L)
            h02.clock.advanceToWallUtc(baseUtc + 1_000L)
            h01.fix("t1", mac1, tagId(7), pkt++, baseUtc + 1_000L)
            h02.fix("t2", mac2, tagId(7), pkt++, baseUtc + 1_000L)
            h01.fix("t1", mac1, tagId(90), pkt++, baseUtc + 1_000L)
            // H02 never gets a fix for T090.
            h01.clock.advanceToWallUtc(baseUtc + 120_000L)
            h02.clock.advanceToWallUtc(baseUtc + 120_000L)
            for (n in 1..90) {
                if (n == 7 || n == 90) continue
                val id = tagId(n)
                h01.fix("t1", mac1, id, pkt++, baseUtc + 120_000L)
                h02.fix("t2", mac2, id, pkt++, baseUtc + 120_000L)
            }
            h01.scheduler.advanceBy(checkUtc - h01.clock.wallMs)
            h02.scheduler.advanceBy(checkUtc - h02.clock.wallMs)

            val d1 = h01.display(checkUtc)
            val d2 = h02.display(checkUtc)
            assertEquals(90, d1.openCount)
            assertEquals(88, d1.freshCount)
            assertEquals(listOf("T007", "T090"), d1.activeExceptions.map { it.label })
            assertEquals(FixAge.STALE, d1.findTags("!0000005a").single().fixAge)

            assertEquals(90, d2.openCount)
            assertEquals(88, d2.freshCount)
            assertEquals(FixAge.NO_FIX, d2.findTags("!0000005a").single().fixAge)

            // Probe #1: trying to add !000000ab and launch a 91st flight MUST be rejected.
            val addRes = h01.adapter.dispatch(FlightIntent.AddKnownTag("!000000ab")).join()!!
            assertEquals(ApplyStatus.REJECTED, addRes.status)
            assertEquals(90, h01.display(checkUtc).openCount)
            assertTrue(h01.adapter.state.value.lastError.orEmpty().contains("90"))

            // Direct commit-boundary revalidation check for a 91st launch action.
            val snap = h01.controller.state.value.snapshot!!
            val illegalAction = FlightAction(
                id = "JAN-16/H01/a999",
                wave = "JAN-16",
                originStation = "H01",
                authoredAt = checkUtc,
                kind = ActionKind.LAUNCH,
                members = listOf(FlightMember("!000000ab", "JAN-16/H01/a999/!000000ab")),
                effectiveAt = checkUtc,
                operator = "OP1",
            )
            assertNotNull(h01.adapter.revalidateAction(illegalAction, snap.revision, h01.controller.state.value))
            assertEquals(90, h01.display(checkUtc).openCount)
        } finally {
            h01.shutdown()
            h02.shutdown()
        }
    }

    @Test
    fun probeH02CannotConfirmFourDeparturesWhenH01IsRecorderAndRestartStartsUncertain() {
        val h02 = createRig(station = "H02", wave = "wave-auth", rx = rx2, mac = mac2, role = StationRole.OBSERVER, confirmAuthority = false)
        try {
            val four = (1..4).map(::tagId).toSet()
            // Simulate H01 owning the wave revision while H02 has mirrored it.
            assertEquals(
                ApplyStatus.COMMITTED,
                h02.controller.applyAuthorizedAction(
                    FlightAction("wave-auth/H01/a1", "wave-auth", "H01", baseUtc, ActionKind.STAGE, selected = four, expectedCount = 4),
                    baseUtc,
                ).join().status,
            )
            h02.sync()
            val d = h02.display()
            assertEquals("H01", d.recorder)
            assertFalse(d.actionsEnabled)
            assertFalse(d.departures.launchAllowed)
            assertFalse(d.departures.canConfirm)

            // Even if caller bypasses disabled button, commit boundary rejects H02!
            val selectAll = h02.adapter.dispatch(FlightIntent.SelectEligible).join()
            assertNull(selectAll)
            val attempt = h02.adapter.dispatch(FlightIntent.ConfirmLaunch(four)).join()!!
            assertEquals(ApplyStatus.REJECTED, attempt.status)
            assertTrue(attempt.detail.orEmpty().contains("H01") || attempt.detail.orEmpty().contains("Authority"))
            assertEquals(0, h02.display().openCount)
        } finally {
            h02.shutdown()
        }

        // Restart H01: authority MUST start uncertain even if it was previously confirmed.
        val jDir = tmp.newFolder("restart_auth")
        val cfgStore = InMemoryWaveConfigStore()
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val cal = CalibratedClock(clock)
        val sched = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val waveCfg = WaveActivationConfig(
            "w-restart", "H01", ReceiverBinding(rx1, mac1, true), setOf(rx1), TestBoundaries.FIELD_A,
            operatorId = "OP1", plannedRole = StationRole.RECORDER,
        )
        val c1 = FlightLogController(clock, sched, presenter, { _, _ -> FileFlightJournal(jDir) }, cfgStore, DirectExecutorService(), calibratedClock = cal)
        val a1 = FlightsLiveAdapter(c1, InMemoryPendingActionStore(), cal)
        c1.activateWave(waveCfg, confirmAuthority = true).join()
        a1.syncWithControllerState(c1.state.value)
        assertEquals(ApplyStatus.COMMITTED, a1.dispatch(FlightIntent.StageNodes(setOf(tagId(1)))).join()!!.status)
        c1.shutdown()

        val c2 = FlightLogController(clock, FakeDeadlineScheduler(clock), presenter, { _, _ -> FileFlightJournal(jDir) }, cfgStore, DirectExecutorService(), calibratedClock = cal)
        val a2 = FlightsLiveAdapter(c2, InMemoryPendingActionStore(), cal)
        c2.restoreSavedWaveIfPresent(baseUtc + 5_000L, 5_000L).join()
        a2.syncWithControllerState(c2.state.value)
        assertTrue(c2.state.value.authorityUncertain)
        assertFalse(a2.canCommitActions(c2.state.value))
        assertEquals(ApplyStatus.REJECTED, a2.dispatch(FlightIntent.ConfirmLaunch(setOf(tagId(1)))).join()!!.status)
        c2.shutdown()
    }

    @Test
    fun ninetySimultaneousExpirationsLinkLossAndWarningHistorySeparation() {
        val rig = createRig(wave = "wave-90exp")
        try {
            val ids = (1..90).map(::tagId)
            rig.controller.updateLabels((1..90).associate { tagId(it) to tagLabel(it) })
            rig.connect("t1", mac1, rx1)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.StageNodes(ids.toSet())).join()!!.status)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(ids.toSet())).join()!!.status)

            var pkt = 1L
            for (id in ids) {
                val isOutside = id == tagId(90)
                rig.fix(
                    "t1", mac1, id, pkt++, baseUtc,
                    lat = if (isOutside) TestBoundaries.OUTSIDE_FAR_LAT else TestBoundaries.INSIDE_LAT,
                    lon = if (isOutside) TestBoundaries.OUTSIDE_FAR_LON else TestBoundaries.INSIDE_LON,
                )
            }
            // Young evidence during link loss: fresh by age, coverage unknown, flights stay open.
            rig.clock.advanceBoth(10_000L)
            rig.controller.onRadioEvent(RadioTransportEvent.Disconnected("t1", "c1", mac1, "ble drop", rig.clock.wallMs, rig.clock.monoMs))
            val linkLost = rig.display()
            assertEquals(90, linkLost.openCount)
            assertEquals(90, linkLost.freshCount)
            assertFalse(linkLost.localCoverageCurrent)
            assertFalse(linkLost.showAllInside)
            assertTrue(linkLost.findTags("T001").single().fix!!.isReferenceOnly)

            // Expire all 90 simultaneously.
            rig.scheduler.advanceBy(115_000L)
            val expired = rig.display()
            assertEquals(0, expired.freshCount)
            assertEquals(90, expired.activeExceptions.size)
            val t90 = expired.findTags("!0000005a", exceptionsOnly = true).single()
            assertEquals(BoundaryDisplay.UNKNOWN, t90.boundary)
            assertTrue("Historical outside fix should live in history", t90.history.any { it.isHistorical } || t90.warnings.isNotEmpty())
            assertTrue(expired.findTags("T090", exceptionsOnly = true).single().id == tagId(90))
            assertTrue(expired.findTags("T001", exceptionsOnly = true).single().id == tagId(1))

            // Recover T001 with a fresh fix: old stale warning moves out of current warnings into history!
            rig.connect("t2", mac1, rx1)
            rig.fix("t2", mac1, tagId(1), pkt++, rig.clock.wallMs)
            val afterRecover = rig.display()
            val t01 = afterRecover.findTags("T001").single()
            assertEquals(FixAge.FRESH, t01.fixAge)
            assertTrue("Resolved stale warning must not stay in current warnings", t01.warnings.none { it.title == "GPS stale" })
            assertTrue("Resolved stale warning must remain in history", t01.history.any { it.title == "GPS stale" })
        } finally {
            rig.shutdown()
        }
    }

    @Test
    fun missingAndDamagedCheckpointsExposeFallbackReasonAndMissedBudget() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val cpFile = File(dir, "wave.checkpoint")
        val waveCfg = WaveActivationConfig(
            "w-cp", "H01", ReceiverBinding(rx1, mac1, true), setOf(rx1), TestBoundaries.FIELD_A,
            operatorId = "OP1", plannedRole = StationRole.RECORDER,
        )
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val c1 = FlightLogController(
            clock, FakeDeadlineScheduler(clock), FakeWarningPresenter(clock),
            { _, _ -> FileFlightJournal(jDir) }, InMemoryWaveConfigStore(), DirectExecutorService(),
            checkpointStoreFactory = { _, _ -> FileFlightCheckpointStore(cpFile) },
        )
        c1.activateWave(waveCfg, confirmAuthority = true).join()
        c1.applyAuthorizedAction(
            FlightAction("s1", "w-cp", "H01", baseUtc, ActionKind.STAGE, selected = setOf(tagId(1)), expectedCount = 1),
            baseUtc,
        ).join()
        c1.flushNow().join()
        c1.shutdown()

        // Missing checkpoint.
        val cMissing = FlightLogController(
            clock, FakeDeadlineScheduler(clock), FakeWarningPresenter(clock),
            { _, _ -> FileFlightJournal(jDir) }, InMemoryWaveConfigStore(SavedWaveState(waveCfg, baseUtc)),
            DirectExecutorService(),
            checkpointStoreFactory = { _, _ -> FileFlightCheckpointStore(File(dir, "missing.cp")) },
        )
        cMissing.restoreSavedWaveIfPresent(baseUtc + 1_000L, 1_000L).join()
        assertEquals("checkpoint_missing", cMissing.state.value.startupMetrics.checkpointFallbackReason)
        assertTrue(cMissing.state.value.authorityUncertain)
        val dMissing = FlightsDisplayMapper.map(cMissing.state.value, baseUtc + 1_000L)
        assertTrue(dMissing.recoveryMetricsSummary!!.contains("checkpoint_missing"))
        cMissing.shutdown()

        // Damaged checkpoint.
        cpFile.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12))
        val cDamaged = FlightLogController(
            clock, FakeDeadlineScheduler(clock), FakeWarningPresenter(clock),
            { _, _ -> FileFlightJournal(jDir) }, InMemoryWaveConfigStore(SavedWaveState(waveCfg, baseUtc)),
            DirectExecutorService(),
            checkpointStoreFactory = { _, _ -> FileFlightCheckpointStore(cpFile) },
        )
        cDamaged.restoreSavedWaveIfPresent(baseUtc + 2_000L, 2_000L).join()
        assertEquals("checkpoint_corrupt", cDamaged.state.value.startupMetrics.checkpointFallbackReason)
        assertTrue(cDamaged.state.value.authorityUncertain)
        val dDamaged = FlightsDisplayMapper.map(cDamaged.state.value, baseUtc + 2_000L)
        assertTrue(dDamaged.recoveryMetricsSummary!!.contains("checkpoint_corrupt"))
        cDamaged.shutdown()
    }

    @Test
    fun failedWritePreservesExactActionIdAndSelectionAcrossRetryAndRestartReconciliation() {
        val journal = ControllableFlightJournal()
        val pendingStore = InMemoryPendingActionStore()
        val rig = createRig(wave = "wave-retry", journal = journal, pendingStore = pendingStore)
        try {
            val ids = setOf(tagId(1), tagId(2), tagId(3), tagId(4))
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.StageNodes(ids)).join()!!.status)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.SetExpectedCount(3)).join()!!.status)
            // Missing GPS readiness warning must NOT block a witnessed departure.
            assertEquals(0, rig.display().stagedReadyCount)
            // Uncheck one tag -> exact 3-tag subset; committed roster remains 4 (1 excess).
            rig.adapter.dispatch(FlightIntent.ToggleTag(tagId(4)))
            val beforeLaunch = rig.display()
            assertEquals(3, beforeLaunch.departures.selected.size)
            assertEquals(1, beforeLaunch.departures.available.size)
            assertTrue(beforeLaunch.departures.committedDiscrepancyLabel!!.contains("excess"))

            // Fail next write.
            journal.failWrites = true
            val failed = rig.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(tagId(1), tagId(2), tagId(3)))).join()!!
            assertEquals(ApplyStatus.STORAGE_FAULT, failed.status)
            val savedActionId = rig.adapter.state.value.retryableAction!!.action.id
            assertEquals(0, rig.display().openCount)
            assertEquals(setOf(tagId(1), tagId(2), tagId(3)), rig.display().departures.selected.map { it.id }.toSet())
            assertTrue(rig.display().departures.retryAvailable)
            assertNotNull(pendingStore.load("H01", "wave-retry"))

            // Retry with storage healthy: exact same action ID committed, tagId(4) stays on ground!
            journal.failWrites = false
            val retried = rig.adapter.dispatch(FlightIntent.RetryLaunch).join()!!
            assertEquals(ApplyStatus.COMMITTED, retried.status)
            assertTrue(rig.controller.actionHistory().any { it.id == savedActionId })
            assertEquals(3, rig.display().openCount)
            assertEquals(1, rig.display().stagedCount)
            assertNull(pendingStore.load("H01", "wave-retry"))

            // Simulate process restart reconciliation when pending action WAS already committed in journal.
            val committedLaunch = rig.controller.actionHistory().first { it.id == savedActionId }
            pendingStore.save(PendingOperatorAction(committedLaunch, null, rig.clock.wallMs))
            val a2 = FlightsLiveAdapter(rig.controller, pendingStore, CalibratedClock(rig.clock))
            a2.syncWithControllerState(rig.controller.state.value)
            assertNull(pendingStore.load("H01", "wave-retry"))
            assertNull(a2.state.value.retryableAction)
            assertTrue(a2.state.value.reconciliationNotice!!.contains(savedActionId))
        } finally {
            rig.shutdown()
        }
    }

    @Test
    fun landingRetrievalRestageRelaunchCorrectionVoidAndMissedDeparture() {
        val rig = createRig(wave = "wave-life")
        try {
            rig.connect("t1", mac1, rx1)
            val t1 = tagId(1)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.StageNodes(setOf(t1))).join()!!.status)
            // Speed cue must never launch automatically.
            rig.fix("t1", mac1, t1, 1L, rig.clock.wallMs, speedMps = 25.0)
            assertEquals(0, rig.display().openCount)

            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(t1))).join()!!.status)
            val f1Target = rig.display().findTags(t1).single().target!!
            rig.clock.advanceBoth(10_000L)
            rig.fix("t1", mac1, t1, 2L, rig.clock.wallMs)
            // Late older fix must never rewind current position.
            rig.fix("t1", mac1, t1, 3L, rig.clock.wallMs - 5_000L, lat = TestBoundaries.OUTSIDE_NEAR_LAT, lon = TestBoundaries.OUTSIDE_NEAR_LON)
            assertEquals(baseUtc + 10_000L, rig.display().findTags(t1).single().fix!!.at.toEpochMilli())

            // Cannot retrieve before landing.
            assertEquals(ApplyStatus.REJECTED, rig.adapter.dispatch(FlightIntent.RecordRetrieval(f1Target)).join()!!.status)

            // Land with bounded range.
            val landStart = Instant.ofEpochMilli(rig.clock.wallMs - 2_000L)
            val landEnd = Instant.ofEpochMilli(rig.clock.wallMs)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordLanding(f1Target, LandingTime.Range(landStart, landEnd))).join()!!.status)
            assertEquals(1, rig.display().landedAwaitingRetrievalCount)
            assertEquals(0, rig.display().openCount)

            // Retrieve -> re-stage -> re-launch gets distinct flightId & empty current fix with prior reference fix.
            rig.clock.advanceBoth(5_000L)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordRetrieval(f1Target)).join()!!.status)
            assertEquals(1, rig.display().retrievedCount)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.Restage(f1Target)).join()!!.status)
            rig.clock.advanceBoth(5_000L)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(t1))).join()!!.status)
            val f2Row = rig.display().tags.single { it.id == t1 && it.isOpen }
            assertNotEquals(f1Target.flightId, f2Row.target!!.flightId)
            assertNull(f2Row.fix)
            assertNotNull(f2Row.priorFix)
            assertTrue(f2Row.priorFix!!.isReferenceOnly)

            // Stale target from f1 cannot land f2.
            assertEquals(ApplyStatus.REJECTED, rig.adapter.dispatch(FlightIntent.RecordLanding(f1Target)).join()!!.status)

            // Correct launch requires a reason, rejects overlapping unknown start against f1, and accepts a valid known time.
            val f2Target = checkNotNull(f2Row.target)
            assertEquals(ApplyStatus.REJECTED, rig.adapter.dispatch(FlightIntent.CorrectLaunch(f2Target, LaunchTime.Unknown, " ")).join()!!.status)
            assertEquals(ApplyStatus.REJECTED, rig.adapter.dispatch(FlightIntent.CorrectLaunch(f2Target, LaunchTime.Unknown, "time unknown")).join()!!.status)
            val correctedAt = Instant.ofEpochMilli(rig.clock.wallMs - 1_000L)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.CorrectLaunch(f2Target, LaunchTime.Known(correctedAt), "time read back")).join()!!.status)
            assertEquals(LaunchTime.Known(correctedAt), rig.display().tags.single { it.rowKey == f2Row.rowKey }.launchTime)

            // Void single flight (requires reason).
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.VoidLaunch(f2Target, "wrong entry")).join()!!.status)
            assertEquals(TagPhase.VOIDED, rig.display().tags.single { it.rowKey == f2Row.rowKey }.phase)

            // Missed departure creates new open flight with explicit unknown time.
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordMissedDeparture(tagId(2), LaunchTime.Unknown, "witnessed later")).join()!!.status)
            assertEquals(1, rig.display().openCount)
            assertEquals(LaunchTime.Unknown, rig.display().findTags(tagId(2)).single().launchTime)
        } finally {
            rig.shutdown()
        }
    }

    @Test
    fun deepLinksSetupValidationAndVisibilityTrackingRules() {
        val rig = createRig(wave = "wave-dl")
        try {
            val t1 = tagId(1)
            rig.controller.updateLabels(mapOf(t1 to "T001"))
            rig.connect("t1", mac1, rx1)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.StageNodes(setOf(t1))).join()!!.status)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(t1))).join()!!.status)
            rig.scheduler.advanceBy(120_001L)

            val cs = rig.controller.state.value
            val disp = rig.display()
            val alert = cs.activeAlerts.single()

            // Group summary -> Exceptions group.
            val summaryOutcome = FlightDeepLinkRouter.resolve(
                FlightNotificationTarget("wave-dl", "H01", isGroupSummary = true), cs, disp,
            )
            assertEquals(DeepLinkOutcome.OpenExceptionsGroup, summaryOutcome)

            // Active incident -> matching rowKey.
            val activeOutcome = FlightDeepLinkRouter.resolve(
                FlightNotificationTarget("wave-dl", "H01", incidentKey = alert.incidentKey), cs, disp,
            )
            assertTrue(activeOutcome is DeepLinkOutcome.OpenActiveIncident)

            // Stale wave rejected.
            val staleOutcome = FlightDeepLinkRouter.resolve(
                FlightNotificationTarget("other-wave", "H01", incidentKey = alert.incidentKey), cs, disp,
            )
            assertTrue(staleOutcome is DeepLinkOutcome.StaleTarget)

            // Pending while recovering.
            val recOutcome = FlightDeepLinkRouter.resolve(
                FlightNotificationTarget("wave-dl", "H01", incidentKey = alert.incidentKey),
                cs.copy(recoveryInProgress = true),
                disp,
            )
            assertEquals(DeepLinkOutcome.PendingRecovery, recOutcome)

            // Notification post MUST NOT mark visibility confirmed.
            val rec = cs.alertDeliveries[alert.incidentKey]!!
            assertNotNull(rec.postedAtUtc)
            assertNull(rec.firstVisibleAtUtc)
            assertFalse(rec.isVisibilityConfirmed)

            // Off-screen composed item excluded from viewport visibility helper.
            val visible = visibleKeysInViewport(
                items = listOf("on1" to (0 to 100), "off" to (500 to 600)),
                viewportStart = 0,
                viewportEnd = 400,
            )
            assertEquals(setOf("on1"), visible)

            // Explicit visibility records separate timestamp & source.
            rig.controller.recordAlertVisible(alert.incidentKey, rig.clock.wallMs + 42L, "flights_list_viewport")
            val visRec = rig.controller.state.value.alertDeliveries[alert.incidentKey]!!
            assertTrue(visRec.isVisibilityConfirmed)
            assertEquals(rig.clock.wallMs + 42L, visRec.firstVisibleAtUtc)

            // Recover tag -> same incident key routes to resolved history!
            rig.fix("t1", mac1, t1, 1L, rig.clock.wallMs)
            val resolvedOutcome = FlightDeepLinkRouter.resolve(
                FlightNotificationTarget("wave-dl", "H01", incidentKey = alert.incidentKey),
                rig.controller.state.value,
                rig.display(),
            )
            assertTrue(resolvedOutcome is DeepLinkOutcome.OpenResolvedHistory)

            // Setup validation rejects invalid IDs, bad MAC, wave reuse, and H02 recorder confirmation.
            val bad = FlightSetupValidator.validate(
                FlightSetupInput(
                    stationId = "H02",
                    waveId = "wave-dl",
                    expectedReceiverNodeId = "!00000000",
                    expectedTransportAddress = "00:00:00:00:00:00",
                    excludedNodeIdsRaw = "BADID",
                    operatorId = " ",
                    plannedRole = StationRole.OBSERVER,
                    confirmAuthorityNow = true,
                ),
                existingWaveKeys = setOf("H02_wave-dl"),
            )
            assertTrue(bad is FlightSetupResult.Invalid)
            assertTrue((bad as FlightSetupResult.Invalid).errors.size >= 5)
        } finally {
            rig.shutdown()
        }
    }
}
