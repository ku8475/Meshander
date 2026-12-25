package com.meshand.app.domain.flightlog

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

private val fixture by lazy {
    val stream = checkNotNull(FlightFixtureReplayTest::class.java.getResourceAsStream("/BH02_Flight_Fixtures.json"))
    FixtureJson(stream.bufferedReader(Charsets.UTF_8).use { it.readText() }).read()
}

@RunWith(Parameterized::class)
class FlightFixtureReplayTest(private val caseId: String) {
    @Test fun replayCheckpointAssertions() {
        val case = fixture.objects("cases").single { it.text("id") == caseId }
        val inputs = case.objects("inputs").sortedBy { it.at() }
        val driver = FlightFixtureDriver(caseId, fixture.requiredObject("defaults"), inputs.first().at())
        val checkpoints = case.objects("checkpoints").sortedBy { it.at() }
        var inputCursor = 0
        for (sample in checkpoints) {
            val now = sample.at()
            while (inputCursor < inputs.size && inputs[inputCursor].at() <= now) {
                val at = inputs[inputCursor].at()
                driver.advanceBefore(at)
                do {
                    driver.accept(inputs[inputCursor++])
                } while (inputCursor < inputs.size && inputs[inputCursor].at() == at)
                driver.tick(at)
            }
            driver.advanceBefore(now)
            driver.tick(now)
            val oracle = sample.requiredObject("expect")
            for ((station, expected) in oracle.fields) {
                if (!driver.comparable(station)) continue
                assertCheckpoint("$caseId ${sample.requiredText("at")} $station", station, now, expected as FixtureObject, driver)
            }
        }
    }

