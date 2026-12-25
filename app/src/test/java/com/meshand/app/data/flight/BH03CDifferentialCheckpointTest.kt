package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32

/**
 * BH-03C differential checkpoint verification:
 * - Sweeps checkpoint creation across every single record boundary of fixed deterministic traces
 *   (conflicts in both orders, real delayed outside evidence, corrected launch/landing windows,
 *   repeated flights on one tag, inside/outside transitions).
 * - Verifies equivalence BEFORE hydration, AFTER hydration, through `FlightLogController`
 *   (presenter delivery count + persisted history), and after a SECOND restart (zero duplicates).
 * - Tests live arrivals before background hydration completes, older checkpoint versions, and
 *   corrupt selective frames.
 */
class BH03CDifferentialCheckpointTest {
    @get:Rule val tmp = TemporaryFolder()
    private val base = 1_800_000_000_000L
    private val rx = "!0000f001"
    private val mac = "AA:BB:CC:DD:EE:01"
    private val tag1 = "!00000001"
    private val tag2 = "!00000002"
    private val tag3 = "!00000003"
    private val cfg = FlightLogConfig("diff", "H01", rx, setOf(rx))

    private fun t(s: Int) = base + s * 1_000L

    private fun inside() = FlightPoint(TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, PointZone.INSIDE)
    private fun outsideNear() = FlightPoint(TestBoundaries.OUTSIDE_NEAR_LAT, TestBoundaries.OUTSIDE_NEAR_LON, PointZone.OUTSIDE_NEAR)
    private fun outsideFar() = FlightPoint(TestBoundaries.OUTSIDE_FAR_LAT, TestBoundaries.OUTSIDE_FAR_LON, PointZone.OUTSIDE_FAR)

    private fun warningSig(w: FlightWarning) =
        listOf(w.kind, w.member.node, w.member.flight, w.thresholdOrReceiptAt, w.eligibleAt, w.dueAt, w.originalDueAt, w.observation?.id)

