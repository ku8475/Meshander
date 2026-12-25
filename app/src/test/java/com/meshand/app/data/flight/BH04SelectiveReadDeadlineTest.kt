package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FileFlightCheckpointStore
import com.meshand.app.domain.flightlog.FileFlightJournal
import com.meshand.app.domain.flightlog.FlightAction
import com.meshand.app.domain.flightlog.FlightLog
import com.meshand.app.domain.flightlog.FlightLogConfig
import com.meshand.app.domain.flightlog.FlightMember
import com.meshand.app.domain.flightlog.FlightObservation
import com.meshand.app.domain.flightlog.FlightPoint
import com.meshand.app.domain.flightlog.ObservationSource
import com.meshand.app.domain.flightlog.PointZone
import com.meshand.app.domain.flightlog.SequencedJournalRead
import com.meshand.app.domain.flightlog.WarningKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * BH-04 Section 4 regression tests proving selective historical frame reads never block
 * another tag's warning deadline lane during unhydrated checkpoint recovery, while retaining
 * explicit uncertainty for the affected tag and re-evaluating accurately in order once resolved.
 */
class BH04SelectiveReadDeadlineTest {
    @get:Rule val tmp = TemporaryFolder()
    private val base = 1_800_000_000_000L
    private val rx = "!0000f001"
    private val tagA = "!00000001"
    private val tagB = "!00000002"
    private val cfg = FlightLogConfig("sel-lane", "H01", rx, setOf(rx))

    private fun t(s: Int) = base + s * 1_000L

    private fun prepareCheckpointJournal(dir: File): Pair<File, File> {
        val jDir = File(dir, "journal")
        val cpFile = File(dir, "recovery.checkpoint")
        val log = FlightLog(cfg, FileFlightJournal(jDir), checkpointStore = FileFlightCheckpointStore(cpFile))
        assertTrue(log.verifyReceiver(rx, "s1", base))
        assertEquals(
            ApplyStatus.COMMITTED,
            log.applyAuthorized(
                FlightAction("stage", cfg.wave, "H01", base, ActionKind.STAGE, selected = setOf(tagA, tagB), expectedCount = 2),
                base,
            ).status,
        )
        assertEquals(
            ApplyStatus.COMMITTED,
            log.applyAuthorized(
                FlightAction(
                    "launch", cfg.wave, "H01", t(1), ActionKind.LAUNCH,
                    members = listOf(FlightMember(tagA, "fA"), FlightMember(tagB, "fB")),
                    effectiveAt = t(1),
                ),
                t(1),
            ).status,
        )
        // Tag A gets an inside fix at s=2 -> stale at s=2 + 120.001 s.
        assertNotNull(
            log.observe(
                FlightObservation(
                    "a-2", cfg.wave, tagA, "H01", rx, "s1", t(2), t(2), ObservationSource.LIVE,
                    FlightPoint(TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, PointZone.INSIDE),
                ),
            ),
        )
        assertTrue(log.flush())
        // Tag B gets omitted pre-checkpoint inside fixes at s=2..6 (s=3 will be matched by a live tie).
        for (s in 2..6) {
            assertNotNull(
                log.observe(
                    FlightObservation(
                        "b-$s", cfg.wave, tagB, "H01", rx, "s1", t(s), t(s), ObservationSource.LIVE,
                        FlightPoint(TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, PointZone.INSIDE),
                    ),
                ),
            )
            assertTrue(log.flush())
        }
        assertTrue(log.writeCheckpoint())
        return jDir to cpFile
    }

