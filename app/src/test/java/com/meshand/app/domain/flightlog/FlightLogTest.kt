package com.meshand.app.domain.flightlog

import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FlightLogTest {
    @get:Rule val files = TemporaryFolder()
    private val node = "!00000007"
    private val other = "!00000008"
    private val receiver = "!0000f001"
    private val newReceiver = "!0000f00a"
    private val config = FlightLogConfig("wave-A", "H01", receiver, setOf(receiver, "!0000f002"))
    private val inside = FlightPoint(41.7, 44.8, PointZone.INSIDE)
    private val outside = FlightPoint(41.7, 44.80105, PointZone.OUTSIDE_NEAR)
    private val f1 = FlightMember(node, "wave-A/H01/a2/$node")
    private val f2 = FlightMember(node, "wave-A/H01/a6/$node")
    private val companion = FlightMember(other, "wave-A/H01/a2/$other")

    private fun action(
        id: String, kind: ActionKind, at: Long, members: List<FlightMember> = emptyList(),
        selection: Set<String> = emptySet(), effective: Long? = null, reason: String? = null,
        target: String? = null,
    ) = FlightAction(
        id, config.wave, config.station, at, kind, selected = selection, members = members,
        effectiveAt = effective, reason = reason, receiver = receiver, operator = "OP1",
        term = "term-1", sequence = id.drop(1).toLong(), targetAction = target,
    )

    private fun live(
        id: String, measured: Long?, receipt: Long, session: String = "s1", radio: String = receiver,
        point: FlightPoint = inside, site: String = "H01", nodeId: String = node,
    ) = FlightObservation(id, config.wave, nodeId, site, radio, session, measured, receipt,
        ObservationSource.LIVE, point, rawGpsTime = measured?.toString())

    private fun stage(log: FlightLog, selection: Set<String> = setOf(node)) {
        assertTrue(log.verifyReceiver(receiver, "s1", 0))
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(action("a1", ActionKind.STAGE, 1, selection = selection), 1).status)
    }

    private fun launch(members: List<FlightMember> = listOf(f1)) =
        action("a2", ActionKind.LAUNCH, 10, members, effective = 10)

    @Test fun exactExpiryAndWarningAreDrivenWithoutPackets() {
        val log = FlightLog(config, MemoryFlightJournal())
        stage(log)
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(launch(), 10).status)
        log.observe(live("fix", 20, 21))
        assertEquals(120_021L, log.nextWakeAt(21))
        assertEquals(setOf(node), log.snapshot(120_020).fresh)
        assertTrue(log.tick(120_020).isEmpty())
        assertEquals(setOf(node), log.snapshot(120_021).stale)
        val warning = log.tick(120_021).single()
        assertEquals(node, warning.member.node)
        assertEquals(WarningKind.GPS_STALE, warning.kind)
        assertEquals(120_020L, warning.thresholdOrReceiptAt)
        assertEquals(125_020L, warning.dueAt)
        assertTrue(log.tick(125_020).isEmpty())
        log.observe(live("retransmission", 20, 125_021))
        assertTrue(log.tick(125_021).isEmpty())
        assertNull(log.nextWakeAt(125_021))
    }

    @Test fun ambiguousEqualTimeStaysDisputedUntilNewerFix() {
        val log = FlightLog(config, MemoryFlightJournal())
        stage(log)
        log.applyAuthorized(launch(), 10)
        log.observe(live("stable", 11, 11))
        log.observe(live("same-1", 20, 20))
        log.observe(live("same-2", 20, 21, point = outside))
        log.observe(live("delayed-inside", 19, 22))
        val disputed = log.snapshot(22)
        assertEquals(setOf(node), disputed.disputed)
        assertEquals(setOf(node), disputed.locationUnknown)
        assertEquals(setOf(node), disputed.noFix)
        assertEquals("delayed-inside", disputed.historyFixByFlight.getValue(f1.flight).id)
        assertEquals(4, log.evidenceFor(node).size)
        assertTrue(log.tick(22).isEmpty())
        log.observe(live("newer", 23, 23))
        assertEquals(setOf(node), log.snapshot(23).fresh)
        assertTrue(log.snapshot(23).disputed.isEmpty())
    }

    @Test fun repeatTagKeepsTwoCompletedFlightsAndGroupRetryIsIdempotent() {
        val store = MemoryFlightJournal()
        val log = FlightLog(config, store)
        stage(log, setOf(node, other))
        val group = launch(listOf(f1, companion))
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(group, 10).status)
        assertEquals(ApplyStatus.DUPLICATE, log.applyAuthorized(group, 11).status)
        log.observe(live("f1 fix", 12, 12))
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(action("a3", ActionKind.LAND, 30, listOf(f1), effective = 30), 30).status)
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(action("a4", ActionKind.RETRIEVE, 31, listOf(f1)), 31).status)
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(action("a5", ActionKind.RESTAGE, 32, selection = setOf(node)), 32).status)
        assertEquals(ApplyStatus.COMMITTED,
            log.applyAuthorized(action("a6", ActionKind.LAUNCH, 33, listOf(f2), effective = 33), 33).status)
        assertEquals(setOf(node, other), log.snapshot(33).noFix)
        log.observe(live("f2 fix", 34, 34))
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(action("a7", ActionKind.LAND, 35, listOf(f2), effective = 35), 35).status)
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(action("a8", ActionKind.RETRIEVE, 36, listOf(f2)), 36).status)
        assertTrue(log.flush())
        val reopened = FlightLog(config, store, 37)
        val snapshot = reopened.snapshot(37)
        assertEquals(listOf(f1, f2), snapshot.retrieved)
        assertEquals("f1 fix", snapshot.historyFixByFlight.getValue(f1.flight).id)
        assertEquals("f2 fix", snapshot.historyFixByFlight.getValue(f2.flight).id)
        assertEquals(1, reopened.actionHistory().count { it.id == group.id })
    }

    @Test fun rejectedMemberOrFailedWriteCannotPartiallyLaunchAGroup() {
        val memory = MemoryFlightJournal()
        var failed = false
        val store = object : FlightJournal by memory {
            override fun append(entries: List<FlightJournalEntry>) {
                if (failed) throw IOException("disk full")
                memory.append(entries)
            }
        }
        val log = FlightLog(config, store)
        stage(log, setOf(node, other))
        val invalid = launch(listOf(f1, FlightMember("!00000009", "not-staged")))
        assertEquals(ApplyStatus.REJECTED, log.applyAuthorized(invalid, 10).status)
        assertEquals(setOf(node, other), log.snapshot(10).staged)
        failed = true
        val group = launch(listOf(f1, companion))
        assertEquals(ApplyStatus.STORAGE_FAULT, log.applyAuthorized(group, 10).status)
        assertEquals("disk full", log.snapshot(10).storageFault)
        assertTrue(FlightLog(config, store).snapshot(10).open.isEmpty())
        failed = false
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(group, 11).status)
        assertEquals(setOf(node, other), FlightLog(config, store).snapshot(11).open)
    }

    @Test fun interruptedFinalGroupFrameIsRetainedAndCanBeRetried() {
        val path = files.newFolder()
        val journal = FileFlightJournal(path)
        val log = FlightLog(config, journal)
        stage(log, setOf(node, other))
        val group = launch(listOf(f1, companion))
        val writerScratch = files.newFolder()
        FileFlightJournal(writerScratch).append(listOf(FlightJournalEntry.Action(group, 10)))
        val encoded = writerScratch.listFiles()!!.single { it.extension == "frame" }.readBytes()
        val torn = File(path, "0000000000000003.frame.interrupted.pending")
        torn.writeBytes(encoded.copyOf(encoded.size - 11))

        val reopened = FlightLog(config, FileFlightJournal(path), 11)
        assertEquals(setOf(node, other), reopened.snapshot(11).staged)
        assertTrue(reopened.snapshot(11).open.isEmpty())
        assertTrue(reopened.storageFault()?.contains(torn.name) == true)
        assertEquals(ApplyStatus.COMMITTED, reopened.applyAuthorized(group, 12).status)
        assertEquals(setOf(node, other), FlightLog(config, FileFlightJournal(path), 12).snapshot(12).open)
        assertEquals(encoded.size - 11L, torn.length())
    }

    @Test fun corruptedPublishedFrameStopsAppendWithoutOverwritingHistory() {
        val path = files.newFolder()
        val log = FlightLog(config, FileFlightJournal(path))
        stage(log)
        log.applyAuthorized(launch(), 10)
        val last = path.listFiles()!!.filter { it.extension == "frame" }.maxBy { it.name }
        val bytes = last.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 1).toByte()
        last.writeBytes(bytes)
        val reopened = FlightLog(config, FileFlightJournal(path), 11)
        assertTrue(reopened.snapshot(11).open.isEmpty())
        assertTrue(reopened.storageFault()?.contains("checksum") == true)
        assertEquals(ApplyStatus.STORAGE_FAULT, reopened.applyAuthorized(launch(), 11).status)
        assertTrue(bytes.contentEquals(last.readBytes()))
    }

    @Test fun realStoreReplaysFirstOutsidePointAndPersistsMissedDeadlineOnReopen() {
        val path = files.newFolder()
        val log = FlightLog(config, FileFlightJournal(path))
        stage(log)
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(launch(), 10).status)
        val point = live("first outside", 20, 21, point = outside)
        log.observe(point)
        val first = log.tick(21).single()
        assertEquals(WarningKind.FIRST_OUTSIDE_PENDING, first.kind)
        assertEquals(point, first.observation)
        assertEquals(5021L, first.dueAt)
        assertTrue(log.flush())

        val reopened = FlightLog(config, FileFlightJournal(path), 130_000)
        assertEquals(setOf(node), reopened.snapshot(130_000).open)
        assertEquals(point, reopened.snapshot(130_000).historyFixByFlight.getValue(f1.flight))
        assertEquals(point, reopened.snapshot(130_000).warningHistory.single().observation)
        assertEquals(CoverageState.RECONNECTING, reopened.snapshot(130_000).coverage)
        val catchUp = reopened.tick(130_000).single()
        assertEquals(WarningKind.GPS_STALE, catchUp.kind)
        assertEquals(125_020L, catchUp.originalDueAt)
        assertEquals(135_000L, catchUp.dueAt)
        assertTrue(catchUp.historicalDeadlineMissed)
        assertTrue(reopened.flush())
        val replay = FlightLog(config, FileFlightJournal(path), 131_000).snapshot(131_000)
        assertEquals(listOf(first, catchUp), replay.warningHistory)
        assertEquals(21L, replay.gaps.single { it.id == "process-130000" }.from)
        assertEquals(GapCause.PROCESS_UNOBSERVED, replay.gaps.single { it.id == "process-130000" }.cause)
    }

    @Test fun sameReceiverAfterGapCannotAdmitRetiredSessionOrImportedFix() {
        val path = files.newFolder()
        val log = FlightLog(config, FileFlightJournal(path))
        stage(log, setOf(node, other))
        log.applyAuthorized(launch(listOf(f1, companion)), 10)
        log.observe(live("first", 20, 20))
        assertTrue(log.flush())
        val reopened = FlightLog(config, FileFlightJournal(path), 25)
        assertFalse(reopened.verifyReceiver(receiver, "s1", 25))
        val landing = action("a3", ActionKind.LAND, 23, listOf(companion), effective = 23)
            .copy(originStation = "H02", receiver = "!0000f002")
        assertEquals(ApplyStatus.COMMITTED, reopened.applyAuthorized(landing, 25).status)
        assertEquals(CoverageState.RECONNECTING, reopened.snapshot(25).coverage)
        assertEquals(setOf(node), reopened.snapshot(25).fresh)
        assertEquals(setOf(node), reopened.snapshot(25).locationUnknown)
        assertEquals(listOf(companion), reopened.snapshot(25).landed)
        assertTrue(reopened.verifyReceiver(receiver, "s2", 26))
        assertEquals(EvidenceIssue.RETIRED_SESSION, reopened.observe(live("old", 27, 27))?.issue)
        assertEquals(EvidenceIssue.IMPORTED,
            reopened.observe(live("remote", 27, 27, "remote", "!0000f002", site = "H02"))?.issue)
        assertEquals(setOf(node), reopened.snapshot(27).locationUnknown)
        assertNull(reopened.observe(live("new", 28, 28, "s2"))?.issue)
        assertTrue(reopened.snapshot(28).locationUnknown.isEmpty())
        assertTrue(reopened.verifyReceiver(newReceiver, "s3", 29, explicitReplacement = true))
        assertEquals(setOf(node), reopened.snapshot(29).noFix)
        assertEquals("new", reopened.snapshot(29).historyFixByFlight[f1.flight]?.id)
        assertEquals(EvidenceIssue.WRONG_RECEIVER, reopened.observe(live("old binding", 30, 30, "s2"))?.issue)
    }

    @Test fun clockStillEmitsWhileAGroupWriteWaits() {
        val memory = MemoryFlightJournal()
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = object : FlightJournal by memory {
            override fun append(entries: List<FlightJournalEntry>) {
                if (entries.any { it is FlightJournalEntry.Action && it.value.kind == ActionKind.LAND }) {
                    writing.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                memory.append(entries)
            }
        }
        val log = FlightLog(config, store)
        stage(log)
        log.applyAuthorized(launch(), 10)
        log.observe(live("fix", 20, 20))
        val worker = Executors.newSingleThreadExecutor()
        try {
            val landing = action("a3", ActionKind.LAND, 120_021, listOf(f1), effective = 120_021)
            val write = worker.submit<ActionResult> { log.applyAuthorized(landing, 120_021) }
            assertTrue(writing.await(5, TimeUnit.SECONDS))
            assertFalse(write.isDone)
            assertEquals(120_021L, log.nextWakeAt(120_020))
            assertEquals(125_020L, log.tick(120_021).single().dueAt)
            release.countDown()
            assertEquals(ApplyStatus.COMMITTED, write.get(5, TimeUnit.SECONDS).status)
            assertTrue(log.snapshot(120_021).open.isEmpty())
        } finally {
            release.countDown()
            worker.shutdownNow()
        }
    }

    @Test fun unknownLaunchCorrectionAndBoundedLandingUseOriginalReceiptTime() {
        val log = FlightLog(config, MemoryFlightJournal())
        stage(log)
        val unknown = action("a2", ActionKind.CORRECT_LAUNCH, 12, listOf(f1), reason = "witness")
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(unknown, 12).status)
        assertEquals(WarningKind.LAUNCH_TIME_UNKNOWN, log.tick(12).single().kind)
        val point = live("first", 15, 16, point = outside)
        log.observe(point)
        assertEquals(setOf(node), log.snapshot(16).noFix)
        val correction = action("a3", ActionKind.CORRECT_LAUNCH, 19, listOf(f1), effective = 13,
            reason = "time established", target = "a2")
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(correction, 19).status)
        assertEquals(point, log.snapshot(19).lastFixByFlight.getValue(f1.flight))
        val warning = log.tick(19).single()
        assertEquals(WarningKind.HISTORICAL_OUTSIDE, warning.kind)
        assertEquals(16L, warning.thresholdOrReceiptAt)
        val landing = action("a4", ActionKind.LAND, 26, listOf(f1), effective = 23).copy(latestEndAt = 25)
        log.observe(live("uncertain endpoint", 22, 23))
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(landing, 26).status)
        assertEquals(EvidenceIssue.RECEIPT_AFTER_END, log.eligibility(f1.flight, "uncertain endpoint"))
        assertEquals(point, log.snapshot(26).historyFixByFlight.getValue(f1.flight))
    }

    @Test fun sameIdDifferentContentRetainsBothAndSuppressesAllInside() {
        val path = files.newFolder()
        val log = FlightLog(config, FileFlightJournal(path))
        stage(log)
        val launch = launch()
        assertEquals(ApplyStatus.COMMITTED, log.applyAuthorized(launch, 10).status)
        log.observe(live("good", 11, 11))
        assertTrue(log.snapshot(11).allInside)
        val tamper = launch.copy(members = listOf(companion))
        assertEquals(ApplyStatus.CONFLICT, log.applyAuthorized(tamper, 12).status)
        assertEquals(ApplyStatus.CONFLICT, log.applyAuthorized(tamper, 13).status)
        assertFalse(log.snapshot(13).allInside)
        val reopened = FlightLog(config, FileFlightJournal(path))
        assertEquals(listOf(tamper), reopened.snapshot(13).conflicts.getValue(launch.id))
        assertEquals(listOf(launch), reopened.actionHistory().filter { it.id == launch.id })
        assertEquals(setOf(node), reopened.snapshot(13).open)
    }

    @Test fun evidenceQueueOverflowSurfacesLossAndClosesOnlyOnVerifiedSession() {
        val log = FlightLog(config, MemoryFlightJournal(), pendingEvidenceLimit = 1)
        stage(log)
        log.applyAuthorized(launch(), 10)
        log.observe(live("kept", 11, 11))
        assertNull(log.observe(live("lost", 12, 12)))
        assertNotNull(log.snapshot(12).storageFault)
        assertEquals(setOf(node), log.snapshot(12).locationUnknown)
        assertEquals(GapCause.EVIDENCE_OVERFLOW, log.snapshot(12).gaps.single().cause)
        assertTrue(log.flush())
        assertFalse(log.verifyReceiver(receiver, "s1", 13))
        assertTrue(log.verifyReceiver(receiver, "s2", 13))
        assertTrue(log.flush())
        assertEquals(13L, log.snapshot(13).gaps.single().until)
        assertNull(log.snapshot(13).storageFault)
        assertEquals(setOf(node), log.snapshot(13).locationUnknown)
        assertNull(log.observe(live("new", 14, 14, "s2"))?.issue)
        assertTrue(log.snapshot(14).locationUnknown.isEmpty())
    }
}
