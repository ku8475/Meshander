package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.*
import org.junit.Assert.*
import org.junit.Test

/** Independent BH-03 checks. Each test gets its own clock, journal and config store. */
class BH03AuditTest {
    private val clock = FakeFlightClock()
    private val journal = ControllableFlightJournal()
    private val store = InMemoryWaveConfigStore()
    private val mac = "AA:BB:CC:DD:EE:01"
    private val rx = "!0000f001"
    private val tag = "!00000001"
    private val cfg = WaveActivationConfig("audit", "H01", ReceiverBinding(rx, mac, true),
        excludedNodeIds = setOf(rx), boundary = TestBoundaries.FIELD_A)
    private val presenter = FakeWarningPresenter(clock)
    private fun controller(s: WaveConfigStore = store) = FlightLogController(
        clock, FakeDeadlineScheduler(clock), presenter, { _, _ -> journal }, s, DirectExecutorService())
    private val c = controller()

    private fun start() {
        c.activateWave(cfg, confirmAuthority = true).join()
        val now = clock.wallMs
        assertEquals(ApplyStatus.COMMITTED, c.applyAuthorizedAction(FlightAction(
            "s", "audit", "H01", now, ActionKind.STAGE, selected = setOf(tag), expectedCount = 1)).join().status)
        clock.advanceBoth(1000)
        assertEquals(ApplyStatus.COMMITTED, c.applyAuthorizedAction(FlightAction(
            "l", "audit", "H01", clock.wallMs, ActionKind.LAUNCH,
            members = listOf(FlightMember(tag, "f1")), effectiveAt = clock.wallMs)).join().status)
    }

    private fun connect(target: FlightLogController = c, token: String = "A",
                        address: String = mac, node: String = rx) {
        clock.advanceBoth(1000)
        target.onRadioEvent(RadioTransportEvent.Connected(token, "sdk", address, true, node,
            clock.wallMs, clock.monoMs))
    }

    private fun fix(target: FlightLogController = c, token: String = "A",
                    address: String = mac, id: Long? = 1L) {
        clock.advanceBoth(1000)
        target.onRadioEvent(RadioTransportEvent.PacketReceived(token, "sdk", address, id, tag,
            PacketKind.POSITION, TestBoundaries.INSIDE_LAT, TestBoundaries.INSIDE_LON,
            gpsFixTimeSec = clock.wallMs / 1000, rxTimeSec = clock.wallMs / 1000,
            receivedAtUtc = clock.wallMs, elapsedMs = clock.monoMs, isLiveSessionCallback = true))
    }

    @Test fun validFixControl() {
        start()
        connect()
        fix()
        assertEquals(setOf(tag), c.state.value.snapshot!!.fresh)
        assertTrue(c.flushNow().join())
        assertEquals(1, c.evidenceFor(tag).size)
    }

    @Test fun firstVerifiedRadioAfterColdRestartWorks() {
        start()
        connect()
        val old = checkNotNull(c.state.value.verification.activeSessionId)
        assertTrue(c.flushNow().join())
        c.shutdown()
        clock.advanceBoth(5000)
        val next = controller()
        next.restoreSavedWaveIfPresent().join()
        assertNull(next.state.value.verification.activeSessionId)
        connect(next, "B")
        val v = next.state.value.verification
        assertNotNull("First reconnect failed: " + v.rejectionReason, v.activeSessionId)
        assertNotEquals(old, v.activeSessionId)
        fix(next, "B")
        assertEquals(setOf(tag), next.state.value.snapshot!!.fresh)
    }

    @Test fun operatorApprovalIsForOneSpecificReplacement() {
        start()
        connect()
        val newMac = "AA:BB:CC:DD:EE:02"
        assertTrue(c.replaceExpectedReceiver(ReceiverBinding("!0000f002", newMac, true), "op", "swap").join())
        connect(c, "B", newMac, "!0000f003")
        fix(c, "B", newMac)
        assertTrue("Unexpected receiver supplied a fresh fix", c.state.value.snapshot!!.fresh.isEmpty())
        assertNull(c.state.value.verification.activeSessionId)
        connect(c, "C", newMac, "!0000f002")
        fix(c, "C", newMac, 2L)
        assertEquals(setOf(tag), c.state.value.snapshot!!.fresh)
    }

    @Test fun bondLossOnSameNodeRevokesCredit() {
        start()
        connect()
        c.onRadioEvent(RadioTransportEvent.OwnNodeObserved("A", "sdk", mac, false, rx,
            clock.wallMs, clock.monoMs))
        fix()
        assertTrue("Unbonded receiver supplied a fresh fix", c.state.value.snapshot!!.fresh.isEmpty())
        assertNull(c.state.value.verification.activeSessionId)
    }

    @Test fun packetFromDifferentTransportGetsNoCredit() {
        start()
        connect()
        fix(address = "AA:BB:CC:DD:EE:02")
        assertTrue("Unexpected transport supplied a fresh fix", c.state.value.snapshot!!.fresh.isEmpty())
    }

    @Test fun configWriteFailureIsVisibleOrActivationFails() {
        val failedStore = object : WaveConfigStore {
            override fun load(): SavedWaveState? = null
            override fun save(state: SavedWaveState) = false
            override fun clear() {}
        }
        val target = controller(failedStore)
        val result = target.activateWave(cfg, confirmAuthority = true)
        if (result.isCompletedExceptionally) return
        val state = result.join()
        assertTrue("Silent failure saving restart config", state.lifecycle != WaveLifecycleState.ACTIVE ||
            state.storage.fault != null || state.recoveryDetail != null)
    }

    @Test fun firstNormalWarningIsNotAMissedStartupDeadline() {
        start()
        clock.advanceBoth(120001)
        c.onServiceResumed()
        assertEquals(1, presenter.calls.size)
        assertFalse("Ordinary on-time warning marked as a recovery miss", c.state.value.startupMetrics.catchUpBudgetMissed)
    }

    @Test fun closeWaveDoesNotLosePendingEvidence() {
        start()
        connect()
        fix()
        assertEquals(setOf(tag), c.state.value.snapshot!!.fresh)
        c.deactivateWave()
        val reopened = controller()
        reopened.restoreWave(cfg).join()
        assertEquals("Accepted point lost when closing wave", 1, reopened.evidenceFor(tag).size)
    }
}
