package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Differential restart tests. Compare the same immutable journal with and without a checkpoint.
 * No radio, clock, fixture files or Android framework required. */
class BH03BReviewTest {
    @get:Rule val tmp = TemporaryFolder()
    private val base = 1_800_000_000_000L
    private val rx = "!0000f001"
    private val tag = "!00000001"
    private val member = FlightMember(tag, "f1")
    private val config = FlightLogConfig("audit", "H01", rx, setOf(rx))
    private val dir by lazy { tmp.newFolder() }
    private val store by lazy { FileFlightCheckpointStore(File(dir, "recovery.checkpoint")) }
    private fun time(s: Int) = base + s * 1000L
    private fun open(fast: Boolean, now: Long? = null) = FlightLog(config,
        FileFlightJournal(File(dir, "journal")), resumedAt = now, checkpointStore = if (fast) store else null)

    private fun commit(log: FlightLog, action: FlightAction) {
        val result = log.applyAuthorized(action, action.authoredAt)
        assertEquals(result.toString(), ApplyStatus.COMMITTED, result.status)
    }

    private fun seed(launch: Boolean = true): FlightLog {
        val log = open(true)
        assertTrue(log.verifyReceiver(rx, "link", base))
        commit(log, FlightAction("stage", "audit", "H01", base, ActionKind.STAGE,
            selected = setOf(tag), expectedCount = 1))
        if (launch) commit(log, FlightAction("launch", "audit", "H01", time(1), ActionKind.LAUNCH,
            members = listOf(member), effectiveAt = time(1)))
        return log
    }

    private fun add(log: FlightLog, measured: Int, received: Int = measured, outside: Boolean = false) {
        val pos = if (outside) FlightPoint(41.7, 44.805, PointZone.OUTSIDE_FAR)
            else FlightPoint(41.7, 44.8, PointZone.INSIDE)
        val id = "gps-$measured-$received-$outside"
        val ev = checkNotNull(log.observe(FlightObservation(id, "audit", tag, "H01", rx, "link",
            time(measured), time(received), ObservationSource.LIVE, pos)))
        assertNull(ev.issue)
    }

    private fun save(log: FlightLog) {
        assertTrue(log.flush())
        assertTrue(log.writeCheckpoint())
    }

    private fun compareAt(second: Int, expected: List<WarningKind>) {
        val now = time(second)
        val full = open(false, now)
        val fast = open(true, now)
        val reference = full.tick(now)
        assertEquals("Reference fixture", expected, reference.map { it.kind })
        val actual = fast.tick(now)
        assertEquals("Dispatch before history hydration", reference.map { it.kind }, actual.map { it.kind })
        assertEquals("Exact points, identities and deadlines", reference, actual)
        assertEquals(full.snapshot(now).fresh, fast.snapshot(now).fresh)
        assertEquals(full.nextWakeAt(now), fast.nextWakeAt(now))
        assertTrue(fast.hydrateDeferredHistory())
        assertEquals(full.evidenceFor(tag), fast.evidenceFor(tag))
        assertEquals(full.tick(now), fast.tick(now))
        assertEquals(full.snapshot(now).warningHistory, fast.snapshot(now).warningHistory)
    }

    @Test fun ordinaryTailAndMassAgeBoundary() {
        val log = seed()
        for (s in 2..8) add(log, s)
        save(log)
        add(log, 9)
        assertTrue(log.flush())
        compareAt(136, listOf(WarningKind.GPS_STALE))
    }

    @Test fun splitTieInsideBeforeCheckpointOutsideAfter() {
        val log = seed()
        for (s in 2..8) add(log, s)
        save(log)
        // Same measurement time as an earlier inside point, now with conflicting coordinates.
        add(log, 3, received = 9, outside = true)
        assertTrue(log.tick(time(9)).isEmpty())
        assertTrue(log.flush())
        compareAt(10, emptyList())
    }

    @Test fun sameTieBothBeforeCheckpoint() {
        val log = seed()
        for (s in 2..8) add(log, s)
        add(log, 3, received = 9, outside = true)
        save(log)
        compareAt(10, emptyList())
    }

