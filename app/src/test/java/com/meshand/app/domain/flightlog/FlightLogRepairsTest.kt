package com.meshand.app.domain.flightlog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FlightLogRepairsTest {
    @get:Rule val files = TemporaryFolder()
    private val radio = "!0000f001"
    private val tag = "!00000007"
    private val spare = "!00000008"
    private val config = FlightLogConfig("repair", "H01", radio, setOf(radio))
    private val first = FlightMember(tag, "first")
    private val second = FlightMember(tag, "second")

    private fun apply(
        log: FlightLog,
        kind: ActionKind,
        at: Long,
        member: FlightMember = first,
        effectiveAt: Long? = null,
        target: String? = null,
    ) {
        val selection = kind == ActionKind.STAGE || kind == ActionKind.RESTAGE
        val action = FlightAction(
            id = "$kind-$at", wave = config.wave, originStation = config.station, authoredAt = at, kind = kind,
            selected = if (selection) setOf(member.node) else emptySet(),
            members = if (selection) emptyList() else listOf(member),
            effectiveAt = effectiveAt, targetAction = target, reason = "Time confirmed by witness",
        )
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(action, at).status)
    }

    private fun start(journal: FlightJournal = MemoryFlightJournal()): FlightLog {
        val log = FlightLog(config, journal)
        assertTrue(log.verifyReceiver(radio, "s1", 0))
        apply(log, ActionKind.STAGE, 1)
        apply(log, ActionKind.LAUNCH, 10, effectiveAt = 10)
        return log
    }

    private fun fix(
        log: FlightLog,
        id: String,
        measuredAt: Long,
        receivedAt: Long,
        zone: PointZone = PointZone.OUTSIDE_NEAR,
        session: String = "s1",
        node: String = tag,
    ): FlightObservation {
        val longitude = when (zone) {
            PointZone.OUTSIDE_NEAR -> 44.80105
            PointZone.OUTSIDE_FAR -> 44.805
            else -> 44.8
        }
        val observation = FlightObservation(
            id, config.wave, node, config.station, radio, session, measuredAt, receivedAt,
            ObservationSource.LIVE, FlightPoint(41.7, longitude, zone),
        )
        assertEquals(FlightEvidence(observation), log.observe(observation))
        return observation
    }

    @Test fun previousFixIsStillContinuousAtExactly120000Milliseconds() {
        val log = start()
        val firstOutside = fix(log, "original", 1_000, 11_000)
        fix(log, "continuous", 120_000, 121_000)
        val snapshot = log.snapshot(121_000)
        assertEquals(setOf(tag), snapshot.outsideConfirmed)
        assertTrue(snapshot.outsidePending.isEmpty())
        assertEquals(firstOutside, log.tick(121_000).single().observation)
    }

    @Test fun oneMoreMillisecondStartsNewEpisodeEvenWithoutAnInterveningTick() {
        val log = start()
        val firstOutside = fix(log, "original", 1_000, 11_000)
        val nextOutside = fix(log, "new episode", 120_000, 121_001)
        val snapshot = log.snapshot(121_001)
        assertEquals(setOf(tag), snapshot.outsidePending)
        assertTrue(snapshot.outsideConfirmed.isEmpty())
        val warnings = log.tick(121_001)
        assertEquals(listOf(firstOutside, nextOutside), warnings.map { it.observation })
        assertEquals(listOf(16_000L, 126_001L), warnings.map { it.dueAt })
        assertTrue(warnings.all { it.kind == WarningKind.FIRST_OUTSIDE_PENDING })
        assertTrue(log.tick(121_002).isEmpty())
    }

    @Test fun latePointsAndTiedReceiptOrderSurviveReplay() {
        val directory = files.newFolder()
        val log = start(FileFlightJournal(directory))
        val original = fix(log, "original", 1_000, 1_100)
        val newest = fix(log, "newest", 3_000, 3_100)
        val lateInside = fix(log, "late-inside", 2_000, 3_100, PointZone.INSIDE)
        val lateOutside = fix(log, "late-outside", 2_500, 3_100, PointZone.OUTSIDE_FAR)
        assertEquals(setOf(tag), log.snapshot(3_100).outsideConfirmed)
        assertTrue(log.flush())

        val reopened = FlightLog(config, FileFlightJournal(directory), resumedAt = 3_200)
        val snapshot = reopened.snapshot(3_200)
        assertEquals(newest, snapshot.lastFixByFlight[first.flight])
        assertEquals(setOf(tag), snapshot.fresh)
        assertEquals(setOf(tag), snapshot.locationUnknown)
        assertEquals(listOf(original, newest, lateInside, lateOutside), reopened.evidenceFor(tag).map { it.observation })
        val warnings = reopened.tick(3_200)
        assertEquals(listOf(WarningKind.FIRST_OUTSIDE_PENDING, WarningKind.HISTORICAL_OUTSIDE), warnings.map { it.kind })
        assertEquals(listOf(original, lateOutside), warnings.map { it.observation })
        assertEquals(listOf(6_100L, 8_100L), warnings.map { it.dueAt })
        assertTrue(reopened.flush())

        val again = FlightLog(config, FileFlightJournal(directory), resumedAt = 3_300)
        assertTrue(again.tick(3_300).isEmpty())
        assertTrue(again.verifyReceiver(radio, "s2", 3_400))
        fix(again, "new-session", 3_500, 3_500, session = "s2")
        assertEquals(setOf(tag), again.snapshot(3_500).outsidePending)
        assertTrue(again.snapshot(3_500).outsideConfirmed.isEmpty())
    }

    @Test fun landingBeforeFirstTickKeepsWarningAcrossDiskReopens() {
        val directory = files.newFolder()
        val log = start(FileFlightJournal(directory))
        val original = fix(log, "pre-landing", 1_000, 1_100)
        apply(log, ActionKind.LAND, 1_200, effectiveAt = 1_200)
        fix(log, "at-landing", 1_200, 1_200, PointZone.OUTSIDE_FAR)
        assertEquals(1_300L, log.nextWakeAt(1_300))
        // This writes evidence after the landing frame, before any warning tick.
        assertTrue(log.flush())

        val reopened = FlightLog(config, FileFlightJournal(directory), resumedAt = 1_300)
        val warning = reopened.tick(1_300).single()
        assertEquals(WarningKind.FIRST_OUTSIDE_PENDING, warning.kind)
        assertEquals(original, warning.observation)
        assertEquals(1_100L, warning.eligibleAt)
        assertEquals(6_100L, warning.dueAt)
        assertEquals(listOf(first), reopened.snapshot(1_300).landed)
        assertTrue(reopened.snapshot(1_300).outsidePending.isEmpty())
        assertTrue(reopened.tick(1_301).isEmpty())
        assertTrue(reopened.flush())

        val again = FlightLog(config, FileFlightJournal(directory), resumedAt = 130_000)
        assertEquals(listOf(warning), again.snapshot(130_000).warningHistory)
        assertEquals(listOf(first), again.snapshot(130_000).landed)
        assertTrue(again.tick(130_000).isEmpty())
    }

    @Test fun correctionRetainsUntickedWarningAsHistoricalAndExplainsIneligibility() {
        val directory = files.newFolder()
        val log = start(FileFlightJournal(directory))
        val original = fix(log, "before-corrected-start", 1_000, 1_100)
        apply(log, ActionKind.CORRECT_LAUNCH, 1_200, effectiveAt = 1_101, target = "LAUNCH-10")
        assertTrue(log.flush())

        val reopened = FlightLog(config, FileFlightJournal(directory), resumedAt = 1_300)
        val warning = reopened.tick(1_300).single()
        assertEquals(WarningKind.HISTORICAL_OUTSIDE, warning.kind)
        assertEquals(original, warning.observation)
        assertEquals(6_100L, warning.dueAt)
        assertEquals(EvidenceIssue.MEASUREMENT_BEFORE_LAUNCH, reopened.eligibility(first.flight, original.id))
        assertEquals("Time confirmed by witness", reopened.actionHistory().last().reason)
        assertEquals(setOf(tag), reopened.snapshot(1_300).noFix)
        assertTrue(reopened.flush())

        val again = FlightLog(config, FileFlightJournal(directory), resumedAt = 1_400)
        assertEquals(listOf(warning), again.snapshot(1_400).warningHistory)
        assertTrue(again.tick(1_400).isEmpty())
    }

    @Test fun correctingOldFlightPreservesReadinessAndNextLaunchOnReplay() {
        val directory = files.newFolder()
        val log = start(FileFlightJournal(directory))
        val firstPoint = fix(log, "first flight", 11, 11, PointZone.INSIDE)
        apply(log, ActionKind.LAND, 20, effectiveAt = 20)
        apply(log, ActionKind.RETRIEVE, 30)
        apply(log, ActionKind.RESTAGE, 40)
        fix(log, "next readiness", 42, 42, PointZone.INSIDE)
        assertEquals(setOf(tag), log.snapshot(42).ready)
        apply(log, ActionKind.CORRECT_LAUNCH, 50, effectiveAt = 9, target = "LAUNCH-10")
        assertEquals(setOf(tag), log.snapshot(50).staged)
        assertEquals(setOf(tag), log.snapshot(50).ready)
        apply(log, ActionKind.LAUNCH, 51, member = second, effectiveAt = 51)
        assertEquals(setOf(tag), log.snapshot(51).noFix)
        val secondPoint = fix(log, "second flight", 52, 52, PointZone.INSIDE)
        assertTrue(log.flush())

        val reopened = FlightLog(config, FileFlightJournal(directory), resumedAt = 53).snapshot(53)
        assertEquals(9L, reopened.flights.getValue(first.flight).launchAt)
        assertEquals(listOf(first), reopened.retrieved)
        assertEquals(FlightStatus.OPEN, reopened.flights.getValue(second.flight).status)
        assertEquals(mapOf(first.flight to firstPoint, second.flight to secondPoint), reopened.lastFixByFlight)
        assertEquals(setOf(tag), reopened.fresh)
        assertTrue(reopened.staged.isEmpty())
    }

    @Test fun selectionDiscrepancyDistinguishesShortExactAndExcessAndGuardsAllClear() {
        for ((expected, discrepancy) in listOf(3 to 1, 2 to 0, 1 to -1)) {
            val log = FlightLog(config, MemoryFlightJournal())
            assertTrue(log.verifyReceiver(radio, "s1", 0))
            val stage = FlightAction("stage", config.wave, config.station, 1, ActionKind.STAGE,
                selected = setOf(tag, spare), expectedCount = expected)
            assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(stage, 1).status)
            assertEquals(discrepancy, log.snapshot(1).countDiscrepancy)
            val launch = FlightAction("launch", config.wave, config.station, 10, ActionKind.LAUNCH,
                members = listOf(first, FlightMember(spare, "spare")), effectiveAt = 10)
            assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(launch, 10).status)
            fix(log, "tag-inside", 11, 11, PointZone.INSIDE)
            fix(log, "spare-inside", 11, 11, PointZone.INSIDE, node = spare)
            val snapshot = log.snapshot(11)
            assertEquals(setOf(tag, spare), snapshot.measuredInside)
            assertEquals(discrepancy, snapshot.countDiscrepancy)
            assertEquals(discrepancy == 0, snapshot.allInside)
            assertFalse(snapshot.locationUnknown.contains(tag))
        }
    }
}
