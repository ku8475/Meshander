package com.meshand.app.domain.geofence

import com.meshand.app.data.meshtastic.MeshtasticMapper
import com.meshand.app.data.osmand.OsmAndMapper
import com.meshand.app.data.repository.NodeRepository
import com.meshand.app.domain.model.LatLon
import com.meshand.app.domain.model.MeshNode
import org.junit.Assert.*
import org.junit.Test
import org.meshtastic.proto.Position
import java.time.Instant

/** Independent operator-facing acceptance checks. Run against a disposable project copy. */
class BloodhoundAcceptanceTest {
    private val t = Instant.parse("2026-12-23T18:00:00Z")
    private fun node(id: Long, age: Long = 0) = MeshNode(
        id, "N$id", null, 40.0, -105.0, 1620, 95, 6f, 0, t,
        fixTime = t.minusSeconds(age), positionReportedAt = t
    )
    private val entries = (1L..90L).map { RosterEntry("AF$it", it) }
    private val roster = FleetRoster(entries, "W90")
    private val mixed = (1L..89L).map { node(it) } + node(991L).copy(shortName = "A01")
    private val wave = (1L..90L).map { node(it) }
    private fun issuedWidget(nodes: List<MeshNode>, active: FleetRoster?) =
        OsmAndMapper.teamWidgetSpec(nodes, null, t, active).text

    @Test fun validRosterExcludesPositionedRelay() {
        assertEquals("89/90", issuedWidget(mixed, roster))
        assertEquals(listOf("AF90"), roster.evaluateReadiness(mixed,t).missingIds)
    }
    @Test fun noRosterMustNotLookLikeAFullIssuedWave() {
        assertNotEquals("90/90", issuedWidget(mixed, null))
    }
    @Test fun beforeAssignmentGpsCannotSatisfyNewAssignment() {
        val changed = FleetRoster(entries.dropLast(1) +
            RosterEntry("AF90", 901L, assignmentStartUtc=t.minusSeconds(5)), "R2")
        assertEquals("89/90", issuedWidget(wave.dropLast(1) + node(901L, 30), changed))
    }
    @Test fun endOfAssignmentMustNotShrinkWave() {
        val expired = FleetRoster(entries.dropLast(1) +
            RosterEntry("AF90", 90L, assignmentEndUtc=t.minusSeconds(1)), "W90")
        assertEquals("89/90", issuedWidget(wave, expired))
    }
    @Test fun staleFixWithCurrentTelemetryMustLookStaleOnMap() {
        val stale = node(90, 121)
        assertEquals("89/90",issuedWidget(wave.dropLast(1) + stale, roster))
        assertTrue("Fix age 121s, current telemetry, map stale=false",OsmAndMapper.toSpec(stale,t)!!.stale)
    }
    @Test fun invalidLatitudeMustNotPassReadiness() {
        val pos = Position.build { latitude_i(950_000_000); longitude_i(-1_050_000_000) }
        val bad = node(90).copy(latitude=MeshtasticMapper.latitudeOf(pos))
        assertEquals("89/90",issuedWidget(wave.dropLast(1) + bad,roster))
    }
    @Test fun lateFastFixMustNotStartFlightTimer() {
        val clock = FlightEnduranceTracker(1800,12.0)
        val current = PositionFix(7,40.0,-105.0,null,t,t,0.0)
        clock.onFix(current)
        val old = current.copy(fixTime=t.minusSeconds(90), receivedAt=t.plusSeconds(1), groundSpeedMps=31.0)
        assertEquals("", NodeRepository.validatePositionTimestamp(old.fixTime,old.receivedAt))
        clock.onFix(old)
        assertNull("Delayed position launched the clock",clock.stateOf(7,t.plusSeconds(1)).launchTime)
    }
    @Test fun firstNearEdgeFixNeedsPendingEvent() {
        val mgr = GeofenceManager(GeofenceBoundary.Circle("Test",LatLon(40.0,-105.0),500.0))
        val result = mgr.onFix(PositionFix(7,40.00458,-105.0,null,t,t))!!
        assertNotNull(result.pendingOutsideEvent)
        assertNull(result.breachEvent)
    }
    @Test fun validImmediateHandoverAtSameSecond() {
        val text = "airframe_id,node_id,assignment_start_utc,assignment_end_utc\n" +
            "AF90,!0000005a,,$t\nAF90,!00000385,$t,\n"
        val assignments = FleetRoster.parseCsv(text).getOrThrow()
        assertEquals(listOf(901L), assignments.activeEntriesAt(t).map { it.nodeId })
    }
    @Test fun mixedRevisionsMustBeRejected() {
        val csv = "airframe_id,node_id,roster_rev\nAF1,!00000001,R1\nAF2,!00000002,R2\n"
        assertTrue(FleetRoster.parseCsv(csv).isFailure)
    }
    @Test fun smallClockLeadCannotHideBufferedExit() {
        val mgr=GeofenceManager(GeofenceBoundary.Circle("Test",LatLon(40.0,-105.0),500.0))
        val inside=PositionFix(7,40.0,-105.0,null,t.plusSeconds(10),t,0.0)
        if (NodeRepository.validatePositionTimestamp(inside.fixTime,inside.receivedAt).isEmpty()) mgr.onFix(inside)
        val exit=PositionFix(7,40.01,-105.0,null,t.plusSeconds(5),t.plusSeconds(5),31.0)
        val result=mgr.onFix(exit)!!
        assertTrue("Later arrival outside went unreported",result.breachEvent != null || result.pendingOutsideEvent != null)
    }
    @Test fun clockRestoreDuringLiveStartupMustKeepOriginalLaunch() {
        val prior=FlightEnduranceTracker(1800,12.0)
        prior.manualLaunch(7L,t.minusSeconds(1200))
        val restart=FlightEnduranceTracker(1800,12.0)
        restart.onFix(PositionFix(7,40.0,-105.0,null,t,t,31.0))
        restart.restoreLaunchTimers(prior.exportLaunchTimers())
        assertEquals(600.0,restart.remainingSeconds(7,t),0.1)
    }
    @Test fun printFallbackRosterId() {
        val csv = "airframe_id,node_id\nAF1,!00000001\n"
        println("Android fallback ID = " + FleetRoster.parseCsv(csv).getOrThrow().rosterRev)
    }
}