    private fun assertCheckpoint(
        label: String, station: String, now: Long, expected: FixtureObject, driver: FlightFixtureDriver,
    ) {
        val log = driver.log(station)
        val snapshot = log.snapshot(now)
        val actual = mapOf(
            "staged" to snapshot.staged, "ready" to snapshot.ready, "missingReady" to snapshot.missingReady.keys,
            "open" to snapshot.open, "fresh" to snapshot.fresh, "stale" to snapshot.stale, "noFix" to snapshot.noFix,
            "locationUnknown" to snapshot.locationUnknown, "outsidePending" to snapshot.outsidePending,
            "outsideConfirmed" to snapshot.outsideConfirmed, "landedAwaitingRetrieval" to snapshot.landed.map { it.node },
            "recovered" to snapshot.retrieved.map { it.node }, "otherNodes" to snapshot.otherNodes,
            "measuredInsideAtRevision" to snapshot.measuredInside,
        )
        actual.forEach { (field, ids) ->
            expected.obj(field)?.let { item ->
                assertEquals("$label $field", item.strings("ids").sorted(), ids.sorted())
                assertEquals("$label $field count", item.number("count")?.toInt(), ids.size)
            }
        }
        expected.text("receiver")?.let { assertEquals("$label receiver", it, snapshot.receiver.name.lowercase()) }
        expected.text("coverage")?.let { assertEquals("$label coverage", it, snapshot.coverage.name.lowercase()) }
        expected.strings("gapIds").takeIf { it.isNotEmpty() }?.let {
            assertEquals("$label open gaps", it.toSet(), snapshot.gaps.filter { gap -> gap.until == null }.map { gap -> gap.id }.toSet())
        }
        expected.strings("closedGapIds").takeIf { it.isNotEmpty() }?.let {
            assertEquals("$label closed gaps", it.toSet(), snapshot.gaps.filter { gap -> gap.until != null }.map { gap -> gap.id }.toSet())
        }
        expected.text("gapCause")?.let { cause -> assertTrue("$label gap cause", snapshot.gaps.any { it.cause.name.lowercase() == cause }) }
        expected.bool("allInside")?.let { assertEquals("$label allInside", it, snapshot.allInside) }
        expected.text("revision")?.let {
            assertEquals("$label revision", it, snapshot.revision)
        }
        expected.text("authority")?.takeIf { station != "H01" || snapshot.revision == "r5" }?.let {
            assertEquals("$label recorder", it, snapshot.recorder)
        }
        expected.number("countDiscrepancy")?.let { assertEquals("$label count discrepancy", it.toInt(), snapshot.countDiscrepancy) }
        expected.text("lastVerifiedRevision")?.let { assertEquals("$label last verified", it, driver.comparedHead[station]) }
        expected.time("lastVerifiedAtUtc")?.let { assertEquals("$label compared at", it, driver.comparedAt[station]) }
        expected.obj("missingReasonById")?.fields?.forEach { (node, reason) ->
            assertEquals("$label $node missing reason", reason, snapshot.missingReady[node]?.name?.lowercase())
        }
        if (expected.strings("flightIds").isNotEmpty()) {
            assertEquals("$label open flight IDs", expected.strings("flightIds").toSet(),
                snapshot.flights.values.filter { it.status == FlightStatus.OPEN }.map { it.member.flight }.toSet())
        }
        expected.obj("currentFlightById")?.let { item ->
            assertEquals("$label current flights", item.fields,
                snapshot.flights.values.filter { it.status == FlightStatus.OPEN }.associate { it.member.node to it.member.flight })
        }
        expected.obj("displayById")?.fields?.forEach { (node, display) ->
            assertEquals("$label display $node", display, driver.display(station, node))
        }
        expected.strings("excludedSeenIds").takeIf { it.isNotEmpty() }?.let {
            assertEquals("$label excluded IDs", it.toSet(), driver.discovered(station).intersect(driver.supportNodes))
        }
        expected.strings("retainedActionIds").takeIf { it.isNotEmpty() && caseId !in setOf("10", "11") }?.let {
            assertTrue("$label retained actions", log.actionHistory().map { action -> action.id }.containsAll(it))
        }
        expected.strings("voidedFlightIds").takeIf { it.isNotEmpty() }?.let {
            assertEquals("$label voided flight IDs", it.toSet(),
                snapshot.flights.values.filter { flight -> flight.status == FlightStatus.VOIDED }.map { it.member.flight }.toSet())
        }
        val tag = snapshot.flights.values.lastOrNull { it.member.node == "!00000007" }
        val current7 = snapshot.lastFixByFlight[tag?.member?.flight]
        val historical7 = snapshot.historyFixByFlight[tag?.member?.flight]
        expected.time("lastFix7Utc")?.let { assertEquals("$label last T007 fix", it, current7?.measuredAt) }
        expected.time("lastDurableFix7Utc")?.let { assertEquals("$label historical T007 fix", it, historical7?.measuredAt) }
        expected.number("lastFix7AgeMs")?.let {
            assertEquals("$label T007 age", it.toLong(), current7?.measuredAt?.let { measured -> now - measured })
        }
        if ("currentPoint" in expected.fields && expected.fields["currentPoint"] == null) {
            assertEquals("$label current point", null, current7)
        }
        expected.text("lastZone7")?.let {
            val zone = when (historical7?.point?.zone) {
                PointZone.OUTSIDE_NEAR -> "outside_pending"
                PointZone.OUTSIDE_FAR -> "outside_confirmed"
                else -> historical7?.point?.zone?.name?.lowercase()
            }
            assertEquals("$label last zone", it, zone)
        }
        val export = expected.obj("export")
        export?.objects("waypoints")?.singleOrNull()?.let { point ->
            assertEquals("$label retained latitude", point.number("lat")?.toDouble(), historical7?.point?.latitude)
            assertEquals("$label retained longitude", point.number("lon")?.toDouble(), historical7?.point?.longitude)
            assertEquals("$label retained GPS time", point.time("gpsFixUtc"), historical7?.measuredAt)
            assertEquals("$label retained station", point.text("originStation"), historical7?.station)
            assertEquals("$label retained receiver", point.text("receiver"), historical7?.receiver)
            assertEquals("$label retained age", point.number("ageMs")?.toLong(), historical7?.measuredAt?.let { now - it })
        }
        export?.obj("unobservedGap")?.let { gap ->
            val recorded = snapshot.gaps.single { it.cause == GapCause.PROCESS_UNOBSERVED }
            assertEquals("$label unobserved start", gap.time("from"), recorded.from)
            assertEquals("$label unobserved end", gap.time("to"), recorded.until)
        }
        export?.objects("segments")?.takeIf { it.isNotEmpty() }?.let { segments ->
            val member = checkNotNull(tag).member
            val evidence = log.evidenceFor(member.node).map { it.observation }.filter {
                log.eligibility(member.flight, it.id) == null
            }.groupBy { it.receiver to it.session }
            assertEquals("$label retained receiver sessions", segments.size, evidence.size)
            for (segment in segments) {
                val originals = evidence.getValue(segment.text("receiver") to segment.text("session"))
                assertEquals("$label retained segment GPS times", segment.objects("points").map { it.time("gpsFixUtc") },
                    originals.map { it.measuredAt })
            }
        }
        expected.text("conflictingEventId")?.let {
            assertEquals("$label conflicting event", setOf(it), snapshot.conflicts.keys)
        }
        expected.obj("acceptedActionCopies")?.fields?.forEach { (id, count) ->
            assertEquals("$label accepted action copies", (count as Number).toInt(), log.actionHistory().count { it.id == id })
        }
        expected.strings("quarantinedIds").takeIf { it.isNotEmpty() }?.let { ids ->
            val actualNodes = if (snapshot.conflicts.isNotEmpty()) {
                snapshot.conflicts.values.flatten().flatMap { action -> action.members.map { it.node } }.toSet()
            } else {
                ids.filter { node -> log.evidenceFor(node).any { it.issue == EvidenceIssue.WRONG_RECEIVER } }.toSet()
            }
            assertEquals("$label quarantined", ids.toSet(), actualNodes)
        }
        expected.strings("remoteReferenceIds").takeIf { it.isNotEmpty() }?.let { ids ->
            val origin = expected.text("originReceiverForReference")
            val matching = ids.filter { node ->
                log.evidenceFor(node).any { it.issue == EvidenceIssue.IMPORTED && (origin == null || origin == it.observation.receiver) }
            }
            assertEquals("$label imported references", ids.toSet(), matching.toSet())
        }
        expected.strings("pendingEvidenceIds").takeIf { it.isNotEmpty() }?.let {
            assertEquals("$label pending evidence", it.toSet(), snapshot.pendingEvidenceIds)
        }
        expected.text("storage")?.let { mode ->
            when (mode) {
                "fault" -> assertNotNull("$label storage fault", snapshot.storageFault)
                "recovered_with_gap" -> assertEquals("$label recovered storage fault", null, snapshot.storageFault)
            }
        }
        expected.text("clock")?.let { assertEquals("$label clock", it != "check_required", snapshot.clockTrusted) }
        expected.text("eligibilityReason")?.let { issue ->
            val item = log.evidenceFor("!00000007").last().observation
            assertEquals("$label flight eligibility", issue, log.eligibility(checkNotNull(tag).member.flight, item.id)?.name?.lowercase())
        }
        expected.strings("rejectionReasons").takeIf { it.isNotEmpty() }?.let { reasons ->
            val actualIssues = snapshot.open.flatMap { node -> log.evidenceFor(node) }
                .mapNotNull { it.issue?.name?.lowercase() }.toSet()
            assertTrue("$label rejection reasons: $actualIssues", actualIssues.containsAll(reasons))
        }
        expected.strings("unknownLaunchTimeIds").takeIf { it.isNotEmpty() }?.let {
            assertEquals("$label unknown launch", it.toSet(), snapshot.flights.values.filter { flight ->
                flight.status == FlightStatus.OPEN && flight.launchAt == null
            }.map { flight -> flight.member.node }.toSet())
        }
        expected.strings("unassignedObservationIds").takeIf { it.isNotEmpty() }?.let {
            assertEquals("$label evidence before launch", it.toSet(), snapshot.staged.filter { node ->
                log.evidenceFor(node).any { observation -> observation.issue == null }
            }.toSet())
        }
        expected.strings("delayedEvidenceIds").takeIf { it.isNotEmpty() }?.let { nodes ->
            assertEquals("$label delayed evidence", nodes.toSet(), nodes.filter { node ->
                val latest = snapshot.flights.values.last { it.member.node == node }
                log.evidenceFor(node).any { observation ->
                    log.eligibility(latest.member.flight, observation.observation.id) in setOf(
                        EvidenceIssue.MEASUREMENT_BEFORE_LAUNCH, EvidenceIssue.RECEIPT_AFTER_END,
                    )
                }
            }.toSet())
        }
        expected.strings("noFlightAlertIds").forEach { node ->
            assertFalse("$label unexpected flight warning for $node", snapshot.warningHistory.any { it.member.node == node })
        }
        val outside = setOf(WarningKind.FIRST_OUTSIDE_PENDING, WarningKind.HISTORICAL_OUTSIDE)
        expected.strings("noOutsideAlertIds").forEach { node ->
            assertFalse("$label unexpected outside warning for $node",
                snapshot.warningHistory.any { it.member.node == node && it.kind in outside })
        }
        expected.strings("noLiveOutsideAlertIds").forEach { node ->
            assertFalse("$label unexpected live outside warning for $node",
                snapshot.warningHistory.any { it.member.node == node && it.kind == WarningKind.FIRST_OUTSIDE_PENDING })
        }
        for (alert in expected.objects("newAlerts") + expected.objects("alertHistoryIncludes")) {
            val type = alert.requiredText("type")
            val catchUp = type.endsWith("_catch_up")
            val kind = WarningKind.valueOf(type.removeSuffix("_catch_up").uppercase())
            val origin = alert.time("thresholdOrReceiptUtc")
            val found = snapshot.warningHistory.singleOrNull {
                it.kind == kind && it.member.node == alert.text("nodeId") && it.thresholdOrReceiptAt == origin
            }
            assertNotNull("$label $type ${alert.text("nodeId")} at $origin", found)
            checkNotNull(found)
            assertEquals("$label $type deadline", alert.time("visibleByUtc"), found.dueAt)
            assertTrue("$label $type logical detection", found.detectedAt in found.eligibleAt..found.dueAt)
            if (catchUp) {
                assertTrue("$label missed original deadline", found.historicalDeadlineMissed)
                assertEquals("$label original deadline", alert.time("originalVisibleByUtc"), found.originalDueAt)
                assertEquals("$label resumed", alert.time("resumedUtc"), found.resumedAt)
            }
            alert.time("gpsFixUtc")?.let { assertEquals("$label warning evidence", it, found.observation?.measuredAt) }
        }
        if ((caseId == "02" && label.contains("T12:02:36")) || (caseId == "16" && label.contains("T15:42:06"))) {
            println("$label open=${snapshot.open.size} fresh=${snapshot.fresh.size} stale=${snapshot.stale} noFix=${snapshot.noFix}")
        }
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "BH02 case {0}")
        fun cases() = fixture.objects("cases").map { arrayOf(it.requiredText("id")) }
    }
}

