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
class BH07RecoveryExportTest {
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

    private fun parseGpx(xml: String): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        return factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
    }

    private fun childElements(parent: Element): List<Element> {
        val list = mutableListOf<Element>()
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) list.add(node as Element)
        }
        return list
    }

    private fun decodeQrMatrix(matrix: QrMatrix, scale: Int = 4): String {
        val total = (matrix.size + matrix.quietZoneModules * 2) * scale
        val pixels = IntArray(total * total) { 0xFFFFFFFF.toInt() }
        val qz = matrix.quietZoneModules
        for (my in 0 until matrix.size) {
            for (mx in 0 until matrix.size) {
                if (matrix.get(mx, my)) {
                    val startY = (my + qz) * scale
                    val startX = (mx + qz) * scale
                    for (dy in 0 until scale) {
                        val rowOffset = (startY + dy) * total
                        for (dx in 0 until scale) {
                            pixels[rowOffset + startX + dx] = 0xFF000000.toInt()
                        }
                    }
                }
            }
        }
        val source = RGBLuminanceSource(total, total, pixels)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        val hints = mapOf(DecodeHintType.CHARACTER_SET to "UTF-8")
        return QRCodeReader().decode(bitmap, hints).text
    }

    private fun decodeQrPng(file: File): String {
        val image = ImageIO.read(file)
        val pixels = IntArray(image.width * image.height)
        image.getRGB(0, 0, image.width, image.height, pixels, 0, image.width)
        val source = RGBLuminanceSource(image.width, image.height, pixels)
        val bitmap = BinaryBitmap(HybridBinarizer(source))
        return QRCodeReader().decode(bitmap).text
    }

    private fun renderQrPng(matrix: QrMatrix, file: File, scale: Int = 8) {
        val total = (matrix.size + matrix.quietZoneModules * 2) * scale
        val image = BufferedImage(total, total, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.color = java.awt.Color.WHITE
        g.fillRect(0, 0, total, total)
        g.color = java.awt.Color.BLACK
        val qz = matrix.quietZoneModules
        for (my in 0 until matrix.size) {
            for (mx in 0 until matrix.size) {
                if (matrix.get(mx, my)) {
                    g.fillRect((mx + qz) * scale, (my + qz) * scale, scale, scale)
                }
            }
        }
        g.dispose()
        ImageIO.write(image, "PNG", file)
    }

    // ── 1. B silent, A still fresh (full live controller integration) ──

    @Test
    fun bSilentAFreshExportsOnlyBWithStaleContextAndLeavesBothOpen() {
        val rig = createLiveRig()
        try {
            val nodes = listOf(meshNode(tagA, "T001"), meshNode(tagB, "T002"))
            rig.connect("tok-1", mac1, rx1)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.StageNodes(setOf(tagA, tagB))).join()!!.status)
            rig.scheduler.advanceBy(1_000L)
            rig.fix("tok-1", mac1, tagA, 1L, rig.clock.wallMs, lat = 39.1000001, lon = -104.7000001, speedMps = 8.4, trackDeg = 123.0)
            rig.fix("tok-1", mac1, tagB, 2L, rig.clock.wallMs, lat = 39.2000002, lon = -104.8000002, speedMps = 11.2, trackDeg = 245.0)
            val bFixUtc = Instant.ofEpochMilli(rig.clock.wallMs)
            val launchedIds = setOf(tagA, tagB)
            rig.scheduler.advanceBy(1_000L)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(launchedIds)).join()!!.status)

            // Post-launch fixes for both A and B.
            rig.scheduler.advanceBy(2_000L)
            val bMeasuredMs = rig.clock.wallMs
            rig.fix("tok-1", mac1, tagA, 3L, rig.clock.wallMs, lat = 39.1100001, lon = -104.7100001, speedMps = 9.0, trackDeg = 90.0)
            rig.fix("tok-1", mac1, tagB, 4L, bMeasuredMs, lat = 39.2222222, lon = -104.8888888, speedMps = 12.5, trackDeg = 180.0)

            // Advance 185 s; only A reports fresh.
            rig.scheduler.advanceBy(185_000L)
            rig.fix("tok-1", mac1, tagA, 5L, rig.clock.wallMs, lat = 39.1300003, lon = -104.7300003)

            val display = rig.display(nodes = nodes)
            assertEquals(2, display.openCount)
            val aDisplay = display.tags.single { it.id == tagA }
            val bDisplay = display.tags.single { it.id == tagB }
            assertEquals(FixAge.FRESH, aDisplay.fixAge)
            assertEquals(FixAge.STALE, bDisplay.fixAge)

            val historyCountBefore = rig.controller.actionHistory().size
            val bRes = RecoveryExporter.evaluateSingle(display, bDisplay) as RecoveryEligibility.Eligible
            val bRecord = bRes.record
            assertEquals(tagB, bRecord.nodeId)
            assertEquals(39.2222222, bRecord.latitude, 0.0)
            assertEquals(-104.8888888, bRecord.longitude, 0.0)
            assertEquals(Instant.ofEpochMilli(bMeasuredMs), bRecord.gpsUtc)
            assertTrue(bRecord.statusFlags.contains("STALE"))
            assertTrue(bRecord.statusFlags.contains("REFERENCE ONLY"))
            assertTrue(bRecord.statusFlags.contains("COVERAGE UNKNOWN"))
            // Beta FlightObservation does not persist ground speed/track; never borrow speedHints!
            assertNull(bRecord.groundSpeedMps)
            assertNull(bRecord.groundTrackDeg)
            assertNotEquals(bFixUtc, bRecord.gpsUtc)

            val gpx = RecoveryExporter.formatGpx(RecoveryExporter.snapshotOf(bRecord))
            val doc = parseGpx(gpx)
            val wpts = doc.getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "wpt")
            assertEquals(1, wpts.length)
            val wpt = wpts.item(0) as Element
            assertEquals("39.2222222", wpt.getAttribute("lat"))
            assertEquals("-104.8888888", wpt.getAttribute("lon"))
            val desc = wpt.getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "desc").item(0).textContent
            assertTrue(desc.contains("LAST KNOWN POSITION"))
            assertTrue(desc.contains("STALE"))
            assertTrue(desc.contains(tagB))
            assertFalse(desc.contains(tagA))
            assertFalse(gpx.contains(mac1, ignoreCase = true))

            // Export never mutates flight state or history.
            val after = rig.display(nodes = nodes)
            assertEquals(2, after.openCount)
            assertEquals(historyCountBefore, rig.controller.actionHistory().size)
        } finally {
            rig.shutdown()
        }
    }

    // ── 2. Coverage lost, clock uncertain, no fix, unresolved evidence, phases, H02 ──

    @Test
    fun coverageLostAndClockUncertainPreserveReferenceEvidenceWithoutInventingTime() {
        val rig = createLiveRig()
        try {
            val nodes = listOf(meshNode(tagA, "T001"))
            rig.connect("tok-1", mac1, rx1)
            rig.adapter.dispatch(FlightIntent.StageNodes(setOf(tagA))).join()
            rig.scheduler.advanceBy(1_000L)
            rig.fix("tok-1", mac1, tagA, 1L, rig.clock.wallMs)
            rig.scheduler.advanceBy(1_000L)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(tagA))).join()!!.status)
            rig.scheduler.advanceBy(2_000L)
            val measuredMs = rig.clock.wallMs
            rig.fix("tok-1", mac1, tagA, 2L, measuredMs, lat = 39.5, lon = -105.25)

            // Disconnect receiver (coverage lost) and advance 30 s.
            rig.disconnect("tok-1", mac1)
            rig.scheduler.advanceBy(30_000L)
            val covLostDisplay = rig.display(nodes = nodes)
            val covLostTag = covLostDisplay.tags.single()
            val covLostRec = (RecoveryExporter.evaluateSingle(covLostDisplay, covLostTag) as RecoveryEligibility.Eligible).record
            assertFalse(covLostRec.currentCoverage)
            assertTrue(covLostRec.isReferenceOnly)
            assertTrue(covLostRec.statusFlags.contains("COVERAGE UNKNOWN"))
            assertTrue(covLostRec.statusFlags.contains("REFERENCE ONLY"))
            assertEquals(Instant.ofEpochMilli(measuredMs), covLostRec.gpsUtc)

            // Untrusted clock -> age is Unknown and CLOCK UNCERTAIN is flagged.
            val clockUntrusted = covLostDisplay.copy(clockTrusted = false, clockUncertaintyMs = 5_000L)
            val untrustedRec = (RecoveryExporter.evaluateSingle(clockUntrusted, covLostTag) as RecoveryEligibility.Eligible).record
            assertEquals("Unknown", RecoveryExporter.formatAgeAtExport(untrustedRec))
            assertTrue(untrustedRec.statusFlags.contains("CLOCK UNCERTAIN"))
            val qr = RecoveryExporter.formatQrText(untrustedRec)
            assertTrue(qr.contains("Age Unknown"))
            assertTrue(qr.contains("CLOCK UNCERTAIN"))
            assertTrue(qr.contains("GPS ${Instant.ofEpochMilli(measuredMs)}"))
        } finally {
            rig.shutdown()
        }
    }

    @Test
    fun ineligibleStatesAndPhasesAreRejectedWithClearReasons() {
        val noFix = syntheticTag(tagA, "T001", includeFix = false, fixAge = FixAge.NO_FIX)
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(noFix)), noFix) is RecoveryEligibility.Ineligible)

        val unavail = syntheticTag(tagA, "T001", fixAge = FixAge.UNAVAILABLE)
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(unavail)), unavail) is RecoveryEligibility.Ineligible)

        val disputed = syntheticTag(tagA, "T001", isDisputed = true)
        val disputedRes = RecoveryExporter.evaluateSingle(syntheticState(listOf(disputed)), disputed)
        assertTrue(disputedRes is RecoveryEligibility.Ineligible)
        assertTrue((disputedRes as RecoveryEligibility.Ineligible).reason.contains("Disputed", ignoreCase = true))

        val uncertain = syntheticTag(tagA, "T001", isUncertain = true)
        val uncertainRes = RecoveryExporter.evaluateSingle(syntheticState(listOf(uncertain)), uncertain)
        assertTrue(uncertainRes is RecoveryEligibility.Ineligible)

        val cached = syntheticTag(tagA, "T001", sourceLabel = "CACHE")
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(cached)), cached) is RecoveryEligibility.Ineligible)

        val telemetry = syntheticTag(tagA, "T001", sourceLabel = "TELEMETRY")
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(telemetry)), telemetry) is RecoveryEligibility.Ineligible)

        val imported = syntheticTag(tagA, "T001", sourceLabel = "IMPORTED")
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(imported)), imported) is RecoveryEligibility.Ineligible)

        val badRx = syntheticTag(tagA, "T001", receiverId = null)
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(badRx)), badRx) is RecoveryEligibility.Ineligible)

        val badTime = syntheticTag(tagA, "T001", gpsAt = Instant.parse("2019-12-31T23:59:59Z"))
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(badTime)), badTime) is RecoveryEligibility.Ineligible)

        val zeroZero = syntheticTag(tagA, "T001", lat = 0.0, lon = 0.0)
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(zeroZero)), zeroZero) is RecoveryEligibility.Ineligible)

        val voided = syntheticTag(tagA, "T001", phase = TagPhase.VOIDED)
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(voided)), voided) is RecoveryEligibility.Ineligible)

        val retrieved = syntheticTag(tagA, "T001", phase = TagPhase.RETRIEVED)
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(retrieved)), retrieved) is RecoveryEligibility.Ineligible)

        // Landed awaiting retrieval IS eligible and clearly marked closed + reference only.
        val landed = syntheticTag(tagA, "T001", phase = TagPhase.LANDED, fixAge = FixAge.NO_FIX, currentCoverage = false, isReferenceOnly = true)
        val landedRes = RecoveryExporter.evaluateSingle(syntheticState(listOf(landed)), landed) as RecoveryEligibility.Eligible
        assertTrue(landedRes.record.statusFlags.contains("CLOSED (LANDED AWAITING RETRIEVAL)"))
        assertTrue(landedRes.record.statusFlags.contains("REFERENCE ONLY"))

        // Empty H02 flight list, recovering, loading, no real wave.
        val good = syntheticTag(tagA, "T001")
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(good), station = "H02", flightListMissing = true), good) is RecoveryEligibility.Ineligible)
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(good), recovering = true), good) is RecoveryEligibility.Ineligible)
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(good), loading = true), good) is RecoveryEligibility.Ineligible)
        assertTrue(RecoveryExporter.evaluateSingle(syntheticState(listOf(good), hasRealWave = false), good) is RecoveryEligibility.Ineligible)
    }

    // ── 3. Reused tag and duplicate labels ──

    @Test
    fun reusedTagWithoutNewFixExportsNoPointAndPriorFixIsNeverUsed() {
        val rig = createLiveRig()
        try {
            val nodes = listOf(meshNode(tagA, "T001"))
            rig.connect("tok-1", mac1, rx1)
            rig.adapter.dispatch(FlightIntent.StageNodes(setOf(tagA))).join()
            rig.scheduler.advanceBy(1_000L)
            rig.fix("tok-1", mac1, tagA, 1L, rig.clock.wallMs)
            rig.scheduler.advanceBy(1_000L)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(tagA))).join()!!.status)
            rig.scheduler.advanceBy(2_000L)
            rig.fix("tok-1", mac1, tagA, 2L, rig.clock.wallMs, lat = 39.4, lon = -104.9)

            val firstFlightTarget = rig.display(nodes = nodes).tags.single().target!!
            assertNotNull(rig.display(nodes = nodes).tags.single().fix)
            rig.scheduler.advanceBy(1_000L)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordLanding(firstFlightTarget, LandingTime.AtNow)).join()!!.status)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordRetrieval(firstFlightTarget)).join()!!.status)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.Restage(firstFlightTarget)).join()!!.status)
            rig.scheduler.advanceBy(1_000L)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.ConfirmLaunch(setOf(tagA))).join()!!.status)

            val afterRelaunch = rig.display(nodes = nodes)
            val newFlight = afterRelaunch.tags.single { it.isOpen }
            assertNotEquals(firstFlightTarget.flightId, newFlight.target!!.flightId)
            assertNull(newFlight.fix)
            assertNotNull(newFlight.priorFix)

            val res = RecoveryExporter.evaluateSingle(afterRelaunch, newFlight)
            assertTrue(res is RecoveryEligibility.Ineligible)
            assertTrue((res as RecoveryEligibility.Ineligible).reason.contains("prior flight", ignoreCase = true))
        } finally {
            rig.shutdown()
        }
    }

    @Test
    fun duplicateLabelsRemainDistinguishableByCanonicalNodeId() {
        val t1 = syntheticTag(tagId(1), "Alpha …0001", flightId = "F-1")
        val t2 = syntheticTag(tagId(2), "Alpha …0002", flightId = "F-2", lon = -104.7654322)
        val state = syntheticState(listOf(t1, t2))
        val batch = RecoveryExporter.createBatchReview(state, listOf(t1.target!!, t2.target!!)) as RecoveryBatchResult.Ready
        val names = batch.snapshot.records.map { it.waypointName }
        assertEquals(listOf("Alpha !00000001", "Alpha !00000002"), names)
        assertEquals(2, names.toSet().size)
        val gpx = RecoveryExporter.formatGpx(batch.snapshot)
        val wpts = parseGpx(gpx).getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "wpt")
        assertEquals(2, wpts.length)
        val parsedNames = (0 until wpts.length).map { i ->
            (wpts.item(i) as Element).getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "name").item(0).textContent
        }.toSet()
        assertEquals(setOf("Alpha !00000001", "Alpha !00000002"), parsedNames)
    }

    // ── 4. Review changes vs timer tick ──

    @Test
    fun timerTickAloneKeepsReviewValidWhileEvidenceOrIdentityChangesInvalidateIt() {
        val t1 = syntheticTag(tagId(1), "T001", flightId = "F-1", observationId = "obs-1")
        val t2 = syntheticTag(tagId(2), "T002", flightId = "F-2", observationId = "obs-2", lon = -104.5)
        val baseState = syntheticState(listOf(t1, t2))
        val snapshot = (RecoveryExporter.createBatchReview(baseState, listOf(t1.target!!, t2.target!!)) as RecoveryBatchResult.Ready).snapshot

        // Timer ticks alone do NOT invalidate.
        assertEquals(ReviewValidation.Valid, RecoveryExporter.validateReview(snapshot, baseState.copy(at = baseUtc.plusSeconds(186))))
        assertEquals(ReviewValidation.Valid, RecoveryExporter.validateReview(snapshot, baseState.copy(at = baseUtc.plusSeconds(600))))

        // Same-count ID swap invalidates.
        val t3 = syntheticTag(tagId(3), "T003", flightId = "F-3", observationId = "obs-3", lon = -104.6)
        val swapped = baseState.copy(tags = listOf(t1, t3))
        val swapVal = RecoveryExporter.validateReview(snapshot, swapped)
        assertTrue(swapVal is ReviewValidation.Invalidated)
        assertFalse((swapVal as ReviewValidation.Invalidated).canRefresh)

        // Newer measurement invalidates but allows refresh.
        val t1Newer = t1.copy(fix = t1.fix!!.copy(observationId = "obs-1b", at = baseUtc.plusSeconds(30)))
        val newerVal = RecoveryExporter.validateReview(snapshot, baseState.copy(tags = listOf(t1Newer, t2)))
        assertTrue(newerVal is ReviewValidation.Invalidated)
        assertTrue((newerVal as ReviewValidation.Invalidated).canRefresh)

        // Flight correction invalidates.
        val t1Corrected = t1.copy(launchTime = LaunchTime.Known(baseUtc.minusSeconds(240)))
        assertTrue(RecoveryExporter.validateReview(snapshot, baseState.copy(tags = listOf(t1Corrected, t2))) is ReviewValidation.Invalidated)

        // Phase change (landed) invalidates.
        val t1Landed = t1.copy(phase = TagPhase.LANDED)
        assertTrue(RecoveryExporter.validateReview(snapshot, baseState.copy(tags = listOf(t1Landed, t2))) is ReviewValidation.Invalidated)

        // Wave switch invalidates and disallows in-place refresh.
        val waveVal = RecoveryExporter.validateReview(snapshot, baseState.copy(wave = "SYN-02"))
        assertTrue(waveVal is ReviewValidation.Invalidated)
        assertFalse((waveVal as ReviewValidation.Invalidated).canRefresh)

        // Station switch invalidates.
        val stationVal = RecoveryExporter.validateReview(snapshot, baseState.copy(station = "H02"))
        assertTrue(stationVal is ReviewValidation.Invalidated)
        assertFalse((stationVal as ReviewValidation.Invalidated).canRefresh)
    }

    // ── 5. Multiple tags: 1, 2, 90 and reject invalid/91 ──

    @Test
    fun gpxParsesOneTwoAndNinetyWaypointsInSchemaOrderAndRejectsInvalidBatches() {
        val all91 = (1..91).map { i ->
            syntheticTag(
                id = tagId(i),
                label = tagLabel(i),
                flightId = "SYN-F$i",
                lat = 39.0 + i * 0.001,
                lon = -104.0 - i * 0.001,
                gpsAt = baseUtc.plusSeconds(i.toLong()),
            )
        }
        val state = syntheticState(all91, at = baseUtc.plusSeconds(300))

        for (count in listOf(1, 2, 90)) {
            val targets = all91.take(count).map { it.target!! }
            val ready = RecoveryExporter.createBatchReview(state, targets) as RecoveryBatchResult.Ready
            val gpx = RecoveryExporter.formatGpx(ready.snapshot)
            val doc = parseGpx(gpx)
            val root = doc.documentElement
            assertEquals("http://www.topografix.com/GPX/1/1", root.namespaceURI)
            assertEquals("gpx", root.localName)
            assertEquals("1.1", root.getAttribute("version"))

            val rootChildren = childElements(root)
            assertEquals("metadata", rootChildren.first().localName)
            assertEquals(listOf("name", "desc", "time"), childElements(rootChildren.first()).map { it.localName })
            assertEquals(0, doc.getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "rte").length)
            assertEquals(0, doc.getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "trk").length)

            val wpts = rootChildren.drop(1)
            assertEquals(count, wpts.size)
            for (i in 0 until count) {
                val wpt = wpts[i]
                assertEquals("wpt", wpt.localName)
                assertEquals(listOf("time", "name", "desc"), childElements(wpt).map { it.localName })
                val rec = ready.snapshot.records[i]
                assertEquals(RecoveryExporter.formatCoordinate(rec.latitude), wpt.getAttribute("lat"))
                assertEquals(RecoveryExporter.formatCoordinate(rec.longitude), wpt.getAttribute("lon"))
                assertEquals(RecoveryExporter.formatIsoUtc(rec.gpsUtc), childElements(wpt)[0].textContent)
                assertEquals(rec.waypointName, childElements(wpt)[1].textContent)
            }
        }

        // Empty rejected.
        assertTrue(RecoveryExporter.createBatchReview(state, emptyList()) is RecoveryBatchResult.Invalid)
        // 91 rejected without partial batch.
        assertTrue(RecoveryExporter.createBatchReview(state, all91.map { it.target!! }) is RecoveryBatchResult.Invalid)
        // Duplicate node ID across two flights rejected.
        val dupFlight = syntheticTag(tagId(1), "T001", flightId = "SYN-F1-OLD")
        val dupState = syntheticState(all91.take(2) + dupFlight)
        assertTrue(RecoveryExporter.createBatchReview(dupState, listOf(all91[0].target!!, dupFlight.target!!)) is RecoveryBatchResult.Invalid)
        // One invalid member rejects the entire batch (no partial export).
        val invalidMember = syntheticTag(tagId(5), "T005", flightId = "SYN-F5", includeFix = false)
        val mixedState = syntheticState(listOf(all91[0], invalidMember))
        assertTrue(RecoveryExporter.createBatchReview(mixedState, listOf(all91[0].target!!, invalidMember.target!!)) is RecoveryBatchResult.Invalid)
    }

    // ── 6. Formatting, locale, XML escaping, Unicode, zero axes, independent QR decode ──

    @Test
    fun formatHandlesNegativeZeroAxisCommaLocaleXmlEscapingUnicodeAndQrRoundTrip() {
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)

            val zeroLat = syntheticTag(tagId(1), "Eq", lat = 0.0, lon = -78.4678382)
            val zeroLon = syntheticTag(tagId(2), "Pm", lat = 51.4768520, lon = -0.0)
            val xmlUnicode = syntheticTag(
                id = tagId(3),
                label = "Ångström & <Δ> \"日本\" 'Tag'",
                flightId = "F&<3>'",
                lat = -33.8567844,
                lon = -151.2152967,
                groundSpeedMps = 6.25,
                groundTrackDeg = 142.5,
            )
            val state = syntheticState(
                tags = listOf(zeroLat, zeroLon, xmlUnicode),
                wave = "W&<1>",
                at = baseUtc.plusSeconds(185),
            )

            val eqRec = (RecoveryExporter.evaluateSingle(state, zeroLat) as RecoveryEligibility.Eligible).record
            assertEquals("0.0000000, -78.4678382", RecoveryExporter.formatClipboard(eqRec))

            val pmRec = (RecoveryExporter.evaluateSingle(state, zeroLon) as RecoveryEligibility.Eligible).record
            assertEquals("51.4768520, 0.0000000", RecoveryExporter.formatClipboard(pmRec))

            val uniRec = (RecoveryExporter.evaluateSingle(state, xmlUnicode) as RecoveryEligibility.Eligible).record
            val clipboard = RecoveryExporter.formatClipboard(uniRec)
            assertEquals("-33.8567844, -151.2152967", clipboard)
            assertFalse(clipboard.contains("http"))

            val qrText = RecoveryExporter.formatQrText(uniRec)
            assertTrue(qrText.contains("BLOODHOUND | LAST KNOWN POSITION"))
            assertTrue(qrText.contains("Speed 6.3 m/s | Track 142.5 deg"))
            val decodedQr = decodeQrMatrix(RecoveryQrEncoder.encode(qrText))
            assertEquals(qrText, decodedQr)

            val gpx = RecoveryExporter.formatGpx(RecoveryExporter.snapshotOf(uniRec))
            val doc = parseGpx(gpx)
            val wpt = doc.getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "wpt").item(0) as Element
            assertEquals("-33.8567844", wpt.getAttribute("lat"))
            assertEquals("-151.2152967", wpt.getAttribute("lon"))
            val name = childElements(wpt)[1].textContent
            val desc = childElements(wpt)[2].textContent
            assertEquals(uniRec.waypointName, name)
            assertTrue(decodedQr.contains(name))
            assertTrue(decodedQr.contains(clipboard))
            assertTrue(desc.contains(clipboard))
            assertTrue(desc.contains(RecoveryExporter.formatIsoUtc(uniRec.gpsUtc)))
            assertTrue(decodedQr.contains(RecoveryExporter.formatIsoUtc(uniRec.gpsUtc)))
            assertTrue(desc.contains("Speed 6.3 m/s | Track 142.5 deg"))
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    // ── 7. Failure paths & FileStore ──

    @Test
    fun failurePathsAndFileStoreNeverClaimFalseSuccessOrLeavePartialFiles() {
        val t1 = syntheticTag(tagId(1), "T001", flightId = "F-1")
        val state = syntheticState(listOf(t1))
        val snapshot = (RecoveryExporter.createBatchReview(state, listOf(t1.target!!)) as RecoveryBatchResult.Ready).snapshot
        val store = RecoveryExportFileStore(tmp.newFolder("recovery_exports"))

        // Cancel save.
        val (pendingSave, prepErr) = RecoveryExportCoordinator.prepareSaveGpx(snapshot, state)
        assertNull(prepErr)
        assertNotNull(pendingSave)
        var writerCalled = false
        val cancelOutcome = RecoveryExportCoordinator.completeSaveGpx(
            pending = pendingSave!!,
            latestState = state,
            destinationSelected = false,
            writer = GpxSaveWriter { _, _ ->
                writerCalled = true
                RecoveryExportOutcome.Success("should not run")
            },
        )
        assertTrue(cancelOutcome is RecoveryExportOutcome.Cancelled)
        assertFalse(writerCalled)

        // State mutates while document picker is open -> refused without writing.
        val mutatedState = state.copy(tags = listOf(t1.copy(fix = t1.fix!!.copy(observationId = "obs-new"))))
        val staleSave = RecoveryExportCoordinator.completeSaveGpx(
            pending = pendingSave,
            latestState = mutatedState,
            destinationSelected = true,
            writer = GpxSaveWriter { _, _ ->
                writerCalled = true
                RecoveryExportOutcome.Success("should not run")
            },
        )
        assertTrue(staleSave is RecoveryExportOutcome.Failed)
        assertFalse(writerCalled)

        // Storage IOException during save.
        val ioSave = RecoveryExportCoordinator.completeSaveGpx(
            pending = pendingSave,
            latestState = state,
            destinationSelected = true,
            writer = GpxSaveWriter { _, _ -> throw IOException("Disk full") },
        )
        assertTrue(ioSave is RecoveryExportOutcome.Failed)

        // Missing recipient app during share.
        val shareFail = RecoveryExportCoordinator.shareGpx(
            snapshot = snapshot,
            latestState = state,
            fileStore = store,
            shareLauncher = GpxShareLauncher { _, _ -> throw IllegalStateException("No activity") },
            nowMs = baseUtc.toEpochMilli(),
        )
        assertTrue(shareFail is RecoveryExportOutcome.Failed)

        // Clipboard error.
        val clipFail = RecoveryExportCoordinator.copyCoordinates(
            snapshot = snapshot,
            latestState = state,
            clipboardWriter = ClipboardWriter { throw SecurityException("Blocked") },
        )
        assertTrue(clipFail is RecoveryExportOutcome.Failed)

        // Filename traversal rejected.
        assertFalse(RecoveryExportFileStore.isSafeGpxFileName("../evil.gpx"))
        assertFalse(RecoveryExportFileStore.isSafeGpxFileName("dir/file.gpx"))
        assertTrue(RecoveryExportFileStore.isSafeGpxFileName(RecoveryExporter.gpxFileName(baseUtc, 2)))

        // Unique directories and expiry cleanup keeps active file.
        val f1 = store.writeUniqueGpx("Bloodhound_LKP_20270115T120305Z_1.gpx", "<gpx/>")
        val f2 = store.writeUniqueGpx("Bloodhound_LKP_20270115T120305Z_1.gpx", "<gpx/>")
        assertNotEquals(f1.parentFile, f2.parentFile)
        assertTrue(f1.parentFile!!.setLastModified(1_000L))
        assertTrue(f2.parentFile!!.setLastModified(1_000_000_000L))
        val removed = store.cleanupExpired(nowMs = 1_000_000_000L + 1_000L, maxAgeMs = 10_000L, keepDir = f2.parentFile)
        assertEquals(1, removed)
        assertFalse(f1.exists())
        assertTrue(f2.exists())
    }

    // ── 8. Synthetic sample emitter + independent PNG QR decode ──

    @Test
    fun emitsSyntheticSamplesAndDecodesGeneratedQrPng() {
        val outDir = System.getProperty("bh07.emitSamplesDir")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: tmp.newFolder("bh07-samples")
        outDir.mkdirs()

        val sampleA = syntheticTag(
            id = "!00000007",
            label = "T007",
            flightId = "F007-2",
            fixAge = FixAge.STALE,
            lat = 39.1234567,
            lon = -104.7654321,
            gpsAt = baseUtc,
            currentCoverage = false,
            isReferenceOnly = true,
        )
        val sampleB = syntheticTag(
            id = "!00000008",
            label = "T008",
            flightId = "F008-1",
            fixAge = FixAge.FRESH,
            lat = 39.1298765,
            lon = -104.7601234,
            gpsAt = baseUtc.plusSeconds(170),
            currentCoverage = true,
            isReferenceOnly = false,
        )
        val state = syntheticState(
            tags = listOf(sampleA, sampleB),
            station = "H01",
            wave = "SYN-01",
            at = baseUtc.plusSeconds(185),
        )

        val singleSnap = (RecoveryExporter.createBatchReview(state, listOf(sampleA.target!!)) as RecoveryBatchResult.Ready).snapshot
        val multiSnap = (RecoveryExporter.createBatchReview(state, listOf(sampleA.target, sampleB.target!!)) as RecoveryBatchResult.Ready).snapshot

        val singleGpx = File(outDir, "sample-single-tag.gpx")
        val multiGpx = File(outDir, "sample-multi-tag.gpx")
        val qrExpectedFile = File(outDir, "sample-qr-expected.txt")
        val qrPngFile = File(outDir, "sample-qr.png")

        val qrExpected = RecoveryExporter.formatQrText(singleSnap.records.single())
        singleGpx.writeText(RecoveryExporter.formatGpx(singleSnap), Charsets.UTF_8)
        multiGpx.writeText(RecoveryExporter.formatGpx(multiSnap), Charsets.UTF_8)
        qrExpectedFile.writeText(qrExpected, Charsets.UTF_8)
        renderQrPng(RecoveryQrEncoder.encode(qrExpected), qrPngFile, scale = 8)

        assertEquals(1, parseGpx(singleGpx.readText(Charsets.UTF_8)).getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "wpt").length)
        assertEquals(2, parseGpx(multiGpx.readText(Charsets.UTF_8)).getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "wpt").length)
        assertEquals(qrExpected, decodeQrPng(qrPngFile))
    }
}