    @Test
    fun blockedSelectiveReadForTagBDoesNotDelayTagADeadlineAndReevaluatesSplitTieAndDelayedOutside() {
        val (jDir, cpFile) = prepareCheckpointJournal(tmp.newFolder())
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val readCalls = AtomicInteger(0)
        val selExec = Executors.newSingleThreadExecutor()
        try {
            val journal = object : FileFlightJournal(jDir) {
                override fun readFrames(sequences: Collection<Long>): SequencedJournalRead {
                    readCalls.incrementAndGet()
                    readEntered.countDown()
                    releaseRead.await(10, TimeUnit.SECONDS)
                    return super.readFrames(sequences)
                }
            }
            val fast = FlightLog(
                config = cfg,
                journal = journal,
                resumedAt = t(7),
                checkpointStore = FileFlightCheckpointStore(cpFile),
                deferSelectiveReadsToCaller = true,
            )
            assertTrue(fast.recoveredFromCheckpoint)
            assertFalse(fast.isHistoryHydrated)
            fast.setAuthorityUncertain(false)
            assertTrue(fast.verifyReceiver(rx, "s2", t(7)))

            // Live conflicting delayed outside fix for Tag B matching omitted b-3.
            assertNotNull(
                fast.observe(
                    FlightObservation(
                        "b-3-out", cfg.wave, tagB, "H01", rx, "s2", t(3), t(8), ObservationSource.LIVE,
                        FlightPoint(TestBoundaries.OUTSIDE_FAR_LAT, TestBoundaries.OUTSIDE_FAR_LON, PointZone.OUTSIDE_FAR),
                    ),
                ),
            )
            assertTrue(fast.hasPendingSelectiveReads())

            // Start selective resolution strictly off the deadline lane.
            val resolveFuture = selExec.submit { fast.resolvePendingSelectiveFrames() }
            assertTrue("Selective read should enter readFrames off deadline lane", readEntered.await(5, TimeUnit.SECONDS))

            // While Tag B's selective read is STILL BLOCKED:
            val blockedSnap = fast.snapshot(t(8))
            assertTrue("Tag B must stay uncertain while selective read is blocked", tagB in blockedSnap.uncertainNodes)
            assertTrue("Tag B must be locationUnknown while blocked", tagB in blockedSnap.locationUnknown)
            assertFalse("allInside must stay false while any node is uncertain", blockedSnap.allInside)
            val blockedWarnings = fast.tick(t(8))
            assertTrue(
                "Tag B must not emit premature outside warning while selective read is blocked",
                blockedWarnings.none { it.member.node == tagB },
            )

            // Tag A's 120.001 s deadline MUST evaluate and fire IMMEDIATELY without waiting for Tag B!
            val tagAExpiryUtc = t(2) + 120_001L
            val nextWake = fast.nextWakeAt(t(8))
            assertEquals(tagAExpiryUtc, nextWake)
            val dueWarnings = fast.tick(tagAExpiryUtc)
            assertEquals(
                listOf(WarningKind.GPS_STALE to tagA),
                dueWarnings.filter { it.member.node == tagA }.map { it.kind to it.member.node },
            )

            // Release Tag B's selective read and verify split-tie resolves with zero false warning.
            releaseRead.countDown()
            resolveFuture.get(5, TimeUnit.SECONDS)
            assertFalse(fast.hasPendingSelectiveReads())
            val resolvedSnap = fast.snapshot(tagAExpiryUtc)
            assertFalse(tagB in resolvedSnap.uncertainNodes)
            val afterWarnings = fast.tick(tagAExpiryUtc)
            assertTrue(
                "Split tie (inside b-3 vs outside at t=3) must NOT emit a false outside warning",
                afterWarnings.none {
                    it.member.node == tagB && (
                        it.kind == WarningKind.FIRST_OUTSIDE_PENDING ||
                            it.kind == WarningKind.HISTORICAL_OUTSIDE
                        )
                },
            )
            assertTrue(readCalls.get() >= 1)

            // Also confirm a true delayed outside fix at an unused timestamp (t=3.5s) DOES emit HISTORICAL_OUTSIDE!
            assertNotNull(
                fast.observe(
                    FlightObservation(
                        "b-35-out", cfg.wave, tagB, "H01", rx, "s2", t(3) + 500L, tagAExpiryUtc + 1_000L,
                        ObservationSource.LIVE,
                        FlightPoint(TestBoundaries.OUTSIDE_FAR_LAT, TestBoundaries.OUTSIDE_FAR_LON, PointZone.OUTSIDE_FAR),
                    ),
                ),
            )
            val histWarnings = fast.tick(tagAExpiryUtc + 1_000L)
            assertTrue(
                "True delayed outside fix must emit HISTORICAL_OUTSIDE",
                histWarnings.any { it.member.node == tagB && it.kind == WarningKind.HISTORICAL_OUTSIDE },
            )
        } finally {
            releaseRead.countDown()
            selExec.shutdownNow()
        }
    }

