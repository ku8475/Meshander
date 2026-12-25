package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * BH-03B focused regression tests covering all six repaired failure classes,
 * real production adapters (`FileFlightJournal`, `FileFlightCheckpointStore`, `FileWaveConfigStore`),
 * and a positive recovery path alongside every rejection.
 */
class BH03BRepairRegressionTest {
    @get:Rule val tmp = TemporaryFolder()
    private val rx1 = "!0000f001"
    private val rx2 = "!0000f002"
    private val mac1 = "AA:BB:CC:DD:EE:01"
    private val mac2 = "AA:BB:CC:DD:EE:02"
    private val t1 = "!00000001"
    private val t2 = "!00000002"
    private val t3 = "!00000003"
    private val t4 = "!00000004"
    private val baseUtc = 1_800_000_000_000L

    private fun cfg(
        waveId: String = "bh03b",
        mac: String = mac1,
        rx: String = rx1,
        freshMs: Long = 120_000L,
    ) = WaveActivationConfig(
        waveId = waveId,
        stationId = "H01",
        receiverBinding = ReceiverBinding(rx, mac, true),
        excludedNodeIds = setOf(rx1, rx2),
        boundary = TestBoundaries.FIELD_A,
        alerts = AlertSettings(freshMs = freshMs, visibleWithinMs = 5_000L, outsideMarginMeters = 20.0),
    )

    private fun stageAndLaunch(
        ctrl: FlightLogController,
        waveCfg: WaveActivationConfig,
        tags: List<String>,
        atUtc: Long,
    ) {
        assertEquals(
            ApplyStatus.COMMITTED,
            ctrl.applyAuthorizedAction(
                FlightAction("s-${waveCfg.waveId}", waveCfg.waveId, "H01", atUtc, ActionKind.STAGE, selected = tags.toSet(), expectedCount = tags.size),
                atUtc = atUtc,
            ).join().status,
        )
        assertEquals(
            ApplyStatus.COMMITTED,
            ctrl.applyAuthorizedAction(
                FlightAction("l-${waveCfg.waveId}", waveCfg.waveId, "H01", atUtc, ActionKind.LAUNCH, members = tags.map { FlightMember(it, "f-${waveCfg.waveId}-$it") }, effectiveAt = atUtc),
                atUtc = atUtc,
            ).join().status,
        )
    }

    // ── Fix 1: Slow close across expiry, failed close silence, clean close no leakage ──

    @Test
    fun slowCloseAcrossExpiryFiresWarningAndDrainsBeforeClearing() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val fileJournal = FileFlightJournal(jDir)
        val journal = ControllableFlightJournal(fileJournal)
        val store = FileWaveConfigStore(File(dir, "wave.cfg"))
        val realClock = object : FlightClock {
            override fun wallUtcMs(): Long = System.currentTimeMillis()
            override fun elapsedMs(): Long = System.nanoTime() / 1_000_000L
        }
        val scheduler = ExecutorDeadlineScheduler(realClock, threadName = "BH-SlowCloseState")
        val io = Executors.newSingleThreadExecutor { Thread(it, "BH-SlowCloseIO").apply { isDaemon = true } }
        val presenter = FakeWarningPresenter(realClock)
        val ctrl = FlightLogController(realClock, scheduler, presenter, { _, _ -> journal }, store, io)
        try {
            val waveCfg = cfg("slow-close", freshMs = 300L)
            val t0 = (realClock.wallUtcMs() / 1000L) * 1000L
            ctrl.activateWave(waveCfg, confirmAuthority = true).join()
            stageAndLaunch(ctrl, waveCfg, listOf(t1), t0)

            // Stall the close flush across the 300 ms expiry window.
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            journal.writeEnteredLatch = entered
            journal.blockLatch = release

            // Queue one harmless gap so flush actually invokes journal.append and blocks.
            ctrl.onRadioEvent(RadioTransportEvent.Connected("tok-sc", "sdk", mac1, true, rx1, t0, realClock.elapsedMs()))
            assertTrue("Should enter append during verification", entered.await(2, TimeUnit.SECONDS))

            val closeFuture = ctrl.deactivateWave()

            // Wait while IO is stalled for the 300 ms NO_VALID_FIX deadline to fire!
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (presenter.calls.none { it.alert.warning.kind == WarningKind.NO_VALID_FIX } && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(
                "Warning must fire even while slow close drain is pending",
                1,
                presenter.calls.count { it.alert.warning.kind == WarningKind.NO_VALID_FIX },
            )
            assertFalse("Close must not complete while drain is stalled", closeFuture.isDone)

            release.countDown()
            journal.blockLatch = null
            assertTrue(closeFuture.get(5, TimeUnit.SECONDS))
            assertNull(store.load())

            // Reopening the raw journal must contain the warning that fired during the slow close.
            val reopened = FlightLog(
                FlightLogConfig(waveCfg.waveId, "H01", rx1, setOf(rx1, rx2), freshMs = 300L),
                FileFlightJournal(jDir),
            )
            assertEquals(1, reopened.snapshot(t0 + 10_000L).warningHistory.count { it.kind == WarningKind.NO_VALID_FIX })
        } finally {
            ctrl.shutdown()
        }
    }