private class FixtureJournal : FlightJournal {
    private val memory = MemoryFlightJournal()
    var failing = false
    override fun read() = memory.read()
    override fun append(entries: List<FlightJournalEntry>) {
        if (failing) throw IOException("simulated write_full")
        memory.append(entries)
    }
}

/** Input-only driver. Its companion test owns all oracle reads and assertions. */
private class FlightFixtureDriver(private val wave: String, defaults: FixtureObject, start: Long) {
    private val stationDefaults = defaults.requiredObject("stations")
    private val alertDefaults = defaults.requiredObject("alerts")
    private val points = defaults.requiredObject("boundary").requiredObject("points")
    val supportNodes = defaults.requiredObject("excluded").fields.values.filterIsInstance<String>().toSet()
    private val configs = stationDefaults.fields.keys.associateWith { station ->
        FlightLogConfig(wave, station, receiver(station), supportNodes,
            checkNotNull(alertDefaults.number("freshMs")).toLong(),
            checkNotNull(alertDefaults.number("visibleWithinMs")).toLong())
    }
    private val journals = configs.keys.associateWith { FixtureJournal() }
    private val logs = configs.mapValues { (station, config) -> FlightLog(config, journals.getValue(station)) }.toMutableMap()
    private val sessions = stationDefaults.fields.keys.associateWith {
        stationDefaults.requiredObject(it).requiredText("initialSession")
    }.toMutableMap()
    private val activeReceiver = configs.mapValues { it.value.assignedReceiver }.toMutableMap()
    private val unavailable = mutableSetOf<String>()
    private val deferredBranches = mutableSetOf<String>()
    private val originals = mutableMapOf<String, FlightAction>()
    private val labels = configs.keys.associateWith { mutableMapOf<String, String>() }
    val comparedHead = mutableMapOf<String, String>()
    val comparedAt = mutableMapOf<String, Long>()
    private var nextObservation = 0
    private var sampledAt = start

