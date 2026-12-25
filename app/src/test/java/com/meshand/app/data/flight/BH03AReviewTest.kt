package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Independent BH-03A restart and warning checks, using only synthetic events. */
class BH03AReviewTest {
    @get:Rule val tmp = TemporaryFolder()
    private val clock = FakeFlightClock()
    private val scheduler = FakeDeadlineScheduler(clock)
    private val journal = ControllableFlightJournal()
    private val store = InMemoryWaveConfigStore()
    private val mac = "AA:BB:CC:DD:EE:01"
    private val rx = "!0000f001"
    private val tag = "!00000001"
    private val cfg = WaveActivationConfig("audit", "H01", ReceiverBinding(rx, mac, true),
        excludedNodeIds = setOf(rx), boundary = TestBoundaries.FIELD_A)
    private val presenter = FakeWarningPresenter(clock)
    private fun controller(s: WaveConfigStore = store, sched: FakeDeadlineScheduler = FakeDeadlineScheduler(clock)) =
        FlightLogController(clock, sched, presenter, { _, _ -> journal }, s, DirectExecutorService())
    private val c = controller(sched = scheduler)

    private fun start() {
        c.activateWave(cfg, confirmAuthority = true).join()
        assertEquals(ApplyStatus.COMMITTED, c.applyAuthorizedAction(FlightAction(
            "s", "audit", "H01", clock.wallMs, ActionKind.STAGE, selected = setOf(tag), expectedCount = 1)).join().status)
        scheduler.advanceBy(1000)
        assertEquals(ApplyStatus.COMMITTED, c.applyAuthorizedAction(FlightAction(
            "l", "audit", "H01", clock.wallMs, ActionKind.LAUNCH,
            members = listOf(FlightMember(tag, "f1")), effectiveAt = clock.wallMs)).join().status)
    }

    private fun connect(target: FlightLogController = c, token: String = "A") {
        target.onRadioEvent(RadioTransportEvent.Connected(token, "sdk", mac, true, rx,
            clock.wallMs, clock.monoMs))
    }

    private fun fix(target: FlightLogController = c, token: String = "A") {
        target.onRadioEvent(RadioTransportEvent.PacketReceived(token, "sdk", mac, 1L, tag,
            PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
            gpsFixTimeSec = clock.wallMs / 1000, rxTimeSec = clock.wallMs / 1000,
            receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs, isLiveSessionCallback = true))
    }

    @Test fun failedCloseKeepsStaleTimerArmed() {
        start()
        connect()
        scheduler.advanceBy(1000)
        fix()
        assertEquals(setOf(tag), c.state.value.snapshot!!.fresh)
        journal.failWrites = true
        assertFalse(c.deactivateWave().join())
        assertTrue(c.isWaveActive)
        assertNotNull(c.state.value.storage.fault)
        scheduler.advanceBy(125000)
        assertEquals("Active wave went silent after failed close", listOf(WarningKind.GPS_STALE),
            presenter.calls.map { it.alert.warning.kind })
    }

    @Test fun connectionDuringSavedConfigReadSurvivesRecovery() {
        start()
        c.shutdown()
        lateinit var next: FlightLogController
        val wrapped = object : WaveConfigStore by store {
            override fun load(): SavedWaveState? {
                connect(next, "new")
                return store.load()
            }
        }
        next = controller(wrapped)
        next.restoreSavedWaveIfPresent().join()
        clock.advanceBoth(3000)
        fix(next, "new")
        assertEquals("New verified transport lost while reading saved config", setOf(tag),
            next.state.value.snapshot!!.fresh)
    }

    private fun warningRestart(mode: NotificationPostState): FlightLogController {
        start()
        presenter.mode = mode
        scheduler.advanceBy(120001)
        assertEquals(1, presenter.calls.size)
        assertEquals(mode, presenter.calls.single().result.state)
        assertTrue(c.flushNow().join())
        c.shutdown()
        clock.advanceBoth(6000)
        presenter.mode = NotificationPostState.POSTED
        val next = controller()
        next.restoreSavedWaveIfPresent().join()
        return next
    }

    @Test fun successfulPostIsNotDuplicated() {
        warningRestart(NotificationPostState.POSTED)
        assertEquals(1, presenter.calls.size)
    }

    @Test fun failedPostStillNeedsDeliveryAfterRestart() {
        val next = warningRestart(NotificationPostState.POST_FAILED)
        assertTrue(next.state.value.snapshot!!.open.contains(tag))
        assertEquals("Failed attempt consumed the incident permanently", 1,
            presenter.calls.count { it.result.state == NotificationPostState.POSTED })
        assertEquals(1, presenter.uniqueIncidentKeys().size)
    }