    @Test
    fun failedCloseFollowedBySilenceRearmsDeadlineWithoutExternalInput() {
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val sched = FakeDeadlineScheduler(clock)
        val journal = ControllableFlightJournal()
        val store = InMemoryWaveConfigStore()
        val presenter = FakeWarningPresenter(clock)
        val ctrl = FlightLogController(clock, sched, presenter, { _, _ -> journal }, store, DirectExecutorService())
        val waveCfg = cfg("fail-close")
        ctrl.activateWave(waveCfg, confirmAuthority = true).join()
        stageAndLaunch(ctrl, waveCfg, listOf(t1), baseUtc)

        ctrl.onRadioEvent(RadioTransportEvent.Connected("tok-fc", "sdk", mac1, true, rx1, baseUtc, 0L))
        journal.failWrites = true
        assertFalse(ctrl.deactivateWave().join())
        assertTrue(ctrl.isWaveActive)
        assertNotNull(ctrl.state.value.storage.fault)
        assertFalse(ctrl.state.value.allInsideAllowed)

        // Pure silence past launch + 120,001 ms: NO_VALID_FIX fires with zero packets/reconnects/UI calls.
        sched.advanceBy(120_001L)
        assertEquals(listOf(WarningKind.NO_VALID_FIX), presenter.calls.map { it.alert.warning.kind })
    }

    @Test
    fun successfulCloseDoesNotLeakTimersOrAlertsIntoNextWave() {
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val sched = FakeDeadlineScheduler(clock)
        val journal1 = ControllableFlightJournal()
        val journal2 = ControllableFlightJournal()
        val store = InMemoryWaveConfigStore()
        val presenter = FakeWarningPresenter(clock)
        val ctrl = FlightLogController(
            clock, sched, presenter,
            { waveId, _ -> if (waveId == "w1") journal1 else journal2 },
            store, DirectExecutorService(),
        )
        val w1 = cfg("w1")
        ctrl.activateWave(w1, confirmAuthority = true).join()
        stageAndLaunch(ctrl, w1, listOf(t1), baseUtc)
        assertTrue(ctrl.deactivateWave().join())
        assertFalse(ctrl.isWaveActive)
        assertEquals(0, sched.pendingWakeCount())

        val w2 = cfg("w2")
        clock.advanceBoth(1_000L)
        ctrl.activateWave(w2, confirmAuthority = true).join()
        stageAndLaunch(ctrl, w2, listOf(t2), clock.wallMs)
        // Advance past w1's 120,001 ms threshold (but 1,000 ms BEFORE w2's threshold).
        sched.advanceBy(119_500L)
        assertTrue("Wave 1 deadline must not leak into wave 2", presenter.calls.isEmpty())
        // Now cross w2's threshold: only w2/t2 fires.
        sched.advanceBy(501L)
        assertEquals(listOf("w2" to t2), presenter.calls.map { it.alert.waveId to it.alert.warning.member.node })
    }

    // ── Fix 2: Durable delivery outcome, bounded retries, visible pending, legacy journals ──

