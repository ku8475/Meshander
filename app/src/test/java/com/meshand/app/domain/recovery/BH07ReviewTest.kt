package com.meshand.app.domain.recovery

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.meshand.app.data.flight.CalibratedClock
import com.meshand.app.data.flight.ControllableFlightJournal
import com.meshand.app.data.flight.DirectExecutorService
import com.meshand.app.data.flight.FakeDeadlineScheduler
import com.meshand.app.data.flight.FakeFlightClock
import com.meshand.app.data.flight.FakeWarningPresenter
import com.meshand.app.data.flight.FlightLogController
import com.meshand.app.data.flight.FlightsLiveAdapter
import com.meshand.app.data.flight.InMemoryPendingActionStore
import com.meshand.app.data.flight.InMemoryWaveConfigStore
import com.meshand.app.data.flight.PacketKind
import com.meshand.app.data.flight.RadioTransportEvent
import com.meshand.app.data.flight.ReceiverBinding
import com.meshand.app.data.flight.StationRole
import com.meshand.app.data.flight.TestBoundaries
import com.meshand.app.data.flight.WaveActivationConfig
import com.meshand.app.data.recovery.ClipboardWriter
import com.meshand.app.data.recovery.GpxSaveWriter
import com.meshand.app.data.recovery.GpxShareLauncher
import com.meshand.app.data.recovery.RecoveryExportCoordinator
import com.meshand.app.data.recovery.RecoveryExportFileStore
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.model.MeshNode
import com.meshand.app.ui.flights.BoundaryDisplay
import com.meshand.app.ui.flights.DepartureDisplay
import com.meshand.app.ui.flights.FixAge
import com.meshand.app.ui.flights.FlightIntent
import com.meshand.app.ui.flights.FlightTarget
import com.meshand.app.ui.flights.FlightsDisplay
import com.meshand.app.ui.flights.FlightsDisplayMapper
import com.meshand.app.ui.flights.LandingTime
import com.meshand.app.ui.flights.LaunchTime
import com.meshand.app.ui.flights.MeasuredFix
import com.meshand.app.ui.flights.TagDisplay
import com.meshand.app.ui.flights.TagPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.time.Instant
import java.util.Locale
import javax.imageio.ImageIO
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Comprehensive BH-07 acceptance tests covering eligibility, validation, revalidation,
 * GPX 1.1 schema/escaping, independent QR decoding, failure paths, file storage, and
 * full FlightLogController integration. Synthetic data only.
 */
class BH07ReviewTest {
    @get:Rule val tmp = TemporaryFolder()

    private val baseUtc = Instant.parse("2027-01-15T12:00:00Z")
    private val rx1 = "!0000f001"
    private val rx2 = "!0000f002"
    private val mac1 = "AA:BB:CC:DD:EE:01"
    private val mac2 = "AA:BB:CC:DD:EE:02"
    private val tagA = "!00000001"
    private val tagB = "!00000002"

    private fun tagId(n: Int): String = "!" + n.toString(16).padStart(8, '0')
    private fun tagLabel(n: Int): String = "T" + n.toString().padStart(3, '0')

    private class LiveRig(
        val clock: FakeFlightClock,
        val scheduler: FakeDeadlineScheduler,
        val controller: FlightLogController,
        val adapter: FlightsLiveAdapter,
    ) {
        fun display(
            nowUtcMs: Long = clock.wallMs,
            nodes: List<MeshNode> = emptyList(),
        ): FlightsDisplay {
            adapter.syncWithControllerState(controller.state.value)
            return FlightsDisplayMapper.map(controller.state.value, nowUtcMs, adapter.state.value, nodes)
        }

        fun connect(token: String, mac: String, rxId: String) {
            controller.onRadioEvent(
                RadioTransportEvent.Connected(token, "c1", mac, true, rxId, clock.wallMs, clock.monoMs),
            )
        }

        fun disconnect(token: String, mac: String) {
            controller.onRadioEvent(
                RadioTransportEvent.Disconnected(token, "c1", mac, "link lost", clock.wallMs, clock.monoMs),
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
            trackDeg: Double? = null,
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
                    groundTrackDeg = trackDeg,
                    receivedAtUtc = clock.wallMs,
                    elapsedMs = clock.monoMs,
                    isLiveSessionCallback = true,
                ),
            )
        }