    private val base = clock.wallMs
    private val logCfg = FlightLogConfig("audit", "H01", rx, setOf(rx))
    private val dir by lazy { tmp.newFolder() }
    private val cp by lazy { FileFlightCheckpointStore(File(dir, "recovery.checkpoint")) }
    private fun open(useCheckpoint: Boolean, resumedAt: Long? = null) = FlightLog(logCfg,
        FileFlightJournal(File(dir, "journal")), resumedAt = resumedAt, checkpointStore = if (useCheckpoint) cp else null)

    private fun seed(): FlightLog {
        val l = open(true)
        assertTrue(l.verifyReceiver(rx, "session-one", base))
        assertEquals(ApplyStatus.COMMITTED, l.applyAuthorized(FlightAction("s", "audit", "H01", base,
            ActionKind.STAGE, selected = setOf(tag), expectedCount = 1), base).status)
        assertEquals(ApplyStatus.COMMITTED, l.applyAuthorized(FlightAction("l", "audit", "H01", base + 1000,
            ActionKind.LAUNCH, members = listOf(FlightMember(tag, "f1")), effectiveAt = base + 1000), base + 1000).status)
        return l
    }

    private fun point(l: FlightLog, id: String, seconds: Int, outside: Boolean = false) {
        val t = base + 1000L * seconds
        val pos = if (outside) FlightPoint(41.7, 44.805, PointZone.OUTSIDE_FAR)
            else FlightPoint(41.7, 44.8, PointZone.INSIDE)
        val ev = checkNotNull(l.observe(FlightObservation(id, "audit", tag, "H01", rx, "session-one",
            t, t, ObservationSource.LIVE, pos)))
        assertNull(ev.issue)
        l.tick(t)
    }

    @Test fun checkpointRetiresSessionThatWasLiveAtSave() {
        val l = seed()
        assertTrue(l.flush())
        assertTrue(l.writeCheckpoint())
        val full = open(false, base + 3000)
        val fast = open(true, base + 3000)
        assertTrue(fast.recoveredFromCheckpoint)
        assertFalse(full.verifyReceiver(rx, "session-one", base + 4000))
        assertFalse("Prior live session accepted after checkpoint restart",
            fast.verifyReceiver(rx, "session-one", base + 4000))
    }

    @Test fun checkpointKeepsConflictingPairTogether() {
        val l = seed()
        point(l, "in", 2)
        point(l, "out", 2, outside = true)
        for (i in 3..8) point(l, "in-$i", i)
        assertTrue(l.flush())
        assertTrue(l.writeCheckpoint())
        val now = base + 10000
        val full = open(false, now)
        val fast = open(true, now)
        assertTrue(fast.recoveredFromCheckpoint)
        val expected = full.tick(now).map { it.kind }
        assertTrue(expected.isEmpty())
        assertEquals("Checkpoint invented an outside incident", expected, fast.tick(now).map { it.kind })
    }

    @Test fun healthyCheckpointAndTrailingFrameControl() {
        val l = seed()
        for (i in 2..8) point(l, "in-$i", i)
        assertTrue(l.flush())
        assertTrue(l.writeCheckpoint())
        point(l, "tail", 9)
        assertTrue(l.flush())
        val now = base + 136000
        val full = open(false, now)
        val fast = open(true, now)
        assertTrue(fast.recoveredFromCheckpoint)
        assertEquals(full.tick(now), fast.tick(now))
        assertTrue(fast.hydrateDeferredHistory())
        assertEquals(full.evidenceFor(tag), fast.evidenceFor(tag))
    }

    @Test fun missingSavedTransportMustNotAuthorizeADifferentAddress() {
        start()
        c.shutdown()
        val path = tmp.newFile("wave.dat")
        val files = FileWaveConfigStore(path)
        assertTrue(files.save(SavedWaveState(cfg, clock.wallMs)))
        assertEquals(mac, files.load()!!.config.receiverBinding.normalizedAddress)
        val before = path.readLines()
        val partial = before.filterNot { it.startsWith("expectedTransportAddress=") }
        assertEquals(before.size - 1, partial.size)
        path.writeText(partial.joinToString("\n"))
        val next = controller(files)
        val restored = next.restoreSavedWaveIfPresent().join()
        if (restored == null || restored.lifecycle != WaveLifecycleState.ACTIVE) return
        val other = "AA:BB:CC:DD:EE:02"
        next.onRadioEvent(RadioTransportEvent.Connected("B", "sdk", other, true, rx, clock.wallMs, clock.monoMs))
        clock.advanceBoth(3000)
        next.onRadioEvent(RadioTransportEvent.PacketReceived("B", "sdk", other, 2L, tag,
            PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
            gpsFixTimeSec = clock.wallMs / 1000, rxTimeSec = clock.wallMs / 1000,
            receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs, isLiveSessionCallback = true))
        assertTrue("Missing saved MAC became a wildcard", next.state.value.snapshot!!.fresh.isEmpty())
        assertNull(next.state.value.verification.activeSessionId)
    }
}