    @Test
    fun boundedRetriesForTransientPostFailureStopAtLimitOrSucceed() {
        // Case A: persistent failure stops after 1 initial + 3 retries = 4 attempts.
        val clockA = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val schedA = FakeDeadlineScheduler(clockA)
        val presenterA = FakeWarningPresenter(clockA, mode = NotificationPostState.POST_FAILED)
        val ctrlA = FlightLogController(
            clockA, schedA, presenterA, { _, _ -> ControllableFlightJournal() },
            InMemoryWaveConfigStore(), DirectExecutorService(),
            maxDeliveryRetries = 3, deliveryRetryDelaysMs = listOf(1_000L, 2_000L, 4_000L),
        )
        val waveCfg = cfg("retry-limit")
        ctrlA.activateWave(waveCfg, confirmAuthority = true).join()
        stageAndLaunch(ctrlA, waveCfg, listOf(t1), baseUtc)
        schedA.advanceBy(120_001L)
        assertEquals(1, presenterA.calls.size)
        assertEquals(1, ctrlA.state.value.pendingDeliveryAlertKeys.size)
        schedA.advanceBy(60_000L)
        assertEquals("Transient retries must be bounded to 1 + 3 = 4", 4, presenterA.calls.size)
        assertEquals(NotificationPostState.POST_FAILED, ctrlA.state.value.alertDeliveries.values.single().postState)
        assertTrue(ctrlA.state.value.alertDeliveries.values.single().deliveryPending)

        // Case B: presenter recovers before second retry -> single successful POST, never claims visibility.
        val clockB = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val schedB = FakeDeadlineScheduler(clockB)
        val presenterB = FakeWarningPresenter(clockB, mode = NotificationPostState.POST_FAILED)
        val ctrlB = FlightLogController(
            clockB, schedB, presenterB, { _, _ -> ControllableFlightJournal() },
            InMemoryWaveConfigStore(), DirectExecutorService(),
            maxDeliveryRetries = 3, deliveryRetryDelaysMs = listOf(1_000L, 2_000L, 4_000L),
        )
        ctrlB.activateWave(cfg("retry-ok"), confirmAuthority = true).join()
        stageAndLaunch(ctrlB, cfg("retry-ok"), listOf(t1), baseUtc)
        schedB.advanceBy(120_001L)
        assertEquals(1, presenterB.calls.size)
        presenterB.mode = NotificationPostState.POSTED
        schedB.advanceBy(1_000L)
        assertEquals(2, presenterB.calls.size)
        val delivery = ctrlB.state.value.alertDeliveries.values.single()
        assertEquals(NotificationPostState.POSTED, delivery.postState)
        assertFalse(delivery.deliveryPending)
        assertFalse("Post must never be treated as screen visibility", delivery.isVisibilityConfirmed)
        assertTrue(ctrlB.state.value.pendingDeliveryAlertKeys.isEmpty())
    }

    @Test
    fun disabledAndPermissionDeniedRemainVisiblyPendingWithoutSpinRetryUntilResumed() {
        for (mode in listOf(NotificationPostState.DISABLED_BY_USER, NotificationPostState.PERMISSION_DENIED)) {
            val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
            val sched = FakeDeadlineScheduler(clock)
            val presenter = FakeWarningPresenter(clock, mode = mode)
            val ctrl = FlightLogController(
                clock, sched, presenter, { _, _ -> ControllableFlightJournal() },
                InMemoryWaveConfigStore(), DirectExecutorService(),
            )
            val waveCfg = cfg("pend-${mode.name}")
            ctrl.activateWave(waveCfg, confirmAuthority = true).join()
            stageAndLaunch(ctrl, waveCfg, listOf(t1), baseUtc)
            sched.advanceBy(120_001L)
            assertEquals(1, presenter.calls.size)
            assertEquals(mode, ctrl.state.value.alertDeliveries.values.single().postState)
            assertEquals(1, ctrl.state.value.pendingDeliveryAlertKeys.size)
            // No spin-retry loop while disabled/denied.
            sched.advanceBy(30_000L)
            assertEquals(1, presenter.calls.size)

            // Once user enables notifications and service resumes, pending alert delivers cleanly.
            presenter.mode = NotificationPostState.POSTED
            ctrl.onServiceResumed()
            assertEquals(2, presenter.calls.size)
            assertEquals(1, presenter.uniqueIncidentKeys().size)
            assertEquals(NotificationPostState.POSTED, ctrl.state.value.alertDeliveries.values.single().postState)
            assertTrue(ctrl.state.value.pendingDeliveryAlertKeys.isEmpty())
        }
    }

