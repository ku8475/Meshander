
package com.meshand.app.ui.flights

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class FlightsPreviewTest {
    @Test fun case02UsesIndependentStationEvidence() {
        val h01 = PreviewSession.start(PreviewCase.CASE_02, PreviewStation.H01).screen
        val h02 = PreviewSession.start(PreviewCase.CASE_02, PreviewStation.H02).screen
        assertEquals(Instant.parse("2027-01-15T12:02:36Z"), h01.at)
        assertEquals(10, h01.openCount)
        assertEquals(10, h02.openCount)
        assertEquals(9, h01.freshCount)
        assertEquals(10, h02.freshCount)
        assertEquals(listOf("T007"), h01.activeExceptions.map { it.label })
        assertTrue(h02.activeExceptions.isEmpty())
        assertFalse(h02.showAllInside)
        assertEquals("10/10 measured inside at rev 2", h02.measuredSummary)
    }

    @Test fun case16NamesBothExceptionsAndFindsFullIdOrShortLabel() {
        for (station in PreviewStation.entries) {
            val state = PreviewSession.start(PreviewCase.CASE_16, station).screen
            assertEquals(Instant.parse("2027-01-15T15:42:06Z"), state.at)
            assertEquals(90, state.openCount)
            assertEquals(88, state.freshCount)
            assertEquals(listOf("T007", "T090"), state.activeExceptions.map { it.label })
            assertEquals(FixAge.STALE, state.findTags("t007").single().fixAge)
            val last = state.findTags("!0000005A").single()
            assertEquals("T090", last.label)
            assertEquals(if (station == PreviewStation.H02) FixAge.NO_FIX else FixAge.STALE, last.fixAge)
        }
    }

    @Test fun linkLossKeepsYoungFixesAndOpenFlightsButCoverageBecomesUnknown() {
        val state = PreviewSession.start(PreviewCase.LINK_LOST, PreviewStation.H01).screen
        assertEquals(10, state.openCount)
        assertEquals(10, state.freshCount)
        assertEquals(10, state.activeExceptions.size)
        assertTrue(state.tags.filter { it.isOpen }.all { it.boundary == BoundaryDisplay.UNKNOWN })
        assertFalse(state.showAllInside)
    }

    @Test fun massExpirationRetainsAllNamedWarningsAndSeparatesHistoricalOutside() {
        val state = PreviewSession.start(PreviewCase.EXPIRED, PreviewStation.H01).screen
        assertEquals(90, state.activeExceptions.size)
        assertEquals(0, state.freshCount)
        val last = state.findTags("T090", exceptionsOnly = true).single()
        assertEquals("!0000005a", last.id)
        assertEquals(BoundaryDisplay.UNKNOWN, last.boundary)
        assertTrue(last.history.any { it.title == "Historical outside fix" })
    }

    @Test fun fixesUseSignedCoordinatesUtcAndAgeWithoutRoundingOffMilliseconds() {
        val fix = MeasuredFix("!ffffff01", 12.1234567, -15.1, Instant.parse("2027-01-15T12:00:35.999Z"))
        assertEquals("+12.1234567, -15.1000000", fix.coordinates)
        assertEquals("2027-01-15 12:00:35.999 UTC", fix.at.utcLabel())
        assertEquals("120.001 s", fix.ageAt(Instant.parse("2027-01-15T12:02:36Z")))
        assertEquals("Unknown", fix.ageAt(fix.at.minusMillis(1)))
    }

    @Test fun postStateIsIndependentOfScreenVisibility() {
        val state = PreviewSession.start(PreviewCase.CASE_02, PreviewStation.H01).screen
        val warning = state.findTags("T007").single().warnings.single()
        assertEquals("Posted", warning.delivery.label)
        assertEquals("Visibility unverified", warning.visibilityLabel)
    }

    @Test fun allClearRequiresControllerPermissionAndCertainLocalEvidence() {
        val backup = PreviewSession.start(PreviewCase.CASE_02, PreviewStation.H02).screen
        val verifiedRecorder = backup.copy(station = "H01", allInsideAllowed = true, authorityUncertain = false)
        assertTrue(verifiedRecorder.showAllInside)
        assertFalse(verifiedRecorder.copy(allInsideAllowed = false).showAllInside)
        assertFalse(verifiedRecorder.copy(localCoverageCurrent = false).showAllInside)
        assertFalse(verifiedRecorder.copy(pendingWrites = 1).showAllInside)
        assertFalse(verifiedRecorder.copy(storageFault = "Write failed").showAllInside)
        assertFalse(verifiedRecorder.copy(recovering = true).showAllInside)
        assertFalse(verifiedRecorder.copy(departures = verifiedRecorder.departures.copy(expectedCount = 1)).showAllInside)
    }

    @Test fun stagingShowsBothDiscrepancySignsAndRejectsSupportIds() {
        var session = PreviewSession.start(PreviewCase.DEPARTURES, PreviewStation.H01)
        val original = session.screen.departures
        assertEquals("1 excess", original.discrepancyLabel)
        assertTrue(original.canConfirm)
        assertTrue(original.selected.any { it.speedHint != null })
        assertEquals(10, session.screen.openCount)
        assertNull(session.pending)
        val exception = original.selected.last().id
        session = session.dispatch(FlightIntent.ToggleTag(exception))
        assertEquals("Count matched", session.screen.departures.discrepancyLabel)
        assertTrue(session.screen.departures.canConfirm)
        val receiver = session.screen.receiverId!!
        assertEquals(session.screen.departures.selected,
            session.dispatch(FlightIntent.AddKnownTag(receiver)).screen.departures.selected)
        session = session.dispatch(FlightIntent.ClearSelection)
        assertEquals("3 short", session.screen.departures.discrepancyLabel)
        session = session.dispatch(FlightIntent.SelectEligible)
        assertTrue(session.screen.departures.selected.none { it.id == receiver })
        session = session.dispatch(FlightIntent.AddKnownTag(" !000000AB "))
        assertTrue(session.screen.departures.selected.any { it.id == "!000000ab" && !it.ready })
        assertTrue(session.screen.departures.otherNodes.any { it.id == receiver })
    }

    @Test fun exactBatchCannotDoubleCommitAndFailurePreservesSelectionForRetry() {
        var session = PreviewSession.start(PreviewCase.WRITE_FAILURE, PreviewStation.H01)
        val original = session.screen
        val ids = original.departures.selected.map { it.id }.toSet()
        assertNull(session.dispatch(FlightIntent.ConfirmLaunch(setOf("!00000001"))).pending)
        session = session.dispatch(FlightIntent.ConfirmLaunch(ids))
        assertNotNull(session.pending)
        assertEquals(original.openCount, session.screen.openCount)
        assertFalse(session.screen.departures.canConfirm)
        assertEquals(session, session.dispatch(FlightIntent.ConfirmLaunch(ids)))
        session = session.finishWrite()
        assertEquals(original.openCount, session.screen.openCount)
        assertEquals(original.departures.selected, session.screen.departures.selected)
        assertNotNull(session.screen.departures.error)
        session = session.dispatch(FlightIntent.RetryLaunch).finishWrite()
        assertEquals(original.openCount + ids.size, session.screen.openCount)
        assertEquals(original.freshCount, session.screen.freshCount)
        assertEquals(0, session.screen.departures.selected.size)
        assertFalse(session.screen.showAllInside)
    }

    @Test fun landingRetrievalAndRelaunchUseDistinctFlightsAndEvidence() {
        var session = PreviewSession.start(PreviewCase.CASE_02, PreviewStation.H01)
        val old = session.screen.findTags("T001").single()
        val target = old.target!!
        assertEquals(session, session.dispatch(FlightIntent.RecordRetrieval(target)))
        session = session.dispatch(FlightIntent.RecordLanding(target))
        assertEquals(9, session.screen.openCount)
        assertEquals(TagPhase.LANDED, session.screen.findTags("T001").single().phase)
        session = session.dispatch(FlightIntent.RecordRetrieval(target))
        session = session.dispatch(FlightIntent.Restage(target))
        session = session.dispatch(FlightIntent.SetExpectedCount(1))
        session = session.dispatch(FlightIntent.ConfirmLaunch(setOf(old.id))).finishWrite()
        val new = session.screen.findTags("T001").single()
        assertEquals(10, session.screen.openCount)
        assertNotEquals(target, new.target)
        assertNull(new.fix)
        assertNotNull(new.priorFix)
        assertEquals(FixAge.NO_FIX, new.fixAge)
        assertEquals(session, session.dispatch(FlightIntent.RecordLanding(target)))
    }

    @Test fun correctionAndVoidRequireReasonAndKeepUnknownTimeExplicit() {
        var session = PreviewSession.start(PreviewCase.CASE_02, PreviewStation.H01)
        val target = session.screen.findTags("T001").single().target!!
        assertEquals(session, session.dispatch(FlightIntent.VoidLaunch(target, " ")))
        session = session.dispatch(FlightIntent.CorrectLaunch(target, LaunchTime.Unknown, "Time not observed"))
        val unknown = session.screen.findTags("T001").single()
        assertEquals(LaunchTime.Unknown, unknown.launchTime)
        assertNull(unknown.fix)
        assertEquals(10, session.screen.openCount)
        assertTrue(unknown.warnings.any { it.title == "Launch time unknown" })
        session = session.dispatch(FlightIntent.CorrectLaunch(target,
            LaunchTime.Known(session.screen.at.minusSeconds(200)), "Read back from log"))
        assertTrue(session.screen.findTags("T001").single().launchTime is LaunchTime.Known)
        session = session.dispatch(FlightIntent.VoidLaunch(target, "Wrong tag recorded"))
        assertEquals(9, session.screen.openCount)
        assertEquals(TagPhase.VOIDED, session.screen.findTags("T001").single().phase)
    }

    @Test fun recoveryRetainsDurableOpenCountAndExposesFaults() {
        val view = PreviewSession.start(PreviewCase.RESTART, PreviewStation.H01).screen
        assertEquals(10, view.openCount)
        assertTrue(view.recovering)
        assertNotNull(view.storageFault)
        assertFalse(view.showAllInside)
        assertFalse(view.departures.canConfirm)
    }

    @Test fun case16PreviewBlocksAdding91stOpenFlight() {
        val initial = PreviewSession.start(PreviewCase.CASE_16, PreviewStation.H01)
        assertEquals(90, initial.screen.openCount)
        val afterAdd = initial.dispatch(FlightIntent.AddKnownTag("!000000ab"))
        assertEquals(90, afterAdd.screen.openCount)
        assertTrue(afterAdd.screen.departures.selected.isEmpty())
        assertNotNull(afterAdd.screen.departures.error)
        val afterConfirm = afterAdd.dispatch(FlightIntent.ConfirmLaunch(setOf("!000000ab"))).finishWrite()
        assertEquals(90, afterConfirm.screen.openCount)
    }

    @Test fun h02ObserverPreviewCannotConfirmDeparturesWhenH01IsRecorder() {
        val h02 = PreviewSession.start(PreviewCase.DEPARTURES, PreviewStation.H02)
        assertEquals("H01", h02.screen.recorder)
        assertFalse(h02.screen.actionsEnabled)
        assertFalse(h02.screen.departures.selectionEnabled)
        assertFalse(h02.screen.departures.launchAllowed)
        assertFalse(h02.screen.departures.canConfirm)
        val ids = h02.screen.departures.selected.map { it.id }.toSet()
        val attempted = h02.dispatch(FlightIntent.ConfirmLaunch(ids)).finishWrite()
        assertNull(attempted.pending)
        assertEquals(h02.screen.openCount, attempted.screen.openCount)
    }
}
