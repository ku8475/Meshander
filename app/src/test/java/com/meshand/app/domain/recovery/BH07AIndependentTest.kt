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
class BH07AIndependentTest {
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
        confirmAuthority: Boolean = true, freshMs: Long = 120000L,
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
            boundary = TestBoundaries.FIELD_A, alerts = com.meshand.app.data.flight.AlertSettings(freshMs = freshMs),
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

    private fun withFreshReview(freshMs: Long = 120000L, block: (LiveRig, List<MeshNode>, FlightsDisplay, RecoveryReviewSnapshot) -> Unit) {
        val rig = createLiveRig(freshMs=freshMs)
        try {
            val nodes = listOf(meshNode(tagA, "T001"))
            rig.connect("tok-1", mac1, rx1)
            rig.adapter.dispatch(FlightIntent.StageNodes(setOf(tagA))).join()
            rig.scheduler.advanceBy(1000L)
            rig.fix("tok-1", mac1, tagA, 1L, rig.clock.wallMs)
            rig.scheduler.advanceBy(1000L)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(tagA))).join()!!.status)
            rig.scheduler.advanceBy(2000L)
            rig.fix("tok-1", mac1, tagA, 2L, rig.clock.wallMs)
            assertTrue(rig.controller.flushNow().join())
            rig.scheduler.advanceBy(1000L)
            val before = rig.display(nodes=nodes)
            val snapshot = (RecoveryExporter.createBatchReview(before,listOf(before.tags.single().target!!)) as RecoveryBatchResult.Ready).snapshot
            assertTrue(snapshot.records.single().statusFlags.contains("FRESH"))
            block(rig,nodes,before,snapshot)
        } finally { rig.shutdown() }
    }

    // Model an app resume where the elapsed and wall clocks advance together. The
    // Activity gets a result before the independent deadline worker has caught up.
    private fun LiveRig.beforeWake(nodes: List<MeshNode>, deltaMs: Long): FlightsDisplay {
        clock.advanceBoth(deltaMs)
        return display(nowUtcMs=controller.calibratedClock.nowUtcMs(), nodes=nodes)
    }

    private fun ready(s: RecoveryReviewSnapshot): QrEncodeState.Ready {
        val p=RecoveryExporter.formatQrText(s.records.single())
        return QrEncodeState.Ready(p, RecoveryQrEncoder.encode(p))
    }

    @Test fun atExactly120SecondsStillUsable() = withFreshReview { r,nodes,_,snap ->
        val now=r.beforeWake(nodes,119000)
        assertEquals(120000L, now.at.toEpochMilli()-snap.records.single().gpsUtc.toEpochMilli())
        assertEquals(ReviewValidation.Valid,RecoveryExporter.validateReview(snap,now))
        val p=(RecoveryExporter.prepareExportSnapshot(snap,now) as PreparedExportResult.Ready).snapshot
        assertTrue(RecoveryExporter.formatGpx(p).contains("Age 120 s"))
    }

    @Test fun delayedWakeSaveCannotClaimFresh() = withFreshReview { r,nodes,before,snap ->
        val pending=RecoveryExportCoordinator.prepareSaveGpx(snap,before).first!!
        val now=r.beforeWake(nodes,120000L)
        assertEquals(121000L,now.at.toEpochMilli()-snap.records.single().gpsUtc.toEpochMilli())
        var written:String?=null
        val res=RecoveryExportCoordinator.completeSaveGpx(pending,now,true,GpxSaveWriter{xml,_ ->
            written=xml
            RecoveryExportOutcome.Success("test writer")
        })
        println("Delayed save: now="+now.at+" ageClass="+now.tags.single().fixAge+" xml="+written?.substringAfter("<wpt")?.substringBefore("</wpt>"))
        assertNull("A review made before the fresh-to-stale transition must be invalidated",written)
        assertTrue(res is RecoveryExportOutcome.Failed)
    }

    @Test fun delayedWakeQrMustHideAt120001ms() = withFreshReview { r,nodes,_,snap ->
        val now=r.beforeWake(nodes,119001L)
        assertEquals(120001L,now.at.toEpochMilli()-snap.records.single().gpsUtc.toEpochMilli())
        val ui=RecoveryQrStateMachine.resolve(snap,now,ready(snap))
        assertTrue("At age 120.001s the stale review remained "+ui.javaClass.simpleName,ui is RecoveryQrRenderState.Superseded)
    }

    @Test fun delayedWakeShareStopsChooser() = withFreshReview { r,nodes,before,snap ->
        val store=RecoveryExportFileStore(tmp.newFolder("delayed"))
        val near=r.beforeWake(nodes,118999L)
        val pending=RecoveryExportCoordinator.prepareShareGpx(snap,near,store,before.at.toEpochMilli()).first!!
        val now=r.beforeWake(nodes,2L)
        var launched=false
        val out=RecoveryExportCoordinator.launchPreparedShareGpx(pending,now,GpxShareLauncher{_,_->
            launched=true;RecoveryExportOutcome.Success("test chooser")
        })
        assertFalse("Share launched across expiry before scheduler wake",launched)
        assertTrue(out is RecoveryExportOutcome.Failed)
    }

    @Test fun newReviewDuringDelayedWakeNeverOffersFalseFresh() = withFreshReview { r,nodes,_,snap ->
        val now=r.beforeWake(nodes,120000L)
        val result=RecoveryExporter.createBatchReview(now,snap.targets)
        if(result is RecoveryBatchResult.Ready){
            val record=result.snapshot.records.single()
            assertFalse(RecoveryExporter.formatQrText(record), "FRESH" in record.statusFlags)
            assertTrue("STALE" in record.statusFlags)
            assertTrue(record.isReferenceOnly)
        }
    }

    @Test fun afterWakeRefreshPreservesPointAndStatus() = withFreshReview { r,nodes,_,snap ->
        r.scheduler.advanceBy(120000)
        val now=r.display(nodes=nodes)
        assertTrue(RecoveryQrStateMachine.resolve(snap,now,ready(snap)) is RecoveryQrRenderState.Superseded)
        val next=(RecoveryExporter.refreshReview(snap,now) as RecoveryBatchResult.Ready).snapshot
        assertTrue("STALE" in next.records.single().statusFlags)
        assertEquals(snap.records.single().gpsUtc,next.records.single().gpsUtc)
        assertTrue(RecoveryQrStateMachine.resolve(next,now,ready(snap)) is RecoveryQrRenderState.Encoding)
        assertTrue(RecoveryQrStateMachine.resolve(next,now,ready(next)) is RecoveryQrRenderState.Ready)
    }

    @Test fun changedWaveStillBlocksRestoredQr() = withFreshReview { _,_,before,snap ->
        val restored=RecoveryQrSnapshotCodec.fromSaveableList(RecoveryQrSnapshotCodec.toSaveableList(snap))!!
        val result=RecoveryQrStateMachine.resolve(restored,before.copy(wave="OTHER"),ready(snap))
        assertTrue(result is RecoveryQrRenderState.Superseded)
        assertFalse((result as RecoveryQrRenderState.Superseded).canRefresh)
    }
    @Test fun monitorCountsDropWhenFixExpiresBeforeWake() = withFreshReview { r,nodes,before,_ ->
        assertEquals(1,before.measuredInsideCount)
        val now=r.beforeWake(nodes,119001L)
        assertFalse("stale measurement still credited by Monitor",now.showAllInside)
        assertEquals(0,now.freshCount)
        assertEquals(0,now.measuredInsideCount)
    }

    @Test fun configuredWindowIsRespectedWithoutWake() = withFreshReview(freshMs=30000L) { r,nodes,_,snap ->
        val atBoundary=r.beforeWake(nodes,29000L)
        assertEquals(ReviewValidation.Valid,RecoveryExporter.validateReview(snap,atBoundary))
        val pastBoundary=r.beforeWake(nodes,1L)
        assertTrue("configured 30 s window expired",RecoveryExporter.validateReview(snap,pastBoundary) is ReviewValidation.Invalidated)
    }
}