    @Test
    fun failedPostRestartRetriesOnceThroughBothCheckpointAndFullReplay() {
        for (useCheckpoint in listOf(false, true)) {
            val dir = tmp.newFolder()
            val jDir = File(dir, "journal")
            val cpFile = File(dir, "recovery.checkpoint")
            val cpStore = if (useCheckpoint) FileFlightCheckpointStore(cpFile) else null
            val store = FileWaveConfigStore(File(dir, "wave.cfg"))
            val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
            val sched = FakeDeadlineScheduler(clock)
            val presenter = FakeWarningPresenter(clock, mode = NotificationPostState.POST_FAILED)
            val c1 = FlightLogController(
                clock, sched, presenter, { _, _ -> FileFlightJournal(jDir) }, store, DirectExecutorService(),
                checkpointStoreFactory = cpStore?.let { s -> { _, _ -> s } },
            )
            val waveCfg = cfg("cp-deliv-$useCheckpoint")
            c1.activateWave(waveCfg, confirmAuthority = true).join()
            stageAndLaunch(c1, waveCfg, listOf(t1), baseUtc)
            sched.advanceBy(120_001L)
            assertEquals(1, presenter.calls.size)
            assertTrue(c1.flushNow().join())
            if (useCheckpoint) assertTrue(c1.writeCheckpointNow().join())
            c1.shutdown()

            // First restart with presenter working: retries original incident ONCE.
            clock.advanceBoth(6_000L)
            presenter.mode = NotificationPostState.POSTED
            val c2 = FlightLogController(
                clock, FakeDeadlineScheduler(clock), presenter, { _, _ -> FileFlightJournal(jDir) }, store, DirectExecutorService(),
                checkpointStoreFactory = cpStore?.let { s -> { _, _ -> s } },
            )
            val r2 = c2.restoreSavedWaveIfPresent().join()!!
            if (useCheckpoint) assertTrue(r2.startupMetrics.recoveredFromCheckpoint)
            assertEquals(1, presenter.calls.count { it.result.state == NotificationPostState.POSTED })
            assertEquals(1, presenter.uniqueIncidentKeys().size)
            assertTrue(c2.flushNow().join())
            if (useCheckpoint) assertTrue(c2.writeCheckpointNow().join())
            c2.shutdown()

            // Second restart: POSTED outcome persisted -> zero duplicate posts.
            clock.advanceBoth(6_000L)
            val c3 = FlightLogController(
                clock, FakeDeadlineScheduler(clock), presenter, { _, _ -> FileFlightJournal(jDir) }, store, DirectExecutorService(),
                checkpointStoreFactory = cpStore?.let { s -> { _, _ -> s } },
            )
            val r3 = c3.restoreSavedWaveIfPresent().join()!!
            if (useCheckpoint) assertTrue(r3.startupMetrics.recoveredFromCheckpoint)
            assertEquals(1, presenter.calls.count { it.result.state == NotificationPostState.POSTED })
            assertEquals(2, presenter.calls.size) // 1 failed + 1 succeeded
        }
    }

    @Test
    fun legacyJournalWarningWithoutDeliveryRecordIsHandledConservatively() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val j = FileFlightJournal(jDir)
        val waveCfg = cfg("legacy-warn")
        val store = FileWaveConfigStore(File(dir, "wave.cfg"))
        assertTrue(store.save(SavedWaveState(waveCfg, baseUtc + 121_000L)))

        // Seed a legacy journal containing a Warning entry with NO WarningDelivery record.
        val legacyWarning = FlightWarning(
            kind = WarningKind.NO_VALID_FIX,
            member = FlightMember(t1, "f-legacy"),
            thresholdOrReceiptAt = baseUtc + 120_000L,
            eligibleAt = baseUtc + 120_001L,
            detectedAt = baseUtc + 120_001L,
            dueAt = baseUtc + 125_000L,
        )
        j.append(
            listOf(
                FlightJournalEntry.Action(FlightAction("s", waveCfg.waveId, "H01", baseUtc, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1), baseUtc),
                FlightJournalEntry.Action(FlightAction("l", waveCfg.waveId, "H01", baseUtc, ActionKind.LAUNCH, members = listOf(FlightMember(t1, "f-legacy")), effectiveAt = baseUtc), baseUtc),
                FlightJournalEntry.Warning(legacyWarning),
            ),
        )

        val clock = FakeFlightClock(wallMs = baseUtc + 130_000L, monoMs = 0L)
        val presenter = FakeWarningPresenter(clock)
        val c1 = FlightLogController(clock, FakeDeadlineScheduler(clock), presenter, { _, _ -> FileFlightJournal(jDir) }, store, DirectExecutorService())
        c1.restoreSavedWaveIfPresent().join()
        assertEquals("Legacy warning with unknown delivery must be presented conservatively", 1, presenter.calls.size)
        assertEquals(legacyWarning.thresholdOrReceiptAt, presenter.calls.single().alert.warning.thresholdOrReceiptAt)
        assertTrue(c1.flushNow().join())
        c1.shutdown()