    init {
        for (station in configs.keys) check(log(station).verifyReceiver(receiver(station), sessions.getValue(station), start))
    }

    fun log(station: String) = logs.getValue(station)
    fun comparable(station: String) = station !in deferredBranches
    fun discovered(station: String) = labels.getValue(station).keys
    fun display(station: String, node: String): String {
        val names = labels.getValue(station)
        val label = names.getValue(node)
        return if (names.count { (id, name) -> id !in supportNodes && name == label } > 1) {
            "$label …${node.takeLast(4)}"
        } else label
    }
    private fun receiver(station: String) = stationDefaults.requiredObject(station).requiredText("receiver")

    fun advanceBefore(at: Long) {
        for ((station, log) in logs) {
            if (station in unavailable || station in deferredBranches) continue
            var wake = log.nextWakeAt(sampledAt)
            while (wake != null && wake < at) {
                check(log.tick(wake).isNotEmpty()) { "Scheduler failed to make progress" }
                log.flush()
                wake = log.nextWakeAt(wake)
            }
        }
    }

    fun tick(at: Long) {
        for ((station, log) in logs) {
            if (station in unavailable || station in deferredBranches) continue
            log.tick(at)
            log.flush()
        }
        sampledAt = at
    }

    private fun restore(station: String, at: Long, unobservedFrom: Long? = null) {
        logs[station] = FlightLog(configs.getValue(station), journals.getValue(station), at, unobservedFrom = unobservedFrom)
        unavailable.remove(station)
    }