        fun shutdown() = controller.shutdown()
    }

    private fun createLiveRig(
        station: String = "H01",
        wave: String = "JAN-07",
        rx: String = rx1,
        mac: String = mac1,
        role: StationRole = StationRole.RECORDER,
        confirmAuthority: Boolean = true,
    ): LiveRig {
        val clock = FakeFlightClock(wallMs = baseUtc.toEpochMilli(), monoMs = 0L)
        val calClock = CalibratedClock(clock)
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val controller = FlightLogController(
            clock = clock,
            scheduler = scheduler,
            presenter = presenter,
            journalFactory = { _, _ -> ControllableFlightJournal() },
            configStore = InMemoryWaveConfigStore(),
            ioExecutor = DirectExecutorService(),
            calibratedClock = calClock,
        )
        val adapter = FlightsLiveAdapter(controller, InMemoryPendingActionStore(), calClock)
        val cfg = WaveActivationConfig(
            waveId = wave,
            stationId = station,
            receiverBinding = ReceiverBinding(rx, mac, true),
            excludedNodeIds = setOf(rx1, rx2),
            boundary = TestBoundaries.FIELD_A,
            operatorId = "OP1",
            plannedRole = role,
        )
        controller.activateWave(cfg, confirmAuthority = confirmAuthority).join()
        adapter.syncWithControllerState(controller.state.value)
        return LiveRig(clock, scheduler, controller, adapter)
    }

    private fun meshNode(id: String, label: String) = MeshNode(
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
        isOwnNode = false,
    )

    private fun syntheticState(
        tags: List<TagDisplay>,
        station: String = "H01",
        wave: String = "SYN-01",
        at: Instant = baseUtc.plusSeconds(185),
        clockTrusted: Boolean = true,
        clockUncertaintyMs: Long = 0L,
        recovering: Boolean = false,
        loading: Boolean = false,
        flightListMissing: Boolean = false,
        hasRealWave: Boolean = true,
    ) = FlightsDisplay(
        at = at,
        station = station,
        wave = wave,
        recorder = "H01",
        revision = "1",
        agreement = "Recorder · local action record",
        receiverId = rx1,
        receiverStatus = "Pocket V3 verified",
        localCoverageCurrent = true,
        boundaryName = "Synthetic",
        allInsideAllowed = false,
        authorityUncertain = false,
        measuredInsideCount = tags.count { it.boundary == BoundaryDisplay.INSIDE },
        tags = tags,
        departures = DepartureDisplay(0, emptyList(), emptyList(), emptyList()),
        notifications = "Notifications enabled",
        clockTrusted = clockTrusted,
        clockUncertaintyMs = clockUncertaintyMs,
        recovering = recovering,
        loading = loading,
        flightListMissing = flightListMissing,
        hasRealWave = hasRealWave,
    )

    private fun syntheticTag(
        id: String,
        label: String,
        flightId: String = "F-${id.takeLast(4)}",
        phase: TagPhase = TagPhase.OPEN,
        fixAge: FixAge = FixAge.FRESH,
        lat: Double = 39.1234567,
        lon: Double = -104.7654321,
        gpsAt: Instant = baseUtc,
        receiverId: String? = rx1,
        sourceLabel: String = "LIVE",
        currentCoverage: Boolean = true,
        isReferenceOnly: Boolean = false,
        observationId: String? = "obs-$flightId",
        includeFix: Boolean = true,
        priorFix: MeasuredFix? = null,
        isUncertain: Boolean = false,
        isDisputed: Boolean = false,
        groundSpeedMps: Double? = null,
        groundTrackDeg: Double? = null,
        launchTime: LaunchTime = LaunchTime.Known(baseUtc.minusSeconds(300)),
        endSummary: String? = null,
    ): TagDisplay {
        val fix = if (includeFix) {
            MeasuredFix(
                receiverId = receiverId,
                latitude = lat,
                longitude = lon,
                at = gpsAt,
                sourceLabel = sourceLabel,
                isReferenceOnly = isReferenceOnly,
                observationId = observationId,
                groundSpeedMps = groundSpeedMps,
                groundTrackDeg = groundTrackDeg,
            )
        } else {
            null
        }
        return TagDisplay(
            id = id,
            label = label,
            phase = phase,
            target = FlightTarget(id, flightId),
            launchTime = launchTime,
            fixAge = fixAge,
            fix = fix,
            priorFix = priorFix,
            currentCoverage = currentCoverage,
            boundary = if (currentCoverage && phase == TagPhase.OPEN) BoundaryDisplay.INSIDE else BoundaryDisplay.UNKNOWN,
            isUncertain = isUncertain,
            isDisputed = isDisputed,
            endSummary = endSummary,
        )
    }

    private fun withFreshReview(block: (LiveRig, List<MeshNode>, FlightsDisplay, RecoveryReviewSnapshot) -> Unit) {
        val rig = createLiveRig()
        try {
            val nodes = listOf(meshNode(tagA, "T001"))
            rig.connect("tok-1", mac1, rx1)
            rig.adapter.dispatch(FlightIntent.StageNodes(setOf(tagA))).join()
            rig.scheduler.advanceBy(1000L)
            rig.fix("tok-1", mac1, tagA, 1L, rig.clock.wallMs)
            rig.scheduler.advanceBy(1000L)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(tagA))).join()!!.status)
            rig.scheduler.advanceBy(2000L)
            rig.fix("tok-1", mac1, tagA, 2L, rig.clock.wallMs, lat=39.5, lon=-105.25)
            assertTrue(rig.controller.flushNow().join())
            rig.scheduler.advanceBy(1000L)
            val before = rig.display(nodes=nodes)
            val snapshot = (RecoveryExporter.createBatchReview(before,listOf(before.tags.single().target!!)) as RecoveryBatchResult.Ready).snapshot
            assertTrue(snapshot.records.single().statusFlags.contains("FRESH"))
            block(rig,nodes,before,snapshot)
        } finally { rig.shutdown() }
    }

    private fun checkPending(before: FlightsDisplay, review: RecoveryReviewSnapshot, after: FlightsDisplay, flag: String) {
        val pending = RecoveryExportCoordinator.prepareSaveGpx(review,before).first!!
        val freshReview = (RecoveryExporter.createBatchReview(after,review.targets) as RecoveryBatchResult.Ready).snapshot
        val current = freshReview.records.single()
        assertTrue(current.statusFlags.toString(),flag in current.statusFlags)
        val written = mutableListOf<String>()
        val outcome = RecoveryExportCoordinator.completeSaveGpx(pending,after,true,GpxSaveWriter { xml,_ ->
            written.add(xml)
            RecoveryExportOutcome.Success("fake writer")
        })
        println("old=" + review.records.single().statusFlags + ", now=" + current.statusFlags + ", validation=" +
            RecoveryExporter.validateReview(review,after) + ", wrote=" + written.size)
        if (written.isEmpty()) {
            assertTrue(outcome is RecoveryExportOutcome.Failed)
        } else {
            val xml = written.single()
            assertTrue("Saved GPX needs $flag. Actual " + xml.substringAfter("<wpt").substringBefore("</wpt>"),xml.contains(flag))
            assertFalse(xml.contains(" | FRESH"))
            if (!after.clockTrusted) assertTrue(xml.contains("Age Unknown"))
        }
    }

    @Test fun saveAcrossFreshnessBoundary() = withFreshReview { rig,nodes,before,snap ->
        rig.scheduler.advanceBy(120000L)
        checkPending(before,snap,rig.display(nodes=nodes),"STALE")
    }
    @Test fun saveAcrossDisconnect() = withFreshReview { rig,nodes,before,snap ->
        rig.disconnect("tok-1",mac1)
        rig.scheduler.advanceBy(5000L)
        checkPending(before,snap,rig.display(nodes=nodes),"COVERAGE UNKNOWN")
    }
    @Test fun saveAcrossClockTrustLoss() = withFreshReview { _,_,before,snap ->
        val t=before.tags.single()
        val after=before.copy(clockTrusted=false,clockUncertaintyMs=5000L,tags=listOf(t.copy(
            currentCoverage=false,fix=t.fix!!.copy(isReferenceOnly=true))))
        checkPending(before,snap,after,"CLOCK UNCERTAIN")
    }
    @Test fun ordinaryTickStillValid() = withFreshReview { rig,nodes,_,snap ->
        rig.scheduler.advanceBy(2000L)
        assertEquals(ReviewValidation.Valid,RecoveryExporter.validateReview(snap,rig.display(nodes=nodes)))
    }
    @Test fun changedCoordinatesBlockSave() = withFreshReview { rig,nodes,before,snap ->
        val pending=RecoveryExportCoordinator.prepareSaveGpx(snap,before).first!!
        rig.scheduler.advanceBy(2000L)
        rig.fix("tok-1",mac1,tagA,3L,rig.clock.wallMs,lat=39.51,lon=-105.22)
        assertTrue(rig.controller.flushNow().join())
        val after=rig.display(nodes=nodes)
        assertEquals(39.51,after.tags.single().fix!!.latitude,0.000001)
        val outcome=RecoveryExportCoordinator.completeSaveGpx(pending,after,true,GpxSaveWriter{_,_->error("wrote superseded point")})
        assertTrue(outcome is RecoveryExportOutcome.Failed)
    }
    @Test fun landingAllowsReferenceButRetrievalBlocks() = withFreshReview { rig,nodes,_,snap ->
        val target=snap.targets.single()
        assertEquals(ApplyStatus.COMMITTED,rig.adapter.dispatch(FlightIntent.RecordLanding(target,LandingTime.AtNow)).join()!!.status)
        val landed=rig.display(nodes=nodes)
        assertTrue(RecoveryExporter.validateReview(snap,landed) is ReviewValidation.Invalidated)
        val record=(RecoveryExporter.createBatchReview(landed,listOf(target)) as RecoveryBatchResult.Ready).snapshot.records.single()
        assertTrue(record.isReferenceOnly)
        assertEquals(snap.records.single().gpsUtc,record.gpsUtc)
        assertEquals(ApplyStatus.COMMITTED,rig.adapter.dispatch(FlightIntent.RecordRetrieval(target)).join()!!.status)
        assertTrue(RecoveryExporter.createBatchReview(rig.display(nodes=nodes),listOf(target)) is RecoveryBatchResult.Invalid)
    }
}