    @Test fun trulyDelayedOutsideInTailStillWarns() {
        val log = seed()
        for (s in 2..8) if (s != 3) add(log, s)
        save(log)
        add(log, 3, received = 9, outside = true)
        assertTrue(log.flush())
        compareAt(10, listOf(WarningKind.HISTORICAL_OUTSIDE))
    }

    private fun missedDeparture(checkpointBeforeCorrection: Boolean) {
        val log = seed(launch = false)
        for (s in 2..8) add(log, s, outside = s == 3)
        assertTrue(log.tick(time(8)).isEmpty())
        if (checkpointBeforeCorrection) save(log) else assertTrue(log.flush())
        // A missed takeoff is corrected after receipt. Simulate restart after the action
        // commits but before the controller can record the historical warning.
        commit(log, FlightAction("correct", "audit", "H01", time(10), ActionKind.CORRECT_LAUNCH,
            members = listOf(member), effectiveAt = time(1), reason = "Observed departure"))
        if (!checkpointBeforeCorrection) save(log)
        compareAt(17, listOf(WarningKind.HISTORICAL_OUTSIDE))
    }

    @Test fun correctionAfterCheckpointRecoversOlderOutsidePoint() = missedDeparture(true)
    @Test fun correctionBeforeCheckpointControl() = missedDeparture(false)

    @Test fun liveSessionRetirementWithTailReconnect() {
        val log = seed()
        add(log, 2)
        save(log)
        log.receiverGap(time(3))
        assertTrue(log.verifyReceiver(rx, "link2", time(4)))
        assertTrue(log.flush())
        val fast = open(true, time(5))
        assertFalse(fast.verifyReceiver(rx, "link", time(6)))
        assertFalse(fast.verifyReceiver(rx, "link2", time(7)))
        assertTrue(fast.verifyReceiver(rx, "link3", time(8)))
    }

    @Test fun movingLaunchEarlierInTailRestoresOldBoundaryEvidence() {
        val log = seed(launch = false)
        for (s in 2..6) add(log, s, outside = s == 3)
        commit(log, FlightAction("launch", "audit", "H01", time(7), ActionKind.LAUNCH,
            members = listOf(member), effectiveAt = time(7)))
        for (s in 7..9) add(log, s)
        assertTrue(log.tick(time(9)).isEmpty())
        save(log)
        commit(log, FlightAction("correct", "audit", "H01", time(10), ActionKind.CORRECT_LAUNCH,
            members = listOf(member), effectiveAt = time(1), targetAction = "launch",
            reason = "Earlier departure independently confirmed"))
        compareAt(17, listOf(WarningKind.HISTORICAL_OUTSIDE))
    }

    @Test fun conflictingTailNeverReachesPresenterOrDurableHistory() {
        val log = seed()
        for (s in 2..8) add(log, s)
        save(log)
        add(log, 3, received = 9, outside = true)
        assertTrue(log.tick(time(9)).isEmpty())
        assertTrue(log.flush())
        val now = time(10)
        assertTrue(open(false, now).tick(now).isEmpty())
        val clock = FakeFlightClock(wallMs = now)
        val presenter = FakeWarningPresenter(clock)
        val controller = FlightLogController(clock, FakeDeadlineScheduler(clock), presenter,
            { _, _ -> FileFlightJournal(File(dir, "journal")) }, InMemoryWaveConfigStore(),
            DirectExecutorService(), checkpointStoreFactory = { _, _ -> store })
        val cfg = WaveActivationConfig("audit", "H01", ReceiverBinding(rx, "AA:BB:CC:DD:EE:01", true),
            excludedNodeIds = setOf(rx), boundary = TestBoundaries.FIELD_A)
        controller.restoreWave(cfg).join()
        assertTrue(controller.flushNow().join())
        controller.shutdown()
        val posted = presenter.calls.map { it.alert.warning.kind }
        val persisted = open(false, now + 1).snapshot(now + 1).warningHistory.map { it.kind }
        assertTrue("Spurious warning posted=$posted persisted=$persisted", posted.isEmpty() && persisted.isEmpty())
    }
}