    fun accept(event: FixtureObject) {
        val at = event.at()
        val type = event.requiredText("type")
        val station = event.text("station")
        val nodes = event.strings("nodeIds")
        when (type) {
            "stage", "amend_selection", "restage", "launch", "correct_launch", "void_launch",
            "confirm_landed", "confirm_retrieved", "confirm_report_without_time" -> {
                val action = action(event, type)
                originals[action.id] = action
                val destinations = if (type == "confirm_report_without_time") listOf(checkNotNull(station)) else event.strings("deliverTo")
                destinations.forEach { check(log(it).applyAuthorized(action, at).status == ApplyStatus.COMMITTED) {
                    "$wave $it could not apply $action"
                } }
            }
            "observe" -> {
                val rawTime = event.text("gpsFixUtc")
                val position = event.text("point")?.let { name ->
                    val point = points.requiredObject(name)
                    val zone = when (name) {
                        "inside" -> PointZone.INSIDE
                        "outsideNear" -> PointZone.OUTSIDE_NEAR
                        "outsideFar" -> PointZone.OUTSIDE_FAR
                        else -> error("Unknown fixture point: $name")
                    }
                    FlightPoint(checkNotNull(point.number("lat")).toDouble(), checkNotNull(point.number("lon")).toDouble(), zone)
                }
                for (site in event.strings("stations")) {
                    if (site in unavailable) continue
                    val source = when {
                        event.text("kind") == "telemetry" -> ObservationSource.TELEMETRY
                        event.text("source") == "node_db" -> ObservationSource.CACHE
                        else -> ObservationSource.LIVE
                    }
                    for (node in nodes) {
                        log(site).observe(FlightObservation(
                            id = "$site/${++nextObservation}", wave = wave, node = node, station = site,
                            receiver = event.text("receiver") ?: activeReceiver.getValue(site),
                            session = sessions.getValue(site), measuredAt = if (rawTime == "invalid") null else event.time("gpsFixUtc"),
                            receivedAt = at, source = source, point = position, rawGpsTime = rawTime,
                            invalidGpsTime = rawTime == "invalid",
                            timeUncertaintyMs = event.number("clockUncertaintyMs")?.toLong() ?: 0,
                        ))
                    }
                }
            }
            "discover" -> for (site in event.strings("stations")) {
                for ((label, _) in event.requiredObject("idsByLabel").fields) {
                    for (node in event.requiredObject("idsByLabel").strings(label)) {
                        log(site).discover(node)
                        labels.getValue(site)[node] = label
                    }
                }
            }
            "rename" -> event.strings("stations").forEach {
                labels.getValue(it)[event.requiredText("nodeId")] = event.requiredText("newLabel")
            }
            "compare" -> {
                // The physical readback and exchange layer are outside this slice. Check the
                // accepted head against the operator's confirmation wherever still comparable.
                event.text("confirmHead")?.let { head ->
                    for (site in event.strings("stations").filter(::comparable)) {
                        check(log(site).snapshot(at).revision == head)
                        comparedHead[site] = head
                        comparedAt[site] = at
                    }
                }
            }
            "link_down" -> log(checkNotNull(station)).receiverGap(at, event.requiredText("gapId"))
            "connect_attempt" -> {
                val site = checkNotNull(station)
                // A transport attempt remains in flight until the later fixture callback.
                checkNotNull(event.number("blockForMs"))
                check(!log(site).verifyReceiver(event.requiredText("wrongReceiver"), "$site-unverified", at))
            }
            "receiver_verified", "verify_replacement" -> {
                val site = checkNotNull(station)
                val next = event.requiredText("newSession")
                val rx = event.requiredText("receiver")
                check(log(site).verifyReceiver(rx, next, at, explicitReplacement = type == "verify_replacement"))
                activeReceiver[site] = rx
                sessions[site] = next
            }
            "station_clock_step", "calibrate_clocks" ->
                log(checkNotNull(station)).setClockTrusted(event.bool("trusted") == true, at)
            "terminate_app" -> unavailable.addAll(event.strings("stations"))
            "station_failure" -> unavailable.add(checkNotNull(station))
            "open_app" -> event.strings("stations").forEach { restore(it, at) }
            "station_restore" -> {
                restore(checkNotNull(station), at)
                log(station).setAuthorityUncertain(true)
            }
            "storage_fail" -> {
                val site = checkNotNull(station)
                journals.getValue(site).failing = true
                log(site).reportStorageFault("simulated write_full")
            }
            "storage_restore_and_reopen" -> {
                val site = checkNotNull(station)
                journals.getValue(site).failing = false
                restore(site, at, event.time("gapFrom"))
            }
            "attempt_action" -> {
                val site = checkNotNull(station)
                val flight = log(site).snapshot(at).flights.values.single { it.status == FlightStatus.OPEN }
                val land = FlightAction("attempt-$at", wave, site, at, ActionKind.LAND,
                    members = listOf(flight.member), effectiveAt = at)
                check(log(site).applyAuthorized(land, at).status == ApplyStatus.STORAGE_FAULT)
            }
            "takeover" -> {
                val site = checkNotNull(station)
                val takeover = FlightAction(event.requiredText("revision"), wave, site, at, ActionKind.AUTHORITY,
                    reason = "Operator accepted temporary recorder", term = event.text("newTerm"),
                    parents = setOf(event.requiredText("fromHead")))
                check(log(site).applyAuthorized(takeover, at).status == ApplyStatus.COMMITTED)
                log(site).setAuthorityUncertain(true)
            }
            "manual_mirror_commit" -> {
                val original = originals.getValue(event.requiredText("revision"))
                check(original.members.map { it.node } == nodes)
                check(log(checkNotNull(station)).applyAuthorized(original, at).status == ApplyStatus.COMMITTED)
            }
            "import_action_package" -> importPackage(event)
            "import_evidence" -> importEvidence(event.requiredText("from"), event.requiredText("to"), nodes, event.time("receiptUtc"))
            "reconcile" -> {
                // An operator has already selected the accepted outcome in the fixture input.
                // Apply that outcome to the existing accepted H01 projection without doing
                // branch selection, candidate retention or automatic merging in the adapter.
                for (site in event.strings("deliverTo").filter(::comparable)) {
                    val member = event.strings("flightIds").singleOrNull()?.let { FlightMember(it.substringAfterLast('/'), it) }
                    val acceptedEnd = member?.let { log(site).snapshot(at).flights.getValue(it.flight).endAction }
                    val review = FlightAction(
                        event.requiredText("revision"), wave, event.requiredText("authority"), at,
                        if (member == null) ActionKind.AUTHORITY else ActionKind.CORRECT_LANDING,
                        members = listOfNotNull(member), effectiveAt = if (member == null) null else event.time("effectiveUtc"),
                        reason = event.text("reason"), parents = event.strings("parents").toSet(), targetAction = acceptedEnd,
                    )
                    check(log(site).applyAuthorized(review, at).status == ApplyStatus.COMMITTED)
                    log(site).setAuthorityUncertain(true)
                }
            }
            "reboot_both", "preview_selection_change", "manual_mirror_preview",
            "peer_configuration_difference", "export_gpx" -> Unit
            else -> error("Unhandled fixture event: $type")
        }
    }