    @Test
    fun realElapsedTimeCheckTagADispatchesBeforeDelayedTagBReadFinishes() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val cpFile = File(dir, "recovery.checkpoint")
        val prepCfg = FlightLogConfig("real-sel", "H01", rx, setOf(rx))
        val prep = FlightLog(prepCfg, FileFlightJournal(jDir), checkpointStore = FileFlightCheckpointStore(cpFile))
        assertTrue(prep.verifyReceiver(rx, "s1", base))
        assertEquals(
            ApplyStatus.COMMITTED,
            prep.applyAuthorized(
                FlightAction("s", prepCfg.wave, "H01", base, ActionKind.STAGE, selected = setOf(tagA, tagB), expectedCount = 2),
                base,
            ).status,
        )
        assertEquals(
            ApplyStatus.COMMITTED,
            prep.applyAuthorized(
                FlightAction(
                    "l", prepCfg.wave, "H01", t(1), ActionKind.LAUNCH,
                    members = listOf(FlightMember(tagA, "fA"), FlightMember(tagB, "fB")),
                    effectiveAt = t(1),
                ),
                t(1),
            ).status,
        )
        assertNotNull(
            prep.observe(
                FlightObservation(
                    "a-1", prepCfg.wave, tagA, "H01", rx, "s1", t(2), t(2),
                    ObservationSource.LIVE, FlightPoint(TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, PointZone.INSIDE),
                ),
            ),
        )
        assertTrue(prep.flush())
        for (s in 2..6) {
            assertNotNull(
                prep.observe(
                    FlightObservation(
                        "b-$s", prepCfg.wave, tagB, "H01", rx, "s1", t(s), t(s),
                        ObservationSource.LIVE, FlightPoint(TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, PointZone.INSIDE),
                    ),
                ),
            )
            assertTrue(prep.flush())
        }
        assertTrue(prep.writeCheckpoint())

        val readEntered = CountDownLatch(1)
        val tagADispatched = CountDownLatch(1)
        val tagBReadDone = CountDownLatch(1)
        val tagADispatchMs = AtomicLong(-1L)
        val tagBReadDoneMs = AtomicLong(-1L)
        val startNs = System.nanoTime()
        val deadlineExec = Executors.newSingleThreadScheduledExecutor()
        val selExec = Executors.newSingleThreadExecutor()
        try {
            val fast = FlightLog(
                config = prepCfg,
                journal = object : FileFlightJournal(jDir) {
                    override fun readFrames(sequences: Collection<Long>): SequencedJournalRead {
                        readEntered.countDown()
                        Thread.sleep(1_200L)
                        val res = super.readFrames(sequences)
                        tagBReadDoneMs.set((System.nanoTime() - startNs) / 1_000_000L)
                        tagBReadDone.countDown()
                        return res
                    }
                },
                resumedAt = t(7),
                checkpointStore = FileFlightCheckpointStore(cpFile),
                deferSelectiveReadsToCaller = true,
            )
            assertTrue(fast.recoveredFromCheckpoint)
            assertFalse(fast.isHistoryHydrated)
            assertTrue(fast.verifyReceiver(rx, "s2", t(7)))

            // Trigger Tag B selective read (will sleep 1,200 ms on selExec).
            assertNotNull(
                fast.observe(
                    FlightObservation(
                        "b-3-out", prepCfg.wave, tagB, "H01", rx, "s2", t(3), t(8),
                        ObservationSource.LIVE,
                        FlightPoint(TestBoundaries.OUTSIDE_FAR_LAT, TestBoundaries.OUTSIDE_FAR_LON, PointZone.OUTSIDE_FAR),
                    ),
                ),
            )
            selExec.submit { fast.resolvePendingSelectiveFrames() }
            assertTrue(readEntered.await(5, TimeUnit.SECONDS))

            // Schedule Tag A deadline 200 ms out on the independent deadline lane.
            deadlineExec.schedule({
                val warnings = fast.tick(t(2) + 120_001L)
                if (warnings.any { it.member.node == tagA && it.kind == WarningKind.GPS_STALE }) {
                    tagADispatchMs.set((System.nanoTime() - startNs) / 1_000_000L)
                    tagADispatched.countDown()
                }
            }, 200L, TimeUnit.MILLISECONDS)

            assertTrue("Tag A stale warning must dispatch", tagADispatched.await(5, TimeUnit.SECONDS))
            assertTrue("Tag B selective read must complete", tagBReadDone.await(5, TimeUnit.SECONDS))
            println("BH04_REAL_SELECTIVE_TIMING tagADispatchMs=${tagADispatchMs.get()} tagBReadDoneMs=${tagBReadDoneMs.get()}")
            assertTrue(
                "Tag A (${tagADispatchMs.get()} ms) must dispatch well before delayed Tag B read finishes (${tagBReadDoneMs.get()} ms)",
                tagADispatchMs.get() < tagBReadDoneMs.get(),
            )
        } finally {
            deadlineExec.shutdownNow()
            selExec.shutdownNow()
        }
    }
}
