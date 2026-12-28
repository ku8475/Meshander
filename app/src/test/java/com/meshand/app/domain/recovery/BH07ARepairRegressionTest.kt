package com.meshand.app.domain.recovery

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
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
import com.meshand.app.ui.flights.FixAge
import com.meshand.app.ui.flights.FlightIntent
import com.meshand.app.ui.flights.FlightsDisplay
import com.meshand.app.ui.flights.FlightsDisplayMapper
import com.meshand.app.ui.flights.LandingTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import java.time.Instant
import javax.xml.parsers.DocumentBuilderFactory

/**
 * BH-07A regression coverage for material status validation, final export timestamp/age
 * preparation, QR state machine safety (no superseded/stale matrix), snapshot recreation
 * codec, two-stage share invalidation, batch member invalidation, and delayed picker
 * return backed by live controller state. Synthetic data only.
 */
class BH07ARepairRegressionTest {
    @get:Rule val tmp = TemporaryFolder()

    private val baseUtc = Instant.parse("2027-01-15T12:00:00Z")
    private val rx1 = "!0000f001"
    private val rx2 = "!0000f002"
    private val mac1 = "AA:BB:CC:DD:EE:01"
    private val tagA = "!00000001"
    private val tagB = "!00000002"
    private val tagC = "!00000003"