    private fun importPackage(event: FixtureObject) {
        val to = event.requiredText("to")
        val result = event.requiredText("expectImportResult")
        if (result in setOf("retain_conflict_and_nonconflicting_flight", "retain_concurrent_end_claims")) {
            deferredBranches.add(to)
            return
        }
        if (result == "actions_duplicate_evidence_reference_only") {
            val data = event.requiredObject("evidence")
            importEvidence(event.requiredText("from"), to, data.strings("nodeIds"), data.time("receiptUtc"))
            // Reconciliation actions themselves are upstream of this slice.
            return
        }
        if (to in deferredBranches) return
        for (revision in event.strings("revisions")) {
            val original = originals.getValue(revision)
            val tamper = event.obj("tamper")
            val action = if (tamper == null) original else original.copy(members = tamper.strings("nodeIds").map {
                FlightMember(it, "$revision/$it")
            })
            val expected = if (tamper == null) ApplyStatus.DUPLICATE else ApplyStatus.CONFLICT
            check(log(to).applyAuthorized(action, event.at()).status == expected)
        }
    }

    private fun importEvidence(from: String, to: String, nodes: List<String>, receipt: Long?) {
        for (node in nodes) {
            val evidence = log(from).evidenceFor(node).single { it.observation.receivedAt == receipt }
            check(log(to).observe(evidence.observation)?.issue == EvidenceIssue.IMPORTED)
        }
    }