        // Second restart must NOT duplicate now that POSTED is recorded durably.
        val c2 = FlightLogController(clock, FakeDeadlineScheduler(clock), presenter, { _, _ -> FileFlightJournal(jDir) }, store, DirectExecutorService())
        c2.restoreSavedWaveIfPresent().join()
        assertEquals(1, presenter.calls.size)
    }

    // ── Fix 3: Incomplete saved transport address faults & operator recovery ──

    @Test
    fun missingBlankAndInvalidSavedAddressesFaultKeepWarningsAndAllowExplicitRebind() {
        val cases = listOf(
            "missing" to { lines: List<String> -> lines.filterNot { it.startsWith("expectedTransportAddress=") } },
            "blank" to { lines: List<String> -> lines.map { if (it.startsWith("expectedTransportAddress=")) "expectedTransportAddress=" else it } },
            "malformed" to { lines: List<String> -> lines.map { if (it.startsWith("expectedTransportAddress=")) "expectedTransportAddress=NOT-A-MAC" else it } },
            "all-zero" to { lines: List<String> -> lines.map { if (it.startsWith("expectedTransportAddress=")) "expectedTransportAddress=00:00:00:00:00:00" else it } },
        )
        for ((label, mutate) in cases) {
            val dir = tmp.newFolder()
            val jDir = File(dir, "journal")
            val cfgFile = File(dir, "wave.cfg")
            val store = FileWaveConfigStore(cfgFile)
            val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
            val waveCfg = cfg("addr-$label")
            val c1 = FlightLogController(clock, FakeDeadlineScheduler(clock), FakeWarningPresenter(clock), { _, _ -> FileFlightJournal(jDir) }, store, DirectExecutorService())
            c1.activateWave(waveCfg, confirmAuthority = true).join()
            stageAndLaunch(c1, waveCfg, listOf(t1), baseUtc)
            assertTrue(c1.flushNow().join())
            c1.shutdown()

            // Corrupt only expectedTransportAddress line.
            val mutated = mutate(cfgFile.readLines())
            cfgFile.writeText(mutated.joinToString("\n"))

            val sched2 = FakeDeadlineScheduler(clock)
            val presenter2 = FakeWarningPresenter(clock)
            val c2 = FlightLogController(clock, sched2, presenter2, { _, _ -> FileFlightJournal(jDir) }, store, DirectExecutorService())
            val restored = c2.restoreSavedWaveIfPresent().join()!!
            assertEquals("[$label] wave must stay active for warnings", WaveLifecycleState.ACTIVE, restored.lifecycle)
            assertNotNull("[$label] recovery fault must be surfaced", restored.storage.fault)
            assertFalse("[$label] allInsideAllowed must be suppressed", restored.allInsideAllowed)

            // Reject rogue address AND even matching node with another address.
            c2.onRadioEvent(RadioTransportEvent.Connected("rogue", "sdk", mac2, true, rx1, clock.wallMs, clock.monoMs))
            clock.advanceBoth(1_000L)
            c2.onRadioEvent(RadioTransportEvent.PacketReceived("rogue", "sdk", mac2, 1L, t1, PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, gpsFixTimeSec = clock.wallMs / 1000L, rxTimeSec = clock.wallMs / 1000L, receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs, isLiveSessionCallback = true))
            assertNull("[$label] incomplete config must never authorize a radio", c2.state.value.verification.activeSessionId)
            assertTrue("[$label] fresh must remain empty", c2.state.value.snapshot!!.fresh.isEmpty())

            // Warnings STILL fire during silence!
            sched2.advanceBy(120_001L)
            assertEquals("[$label] warning must still fire", 1, presenter2.calls.count { it.alert.warning.kind == WarningKind.NO_VALID_FIX })

            // Explicit operator rebind restores valid binding, clears fault, and credits ONLY new live fixes.
            assertFalse("[$label] rebind must reject invalid MAC", c2.replaceExpectedReceiver(ReceiverBinding(rx1, "INVALID", true), "op", "bad").join())
            assertTrue("[$label] valid rebind should succeed", c2.replaceExpectedReceiver(ReceiverBinding(rx1, mac1, true), "op", "confirmed paired radio").join())
            assertNull("[$label] fault should clear after explicit valid rebind", c2.state.value.storage.fault)
            c2.onRadioEvent(RadioTransportEvent.Connected("ok", "sdk", mac1, true, rx1, clock.wallMs, clock.monoMs))
            clock.advanceBoth(1_000L)
            c2.onRadioEvent(RadioTransportEvent.PacketReceived("ok", "sdk", mac1, 2L, t1, PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, gpsFixTimeSec = clock.wallMs / 1000L, rxTimeSec = clock.wallMs / 1000L, receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs, isLiveSessionCallback = true))
            assertNotNull("[$label] verified session expected after rebind", c2.state.value.verification.activeSessionId)
            assertEquals("[$label] new live fix should restore fresh", setOf(t1), c2.state.value.snapshot!!.fresh)
        }
    }

    @Test
    fun freshActivationRejectsBlankAndInvalidTransportAddress() {
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        for (bad in listOf("", "   ", "ZZ:ZZ:ZZ:ZZ:ZZ:ZZ", "FF:FF:FF:FF:FF:FF")) {
            val ctrl = FlightLogController(
                clock, FakeDeadlineScheduler(clock), FakeWarningPresenter(clock),
                { _, _ -> ControllableFlightJournal() }, InMemoryWaveConfigStore(), DirectExecutorService(),
            )
            val state = ctrl.activateWave(cfg("bad-$bad", mac = bad), confirmAuthority = true).join()
            assertEquals(WaveLifecycleState.INACTIVE, state.lifecycle)
            assertNotNull(state.storage.fault)
        }
    }

    // ── Fix 4: Disconnect, replacement, and bond changes during saved-config read ──

    @Test
    fun disconnectAndReplacementDuringSavedConfigReadTrackOnlyCurrentLiveTransport() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val baseStore = FileWaveConfigStore(File(dir, "wave.cfg"))
        val waveCfg = cfg("startup-race")
        val clock = FakeFlightClock(wallMs = baseUtc, monoMs = 0L)
        val c1 = FlightLogController(clock, FakeDeadlineScheduler(clock), FakeWarningPresenter(clock), { _, _ -> FileFlightJournal(jDir) }, baseStore, DirectExecutorService())
        c1.activateWave(waveCfg, confirmAuthority = true).join()
        stageAndLaunch(c1, waveCfg, listOf(t1), baseUtc)
        assertTrue(c1.flushNow().join())
        c1.shutdown()

        // Case A: connect then disconnect during load() -> no verified session after restore.
        lateinit var cDisc: FlightLogController
        val discStore = object : WaveConfigStore by baseStore {
            override fun load(): SavedWaveState? {
                cDisc.onRadioEvent(RadioTransportEvent.Connected("t-disc", "sdk", mac1, true, rx1, clock.wallMs, clock.monoMs))
                cDisc.onRadioEvent(RadioTransportEvent.Disconnected("t-disc", "sdk", mac1, "dropped", clock.wallMs, clock.monoMs))
                return baseStore.load()
            }
        }
        cDisc = FlightLogController(clock, FakeDeadlineScheduler(clock), FakeWarningPresenter(clock), { _, _ -> FileFlightJournal(jDir) }, discStore, DirectExecutorService())
        cDisc.restoreSavedWaveIfPresent().join()
        assertNull("Disconnected transport during load must not verify", cDisc.state.value.verification.activeSessionId)

        // Case B: t-old replaced by t-new during load(), with t-new initially unbonded then bonded via OwnNodeObserved.
        lateinit var cRep: FlightLogController
        val repStore = object : WaveConfigStore by baseStore {
            override fun load(): SavedWaveState? {
                cRep.onRadioEvent(RadioTransportEvent.Connected("t-old", "sdk", mac1, true, rx1, clock.wallMs, clock.monoMs))
                cRep.onRadioEvent(RadioTransportEvent.Connected("t-new", "sdk", mac1, false, rx1, clock.wallMs, clock.monoMs))
                cRep.onRadioEvent(RadioTransportEvent.OwnNodeObserved("t-new", "sdk", mac1, true, rx1, clock.wallMs, clock.monoMs))
                return baseStore.load()
            }
        }
        cRep = FlightLogController(clock, FakeDeadlineScheduler(clock), FakeWarningPresenter(clock), { _, _ -> FileFlightJournal(jDir) }, repStore, DirectExecutorService())
        cRep.restoreSavedWaveIfPresent().join()
        assertNotNull("Updated current live transport must verify after restore", cRep.state.value.verification.activeSessionId)

        // Stale packet on retired t-old gets zero credit; new packet on t-new earns fresh credit.
        clock.advanceBoth(2_000L)
        cRep.onRadioEvent(RadioTransportEvent.PacketReceived("t-old", "sdk", mac1, 1L, t1, PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, gpsFixTimeSec = clock.wallMs / 1000L, rxTimeSec = clock.wallMs / 1000L, receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs, isLiveSessionCallback = true))
        assertTrue(cRep.state.value.snapshot!!.fresh.isEmpty())
        cRep.onRadioEvent(RadioTransportEvent.PacketReceived("t-new", "sdk", mac1, 2L, t1, PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON, gpsFixTimeSec = clock.wallMs / 1000L, rxTimeSec = clock.wallMs / 1000L, receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs, isLiveSessionCallback = true))
        assertEquals(setOf(t1), cRep.state.value.snapshot!!.fresh)
    }

    // ── Fix 5: Checkpoint equivalence BEFORE and AFTER hydration (ties, breaks, delayed) ──

    @Test
    fun checkpointPreAndPostHydrationMatchesFullReplayAcrossTiesBreaksAndDelayedOutside() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val cpStore = FileFlightCheckpointStore(File(dir, "recovery.checkpoint"))
        val logCfg = FlightLogConfig("eq", "H01", rx1, setOf(rx1))
        val l = FlightLog(logCfg, FileFlightJournal(jDir), checkpointStore = cpStore)
        assertTrue(l.verifyReceiver(rx1, "s1", baseUtc))
        val tags = listOf(t1, t2, t3, t4)
        assertEquals(ApplyStatus.COMMITTED, l.applyAuthorized(FlightAction("s", "eq", "H01", baseUtc, ActionKind.STAGE, selected = tags.toSet(), expectedCount = 4), baseUtc).status)
        assertEquals(ApplyStatus.COMMITTED, l.applyAuthorized(FlightAction("l", "eq", "H01", baseUtc + 1_000L, ActionKind.LAUNCH, members = tags.map { FlightMember(it, "f-$it") }, effectiveAt = baseUtc + 1_000L), baseUtc + 1_000L).status)

        fun obs(id: String, node: String, measSec: Int, rxSec: Int, outside: Boolean, far: Boolean = false) {
            val pt = when {
                far -> FlightPoint(41.7, 44.805, PointZone.OUTSIDE_FAR)
                outside -> FlightPoint(41.7, 44.80105, PointZone.OUTSIDE_NEAR)
                else -> FlightPoint(41.7, 44.8, PointZone.INSIDE)
            }
            val ev = checkNotNull(l.observe(FlightObservation(id, "eq", node, "H01", rx1, "s1", baseUtc + measSec * 1_000L, baseUtc + rxSec * 1_000L, ObservationSource.LIVE, pt)))
            assertNull(ev.issue)
        }

        // t1: conflicting inside/outside pair at t=2, then 6 inside points t=3..8 (no warning).
        obs("t1-in-2", t1, 2, 2, outside = false)
        obs("t1-out-2", t1, 2, 2, outside = true, far = true)
        for (i in 3..8) obs("t1-in-$i", t1, i, i, outside = false)

        // t2: outside t=2, intervening inside t=3 (breaks continuity), outside t=4, inside t=5..9.
        obs("t2-out-2", t2, 2, 2, outside = true)
        obs("t2-in-3", t2, 3, 3, outside = false)
        obs("t2-out-4", t2, 4, 4, outside = true)
        for (i in 5..9) obs("t2-in-$i", t2, i, i, outside = false)

        // t3: inside t=5 received first, then delayed outside t=2 received at t=6 (HISTORICAL_OUTSIDE!).
        obs("t3-in-5", t3, 5, 5, outside = false)
        obs("t3-del-out-2", t3, 2, 6, outside = true, far = true)

        // t4: two consecutive outside points t=2, t=3 (confirmed), then inside t=4, inside t=5..8.
        obs("t4-out-2", t4, 2, 2, outside = true)
        obs("t4-out-3", t4, 3, 3, outside = true)
        for (i in 4..8) obs("t4-in-$i", t4, i, i, outside = false)

        assertTrue(l.flush())
        assertTrue(l.writeCheckpoint())

        val now = baseUtc + 10_000L
        val full = FlightLog(logCfg, FileFlightJournal(jDir), resumedAt = now, checkpointStore = null)
        val fast = FlightLog(logCfg, FileFlightJournal(jDir), resumedAt = now, checkpointStore = cpStore)
        assertTrue(fast.recoveredFromCheckpoint)
        assertFalse("Must compare BEFORE hydration", fast.isHistoryHydrated)

        fun warningSig(w: FlightWarning) =
            listOf(w.kind, w.member.node, w.member.flight, w.thresholdOrReceiptAt, w.eligibleAt, w.dueAt, w.originalDueAt, w.observation?.id)

        val fullWarnings = full.tick(now).map(::warningSig)
        val fastPreWarnings = fast.tick(now).map(::warningSig)
        assertEquals("Pre-hydration warnings must match full replay exactly", fullWarnings, fastPreWarnings)
        assertTrue("t1 must have zero warnings", fullWarnings.none { it[1] == t1 })
        assertEquals("t2 must have 2 FIRST_OUTSIDE_PENDING warnings", 2, fullWarnings.count { it[1] == t2 && it[0] == WarningKind.FIRST_OUTSIDE_PENDING })
        assertEquals("t3 delayed fix must be HISTORICAL_OUTSIDE", 1, fullWarnings.count { it[1] == t3 && it[0] == WarningKind.HISTORICAL_OUTSIDE && it[7] == "t3-del-out-2" })
        assertEquals("t4 consecutive outside must produce only 1 FIRST_OUTSIDE_PENDING", 1, fullWarnings.count { it[1] == t4 && it[0] == WarningKind.FIRST_OUTSIDE_PENDING && it[7] == "t4-out-2" })

        val fullSnap = full.snapshot(now)
        val fastPreSnap = fast.snapshot(now)
        assertEquals(fullSnap.open, fastPreSnap.open)
        assertEquals(fullSnap.fresh, fastPreSnap.fresh)
        assertEquals(fullSnap.stale, fastPreSnap.stale)
        assertEquals(fullSnap.disputed, fastPreSnap.disputed)
        assertEquals(fullSnap.locationUnknown, fastPreSnap.locationUnknown)
        assertEquals(full.nextWakeAt(now), fast.nextWakeAt(now))

        // Post-hydration must remain 100% identical including raw evidence history.
        assertTrue(fast.hydrateDeferredHistory())
        val fastPostSnap = fast.snapshot(now)
        assertEquals(fullSnap.warningHistory.map(::warningSig), fastPostSnap.warningHistory.map(::warningSig))
        assertEquals(full.nextWakeAt(now), fast.nextWakeAt(now))
        for (tag in tags) {
            assertEquals(full.evidenceFor(tag), fast.evidenceFor(tag))
        }
    }

    // ── Fix 6: Multi-generation checkpoint session retirement & gap metadata ──

    @Test
    fun multiGenerationCheckpointsRetireAllPriorSessionsAndPreserveGapMetadata() {
        val dir = tmp.newFolder()
        val jDir = File(dir, "journal")
        val cpStore = FileFlightCheckpointStore(File(dir, "recovery.checkpoint"))
        val logCfg = FlightLogConfig("gen", "H01", rx1, setOf(rx1))

        // Gen 1: verify s1 (stays live at CP1 save).
        val l1 = FlightLog(logCfg, FileFlightJournal(jDir), checkpointStore = cpStore)
        assertTrue(l1.verifyReceiver(rx1, "s1", baseUtc))
        assertEquals(ApplyStatus.COMMITTED, l1.applyAuthorized(FlightAction("s", "gen", "H01", baseUtc, ActionKind.STAGE, selected = setOf(t1), expectedCount = 1), baseUtc).status)
        assertTrue(l1.flush())
        assertTrue(l1.writeCheckpoint())

        // Restart into Gen 2: s1 rejected on both; gap retiredSession == "s1"; s2 accepted on first attempt.
        val f2 = FlightLog(logCfg, FileFlightJournal(jDir), resumedAt = baseUtc + 5_000L, checkpointStore = null)
        val c2 = FlightLog(logCfg, FileFlightJournal(jDir), resumedAt = baseUtc + 5_000L, checkpointStore = cpStore)
        assertTrue(c2.recoveredFromCheckpoint)
        assertFalse(f2.verifyReceiver(rx1, "s1", baseUtc + 6_000L))
        assertFalse(c2.verifyReceiver(rx1, "s1", baseUtc + 6_000L))
        assertEquals(
            f2.snapshot(baseUtc + 6_000L).gaps.filter { it.cause == GapCause.PROCESS_UNOBSERVED }.map { it.retiredSession },
            c2.snapshot(baseUtc + 6_000L).gaps.filter { it.cause == GapCause.PROCESS_UNOBSERVED }.map { it.retiredSession },
        )
        assertEquals("s1", c2.snapshot(baseUtc + 6_000L).gaps.single { it.cause == GapCause.PROCESS_UNOBSERVED }.retiredSession)
        assertTrue(c2.verifyReceiver(rx1, "s2", baseUtc + 7_000L))
        assertTrue(c2.flush())
        assertTrue(c2.hydrateDeferredHistory())
        assertTrue(c2.writeCheckpoint())

        // Restart into Gen 3: BOTH s1 and s2 rejected; gap retiredSession == "s2"; s3 accepted on first attempt.
        val f3 = FlightLog(logCfg, FileFlightJournal(jDir), resumedAt = baseUtc + 10_000L, checkpointStore = null)
        val c3 = FlightLog(logCfg, FileFlightJournal(jDir), resumedAt = baseUtc + 10_000L, checkpointStore = cpStore)
        assertTrue(c3.recoveredFromCheckpoint)
        assertFalse(f3.verifyReceiver(rx1, "s1", baseUtc + 11_000L))
        assertFalse(c3.verifyReceiver(rx1, "s1", baseUtc + 11_000L))
        assertFalse(f3.verifyReceiver(rx1, "s2", baseUtc + 11_000L))
        assertFalse(c3.verifyReceiver(rx1, "s2", baseUtc + 11_000L))
        assertEquals(
            f3.snapshot(baseUtc + 11_000L).gaps.filter { it.cause == GapCause.PROCESS_UNOBSERVED }.map { it.retiredSession },
            c3.snapshot(baseUtc + 11_000L).gaps.filter { it.cause == GapCause.PROCESS_UNOBSERVED }.map { it.retiredSession },
        )
        assertTrue(c3.verifyReceiver(rx1, "s3", baseUtc + 12_000L))
    }
}