    private class LiveRig(
        val clock: FakeFlightClock,
        val scheduler: FakeDeadlineScheduler,
        val controller: FlightLogController,
        val adapter: FlightsLiveAdapter,
        val nodes: List<MeshNode>,
    ) {
        /** Mimics MainViewModel.currentFlightsDisplay() — reads live controller/adapter/clock directly. */
        fun currentDisplay(): FlightsDisplay {
            adapter.syncWithControllerState(controller.state.value)
            return FlightsDisplayMapper.map(
                controller = controller.state.value,
                nowUtcMs = clock.wallMs,
                adapter = adapter.state.value,
                discoveredNodes = nodes,
            )
        }

        fun connect(token: String = "tok-1", mac: String = "AA:BB:CC:DD:EE:01", rxId: String = "!0000f001") {
            controller.onRadioEvent(
                RadioTransportEvent.Connected(token, "c1", mac, true, rxId, clock.wallMs, clock.monoMs),
            )
        }

        fun disconnect(token: String = "tok-1", mac: String = "AA:BB:CC:DD:EE:01") {
            controller.onRadioEvent(
                RadioTransportEvent.Disconnected(token, "c1", mac, "link lost", clock.wallMs, clock.monoMs),
            )
        }

        fun fix(
            nodeId: String,
            pktId: Long,
            lat: Double = TestBoundaries.INSIDE_LAT,
            lon: Double = TestBoundaries.INSIDE_LON,
            fixUtcMs: Long = clock.wallMs,
            token: String = "tok-1",
            mac: String = "AA:BB:CC:DD:EE:01",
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
                    groundSpeedMps = null,
                    groundTrackDeg = null,
                    receivedAtUtc = clock.wallMs,
                    elapsedMs = clock.monoMs,
                    isLiveSessionCallback = true,
                ),
            )
        }

        fun shutdown() = controller.shutdown()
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

    private fun createLaunchedRig(
        nodeSpecs: List<Pair<String, String>> = listOf(tagA to "T001"),
        wave: String = "JAN-07A",
        station: String = "H01",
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
            receiverBinding = ReceiverBinding(rx1, mac1, true),
            excludedNodeIds = setOf(rx1, rx2),
            boundary = TestBoundaries.FIELD_A,
            operatorId = "OP1",
            plannedRole = StationRole.RECORDER,
        )
        controller.activateWave(cfg, confirmAuthority = true).join()
        val rig = LiveRig(clock, scheduler, controller, adapter, nodeSpecs.map { meshNode(it.first, it.second) })
        rig.connect()
        val ids = nodeSpecs.map { it.first }.toSet()
        assertEquals(ApplyStatus.COMMITTED, adapter.dispatch(FlightIntent.StageNodes(ids)).join()!!.status)
        scheduler.advanceBy(1_000L)
        var pkt = 1L
        for (id in ids) {
            rig.fix(id, pkt++)
        }
        scheduler.advanceBy(1_000L)
        assertEquals(ApplyStatus.COMMITTED, adapter.dispatch(FlightIntent.ConfirmLaunch(ids)).join()!!.status)
        scheduler.advanceBy(2_000L)
        nodeSpecs.forEachIndexed { idx, (id, _) ->
            rig.fix(id, pkt++, lat = 39.5 + idx * 0.01, lon = -105.25 - idx * 0.01)
        }
        assertTrue(controller.flushNow().join())
        scheduler.advanceBy(1_000L)
        return rig
    }

    private fun decodeQrMatrix(matrix: QrMatrix, scale: Int = 8): String {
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
        val bitmap = BinaryBitmap(GlobalHistogramBinarizer(source))
        val hints = mapOf(
            DecodeHintType.CHARACTER_SET to "UTF-8",
            DecodeHintType.PURE_BARCODE to true,
        )
        return QRCodeReader().decode(bitmap, hints).text
    }

    private fun parseFirstWaypointDesc(xml: String): Triple<String, String, String> {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        val wpt = doc.getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "wpt").item(0) as Element
        val time = wpt.getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "time").item(0).textContent
        val desc = wpt.getElementsByTagNameNS("http://www.topografix.com/GPX/1/1", "desc").item(0).textContent
        return Triple(wpt.getAttribute("lat"), time, desc)
    }

    // ── 1. Open QR followed by a new fix, encoding transition, and error state ──

    @Test
    fun openQrRemovesMatrixOnNewFixNeverShowsOldMatrixWhileEncodingOrOnError() {
        val rig = createLaunchedRig()
        try {
            val initial = rig.currentDisplay()
            val oldSnap = (RecoveryExporter.createBatchReview(initial, listOf(initial.tags.single().target!!)) as RecoveryBatchResult.Ready).snapshot
            val oldPayload = RecoveryExporter.formatQrText(oldSnap.records.single())
            val oldMatrix = RecoveryQrEncoder.encode(oldPayload)

            val readyBefore = RecoveryQrStateMachine.resolve(
                frozenSnapshot = oldSnap,
                latestState = initial,
                encodeState = QrEncodeState.Ready(oldPayload, oldMatrix),
            )
            assertTrue(readyBefore is RecoveryQrRenderState.Ready)
            assertEquals(oldPayload, decodeQrMatrix((readyBefore as RecoveryQrRenderState.Ready).matrix))

            // New fix arrives while QR is open.
            rig.scheduler.advanceBy(2_000L)
            rig.fix(tagA, 100L, lat = 39.5555555, lon = -105.3333333)
            assertTrue(rig.controller.flushNow().join())
            val afterFix = rig.currentDisplay()

            val superseded = RecoveryQrStateMachine.resolve(
                frozenSnapshot = oldSnap,
                latestState = afterFix,
                encodeState = QrEncodeState.Ready(oldPayload, oldMatrix),
            )
            assertTrue(superseded is RecoveryQrRenderState.Superseded)
            superseded as RecoveryQrRenderState.Superseded
            assertTrue(superseded.canRefresh)
            assertTrue(superseded.reasons.joinToString(" ").contains("measurement", ignoreCase = true))

            // Operator refreshes — even if stale Ready(oldPayload, oldMatrix) were still held, matrix is cleared.
            val refreshedSnap = (RecoveryExporter.refreshReview(oldSnap, afterFix) as RecoveryBatchResult.Ready).snapshot
            val newPayload = RecoveryExporter.formatQrText(refreshedSnap.records.single())
            val whileEncoding = RecoveryQrStateMachine.resolve(
                frozenSnapshot = refreshedSnap,
                latestState = afterFix,
                encodeState = QrEncodeState.Ready(oldPayload, oldMatrix),
            )
            assertTrue(whileEncoding is RecoveryQrRenderState.Encoding)

            // Encoding error hides matrix as well.
            val onError = RecoveryQrStateMachine.resolve(
                frozenSnapshot = refreshedSnap,
                latestState = afterFix,
                encodeState = QrEncodeState.Failed(newPayload, "encoder error"),
            )
            assertTrue(onError is RecoveryQrRenderState.EncodeError)

            // Freshly encoded matrix decodes cleanly to the refreshed payload and new coordinates.
            val newMatrix = RecoveryQrEncoder.encode(newPayload)
            val readyAfter = RecoveryQrStateMachine.resolve(
                frozenSnapshot = refreshedSnap,
                latestState = afterFix,
                encodeState = QrEncodeState.Ready(newPayload, newMatrix),
            )
            assertTrue(readyAfter is RecoveryQrRenderState.Ready)
            val decoded = decodeQrMatrix((readyAfter as RecoveryQrRenderState.Ready).matrix)
            assertEquals(newPayload, decoded)
            assertTrue(decoded.contains("39.5555555, -105.3333333"))
            assertFalse(decoded.contains("39.5000000, -105.2500000"))
        } finally {
            rig.shutdown()
        }
    }

    // ── 2. Open QR across freshness, disconnect, and clock trust transitions ──

    @Test
    fun openQrInvalidatesOnFreshnessDisconnectAndClockTrustLossAndRefreshesAccurately() {
        // 2a. Freshness expiry
        val rigFresh = createLaunchedRig()
        try {
            val s0 = rigFresh.currentDisplay()
            val snap = (RecoveryExporter.createBatchReview(s0, listOf(s0.tags.single().target!!)) as RecoveryBatchResult.Ready).snapshot
            val gpsUtc = snap.records.single().gpsUtc
            val p0 = RecoveryExporter.formatQrText(snap.records.single())
            val m0 = RecoveryQrEncoder.encode(p0)

            rigFresh.scheduler.advanceBy(120_000L)
            val staleState = rigFresh.currentDisplay()
            val rendered = RecoveryQrStateMachine.resolve(snap, staleState, QrEncodeState.Ready(p0, m0))
            assertTrue(rendered is RecoveryQrRenderState.Superseded)
            rendered as RecoveryQrRenderState.Superseded
            assertTrue(rendered.canRefresh)
            assertTrue(rendered.reasons.joinToString(" ").contains("freshness", ignoreCase = true))

            val refreshed = (RecoveryExporter.refreshReview(snap, staleState) as RecoveryBatchResult.Ready).snapshot
            val staleText = RecoveryExporter.formatQrText(refreshed.records.single())
            val decoded = decodeQrMatrix(RecoveryQrEncoder.encode(staleText))
            assertEquals(staleText, decoded)
            assertTrue(decoded.contains("STALE"))
            assertTrue(decoded.contains("COVERAGE UNKNOWN"))
            assertTrue(decoded.contains("REFERENCE ONLY"))
            assertFalse(decoded.contains(" | FRESH"))
            assertEquals(gpsUtc, refreshed.records.single().gpsUtc)
        } finally {
            rigFresh.shutdown()
        }

        // 2b. Disconnect (coverage lost while still within freshness window)
        val rigDisc = createLaunchedRig()
        try {
            val s0 = rigDisc.currentDisplay()
            val snap = (RecoveryExporter.createBatchReview(s0, listOf(s0.tags.single().target!!)) as RecoveryBatchResult.Ready).snapshot
            val p0 = RecoveryExporter.formatQrText(snap.records.single())
            val m0 = RecoveryQrEncoder.encode(p0)

            rigDisc.disconnect()
            rigDisc.scheduler.advanceBy(5_000L)
            val discState = rigDisc.currentDisplay()
            val rendered = RecoveryQrStateMachine.resolve(snap, discState, QrEncodeState.Ready(p0, m0))
            assertTrue(rendered is RecoveryQrRenderState.Superseded)
            rendered as RecoveryQrRenderState.Superseded
            assertTrue(rendered.canRefresh)
            assertTrue(rendered.reasons.joinToString(" ").contains("coverage", ignoreCase = true))

            val refreshed = (RecoveryExporter.refreshReview(snap, discState) as RecoveryBatchResult.Ready).snapshot
            val discText = RecoveryExporter.formatQrText(refreshed.records.single())
            val decoded = decodeQrMatrix(RecoveryQrEncoder.encode(discText))
            assertTrue(decoded.contains("COVERAGE UNKNOWN"))
            assertTrue(decoded.contains("REFERENCE ONLY"))
            assertFalse(decoded.contains(" | FRESH"))
        } finally {
            rigDisc.shutdown()
        }

        // 2c. Clock trust loss
        val rigClk = createLaunchedRig()
        try {
            val s0 = rigClk.currentDisplay()
            val snap = (RecoveryExporter.createBatchReview(s0, listOf(s0.tags.single().target!!)) as RecoveryBatchResult.Ready).snapshot
            val p0 = RecoveryExporter.formatQrText(snap.records.single())
            val m0 = RecoveryQrEncoder.encode(p0)

            val untrusted = s0.copy(clockTrusted = false, clockUncertaintyMs = 5_000L)
            val rendered = RecoveryQrStateMachine.resolve(snap, untrusted, QrEncodeState.Ready(p0, m0))
            assertTrue(rendered is RecoveryQrRenderState.Superseded)
            rendered as RecoveryQrRenderState.Superseded
            assertTrue(rendered.canRefresh)
            assertTrue(rendered.reasons.joinToString(" ").contains("clock trust", ignoreCase = true))

            val refreshed = (RecoveryExporter.refreshReview(snap, untrusted) as RecoveryBatchResult.Ready).snapshot
            val text = RecoveryExporter.formatQrText(refreshed.records.single())
            val decoded = decodeQrMatrix(RecoveryQrEncoder.encode(text))
            assertTrue(decoded.contains("Age Unknown"))
            assertTrue(decoded.contains("CLOCK UNCERTAIN"))
            assertTrue(decoded.contains("REFERENCE ONLY"))
            assertFalse(decoded.contains(" | FRESH"))
        } finally {
            rigClk.shutdown()
        }
    }

    // ── 3. Open QR followed by landing and retrieval ──

    @Test
    fun openQrAllowsRefreshAfterLandingAndBlocksRefreshAfterRetrieval() {
        val rig = createLaunchedRig()
        try {
            val s0 = rig.currentDisplay()
            val target = s0.tags.single().target!!
            val snap = (RecoveryExporter.createBatchReview(s0, listOf(target)) as RecoveryBatchResult.Ready).snapshot
            val gpsUtc = snap.records.single().gpsUtc

            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordLanding(target, LandingTime.AtNow)).join()!!.status)
            val landedState = rig.currentDisplay()
            val landedRender = RecoveryQrStateMachine.resolve(snap, landedState, QrEncodeState.Idle)
            assertTrue(landedRender is RecoveryQrRenderState.Superseded)
            assertTrue((landedRender as RecoveryQrRenderState.Superseded).canRefresh)

            val refreshed = (RecoveryExporter.refreshReview(snap, landedState) as RecoveryBatchResult.Ready).snapshot
            assertEquals(gpsUtc, refreshed.records.single().gpsUtc)
            val landedQr = RecoveryExporter.formatQrText(refreshed.records.single())
            assertTrue(landedQr.contains("CLOSED (LANDED AWAITING RETRIEVAL)"))
            assertTrue(landedQr.contains("REFERENCE ONLY"))

            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordRetrieval(target)).join()!!.status)
            val retrievedState = rig.currentDisplay()
            val retrievedRender = RecoveryQrStateMachine.resolve(refreshed, retrievedState, QrEncodeState.Idle)
            assertTrue(retrievedRender is RecoveryQrRenderState.Superseded)
            assertFalse((retrievedRender as RecoveryQrRenderState.Superseded).canRefresh)
        } finally {
            rig.shutdown()
        }
    }

    // ── 4. Rotation / recreation snapshot codec & fail-closed behavior ──

    @Test
    fun snapshotCodecRoundTripsRevalidatesExactOldSnapshotAndFailsClosed() {
        val rig = createLaunchedRig(nodeSpecs = listOf(tagA to "T001", tagB to "T002"))
        try {
            val s0 = rig.currentDisplay()
            val tagATarget = s0.tags.single { it.id == tagA }.target!!
            val tagBDisplay = s0.tags.single { it.id == tagB }
            val original = (RecoveryExporter.createBatchReview(s0, listOf(tagATarget)) as RecoveryBatchResult.Ready).snapshot

            val serialized = RecoveryQrSnapshotCodec.toSaveableList(original)
            val restored = RecoveryQrSnapshotCodec.fromSaveableList(serialized)
            assertEquals(original, restored)

            // Same state after rotation -> still Valid.
            val restoredForA = RecoveryQrSnapshotCodec.restoreForTag(restored, s0.tags.single { it.id == tagA })
            assertEquals(original, restoredForA)
            assertEquals(ReviewValidation.Valid, RecoveryExporter.validateReview(restoredForA!!, s0))

            // Wrong tag never inherits another tag's snapshot.
            assertNull(RecoveryQrSnapshotCodec.restoreForTag(restored, tagBDisplay))

            // Status change while rotating -> restores OLD snapshot and immediately shows Superseded.
            rig.disconnect()
            rig.scheduler.advanceBy(5_000L)
            val afterDisconnect = rig.currentDisplay()
            val revalidated = RecoveryQrStateMachine.resolve(restoredForA, afterDisconnect, QrEncodeState.Idle)
            assertTrue(revalidated is RecoveryQrRenderState.Superseded)
            assertTrue((revalidated as RecoveryQrRenderState.Superseded).canRefresh)

            // New fix while rotating -> never silently switches to the new coordinates.
            rig.connect(token = "tok-2")
            rig.scheduler.advanceBy(1_000L)
            rig.fix(tagA, 200L, lat = 39.6111111, lon = -105.4111111, token = "tok-2")
            assertTrue(rig.controller.flushNow().join())
            val afterNewFix = rig.currentDisplay()
            val afterFixState = RecoveryQrStateMachine.resolve(restoredForA, afterNewFix, QrEncodeState.Idle)
            assertTrue(afterFixState is RecoveryQrRenderState.Superseded)

            // Retrieval while rotating -> Superseded with canRefresh = false.
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordLanding(tagATarget, LandingTime.AtNow)).join()!!.status)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordRetrieval(tagATarget)).join()!!.status)
            val afterRetrieval = RecoveryQrStateMachine.resolve(restoredForA, rig.currentDisplay(), QrEncodeState.Idle)
            assertTrue(afterRetrieval is RecoveryQrRenderState.Superseded)
            assertFalse((afterRetrieval as RecoveryQrRenderState.Superseded).canRefresh)

            // Corrupt, wrong version, truncated, or invalid numeric fields fail closed.
            assertNull(RecoveryQrSnapshotCodec.fromSaveableList(null))
            assertNull(RecoveryQrSnapshotCodec.fromSaveableList(emptyList()))
            assertNull(RecoveryQrSnapshotCodec.fromSaveableList(serialized.dropLast(1)))
            val badVersion = serialized.toMutableList().apply { this[0] = "v99" }
            assertNull(RecoveryQrSnapshotCodec.fromSaveableList(badVersion))
            val badLat = serialized.toMutableList().apply { this[12] = 95.0 }
            assertNull(RecoveryQrSnapshotCodec.fromSaveableList(badLat))
            val badInstant = serialized.toMutableList().apply { this[14] = "not-a-timestamp" }
            assertNull(RecoveryQrSnapshotCodec.fromSaveableList(badInstant))
        } finally {
            rig.shutdown()
        }
    }

    // ── 5. Single changed member blocks entire multi-tag batch ──

    @Test
    fun singleChangedMemberBlocksWholeBatchAcrossSaveShareAndCopy() {
        val rig = createLaunchedRig(nodeSpecs = listOf(tagA to "T001", tagB to "T002"))
        val store = RecoveryExportFileStore(tmp.newFolder("batch_share"))
        try {
            val s0 = rig.currentDisplay()
            val targets = s0.tags.map { it.target!! }
            val batch = (RecoveryExporter.createBatchReview(s0, targets) as RecoveryBatchResult.Ready).snapshot
            val pending = RecoveryExportCoordinator.prepareSaveGpx(batch, s0).first!!

            val tagADisp = s0.tags.single { it.id == tagA }
            val tagBDisp = s0.tags.single { it.id == tagB }
            val bStaleState = s0.copy(
                at = s0.at.plusSeconds(120),
                tags = listOf(tagADisp, tagBDisp.copy(fixAge = FixAge.STALE, currentCoverage = false)),
            )
            val bDiscState = s0.copy(
                tags = listOf(tagADisp, tagBDisp.copy(currentCoverage = false)),
            )
            val bClockState = s0.copy(clockTrusted = false, clockUncertaintyMs = 3_000L)
            val bNewFixState = s0.copy(
                tags = listOf(tagADisp, tagBDisp.copy(fix = tagBDisp.fix!!.copy(observationId = "obs-b2", latitude = 39.99))),
            )

            for (changed in listOf(bStaleState, bDiscState, bClockState, bNewFixState)) {
                assertTrue(RecoveryExporter.validateReview(batch, changed) is ReviewValidation.Invalidated)
                assertNull(RecoveryExportCoordinator.prepareSaveGpx(batch, changed).first)
                var wrote = false
                val saveRes = RecoveryExportCoordinator.completeSaveGpx(pending, changed, true) { _, _ ->
                    wrote = true
                    RecoveryExportOutcome.Success("should not write")
                }
                assertTrue(saveRes is RecoveryExportOutcome.Failed)
                assertFalse(wrote)

                var launched = false
                val shareRes = RecoveryExportCoordinator.shareGpx(batch, changed, store, { _, _ ->
                    launched = true
                    RecoveryExportOutcome.Success("should not share")
                }, changed.at.toEpochMilli())
                assertTrue(shareRes is RecoveryExportOutcome.Failed)
                assertFalse(launched)
            }

            // Refreshing the stale-B batch keeps both members and emits accurate per-tag flags.
            val refreshed = (RecoveryExporter.refreshReview(batch, bStaleState) as RecoveryBatchResult.Ready).snapshot
            val recA = refreshed.records.single { it.nodeId == tagA }
            val recB = refreshed.records.single { it.nodeId == tagB }
            assertTrue(recA.statusFlags.contains("FRESH"))
            assertTrue(recB.statusFlags.contains("STALE"))
            assertTrue(recB.statusFlags.contains("COVERAGE UNKNOWN"))
            assertTrue(recB.statusFlags.contains("REFERENCE ONLY"))
        } finally {
            rig.shutdown()
        }
    }

    // ── 6. Ordinary timer ticks & unrelated tag updates preserve review & recompute export age ──

    @Test
    fun ordinaryTickAndUnrelatedTagUpdateStayValidAndRecomputeExportTimeAndAge() {
        val rig = createLaunchedRig(nodeSpecs = listOf(tagA to "T001", tagC to "T003"))
        val store = RecoveryExportFileStore(tmp.newFolder("tick_share"))
        try {
            val s0 = rig.currentDisplay()
            val targetA = s0.tags.single { it.id == tagA }.target!!
            val targetC = s0.tags.single { it.id == tagC }.target!!
            val snapA = (RecoveryExporter.createBatchReview(s0, listOf(targetA)) as RecoveryBatchResult.Ready).snapshot
            val gpsUtcA = snapA.records.single().gpsUtc
            val pending = RecoveryExportCoordinator.prepareSaveGpx(snapA, s0).first!!

            // Advance 30 s within freshness window and mutate UNRELATED tag C (new fix + landed).
            rig.scheduler.advanceBy(30_000L)
            rig.fix(tagC, 77L, lat = 39.77, lon = -105.77)
            assertEquals(ApplyStatus.COMMITTED, rig.adapter.dispatch(FlightIntent.RecordLanding(targetC, LandingTime.AtNow)).join()!!.status)
            val s30 = rig.currentDisplay()

            assertEquals(ReviewValidation.Valid, RecoveryExporter.validateReview(snapA, s30))

            var savedXml: String? = null
            val saveOut = RecoveryExportCoordinator.completeSaveGpx(pending, s30, true) { xml, _ ->
                savedXml = xml
                RecoveryExportOutcome.Success("ok")
            }
            assertTrue(saveOut is RecoveryExportOutcome.Success)
            val (_, savedTime, savedDesc) = parseFirstWaypointDesc(savedXml!!)
            assertEquals(gpsUtcA.toString(), savedTime)
            assertTrue(savedDesc, savedDesc.contains("Export ${s30.at}"))
            assertTrue(savedDesc, savedDesc.contains("Age 31 s"))
            assertTrue(savedDesc, savedDesc.contains(" | FRESH"))

            // Share path also computes export UTC and age at final preparation.
            var sharedFile: File? = null
            val shareOut = RecoveryExportCoordinator.shareGpx(snapA, s30, store, { file, _ ->
                sharedFile = file
                RecoveryExportOutcome.Success("ok")
            }, s30.at.toEpochMilli())
            assertTrue(shareOut is RecoveryExportOutcome.Success)
            val (_, sharedTime, sharedDesc) = parseFirstWaypointDesc(sharedFile!!.readText(Charsets.UTF_8))
            assertEquals(gpsUtcA.toString(), sharedTime)
            assertTrue(sharedDesc, sharedDesc.contains("Export ${s30.at}"))
            assertTrue(sharedDesc, sharedDesc.contains("Age 31 s"))

            // Backward clock (exportUtc < gpsUtc) invalidates review and formats Age Unknown on refresh.
            val backward = s30.copy(at = gpsUtcA.minusSeconds(5))
            assertTrue(RecoveryExporter.validateReview(snapA, backward) is ReviewValidation.Invalidated)
            val refreshedBack = (RecoveryExporter.refreshReview(snapA, backward) as RecoveryBatchResult.Ready).snapshot
            assertEquals("Unknown", RecoveryExporter.formatAgeAtExport(refreshedBack.records.single()))
        } finally {
            rig.shutdown()
        }
    }

    // ── 7. Two-stage share invalidation deletes staged file and blocks chooser ──

    @Test
    fun statusTransitionBetweenSharePrepareAndLaunchDeletesFileAndBlocksChooser() {
        val rig = createLaunchedRig()
        val store = RecoveryExportFileStore(tmp.newFolder("two_stage_share"))
        try {
            val s0 = rig.currentDisplay()
            val snap = (RecoveryExporter.createBatchReview(s0, listOf(s0.tags.single().target!!)) as RecoveryBatchResult.Ready).snapshot

            // Already invalidated before Stage 1 -> no file created.
            rig.disconnect()
            rig.scheduler.advanceBy(2_000L)
            val sDisc = rig.currentDisplay()
            val (nonePrepared, prepErr) = RecoveryExportCoordinator.prepareShareGpx(snap, sDisc, store, sDisc.at.toEpochMilli())
            assertNull(nonePrepared)
            assertNotNull(prepErr)

            // Reconnect and prepare a valid Stage 1 file.
            rig.connect(token = "tok-2")
            rig.fix(tagA, 40L, lat = 39.5, lon = -105.25, token = "tok-2")
            assertTrue(rig.controller.flushNow().join())
            val sValid = rig.currentDisplay()
            val snap2 = (RecoveryExporter.createBatchReview(sValid, listOf(sValid.tags.single().target!!)) as RecoveryBatchResult.Ready).snapshot
            val (prepared, err2) = RecoveryExportCoordinator.prepareShareGpx(snap2, sValid, store, sValid.at.toEpochMilli())
            assertNull(err2)
            assertNotNull(prepared)
            assertTrue(prepared!!.file.exists())

            // Status transitions before Stage 2 (freshness boundary: > 120 s).
            rig.scheduler.advanceBy(121_000L)
            val sExpired = rig.currentDisplay()
            var chooserCalled = false
            val launchOut = RecoveryExportCoordinator.launchPreparedShareGpx(prepared, sExpired) { _, _ ->
                chooserCalled = true
                RecoveryExportOutcome.Success("should not launch")
            }
            assertTrue(launchOut is RecoveryExportOutcome.Failed)
            assertFalse(chooserCalled)
            assertFalse("Staged temp file must be cleaned up when invalidated", prepared.file.exists())

            // Launcher exception reports Failed cleanly.
            val snap3 = (RecoveryExporter.createBatchReview(sExpired, listOf(sExpired.tags.single().target!!)) as RecoveryBatchResult.Ready).snapshot
            val (prepared3, _) = RecoveryExportCoordinator.prepareShareGpx(snap3, sExpired, store, sExpired.at.toEpochMilli())
            val failOut = RecoveryExportCoordinator.launchPreparedShareGpx(prepared3!!, sExpired) { _, _ ->
                throw IllegalStateException("no chooser")
            }
            assertTrue(failOut is RecoveryExportOutcome.Failed)
        } finally {
            rig.shutdown()
        }
    }

    // ── 8. Delayed picker return with live controller state & copy validation ──

    @Test
    fun delayedPickerReturnUsesLiveStateAndBlocksChangedStatusWaveOrCopy() {
        val rig = createLaunchedRig()
        try {
            val s0 = rig.currentDisplay()
            val target = s0.tags.single().target!!
            val snap = (RecoveryExporter.createBatchReview(s0, listOf(target)) as RecoveryBatchResult.Ready).snapshot
            val pending = RecoveryExportCoordinator.prepareSaveGpx(snap, s0).first!!

            // Delayed picker return after 10 s within FRESH succeeds using live Export UTC & Age 11 s.
            rig.scheduler.advanceBy(10_000L)
            val live10 = rig.currentDisplay()
            var outXml: String? = null
            val ok = RecoveryExportCoordinator.completeSaveGpx(pending, live10, true) { xml, _ ->
                outXml = xml
                RecoveryExportOutcome.Success("saved")
            }
            assertTrue(ok is RecoveryExportOutcome.Success)
            val (_, _, desc10) = parseFirstWaypointDesc(outXml!!)
            assertTrue(desc10, desc10.contains("Age 11 s"))

            // Cancel returns Cancelled without calling writer.
            var called = false
            val cancelled = RecoveryExportCoordinator.completeSaveGpx(pending, rig.currentDisplay(), false) { _, _ ->
                called = true
                RecoveryExportOutcome.Success("nope")
            }
            assertTrue(cancelled is RecoveryExportOutcome.Cancelled)
            assertFalse(called)

            // Cross freshness boundary while picker is open -> refused without calling writer.
            rig.scheduler.advanceBy(115_000L)
            val expiredLive = rig.currentDisplay()
            val failedSave = RecoveryExportCoordinator.completeSaveGpx(pending, expiredLive, true) { _, _ ->
                called = true
                RecoveryExportOutcome.Success("nope")
            }
            assertTrue(failedSave is RecoveryExportOutcome.Failed)
            assertFalse(called)

            // Copy coordinates uses the same validation and refuses stale/superseded snapshot.
            var copied = false
            val failedCopy = RecoveryExportCoordinator.copyCoordinates(snap, expiredLive) {
                copied = true
                RecoveryExportOutcome.Success("nope")
            }
            assertTrue(failedCopy is RecoveryExportOutcome.Failed)
            assertFalse(copied)

            // Wave deactivation while picker is open -> refused without calling writer.
            assertTrue(rig.controller.deactivateWave().join())
            val waveClosed = rig.currentDisplay()
            val closedSave = RecoveryExportCoordinator.completeSaveGpx(pending, waveClosed, true) { _, _ ->
                called = true
                RecoveryExportOutcome.Success("nope")
            }
            assertTrue(closedSave is RecoveryExportOutcome.Failed)
            assertFalse(called)
        } finally {
            rig.shutdown()
        }
    }
}