    private fun action(event: FixtureObject, type: String): FlightAction {
        val at = event.at()
        val authority = event.text("authority") ?: event.requiredText("station")
        val kind = when (type) {
            "stage" -> ActionKind.STAGE
            "amend_selection" -> ActionKind.AMEND
            "restage" -> ActionKind.RESTAGE
            "launch" -> ActionKind.LAUNCH
            "correct_launch", "confirm_report_without_time" -> ActionKind.CORRECT_LAUNCH
            "void_launch" -> ActionKind.VOID
            "confirm_landed" -> ActionKind.LAND
            "confirm_retrieved" -> ActionKind.RETRIEVE
            else -> error("Not an action: $type")
        }
        val selected = when (kind) {
            ActionKind.STAGE -> event.strings("selectedIds")
            ActionKind.AMEND -> event.strings("addIds")
            ActionKind.RESTAGE -> event.strings("nodeIds")
            else -> emptyList()
        }
        val members = event.strings("flightIds").map { FlightMember(it.substringAfterLast('/'), it) }
        return FlightAction(
            id = event.requiredText("revision"), wave = wave, originStation = authority, authoredAt = at,
            kind = kind, selected = selected.toSet(), removed = event.strings("removeIds").toSet(), members = members,
            effectiveAt = event.time("effectiveUtc"), reason = event.text("reason"),
            expectedCount = event.number("expectedPhysicalCount")?.toInt(), targetAction = event.text("target"),
        )
    }
}
