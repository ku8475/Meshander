package com.meshand.app.domain.flightlog

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/** Supplemental BH-02A checks. Synthetic GPS only, no real time, radios or Android UI. */
class BH02AReviewTest {
    @get:Rule val tmp = TemporaryFolder()
    private val rx = "!0000f001"
    private val cfg = FlightLogConfig("W", "H01", rx, setOf(rx,"!0000f002"))
    private val tags = (1..90).map { "!" + it.toString(16).padStart(8, '0') }
    private val n = tags[6]
    private fun begin(j:FlightJournal, ids:List<String> = listOf(n)):FlightLog {
        val l=FlightLog(cfg,j)
        assertTrue(l.verifyReceiver(rx,"s1",0))
        assertEquals(ApplyStatus.COMMITTED,l.applyAuthorized(FlightAction("a","W","H01",1,
            ActionKind.STAGE,selected=ids.toSet(),expectedCount=ids.size),1).status)
        assertEquals(ApplyStatus.COMMITTED,l.applyAuthorized(FlightAction("b","W","H01",2,
            ActionKind.LAUNCH,members=ids.map{FlightMember(it,"f"+it)},effectiveAt=2),2).status)
        return l
    }
    private fun packet(node:String, t:Long, r:Long=t, zone:PointZone=PointZone.INSIDE, s:String="s1") =
        FlightObservation("$node-$t-$r-$s","W",node,"H01",rx,s,t,r,ObservationSource.LIVE,
            FlightPoint(41.7,if(zone==PointZone.INSIDE) 44.8 else 44.80105,zone))

    @Test fun twoEpisodesOneLandingAndReplayAreIdempotent() {
        val d=tmp.newFolder()
        val l=begin(FileFlightJournal(d))
        val a=packet(n,1000,11000,PointZone.OUTSIDE_NEAR)
        val b=packet(n,120000,121001,PointZone.OUTSIDE_NEAR)
        for (f in listOf(a,b)) assertNull(requireNotNull(l.observe(f)).issue)
        assertEquals(ApplyStatus.COMMITTED,l.applyAuthorized(FlightAction("c","W","H01",121010,
            ActionKind.LAND,members=listOf(FlightMember(n,"f"+n)),effectiveAt=121010),121010).status)
        assertTrue(l.flush())
        val restored=FlightLog(cfg,FileFlightJournal(d),resumedAt=121020)
        val alerts=restored.tick(121020)
        assertEquals(listOf(a,b),alerts.map {it.observation})
        assertEquals(16000L,alerts.first().originalDueAt)
        assertEquals(126001L,alerts.last().dueAt)
        assertTrue(restored.snapshot(121020).open.isEmpty())
        assertTrue(restored.flush())
        val twice=FlightLog(cfg,FileFlightJournal(d),resumedAt=121100)
        assertTrue(twice.tick(121100).isEmpty())
        assertEquals(2,twice.snapshot(121100).warningHistory.size)
    }
    @Test fun mixedSourceAfterGapNeedsANewLocalFix() {
        val l=begin(MemoryFlightJournal())
        l.observe(packet(n,500))
        l.receiverGap(501)
        assertTrue(l.verifyReceiver(rx,"s2",510))
        val old=packet(n,511)
        assertEquals(EvidenceIssue.RETIRED_SESSION,l.observe(old)?.issue)
        val foreign=packet(n,512,s="s2").copy(station="H02",receiver="!0000f002",source=ObservationSource.IMPORTED)
        assertEquals(EvidenceIssue.IMPORTED,l.observe(foreign)?.issue)
        assertEquals(setOf(n),l.snapshot(512).locationUnknown)
        assertFalse(l.snapshot(512).allInside)
        l.observe(packet(n,513,s="s2"))
        assertTrue(l.snapshot(513).allInside)
    }
    @Test fun alternatingLatePacketsCannotEraseOrPromoteALiveBreach() {
        val l=begin(MemoryFlightJournal())
        l.observe(packet(n,60000,61000,PointZone.OUTSIDE_NEAR))
        l.tick(61000)
        for (i in 1L..100L) {
            val z=if (i%2==0L) PointZone.OUTSIDE_NEAR else PointZone.INSIDE
            l.observe(packet(n,1000+i,61000+i,z))
        }
        assertEquals(setOf(n),l.snapshot(61100).outsidePending)
        assertEquals(50,l.tick(61100).count{it.kind==WarningKind.HISTORICAL_OUTSIDE})
        l.observe(packet(n,62000,63000,PointZone.OUTSIDE_NEAR))
        assertEquals(setOf(n),l.snapshot(63000).outsideConfirmed)
        l.observe(packet(n,61500,64000))
        assertEquals(setOf(n),l.snapshot(64000).outsideConfirmed)
        assertTrue(l.tick(64000).isEmpty())
    }
    @Test fun syntheticTwelveHourVolumeThenNinetyExpirations() {
        val d=tmp.newFolder()
        val l=begin(FileFlightJournal(d),tags)
        for (i in 0 until 720) {
            val t=1000L+i*60000L
            for (id in tags) assertNull(requireNotNull(l.observe(packet(id,t))).issue)
            assertTrue(l.flush())
        }
        val last=1000L+719*60000L
        assertTrue(l.snapshot(last).allInside)
        val start=System.nanoTime()
        val restored=FlightLog(cfg,FileFlightJournal(d),resumedAt=last+500)
        val stop=System.nanoTime()
        assertEquals(64800,tags.sumOf{restored.evidenceFor(it).size})
        val snapshot=restored.snapshot(last+500)
        assertEquals(tags.toSet(),snapshot.fresh)
        assertEquals(tags.toSet(),snapshot.locationUnknown)
        assertFalse(snapshot.allInside)
        assertTrue(restored.tick(last+500).isEmpty())
        assertEquals(last+120001,restored.nextWakeAt(last+500))
        val alerts=restored.tick(last+120001)
        assertEquals(90,alerts.size)
        assertEquals(tags.toSet(),alerts.map{it.member.node}.toSet())
        assertTrue(alerts.all{it.kind==WarningKind.GPS_STALE && it.dueAt==last+125000})
        assertTrue(restored.tick(last+120002).isEmpty())
        println("Simulated data only: frames="+d.listFiles()!!.count{it.extension=="frame"}+
            " bytes="+d.listFiles()!!.sumOf{it.length()}+" reopenMs="+(stop-start)/1000000)
    }
}