    private fun sweepEveryBoundary(
        traceName: String,
        evalSecond: Int,
        tags: List<String>,
        steps: List<(FlightLog) -> Unit>,
    ) {
        val now = t(evalSecond)
        for (cpAt in 1 until steps.size) {
            val dir = tmp.newFolder()
            val jDir = File(dir, "journal")
            val cpFile = File(dir, "recovery.checkpoint")
            val cpStore = FileFlightCheckpointStore(cpFile)
            val log = FlightLog(cfg, FileFlightJournal(jDir), checkpointStore = cpStore)
            assertTrue("[$traceName cp=$cpAt] verifyReceiver", log.verifyReceiver(rx, "s1", base))

            for (i in steps.indices) {
                steps[i](log)
                assertTrue("[$traceName cp=$cpAt step=$i] flush", log.flush())
                if (i + 1 == cpAt) {
                    assertTrue("[$traceName cp=$cpAt] writeCheckpoint", log.writeCheckpoint())
                }
            }

            // Separate directory copies so controller dispatch/flush never mutates raw comparison journals.
            val fullJDir = File(dir, "j_full").apply { jDir.copyRecursively(this) }
            val fastJDir = File(dir, "j_fast").apply { jDir.copyRecursively(this) }
            val ctrlJDir = File(dir, "j_ctrl").apply { jDir.copyRecursively(this) }
            val fastCp = File(dir, "cp_fast").apply { cpFile.copyTo(this) }
            val ctrlCp = File(dir, "cp_ctrl").apply { cpFile.copyTo(this) }

            val full = FlightLog(cfg, FileFlightJournal(fullJDir), resumedAt = now, checkpointStore = null)
            val fast = FlightLog(cfg, FileFlightJournal(fastJDir), resumedAt = now, checkpointStore = FileFlightCheckpointStore(fastCp))
            assertTrue("[$traceName cp=$cpAt] expected checkpoint recovery (fallback=${fast.checkpointFallbackReason})", fast.recoveredFromCheckpoint)

            val fullWarnings = full.tick(now).map(::warningSig)
            val fastPreWarnings = fast.tick(now).map(::warningSig)
            assertEquals("[$traceName cp=$cpAt] pre-hydration warnings differ", fullWarnings, fastPreWarnings)

            val fullSnap = full.snapshot(now)
            val fastPreSnap = fast.snapshot(now)
            assertEquals("[$traceName cp=$cpAt] open", fullSnap.open, fastPreSnap.open)
            assertEquals("[$traceName cp=$cpAt] fresh", fullSnap.fresh, fastPreSnap.fresh)
            assertEquals("[$traceName cp=$cpAt] stale", fullSnap.stale, fastPreSnap.stale)
            assertEquals("[$traceName cp=$cpAt] disputed", fullSnap.disputed, fastPreSnap.disputed)
            assertEquals("[$traceName cp=$cpAt] outsidePending", fullSnap.outsidePending, fastPreSnap.outsidePending)
            assertEquals("[$traceName cp=$cpAt] outsideConfirmed", fullSnap.outsideConfirmed, fastPreSnap.outsideConfirmed)
            assertEquals("[$traceName cp=$cpAt] measuredInside", fullSnap.measuredInside, fastPreSnap.measuredInside)
            assertEquals("[$traceName cp=$cpAt] locationUnknown", fullSnap.locationUnknown, fastPreSnap.locationUnknown)
            assertEquals("[$traceName cp=$cpAt] nextWakeAt", full.nextWakeAt(now), fast.nextWakeAt(now))

            assertTrue("[$traceName cp=$cpAt] hydrateDeferredHistory", fast.hydrateDeferredHistory())
            assertEquals("[$traceName cp=$cpAt] post-hydration warnings", fullWarnings, fastPreWarnings)
            assertEquals("[$traceName cp=$cpAt] post-hydration history", full.snapshot(now).warningHistory.map(::warningSig), fast.snapshot(now).warningHistory.map(::warningSig))
            for (tag in tags) {
                assertEquals("[$traceName cp=$cpAt tag=$tag] evidence", full.evidenceFor(tag), fast.evidenceFor(tag))
            }

            // Through FlightLogController + SECOND restart (zero duplicates, exact persisted history).
            val waveCfg = WaveActivationConfig("diff", "H01", ReceiverBinding(rx, mac, true), setOf(rx), TestBoundaries.FIELD_A)
            val clock = FakeFlightClock(wallMs = now, monoMs = 0L)
            val presenter = FakeWarningPresenter(clock)
            val store = InMemoryWaveConfigStore(SavedWaveState(waveCfg, now))
            val c1 = FlightLogController(
                clock, FakeDeadlineScheduler(clock), presenter,
                { _, _ -> FileFlightJournal(ctrlJDir) }, store, DirectExecutorService(),
                checkpointStoreFactory = { _, _ -> FileFlightCheckpointStore(ctrlCp) },
            )
            c1.restoreSavedWaveIfPresent(now, 0L).join()
            assertTrue("[$traceName cp=$cpAt] c1 flush", c1.flushNow().join())
            val firstPosted = presenter.calls.map { warningSig(it.alert.warning) }
            assertEquals("[$traceName cp=$cpAt] controller posted warnings", fullWarnings, firstPosted)
            c1.shutdown()

            val persisted = FlightLog(cfg, FileFlightJournal(ctrlJDir), resumedAt = now + 1_000L).snapshot(now + 1_000L).warningHistory.map(::warningSig)
            assertEquals("[$traceName cp=$cpAt] persisted warning history", fullWarnings, persisted)

            // Second restart must produce ZERO duplicate posts.
            val c2 = FlightLogController(
                FakeFlightClock(wallMs = now + 2_000L, monoMs = 0L),
                FakeDeadlineScheduler(FakeFlightClock(wallMs = now + 2_000L, monoMs = 0L)),
                presenter,
                { _, _ -> FileFlightJournal(ctrlJDir) }, store, DirectExecutorService(),
                checkpointStoreFactory = { _, _ -> FileFlightCheckpointStore(ctrlCp) },
            )
            c2.restoreSavedWaveIfPresent(now + 2_000L, 0L).join()
            assertEquals("[$traceName cp=$cpAt] second restart duplicated deliveries", firstPosted.size, presenter.calls.size)
            c2.shutdown()
        }
    }

