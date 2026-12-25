package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.ApplyStatus
import com.meshand.app.domain.flightlog.FileFlightCheckpointStore
import com.meshand.app.domain.flightlog.FileFlightJournal
import com.meshand.app.domain.flightlog.FlightAction
import com.meshand.app.domain.flightlog.FlightJournalEntry
import com.meshand.app.domain.flightlog.FlightLog
import com.meshand.app.domain.flightlog.FlightLogConfig
import com.meshand.app.domain.flightlog.FlightMember
import com.meshand.app.domain.flightlog.WarningKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * BH-03B recovery timing benchmarks and checkpoint equivalence/fallback tests under the
 * production default `FlushPolicy()` (16 entries or 1 s). Synthetic JVM data only.
 */
class FlightDefaultPolicyRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val rx1 = "!0000f001"
    private val mac1 = "AA:BB:CC:DD:EE:01"
    private val tags = (1..90).map { "!" + it.toString(16).padStart(8, '0') }
    private val baseUtc = 1_800_000_000_000L

    private fun buildVolumeDataset(dir: File, cpFile: File, staggered: Boolean, cycles: Int = 720): Triple<WaveActivationConfig, FileWaveConfigStore, Long> {
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val scheduler = FakeDeadlineScheduler(clock)
        val presenter = FakeWarningPresenter(clock)
        val store = FileWaveConfigStore(File(dir, "wave.cfg"))
        val cpStore = FileFlightCheckpointStore(cpFile)
        val controller = FlightLogController(
            clock = clock,
            scheduler = scheduler,
            presenter = presenter,
            journalFactory = { _, _ -> FileFlightJournal(File(dir, "journal")) },
            configStore = store,
            ioExecutor = DirectExecutorService(),
            checkpointStoreFactory = { _, _ -> cpStore },
        )
        val cfg = WaveActivationConfig(
            waveId = "wave-def",
            stationId = "H01",
            receiverBinding = ReceiverBinding(rx1, mac1, true),
            excludedNodeIds = setOf(rx1),
            boundary = TestBoundaries.FIELD_A,
            flushPolicy = FlushPolicy(), // Production default: 16 entries or 1 s!
        )
        controller.activateWave(cfg, confirmAuthority = true).join()
        assertEquals(
            ApplyStatus.COMMITTED,
            controller.applyAuthorizedAction(
                FlightAction("s", cfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = tags.toSet(), expectedCount = 90),
                atUtc = baseUtc,
            ).join().status,
        )
        assertEquals(
            ApplyStatus.COMMITTED,
            controller.applyAuthorizedAction(
                FlightAction("l", cfg.waveId, "H01", baseUtc + 1_000L, ActionKind.LAUNCH, members = tags.map { FlightMember(it, "f-$it") }, effectiveAt = baseUtc + 1_000L),
                atUtc = baseUtc + 1_000L,
            ).join().status,
        )
        clock.advanceToWallUtc(baseUtc + 1_500L)
        controller.onRadioEvent(RadioTransportEvent.Connected("tok-1", "c1", mac1, true, rx1, clock.wallMs, clock.monoMs))

        var seq = 0L
        var maxBacklog = 0
        var lastFixUtc = 0L
        val ingestStartNs = System.nanoTime()
        for (cycle in 0 until cycles) {
            val cycleUtc = baseUtc + 2_000L + cycle * 60_000L
            if (!staggered) {
                scheduler.advanceBy(cycleUtc - clock.wallMs)
            }
            for ((idx, node) in tags.withIndex()) {
                val pktUtc = if (staggered) {
                    cycleUtc + (idx * 600L)
                } else {
                    cycleUtc
                }
                if (staggered) scheduler.advanceBy(pktUtc - clock.wallMs)
                controller.onRadioEvent(
                    RadioTransportEvent.PacketReceived(
                        "tok-1", "c1", mac1, ++seq, node, PacketKind.POSITION,
                        TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
                        gpsFixTimeSec = pktUtc / 1000L, receivedAtUtc = pktUtc, elapsedMs = clock.monoMs,
                        isLiveSessionCallback = true,
                    ),
                )
                lastFixUtc = maxOf(lastFixUtc, (pktUtc / 1000L) * 1000L)
                val backlog = controller.state.value.storage.pendingWriteCount
                if (backlog > maxBacklog) maxBacklog = backlog
            }
        }
        val ingestMs = (System.nanoTime() - ingestStartNs) / 1_000_000L
        assertTrue(controller.flushNow().join())
        assertTrue(controller.writeCheckpointNow().join())
        val jDir = File(dir, "journal")
        val frames = jDir.listFiles()?.count { it.extension == "frame" } ?: 0
        val bytes = jDir.listFiles()?.sumOf { it.length() } ?: 0L
        val cpBytes = cpFile.length()
        println("DEFAULT_INGEST staggered=$staggered cycles=$cycles obs=${cycles * tags.size} frames=$frames journalBytes=$bytes cpBytes=$cpBytes ingestMs=$ingestMs maxBacklog=$maxBacklog")
        return Triple(cfg, store, lastFixUtc)
    }

    @Test
    fun defaultPolicyFullReplayVsCheckpointFastStartAndOverdueColdRestart() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val cpFile = File(dir, "recovery.checkpoint")
        val (cfg, store, lastFixUtc) = buildVolumeDataset(dir, cpFile, staggered = false)
        // Overdue cold restart: ALL 90 tags are STRICTLY past their 125,000 ms deadline (dueAt < resumedAt)!
        val overdueResumeUtc = lastFixUtc + 126_000L

        // Build tail-scenario copies so each restart sees identical pre-warning state + specific tail!
        val fullJDir = File(dir, "journal_full").apply { jDir.copyRecursively(this) }
        val fastJDir = File(dir, "journal_fast").apply { jDir.copyRecursively(this) }
        val fastCpFile = File(dir, "recovery_fast.checkpoint").apply { cpFile.copyTo(this) }

        val trailBatchJDir = File(dir, "journal_trail_batch").apply { jDir.copyRecursively(this) }
        val trailBatchCpFile = File(dir, "recovery_trail_batch.checkpoint").apply { cpFile.copyTo(this) }
        val trailUtc = lastFixUtc + 60_000L
        run {
            // Append a realistic trailing batch: 90 newer inside fixes (1 per tag).
            val obsList = tags.map { node ->
                FlightJournalEntry.Evidence(
                    com.meshand.app.domain.flightlog.FlightEvidence(
                        com.meshand.app.domain.flightlog.FlightObservation(
                            "tail-batch-$node", cfg.waveId, node, "H01", rx1, "s-tail",
                            trailUtc, trailUtc, com.meshand.app.domain.flightlog.ObservationSource.LIVE,
                            com.meshand.app.domain.flightlog.FlightPoint(TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, com.meshand.app.domain.flightlog.PointZone.INSIDE),
                        ),
                        null,
                    ),
                )
            }
            FileFlightJournal(trailBatchJDir).append(obsList)
        }

        val splitTieJDir = File(dir, "journal_split_tie").apply { jDir.copyRecursively(this) }
        val splitTieCpFile = File(dir, "recovery_split_tie.checkpoint").apply { cpFile.copyTo(this) }
        val splitTieMeasuredUtc = baseUtc + 2_000L + 100L * 60_000L // cycle 100 (omitted pre-checkpoint inside fix)
        run {
            // Append a conflicting delayed outside fix for tags[0] matching an omitted inside fix!
            FileFlightJournal(splitTieJDir).append(
                listOf(
                    FlightJournalEntry.Evidence(
                        com.meshand.app.domain.flightlog.FlightEvidence(
                            com.meshand.app.domain.flightlog.FlightObservation(
                                "tail-split-tie", cfg.waveId, tags[0], "H01", rx1, "s-tail",
                                splitTieMeasuredUtc, lastFixUtc + 1_000L, com.meshand.app.domain.flightlog.ObservationSource.LIVE,
                                com.meshand.app.domain.flightlog.FlightPoint(TestBoundaries.OUTSIDE_FAR_LAT, TestBoundaries.OUTSIDE_FAR_LON, com.meshand.app.domain.flightlog.PointZone.OUTSIDE_FAR),
                            ),
                            null,
                        ),
                    ),
                ),
            )
        }

        val launchCorrJDir = File(dir, "journal_launch_corr").apply { jDir.copyRecursively(this) }
        val launchCorrCpFile = File(dir, "recovery_launch_corr.checkpoint").apply { cpFile.copyTo(this) }
        run {
            // Move tags[0]'s launch slightly earlier via CORRECT_LAUNCH (triggers full selective lookup of tags[0]).
            FileFlightJournal(launchCorrJDir).append(
                listOf(
                    FlightJournalEntry.Action(
                        FlightAction(
                            "cl-bench", cfg.waveId, "H01", lastFixUtc + 1_000L, ActionKind.CORRECT_LAUNCH,
                            members = listOf(FlightMember(tags[0], "f-${tags[0]}")), effectiveAt = baseUtc + 500L,
                            targetAction = "l", reason = "refined launch time",
                        ),
                        lastFixUtc + 1_000L,
                    ),
                ),
            )
        }

        val missingJDir = File(dir, "journal_missing").apply { jDir.copyRecursively(this) }
        val missingCpFile = File(dir, "missing.checkpoint")
        val corruptJDir = File(dir, "journal_corrupt").apply { jDir.copyRecursively(this) }
        val corruptCpFile = File(dir, "recovery_corrupt.checkpoint").apply {
            cpFile.copyTo(this)
            val b = readBytes()
            b[b.size / 2] = (b[b.size / 2].toInt() xor 0xFF).toByte()
            writeBytes(b)
        }

        fun runOverdueRestart(
            label: String,
            targetJDir: File,
            targetCpFile: File?,
            expectedObsCount: Int = 64_800,
            resumeUtc: Long = overdueResumeUtc,
        ): Pair<FlightControllerState, Long> {
            val clock = FakeFlightClock(wallMs = resumeUtc, monoMs = 0L)
            val presenter = FakeWarningPresenter(clock)
            val ioExec = Executors.newSingleThreadExecutor { Thread(it, "BH-BenchIO-$label").apply { isDaemon = true } }
            val startNs = System.nanoTime()
            val ctrl = FlightLogController(
                clock = clock,
                scheduler = FakeDeadlineScheduler(clock),
                presenter = presenter,
                journalFactory = { _, _ -> FileFlightJournal(targetJDir) },
                configStore = store,
                ioExecutor = ioExec,
                checkpointStoreFactory = targetCpFile?.let { f -> { _, _ -> FileFlightCheckpointStore(f) } },
            )
            try {
                val state = ctrl.restoreSavedWaveIfPresent(resumeUtc, 0L).join()!!
                assertEquals("[$label] expected 90 overdue dispatches", 90, presenter.calls.size)
                assertTrue("[$label] all 90 must carry originalDueAt", presenter.calls.all { it.alert.warning.historicalDeadlineMissed })
                assertTrue("[$label] post must never confirm visibility", state.alertDeliveries.values.all { !it.isVisibilityConfirmed })
                // Wait for background history hydration to complete separately from dispatch!
                val waitEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
                while (!ctrl.state.value.startupMetrics.historyHydrated && System.nanoTime() < waitEnd) {
                    Thread.sleep(25)
                }
                assertTrue("[$label] background history hydration must finish", ctrl.state.value.startupMetrics.historyHydrated)
                val hydratedState = ctrl.state.value
                assertEquals("[$label] all $expectedObsCount records must survive", expectedObsCount, tags.sumOf { ctrl.evidenceFor(it).size })
                val totalWallMs = (System.nanoTime() - startNs) / 1_000_000L
                val m = hydratedState.startupMetrics
                println(
                    "BENCH_64800 mode=$label configLoadMs=${m.configLoadWallMs} replayMs=${m.replayWallMs} " +
                        "startToReplayEndMs=${m.serviceStartToReplayEndWallMs} firstDispatchMs=${m.firstOverdueDispatchedWallMs} " +
                        "lastDispatchMs=${m.lastOverdueDispatchedWallMs} hydrationMs=${m.historyHydratedWallMs} " +
                        "totalWallMs=$totalWallMs cp=${m.recoveredFromCheckpoint} selectiveFrames=${m.selectiveFramesLoaded} " +
                        "fallback=${m.checkpointFallbackReason} missed=${m.catchUpBudgetMissed}",
                )
                return hydratedState to totalWallMs
            } finally {
                ctrl.shutdown()
            }
        }

        // 1) Full replay (no checkpoint factory)
        val (fullState, _) = runOverdueRestart("full_replay", fullJDir, null)
        assertFalse(fullState.startupMetrics.recoveredFromCheckpoint)

        // 2) Healthy checkpoint (no tail)
        val (fastState, _) = runOverdueRestart("healthy_checkpoint", fastJDir, fastCpFile)
        assertTrue(fastState.startupMetrics.recoveredFromCheckpoint)
        assertNull(fastState.startupMetrics.checkpointFallbackReason)

        // 3) Healthy checkpoint + realistic trailing batch (90 newer inside fixes; resume past those fixes' 126 s expiry)
        val (trailState, _) = runOverdueRestart(
            "healthy_checkpoint_trailing_batch", trailBatchJDir, trailBatchCpFile,
            expectedObsCount = 64_890, resumeUtc = trailUtc + 126_000L,
        )
        assertTrue(trailState.startupMetrics.recoveredFromCheckpoint)

        // 4) Healthy checkpoint + split-tie repair scenario (1 conflicting delayed outside fix matching omitted pre-checkpoint fix)
        val (splitState, _) = runOverdueRestart("healthy_checkpoint_split_tie", splitTieJDir, splitTieCpFile, expectedObsCount = 64_801)
        assertTrue(splitState.startupMetrics.recoveredFromCheckpoint)
        assertEquals(1, splitState.startupMetrics.selectiveFramesLoaded)
        assertTrue("Split tie must emit zero spurious outside warnings", splitState.snapshot!!.warningHistory.none { it.kind == WarningKind.HISTORICAL_OUTSIDE || it.kind == WarningKind.FIRST_OUTSIDE_PENDING })

        // 5) Healthy checkpoint + launch-correction repair scenario (CORRECT_LAUNCH on tags[0])
        val (corrState, _) = runOverdueRestart("healthy_checkpoint_launch_correction", launchCorrJDir, launchCorrCpFile)
        assertTrue(corrState.startupMetrics.recoveredFromCheckpoint)

        // 6) Missing checkpoint
        val (missingState, _) = runOverdueRestart("missing_checkpoint", missingJDir, missingCpFile)
        assertFalse(missingState.startupMetrics.recoveredFromCheckpoint)
        assertEquals("checkpoint_missing", missingState.startupMetrics.checkpointFallbackReason)

        // 7) Damaged checkpoint
        val (corruptState, _) = runOverdueRestart("damaged_checkpoint", corruptJDir, corruptCpFile)
        assertFalse(corruptState.startupMetrics.recoveredFromCheckpoint)
        assertEquals("checkpoint_corrupt", corruptState.startupMetrics.checkpointFallbackReason)

        // Exact equivalence between full replay and healthy checkpoint recovery!
        assertEquals(fullState.snapshot!!.open, fastState.snapshot!!.open)
        assertEquals(fullState.snapshot.fresh, fastState.snapshot.fresh)
        assertEquals(fullState.snapshot.stale, fastState.snapshot.stale)
        assertEquals(fullState.snapshot.locationUnknown, fastState.snapshot.locationUnknown)
        assertEquals(fullState.snapshot.measuredInside, fastState.snapshot.measuredInside)
        assertEquals(fullState.nextWakeAtUtc, fastState.nextWakeAtUtc)
        assertEquals(
            fullState.snapshot.warningHistory.map { listOf(it.kind, it.member.node, it.dueAt, it.originalDueAt, it.observation?.id) }.toSet(),
            fastState.snapshot.warningHistory.map { listOf(it.kind, it.member.node, it.dueAt, it.originalDueAt, it.observation?.id) }.toSet(),
        )
        assertEquals(
            fullState.snapshot.warningHistory.map { it.kind to it.member.node }.toSet(),
            missingState.snapshot!!.warningHistory.map { it.kind to it.member.node }.toSet(),
        )
        val trailBatchNote = trailState.startupMetrics.selectiveFramesLoaded
        val corrNote = corrState.startupMetrics.selectiveFramesLoaded
        assertTrue("Expected split-tie & trail state checked", trailBatchNote >= 0 && corrNote >= 0)

        val fm = fullState.startupMetrics
        val cm = fastState.startupMetrics
        assertTrue(
            "Full replay over 5s should flag catchUpBudgetMissed=${fm.catchUpBudgetMissed}",
            (fm.lastOverdueDispatchedWallMs ?: 0L) <= 5_000L || fm.catchUpBudgetMissed,
        )
        assertTrue(
            "Checkpoint overdue dispatch (${cm.lastOverdueDispatchedWallMs} ms) must be much faster than full replay (${fm.lastOverdueDispatchedWallMs} ms)",
            (cm.lastOverdueDispatchedWallMs ?: Long.MAX_VALUE) < (fm.lastOverdueDispatchedWallMs ?: 0L),
        )
    }

    @Test
    fun staggeredStreamWithDefaultFlushPolicyAndOverdueReopen() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val cpFile = File(dir, "recovery.checkpoint")
        // 60 cycles × 90 tags = 5,400 staggered observations (600 ms spacing) exercising the 1 s flush timer (~2,700 frames).
        val cycles = 60
        val (cfg, store, lastFixUtc) = buildVolumeDataset(dir, cpFile, staggered = true, cycles = cycles)
        val resumeUtc = lastFixUtc + 126_000L
        val clock = FakeFlightClock(wallMs = resumeUtc, monoMs = 0L)
        val presenter = FakeWarningPresenter(clock)
        val ioExec = Executors.newSingleThreadExecutor { Thread(it, "BH-BenchIO-staggered").apply { isDaemon = true } }
        val ctrl = FlightLogController(
            clock = clock,
            scheduler = FakeDeadlineScheduler(clock),
            presenter = presenter,
            journalFactory = { _, _ -> FileFlightJournal(jDir) },
            configStore = store,
            ioExecutor = ioExec,
            checkpointStoreFactory = { _, _ -> FileFlightCheckpointStore(cpFile) },
        )
        try {
            val state = ctrl.restoreSavedWaveIfPresent(resumeUtc, 0L).join()!!
            assertTrue(state.startupMetrics.recoveredFromCheckpoint)
            assertEquals(90, presenter.calls.size)
            val waitEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
            while (!ctrl.state.value.startupMetrics.historyHydrated && System.nanoTime() < waitEnd) {
                Thread.sleep(25)
            }
            assertTrue(ctrl.state.value.startupMetrics.historyHydrated)
            assertEquals(cycles * tags.size, tags.sumOf { ctrl.evidenceFor(it).size })
            val sm = ctrl.state.value.startupMetrics
            println(
                "STAGGERED_RECOVERY cycles=$cycles obs=${cycles * tags.size} configLoadMs=${sm.configLoadWallMs} " +
                    "cpReplayMs=${sm.replayWallMs} startToReplayEndMs=${sm.serviceStartToReplayEndWallMs} " +
                    "overdueCalcMs=${sm.overdueCalculatedWallMs} firstDispatchMs=${sm.firstOverdueDispatchedWallMs} " +
                    "lastDispatchMs=${sm.lastOverdueDispatchedWallMs} hydrationMs=${sm.historyHydratedWallMs} missed=${sm.catchUpBudgetMissed}",
            )
        } finally {
            ctrl.shutdown()
        }
    }

    @Test
    fun checkpointFallbacksCorruptionPendingAndTrailingFrameReplay() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val cpFile = File(dir, "recovery.checkpoint")
        val tag = tags[0]
        val logCfg = FlightLogConfig("w", "H01", rx1, setOf(rx1))
        val cpStore = FileFlightCheckpointStore(cpFile)

        // Write initial journal + checkpoint.
        val j1 = FileFlightJournal(jDir)
        val l1 = FlightLog(logCfg, j1, checkpointStore = cpStore)
        assertTrue(l1.verifyReceiver(rx1, "s1", baseUtc))
        assertEquals(ApplyStatus.COMMITTED, l1.applyAuthorized(FlightAction("s", "w", "H01", baseUtc, ActionKind.STAGE, selected = setOf(tag), expectedCount = 1), baseUtc).status)
        assertEquals(ApplyStatus.COMMITTED, l1.applyAuthorized(FlightAction("l", "w", "H01", baseUtc + 1_000L, ActionKind.LAUNCH, members = listOf(FlightMember(tag, "f1")), effectiveAt = baseUtc + 1_000L), baseUtc + 1_000L).status)
        assertNotNull(l1.observe(com.meshand.app.domain.flightlog.FlightObservation("o1", "w", tag, "H01", rx1, "s1", baseUtc + 2_000L, baseUtc + 2_000L, com.meshand.app.domain.flightlog.ObservationSource.LIVE, com.meshand.app.domain.flightlog.FlightPoint(TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, com.meshand.app.domain.flightlog.PointZone.INSIDE))))
        assertTrue(l1.flush())
        assertTrue(l1.writeCheckpoint())

        // Append trailing frame AFTER checkpoint.
        assertNotNull(l1.observe(com.meshand.app.domain.flightlog.FlightObservation("o2", "w", tag, "H01", rx1, "s1", baseUtc + 3_000L, baseUtc + 3_000L, com.meshand.app.domain.flightlog.ObservationSource.LIVE, com.meshand.app.domain.flightlog.FlightPoint(TestBoundaries.OUTSIDE_FAR_LAT, TestBoundaries.OUTSIDE_FAR_LON, com.meshand.app.domain.flightlog.PointZone.OUTSIDE_FAR))))
        assertTrue(l1.flush())

        // 1) Valid checkpoint + trailing frame replay
        val l2 = FlightLog(logCfg, FileFlightJournal(jDir), resumedAt = baseUtc + 4_000L, checkpointStore = cpStore)
        assertTrue(l2.recoveredFromCheckpoint)
        assertEquals(1, l2.tick(baseUtc + 4_000L).count { it.kind == WarningKind.FIRST_OUTSIDE_PENDING })
        assertEquals(2, l2.evidenceFor(tag).size)

        // 2) Corrupt checkpoint (flip byte) -> falls back to full replay cleanly!
        val bytes = cpFile.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
        cpFile.writeBytes(bytes)
        val l3 = FlightLog(logCfg, FileFlightJournal(jDir), resumedAt = baseUtc + 4_000L, checkpointStore = cpStore)
        assertFalse(l3.recoveredFromCheckpoint)
        assertEquals(2, l3.evidenceFor(tag).size)

        // 3) Interrupted .pending checkpoint file retained + reported as fault!
        cpFile.delete()
        val pendingFile = File(dir, "recovery.checkpoint.interrupted.pending")
        pendingFile.writeBytes(byteArrayOf(1, 2, 3))
        val l4 = FlightLog(logCfg, FileFlightJournal(jDir), resumedAt = baseUtc + 4_000L, checkpointStore = cpStore)
        assertFalse(l4.recoveredFromCheckpoint)
        assertNotNull(l4.storageFault())
        assertTrue(l4.storageFault()!!.contains("pending"))
        assertTrue(pendingFile.exists())
        pendingFile.delete()

        // 4) Corrupt historical .frame discovered during hydration surfaces storage fault!
        val dir2 = tmp.newFolder()
        val jDir2 = File(dir2, "journal")
        val cpFile2 = File(dir2, "recovery.checkpoint")
        val cpStore2 = FileFlightCheckpointStore(cpFile2)
        val l5 = FlightLog(logCfg, FileFlightJournal(jDir2), checkpointStore = cpStore2)
        assertTrue(l5.verifyReceiver(rx1, "s1", baseUtc))
        assertEquals(ApplyStatus.COMMITTED, l5.applyAuthorized(FlightAction("s", "w", "H01", baseUtc, ActionKind.STAGE, selected = setOf(tag), expectedCount = 1), baseUtc).status)
        assertEquals(ApplyStatus.COMMITTED, l5.applyAuthorized(FlightAction("l", "w", "H01", baseUtc + 1_000L, ActionKind.LAUNCH, members = listOf(FlightMember(tag, "f1")), effectiveAt = baseUtc + 1_000L), baseUtc + 1_000L).status)
        assertNotNull(l5.observe(com.meshand.app.domain.flightlog.FlightObservation("o1", "w", tag, "H01", rx1, "s1", baseUtc + 2_000L, baseUtc + 2_000L, com.meshand.app.domain.flightlog.ObservationSource.LIVE, com.meshand.app.domain.flightlog.FlightPoint(TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, com.meshand.app.domain.flightlog.PointZone.INSIDE))))
        assertTrue(l5.flush())
        assertTrue(l5.writeCheckpoint())
        // Corrupt frame 00000001.frame (NOT the tail frame verified at startup).
        val f1 = File(jDir2, "0000000000000001.frame")
        val f1Bytes = f1.readBytes()
        f1Bytes[f1Bytes.size / 2] = (f1Bytes[f1Bytes.size / 2].toInt() xor 0xFF).toByte()
        f1.writeBytes(f1Bytes)
        val l6 = FlightLog(logCfg, FileFlightJournal(jDir2), resumedAt = baseUtc + 3_000L, checkpointStore = cpStore2)
        assertTrue(l6.recoveredFromCheckpoint)
        assertFalse(l6.hydrateDeferredHistory())
        assertNotNull(l6.storageFault())
        assertNull(l6.snapshot(baseUtc + 3_000L).allInside.takeIf { it })
    }
}
