package com.meshand.app.domain.flightlog

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/** Independent synthetic acceptance checks for the BH-02 candidate. No hardware. */
class BH02AuditTest {
    @get:Rule val dir = TemporaryFolder()
    private val radio = "!0000f001"
    private val tag = "!00000007"
    private val config = FlightLogConfig("test", "H01", radio, setOf(radio,"!0000f002"))
    private val pair = FlightMember(tag,"first")
    private val near = PointZone.OUTSIDE_NEAR
    private fun act(log: FlightLog, id: String, kind: ActionKind, at: Long,
                    effective: Long? = null, target: String? = null, member: FlightMember = pair) {
        val stage = kind in setOf(ActionKind.STAGE, ActionKind.RESTAGE)
        val a = FlightAction(id, "test", "H01", at, kind,
            selected = if (stage) setOf(tag) else emptySet(),
            members = if (stage) emptyList() else listOf(member),
            effectiveAt = effective, reason = "witnessed", targetAction = target)
        assertEquals(id, ApplyStatus.COMMITTED, log.applyAuthorized(a, at).status)
    }
    private fun start(j: FlightJournal = MemoryFlightJournal()): FlightLog {
        val log = FlightLog(config,j)
        assertTrue(log.verifyReceiver(radio, "s1", 0))
        act(log,"stage",ActionKind.STAGE,1)
        act(log,"launch",ActionKind.LAUNCH,10,10)
        return log
    }
    private fun fix(l: FlightLog, m: Long, r: Long, z: PointZone = near, session: String = "s1") {
        val p = FlightPoint(41.7, if (z==near) 44.80105 else 44.8, z)
        val e = l.observe(FlightObservation("p-$r","test",tag,"H01",radio,session,m,r,ObservationSource.LIVE,p))
        assertNotNull(e)
        assertNull(e!!.issue)
    }

    @Test fun staleGapBreaksOutsideConfirmation() {
        val l=start()
        fix(l,1000,11000)
        assertEquals(setOf(tag),l.snapshot(11000).outsidePending)
        l.tick(11000)
        assertEquals(setOf(tag),l.snapshot(121001).stale)
        l.tick(121001)
        // GPS age exceeded 120 s, even though both pairwise deltas are under 120 s.
        fix(l,120000,122000)
        assertEquals("First new near point must remain pending",setOf(tag),l.snapshot(122000).outsidePending)
    }
    @Test fun staleGapRequiresNewOutsideWarning() {
        val l=start()
        fix(l,1000,11000)
        assertTrue(l.tick(11000).any { it.kind==WarningKind.FIRST_OUTSIDE_PENDING })
        assertTrue(l.tick(121001).any { it.kind==WarningKind.GPS_STALE })
        fix(l,120000,122000)
        assertTrue("New segment needs a named outside warning",l.tick(122000).any {
            it.kind==WarningKind.FIRST_OUTSIDE_PENDING && it.observation?.receivedAt==122000L && it.dueAt==127000L })
    }
    @Test fun delayedHistoricalPointCannotPromoteLiveBreach() {
        val l=start()
        fix(l,3000,3100)
        l.tick(3100)
        assertEquals(setOf(tag),l.snapshot(3100).outsidePending)
        fix(l,2000,3200)
        assertTrue(l.tick(3200).any { it.kind==WarningKind.HISTORICAL_OUTSIDE })
        assertEquals("Older fix is historical only",setOf(tag),l.snapshot(3200).outsidePending)
    }
    @Test fun delayedHistoricalInsideCannotClearLiveConfirmation() {
        val l=start()
        fix(l,1000,1100)
        fix(l,3000,3100)
        assertEquals(setOf(tag),l.snapshot(3100).outsideConfirmed)
        fix(l,2000,3200,PointZone.INSIDE)
        assertEquals("Late inside point cannot rewind live breach",setOf(tag),l.snapshot(3200).outsideConfirmed)
    }
    @Test fun correctingRetrievedFlightKeepsNextStaging() {
        val l=start()
        act(l,"land",ActionKind.LAND,20,20)
        act(l,"return",ActionKind.RETRIEVE,30)
        act(l,"again",ActionKind.RESTAGE,40)
        fix(l,42,42,PointZone.INSIDE)
        assertEquals(setOf(tag),l.snapshot(42).ready)
        act(l,"earlier",ActionKind.CORRECT_LAUNCH,50,9,"launch")
        assertEquals("Correcting flight one must preserve the next staging",setOf(tag),l.snapshot(50).staged)
        assertEquals(setOf(tag),l.snapshot(50).ready)
    }
    @Test fun moreSelectedThanExpectedIsADiscrepancy() {
        val l=FlightLog(config,MemoryFlightJournal())
        assertTrue(l.verifyReceiver(radio,"s1",0))
        val a=FlightAction("a","test","H01",1,ActionKind.STAGE,selected=setOf(tag,"!00000008"),expectedCount=1)
        val result=l.applyAuthorized(a,1)
        assertTrue("Expected one but selected two",result.status==ApplyStatus.REJECTED || l.snapshot(1).countDiscrepancy!=0)
    }
    @Test fun newSessionNeedsNewPosition() {
        val l=start()
        fix(l,1000,1000,PointZone.INSIDE)
        l.receiverGap(2000)
        assertTrue(l.verifyReceiver(radio,"s2",2500))
        assertFalse(l.snapshot(3000).allInside)
        fix(l,3100,3100,PointZone.INSIDE,"s2")
        assertTrue(l.snapshot(3100).allInside)
    }
    @Test fun tornFrameKeepsFaultAndOpenFlight() {
        val d=dir.newFolder()
        val l=start(FileFlightJournal(d))
        fix(l,100,100,PointZone.INSIDE)
        assertTrue(l.flush())
        d.resolve("torn.pending").writeText("unpublished")
        val l2=FlightLog(config,FileFlightJournal(d),resumedAt=101)
        assertNotNull(l2.storageFault())
        assertFalse(l2.snapshot(101).allInside)
        assertEquals(setOf(tag),l2.snapshot(101).open)
    }
    @Test fun positiveControlContinuousNearConfirms() {
        val l=start()
        fix(l,1000,11000)
        fix(l,61000,71000)
        assertEquals(setOf(tag),l.snapshot(71000).outsideConfirmed)
    }

    @Test fun staleAtFirstReceiptIsHistoricalOutside() {
        val l=start()
        fix(l,1000,130000)
        val w=l.tick(130000)
        assertEquals(setOf(tag),l.snapshot(130000).stale)
        assertTrue("A stale point must surface with its historical designation",
            w.any { it.kind==WarningKind.HISTORICAL_OUTSIDE && it.observation?.measuredAt==1000L })
        assertFalse(w.any {it.kind==WarningKind.FIRST_OUTSIDE_PENDING})
    }
    @Test fun outsidePointSurvivesLandingBetweenTicks() {
        val l=start()
        fix(l,1000,1100)
        act(l,"land",ActionKind.LAND,1200,1200)
        val w=l.tick(1300)
        assertTrue("A confirmed end must not erase an unprocessed outside observation",
            w.any { it.observation?.measuredAt==1000L && it.dueAt<=6100L })
    }
}