    private fun stage(log: FlightLog, tags: Set<String> = setOf(tag1)) {
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(FlightAction("stage", "diff", "H01", base, ActionKind.STAGE, selected = tags, expectedCount = tags.size), base).status)
    }

    private fun launch(log: FlightLog, id: String, node: String, flight: String, effectiveSec: Int, authoredSec: Int = effectiveSec) {
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(FlightAction(id, "diff", "H01", t(authoredSec), ActionKind.LAUNCH, members = listOf(FlightMember(node, flight)), effectiveAt = t(effectiveSec)), t(authoredSec)).status)
    }

    private fun obs(log: FlightLog, id: String, node: String, measuredSec: Int, rxSec: Int, pt: FlightPoint) {
        assertNotNull(log.observe(FlightObservation(id, "diff", node, "H01", rx, "s1", t(measuredSec), t(rxSec), ObservationSource.LIVE, pt)))
    }

    @Test
    fun sameTimeConflictsBothOrdersEveryBoundary() {
        val insideFirst = listOf<(FlightLog) -> Unit>(
            { stage(it) },
            { launch(it, "l1", tag1, "f1", 1) },
            { obs(it, "o2", tag1, 2, 2, inside()) },
            { obs(it, "o3-in", tag1, 3, 3, inside()) },
            { obs(it, "o4", tag1, 4, 4, inside()) },
            { obs(it, "o5", tag1, 5, 5, inside()) },
            { obs(it, "o6", tag1, 6, 6, inside()) },
            { obs(it, "o3-out", tag1, 3, 7, outsideFar()) },
        )
        sweepEveryBoundary("conflict_inside_first", 10, listOf(tag1), insideFirst)

        val outsideFirst = listOf<(FlightLog) -> Unit>(
            { stage(it) },
            { launch(it, "l1", tag1, "f1", 1) },
            { obs(it, "o2", tag1, 2, 2, inside()) },
            { obs(it, "o3-out", tag1, 3, 3, outsideFar()) },
            { obs(it, "o4", tag1, 4, 4, inside()) },
            { obs(it, "o5", tag1, 5, 5, inside()) },
            { obs(it, "o6", tag1, 6, 6, inside()) },
            { obs(it, "o3-in", tag1, 3, 7, inside()) },
        )
        sweepEveryBoundary("conflict_outside_first", 10, listOf(tag1), outsideFirst)
    }

    @Test
    fun realDelayedOutsideEvidenceEveryBoundary() {
        val steps = listOf<(FlightLog) -> Unit>(
            { stage(it) },
            { launch(it, "l1", tag1, "f1", 1) },
            { obs(it, "o2", tag1, 2, 2, inside()) },
            { obs(it, "o4", tag1, 4, 4, inside()) },
            { obs(it, "o5", tag1, 5, 5, inside()) },
            { obs(it, "o6", tag1, 6, 6, inside()) },
            { obs(it, "o3-del-out", tag1, 3, 7, outsideFar()) },
        )
        sweepEveryBoundary("delayed_outside", 10, listOf(tag1), steps)
    }

    @Test
    fun correctedLaunchAndLandingWindowsEveryBoundary() {
        val launchSteps = listOf<(FlightLog) -> Unit>(
            { stage(it) },
            { obs(it, "o2-in", tag1, 2, 2, inside()) },
            { obs(it, "o3-out", tag1, 3, 3, outsideFar()) },
            { obs(it, "o4-in", tag1, 4, 4, inside()) },
            { launch(it, "l1", tag1, "f1", 5) },
            { obs(it, "o6-in", tag1, 6, 6, inside()) },
            { obs(it, "o7-in", tag1, 7, 7, inside()) },
            {
                assertEquals(
                    ApplyStatus.COMMITTED,
                    it.applyAuthorized(FlightAction("cl-earlier", "diff", "H01", t(8), ActionKind.CORRECT_LAUNCH, members = listOf(FlightMember(tag1, "f1")), effectiveAt = t(1), targetAction = "l1", reason = "earlier takeoff"), t(8)).status,
                )
            },
            {
                assertEquals(
                    ApplyStatus.COMMITTED,
                    it.applyAuthorized(FlightAction("cl-later", "diff", "H01", t(9), ActionKind.CORRECT_LAUNCH, members = listOf(FlightMember(tag1, "f1")), effectiveAt = t(2), targetAction = "l1", reason = "refined takeoff"), t(9)).status,
                )
            },
        )
        sweepEveryBoundary("corrected_launch", 12, listOf(tag1), launchSteps)

        val landingSteps = listOf<(FlightLog) -> Unit>(
            { stage(it) },
            { launch(it, "l1", tag1, "f1", 1) },
            { obs(it, "o2-in", tag1, 2, 2, inside()) },
            { obs(it, "o4-out", tag1, 4, 4, outsideFar()) },
            {
                assertEquals(
                    ApplyStatus.COMMITTED,
                    it.applyAuthorized(FlightAction("land1", "diff", "H01", t(5), ActionKind.LAND, members = listOf(FlightMember(tag1, "f1")), effectiveAt = t(3)), t(5)).status,
                )
            },
            { obs(it, "o6-in", tag1, 6, 6, inside()) },
            {
                assertEquals(
                    ApplyStatus.COMMITTED,
                    it.applyAuthorized(FlightAction("cland1", "diff", "H01", t(7), ActionKind.CORRECT_LANDING, members = listOf(FlightMember(tag1, "f1")), effectiveAt = t(5), targetAction = "land1", reason = "later landing"), t(7)).status,
                )
            },
        )
        sweepEveryBoundary("corrected_landing", 10, listOf(tag1), landingSteps)
    }

    @Test
    fun repeatedFlightsAndInsideOutsideTransitionsEveryBoundary() {
        val repeatedSteps = listOf<(FlightLog) -> Unit>(
            { stage(it) },
            { launch(it, "l1", tag1, "f1", 1) },
            { obs(it, "o2-in", tag1, 2, 2, inside()) },
            { obs(it, "o3-out", tag1, 3, 3, outsideNear()) },
            {
                assertEquals(
                    ApplyStatus.COMMITTED,
                    it.applyAuthorized(FlightAction("land1", "diff", "H01", t(4), ActionKind.LAND, members = listOf(FlightMember(tag1, "f1")), effectiveAt = t(4)), t(4)).status,
                )
            },
            {
                assertEquals(
                    ApplyStatus.COMMITTED,
                    it.applyAuthorized(FlightAction("ret1", "diff", "H01", t(5), ActionKind.RETRIEVE, members = listOf(FlightMember(tag1, "f1"))), t(5)).status,
                )
            },
            {
                assertEquals(
                    ApplyStatus.COMMITTED,
                    it.applyAuthorized(FlightAction("restage1", "diff", "H01", t(6), ActionKind.RESTAGE, selected = setOf(tag1)), t(6)).status,
                )
            },
            { launch(it, "l2", tag1, "f2", 7) },
            { obs(it, "o8-out1", tag1, 8, 8, outsideNear()) },
            { obs(it, "o9-in", tag1, 9, 9, inside()) },
            { obs(it, "o10-out2", tag1, 10, 10, outsideNear()) },
            { obs(it, "o11-out3", tag1, 11, 11, outsideNear()) },
            { obs(it, "o12-in", tag1, 12, 12, inside()) },
        )
        sweepEveryBoundary("repeated_flights_and_transitions", 15, listOf(tag1), repeatedSteps)
    }

    @Test
    fun liveTailArrivalsBeforeHydrationKeepUnaffectedTimerAndResolveSelectively() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val cpStore = FileFlightCheckpointStore(File(dir, "recovery.checkpoint"))
        val l1 = FlightLog(cfg, FileFlightJournal(jDir), checkpointStore = cpStore)
        assertTrue(l1.verifyReceiver(rx, "s1", base))
        stage(l1, setOf(tag1, tag2, tag3))
        launch(l1, "l1", tag1, "f1", 1)
        launch(l1, "l2", tag2, "f2", 1)
        // tag3 NOT launched before pre-launch outside fix at s=3; launched at s=6.
        for (s in 2..5) {
            obs(l1, "t1-$s", tag1, s, s, inside())
            assertTrue(l1.flush())
            obs(l1, "t2-$s", tag2, s, s, inside())
            assertTrue(l1.flush())
            obs(l1, "t3-$s", tag3, s, s, if (s == 3) outsideFar() else inside())
            assertTrue(l1.flush())
        }
        launch(l1, "l3", tag3, "f3", 6)
        assertTrue(l1.flush())
        for (s in 6..8) {
            obs(l1, "t1-$s", tag1, s, s, inside())
            obs(l1, "t2-$s", tag2, s, s, inside())
            obs(l1, "t3-$s", tag3, s, s, inside())
            assertTrue(l1.flush())
        }
        assertTrue(l1.writeCheckpoint())

        // Restart from checkpoint WITHOUT hydrating background history!
        val fast = FlightLog(cfg, FileFlightJournal(jDir), resumedAt = t(9), checkpointStore = cpStore)
        assertTrue(fast.recoveredFromCheckpoint)
        assertFalse(fast.isHistoryHydrated)
        assertTrue(fast.verifyReceiver(rx, "s2", t(9)))

        // Live conflicting delayed outside fix for tag2 (matches omitted t2-3) arrives BEFORE hydration.
        assertNotNull(fast.observe(FlightObservation("t2-3-out", "diff", tag2, "H01", rx, "s2", t(3), t(10), ObservationSource.LIVE, outsideFar())))
        val warningsAt10 = fast.tick(t(10))
        assertTrue("Split tie live arrival must not emit false outside warning: $warningsAt10", warningsAt10.none { it.member.node == tag2 })

        // Live CORRECT_LAUNCH for tag3 moving launch earlier from 6 to 1 BEFORE hydration.
        assertEquals(
            ApplyStatus.COMMITTED,
            fast.applyAuthorized(FlightAction("cl3", "diff", "H01", t(11), ActionKind.CORRECT_LAUNCH, members = listOf(FlightMember(tag3, "f3")), effectiveAt = t(1), targetAction = "l3", reason = "earlier"), t(11)).status,
        )
        val warningsAt11 = fast.tick(t(11))
        assertEquals("Tag3 must recover pre-launch outside fix", listOf("t3-3"), warningsAt11.filter { it.member.node == tag3 }.map { it.observation?.id })

        // Unaffected tag1 stale timer keeps running and fires right at 8 + 120.001 s.
        val wake = fast.nextWakeAt(t(11))!!
        assertEquals(t(8) + 120_001L, wake)
        val stale = fast.tick(wake)
        assertEquals(listOf(WarningKind.GPS_STALE to tag1), stale.filter { it.member.node == tag1 }.map { it.kind to it.member.node })
    }

    @Test
    fun olderCheckpointVersionAndCorruptSelectiveFrameFallBackSafely() {
        // 1) Older checkpoint version (0x42480302) -> clean fallback with exact reason.
        val dir1 = tmp.newFolder()
        val jDir1 = File(dir1, "journal")
        val cpFile1 = File(dir1, "recovery.checkpoint")
        val l1 = FlightLog(cfg, FileFlightJournal(jDir1))
        assertTrue(l1.verifyReceiver(rx, "s1", base))
        stage(l1)
        launch(l1, "l1", tag1, "f1", 1)
        obs(l1, "o2", tag1, 2, 2, inside())
        assertTrue(l1.flush())
        // Write valid CRC32 header with old version 0x42480302.
        val baos = ByteArrayOutputStream()
        DataOutputStream(baos).use { it.writeInt(0x42480302); it.writeLong(0L) }
        val payload = baos.toByteArray()
        val crc = CRC32().apply { update(payload) }.value.toInt()
        DataOutputStream(baos).use { it.writeInt(crc) }
        cpFile1.writeBytes(baos.toByteArray())

        val reopened1 = FlightLog(cfg, FileFlightJournal(jDir1), resumedAt = t(5), checkpointStore = FileFlightCheckpointStore(cpFile1))
        assertFalse(reopened1.recoveredFromCheckpoint)
        assertEquals("checkpoint_incompatible_version", reopened1.checkpointFallbackReason)
        assertEquals(1, reopened1.evidenceFor(tag1).size)

        // 2) Corrupt omitted pre-checkpoint frame hit during live selective resolution -> faults & suppresses all-clear
        //    without emitting a false outside warning or stopping tag1's no-fix timer!
        val dir2 = tmp.newFolder()
        val jDir2 = File(dir2, "journal")
        val cpStore2 = FileFlightCheckpointStore(File(dir2, "recovery.checkpoint"))
        val l2 = FlightLog(cfg, FileFlightJournal(jDir2), checkpointStore = cpStore2)
        assertTrue(l2.verifyReceiver(rx, "s1", base))
        stage(l2, setOf(tag1, tag2))
        launch(l2, "l1", tag1, "f1", 1)
        launch(l2, "l2", tag2, "f2", 1)
        for (s in 2..6) {
            obs(l2, "t2-$s", tag2, s, s, inside())
            assertTrue(l2.flush())
        }
        assertTrue(l2.writeCheckpoint())

        // Corrupt frame containing t2-3 (omitted pre-checkpoint frame, NOT tail frame).
        // Frame sequence: 1=binding, 2=stage, 3=l1, 4=l2, 5=t2-2, 6=t2-3
        val targetFrame = File(jDir2, "0000000000000006.frame")
        val bytes = targetFrame.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
        targetFrame.writeBytes(bytes)

        val fast2 = FlightLog(cfg, FileFlightJournal(jDir2), resumedAt = t(7), checkpointStore = cpStore2)
        assertTrue(fast2.recoveredFromCheckpoint)
        assertTrue(fast2.verifyReceiver(rx, "s2", t(7)))
        // Live conflicting delayed outside fix for tag2 tries to read corrupted frame 5.
        assertNotNull(fast2.observe(FlightObservation("t2-3-out", "diff", tag2, "H01", rx, "s2", t(3), t(8), ObservationSource.LIVE, outsideFar())))
        val w8 = fast2.tick(t(8))
        assertTrue("Uncertain node must not emit spurious unverified outside warning", w8.none { it.member.node == tag2 && it.kind == WarningKind.HISTORICAL_OUTSIDE })
        val snap8 = fast2.snapshot(t(8))
        assertNotNull(snap8.storageFault)
        assertFalse(snap8.allInside)
        // Unaffected tag1 timer still fires on time!
        val wNoFix = fast2.tick(t(1) + 120_001L)
        assertEquals(listOf(WarningKind.NO_VALID_FIX to tag1), wNoFix.filter { it.member.node == tag1 }.map { it.kind to it.member.node })
    }
}
