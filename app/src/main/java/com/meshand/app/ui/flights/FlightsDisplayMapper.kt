package com.meshand.app.ui.flights

import com.meshand.app.data.flight.FlightControllerState
import com.meshand.app.data.flight.FlightWarningFormatter
import com.meshand.app.data.flight.FlightsAdapterState
import com.meshand.app.data.flight.MAX_SIMULTANEOUS_OPEN_TAGS
import com.meshand.app.data.flight.NotificationPostState
import com.meshand.app.data.flight.WaveLifecycleState
import com.meshand.app.data.flight.isCanonicalNodeId
import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.CoverageState
import com.meshand.app.domain.flightlog.FlightObservation
import com.meshand.app.domain.flightlog.FlightRecord
import com.meshand.app.domain.flightlog.FlightSnapshot
import com.meshand.app.domain.flightlog.FlightStatus
import com.meshand.app.domain.flightlog.FlightWarning
import com.meshand.app.domain.flightlog.MissingReadyReason
import com.meshand.app.domain.flightlog.ReceiverState
import com.meshand.app.domain.flightlog.WarningKind
import com.meshand.app.domain.model.MeshNode
import java.time.Instant

/**
 * Pure JVM-testable projection mapper from [FlightControllerState] + [FlightSnapshot]
 * into [FlightsDisplay]. Never performs disk I/O or invents missing coordinates.
 */
object FlightsDisplayMapper {

    fun map(
        controller: FlightControllerState,
        nowUtcMs: Long,
        adapter: FlightsAdapterState = FlightsAdapterState(),
        discoveredNodes: List<MeshNode> = emptyList(),
        deepLinkNotice: String? = null,
    ): FlightsDisplay {
        val now = Instant.ofEpochMilli(nowUtcMs)
        val snap = controller.snapshot
        val station = controller.stationId.orEmpty().ifBlank { "Unconfigured" }
        val wave = controller.waveId.orEmpty().ifBlank { "No active wave" }
        val excluded = buildSet {
            addAll(controller.excludedNodeIds)
            controller.verification.expectedReceiverNodeId?.let(::add)
            discoveredNodes.filter { it.isOwnNode }.mapTo(this) { it.nodeIdHex.lowercase() }
        }

        // Merge known labels without mutating node IDs.
        val rawLabels = LinkedHashMap<String, String>()
        for (node in discoveredNodes) {
            val canonical = node.nodeIdHex.lowercase()
            if (!isCanonicalNodeId(canonical)) continue
            val name = node.shortName?.trim()?.takeIf { it.isNotEmpty() }
                ?: node.longName?.trim()?.takeIf { it.isNotEmpty() }
            if (name != null) rawLabels[canonical] = name
        }
        for ((id, name) in controller.labelsByNode) {
            if (isCanonicalNodeId(id) && name.trim().isNotEmpty()) rawLabels[id] = name.trim()
        }
        val labelCounts = rawLabels.entries
            .filter { it.key !in excluded }
            .groupingBy { it.value }
            .eachCount()

        fun displayLabel(nodeId: String): String {
            val base = rawLabels[nodeId] ?: return nodeId
            return if ((labelCounts[base] ?: 0) > 1 && nodeId !in excluded) {
                "$base …${nodeId.takeLast(4)}"
            } else base
        }

        val receiverId = controller.verification.expectedReceiverNodeId
        val receiverStatus = formatReceiverStatus(controller)
        val agreement = formatAgreement(controller, snap, nowUtcMs)
        val revision = snap?.revision ?: "0"
        val recorder = snap?.recorder ?: if (controller.plannedRole.name == "RECORDER") "$station (unconfirmed)" else "Unassigned"
        val loading = controller.lifecycle == WaveLifecycleState.RESTORING && snap == null
        val recovering = controller.recoveryInProgress || controller.lifecycle == WaveLifecycleState.RESTORING
        val adapterForWave = if (adapter.waveInstance == null || adapter.waveInstance == controller.waveInstance) {
            adapter
        } else FlightsAdapterState(loadingPendingAction = controller.lifecycle == WaveLifecycleState.ACTIVE)
        val localCoverageCurrent = snap != null &&
            controller.coverage == CoverageState.CURRENT &&
            controller.clockTrusted &&
            controller.storage.fault == null &&
            !controller.storage.overflowOccurred &&
            !recovering &&
            !controller.selectiveResolutionPending

        val canCommit = controller.lifecycle == WaveLifecycleState.ACTIVE &&
            !recovering &&
            !controller.authorityUncertain &&
            !controller.operatorId.isNullOrBlank() &&
            !controller.closing &&
            controller.plannedRole.name == "RECORDER" &&
            (snap?.recorder == null || snap.recorder == controller.stationId)

        val tags = if (snap != null) {
            buildTags(controller, snap, nowUtcMs, ::displayLabel)
        } else {
            emptyList()
        }

        val overCapacityWarning = when {
            snap != null && snap.open.size > MAX_SIMULTANEOUS_OPEN_TAGS ->
                "Over operating limit: ${snap.open.size} open flights (max $MAX_SIMULTANEOUS_OPEN_TAGS). Existing confirmed flights are preserved."
            else -> null
        }

        val departures = buildDepartures(
            controller = controller,
            snap = snap,
            adapter = adapterForWave,
            discoveredNodes = discoveredNodes,
            excluded = excluded,
            canCommit = canCommit,
            labelOf = ::displayLabel,
        )

        val storageFault = formatStorageFault(controller)
        val notifications = formatNotifications(controller)
        val recoveryMetrics = formatRecoveryMetrics(controller)

        val effectiveLoadError = when {
            controller.lifecycle == WaveLifecycleState.INACTIVE && controller.storage.fault != null -> controller.storage.fault
            controller.lifecycle == WaveLifecycleState.ACTIVE && snap == null -> "Flight projection unavailable"
            else -> null
        }

        val combinedOverCapacity = overCapacityWarning ?: departures.overCapacityWarning
        val measuredInsideCount = if (snap == null) 0 else tags.count {
            it.isOpen && it.fixAge == FixAge.FRESH && it.id in snap.measuredInside
        }
        val stagedCount = snap?.staged?.size ?: 0
        val stagedReadyCount = snap?.ready?.size ?: 0
        val landedCount = snap?.landed?.size ?: 0
        val retrievedCount = snap?.retrieved?.size ?: 0

        return FlightsDisplay(
            at = now,
            station = station,
            wave = wave,
            recorder = recorder,
            revision = revision,
            agreement = agreement,
            receiverId = receiverId,
            receiverStatus = receiverStatus,
            localCoverageCurrent = localCoverageCurrent,
            boundaryName = when {
                !controller.boundaryPresent -> "No boundary loaded · classification disabled"
                !controller.boundaryId.isNullOrBlank() -> controller.boundaryId
                else -> "Boundary active"
            },
            allInsideAllowed = controller.allInsideAllowed,
            authorityUncertain = controller.authorityUncertain,
            measuredInsideCount = measuredInsideCount,
            tags = tags,
            departures = departures,
            notifications = notifications,
            storageFault = storageFault,
            pendingWrites = controller.storage.pendingWriteCount + (if (adapterForWave.writingPendingAction) 1 else 0),
            durableRevision = snap?.revision,
            recovering = recovering,
            recoveryDetail = controller.recoveryDetail,
            loadError = effectiveLoadError,
            loading = loading,
            actionsEnabled = departures.rosterEditable,
            stagedCount = stagedCount,
            stagedReadyCount = stagedReadyCount,
            landedAwaitingRetrievalCount = landedCount,
            retrievedCount = retrievedCount,
            committedDiscrepancy = snap?.let { if (it.expectedCount != null) it.countDiscrepancy else null },
            clockTrusted = controller.clockTrusted,
            clockUncertaintyMs = controller.clockUncertaintyMs,
            boundaryPresent = controller.boundaryPresent,
            overCapacityWarning = overCapacityWarning,
            recoveryMetricsSummary = recoveryMetrics,
            deepLinkNotice = deepLinkNotice,
            reconciliationNotice = adapterForWave.reconciliationNotice,
            pendingActionReview = pendingActionReview(adapterForWave),
            pendingMarkerFault = adapterForWave.markerFault?.detail,
            checkingPendingMarker = adapterForWave.loadingPendingAction,
            archivingPendingMarker = adapterForWave.resolvingPendingMarker,
            canArchivePendingMarker = canCommit && snap != null && controller.storage.fault == null &&
                !adapterForWave.hasPendingCommit && adapterForWave.markerFault?.unreadable == true,
            flightListMissing = controller.plannedRole.name == "OBSERVER" && !recovering &&
                snap != null && snap.selectedRoster.isEmpty() && snap.flights.isEmpty(),
            hasRealWave = controller.lifecycle == WaveLifecycleState.ACTIVE &&
                !controller.waveId.isNullOrBlank() &&
                !controller.stationId.isNullOrBlank() &&
                snap != null,
        )
    }

    private fun pendingActionReview(adapter: FlightsAdapterState): PendingActionReview? {
        val action = adapter.retryableAction?.action ?: return null
        return PendingActionReview(
            actionLabel = when (action.kind) {
                ActionKind.AMEND -> "Roster edit"
                ActionKind.LAUNCH -> "Launch"
                else -> action.kind.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
            },
            actionId = action.id,
            tagIds = (action.selected + action.removed + action.members.map { it.node }).sorted(),
            markerStatus = when {
                adapter.markerFault?.unreadable == true -> "Marker durability could not be verified."
                adapter.retryMarkerSaved -> "Action marker saved on this tablet."
                else -> "Action is only in memory. Restarting can lose this attempt."
            },
        )
    }

    private fun buildTags(
        controller: FlightControllerState,
        snap: FlightSnapshot,
        nowUtcMs: Long,
        labelOf: (String) -> String,
    ): List<TagDisplay> {
        val waveId = controller.waveId.orEmpty()
        val stationId = controller.stationId.orEmpty()
        val excluded = controller.excludedNodeIds + setOfNotNull(controller.verification.expectedReceiverNodeId)

        // Group warnings strictly by flight ID (never bleed across reused tag flights).
        val warningsByFlight = snap.warningHistory.groupBy { it.member.flight }
        // Track the latest non-voided flight's prior fix strictly for reference display on a newer flight.
        val flightsByNode = snap.flights.values.groupBy { it.member.node }
        val priorFixByFlight = HashMap<String, FlightObservation>()
        for ((_, list) in flightsByNode) {
            var previousFix: FlightObservation? = null
            for (record in list) {
                if (previousFix != null) {
                    priorFixByFlight[record.member.flight] = previousFix
                }
                val ownFix = snap.historyFixByFlight[record.member.flight]
                    ?: snap.lastFixByFlight[record.member.flight]
                if (record.status != FlightStatus.VOIDED && ownFix != null) {
                    previousFix = ownFix
                }
            }
        }

        return snap.flights.values.map { record ->
            val node = record.member.node
            val flightId = record.member.flight
            val phase = when (record.status) {
                FlightStatus.OPEN -> TagPhase.OPEN
                FlightStatus.LANDED -> TagPhase.LANDED
                FlightStatus.RETRIEVED -> TagPhase.RETRIEVED
                FlightStatus.VOIDED -> TagPhase.VOIDED
            }
            val currentObs = snap.lastFixByFlight[flightId]
            val historyObs = snap.historyFixByFlight[flightId]
            val fixAge = if (phase == TagPhase.OPEN) {
                when {
                    currentObs == null -> FixAge.NO_FIX
                    currentObs.measuredAt == null || currentObs.invalidGpsTime -> FixAge.UNAVAILABLE
                    // The calibrated clock can cross expiry before the deadline worker publishes.
                    // Never upgrade a stale snapshot. Recheck a fresh one at display/export time.
                    node in snap.stale -> FixAge.STALE
                    else -> {
                        val ageMs = nowUtcMs - currentObs.measuredAt
                        if (ageMs in 0..controller.alertSettings.freshMs) FixAge.FRESH else FixAge.STALE
                    }
                }
            } else {
                FixAge.NO_FIX
            }
            val nodeUncertain = node in snap.uncertainNodes
            val currentCoverage = phase == TagPhase.OPEN &&
                !nodeUncertain &&
                controller.coverage != CoverageState.RECONNECTING &&
                node !in snap.locationUnknown &&
                controller.clockTrusted &&
                controller.storage.fault == null &&
                !controller.storage.overflowOccurred &&
                fixAge == FixAge.FRESH

            val boundary = when {
                phase != TagPhase.OPEN -> BoundaryDisplay.UNKNOWN
                nodeUncertain || node in snap.locationUnknown || !currentCoverage -> BoundaryDisplay.UNKNOWN
                !controller.boundaryPresent -> BoundaryDisplay.UNKNOWN
                node in snap.outsideConfirmed -> BoundaryDisplay.OUTSIDE_CONFIRMED
                node in snap.outsidePending -> BoundaryDisplay.OUTSIDE_PENDING
                node in snap.measuredInside -> BoundaryDisplay.INSIDE
                else -> BoundaryDisplay.UNKNOWN
            }

            // Convert current flight fix (never reuse another flight's fix).
            val fix = currentObs?.toMeasuredFix(isReferenceOnly = !currentCoverage)
            // Reference-only prior fix: from earlier flight on this node, OR historical-link fix if different.
            val priorObs = when {
                historyObs != null && historyObs.id != currentObs?.id -> historyObs
                else -> priorFixByFlight[flightId]
            }
            val priorFix = priorObs?.toMeasuredFix(isReferenceOnly = true)

            val rawWarnings = warningsByFlight[flightId].orEmpty()
            val (activeWarnings, historicalWarnings) = partitionWarnings(
                record = record,
                rawWarnings = rawWarnings,
                snap = snap,
                controller = controller,
                waveId = waveId,
                stationId = stationId,
                excluded = excluded,
            )

            val endSummary = when {
                record.status == FlightStatus.VOIDED -> "Voided"
                record.endAt == null && record.status != FlightStatus.OPEN -> "Landing time unknown"
                record.endAt != null && record.latestEndAt != null ->
                    "Landed between ${Instant.ofEpochMilli(record.endAt).utcLabel()} and ${Instant.ofEpochMilli(record.latestEndAt).utcLabel()}"
                record.endAt != null -> "Landed ${Instant.ofEpochMilli(record.endAt).utcLabel()}"
                else -> null
            }

            val actionNote = when {
                node in snap.disputed -> "Disputed fixes at same measurement timestamp · awaiting later unambiguous fix"
                node in snap.conflicts.keys -> "Action conflict recorded · verify"
                nodeUncertain -> "Selective historical verification pending · coverage held unknown"
                record.status == FlightStatus.RETRIEVED && record.retrievedAt != null ->
                    "Retrieved ${Instant.ofEpochMilli(record.retrievedAt).utcLabel()}"
                else -> endSummary
            }

            TagDisplay(
                id = node,
                label = labelOf(node),
                phase = phase,
                target = FlightTarget(node, flightId),
                launchTime = record.launchAt?.let { LaunchTime.Known(Instant.ofEpochMilli(it)) } ?: LaunchTime.Unknown,
                fixAge = fixAge,
                fix = fix,
                priorFix = priorFix,
                currentCoverage = currentCoverage,
                boundary = boundary,
                warnings = activeWarnings,
                history = historicalWarnings,
                actionNote = actionNote,
                isUncertain = nodeUncertain,
                endSummary = endSummary,
                isDisputed = node in snap.disputed,
            )
        }
    }

    private fun partitionWarnings(
        record: FlightRecord,
        rawWarnings: List<FlightWarning>,
        snap: FlightSnapshot,
        controller: FlightControllerState,
        waveId: String,
        stationId: String,
        excluded: Set<String>,
    ): Pair<List<WarningDisplay>, List<WarningDisplay>> {
        if (rawWarnings.isEmpty()) return emptyList<WarningDisplay>() to emptyList()
        val node = record.member.node
        val isOpen = record.status == FlightStatus.OPEN

        val active = mutableListOf<WarningDisplay>()
        val history = mutableListOf<WarningDisplay>()

        // Pick only the latest active instance per live condition kind; older ones are history.
        val latestStale = rawWarnings.filter { it.kind == WarningKind.GPS_STALE }.maxByOrNull { it.thresholdOrReceiptAt }
        val latestNoFix = rawWarnings.filter { it.kind == WarningKind.NO_VALID_FIX }.maxByOrNull { it.thresholdOrReceiptAt }
        val latestLaunchUnknown = rawWarnings.filter { it.kind == WarningKind.LAUNCH_TIME_UNKNOWN }.maxByOrNull { it.thresholdOrReceiptAt }
        val latestOutside = rawWarnings.filter { it.kind == WarningKind.FIRST_OUTSIDE_PENDING }.maxByOrNull { it.thresholdOrReceiptAt }
        val latestClock = rawWarnings.filter { it.kind == WarningKind.CLOCK_CHECK }.maxByOrNull { it.thresholdOrReceiptAt }

        for (w in rawWarnings.sortedByDescending { it.detectedAt }) {
            val incidentKey = FlightWarningFormatter.stableIncidentKey(waveId, stationId, w)
            val delivery = controller.alertDeliveries[incidentKey]
            val title = when (w.kind) {
                WarningKind.GPS_STALE -> "GPS stale"
                WarningKind.NO_VALID_FIX -> "No valid GPS fix"
                WarningKind.LAUNCH_TIME_UNKNOWN -> "Launch time unknown"
                WarningKind.FIRST_OUTSIDE_PENDING ->
                    if (isOpen && node in snap.outsideConfirmed) "Outside confirmed" else "Outside fix · pending"
                WarningKind.HISTORICAL_OUTSIDE -> "Historical outside fix"
                WarningKind.CLOCK_CHECK -> "Clock check required"
            }
            val detail = buildString {
                if (w.historicalDeadlineMissed) {
                    val orig = w.originalDueAt ?: w.dueAt
                    append("Catch-up · original due ${Instant.ofEpochMilli(orig).utcLabel()}")
                }
                if (w.kind == WarningKind.HISTORICAL_OUTSIDE) {
                    if (isNotEmpty()) append(" · ")
                    append("Historical evidence · does not rewind live state")
                }
                if (delivery?.visibilitySource != null) {
                    if (isNotEmpty()) append(" · ")
                    append("Seen via ${delivery.visibilitySource}")
                }
            }.takeIf { it.isNotEmpty() }

            val display = WarningDisplay(
                title = title,
                at = Instant.ofEpochMilli(w.thresholdOrReceiptAt),
                delivery = delivery?.postState?.toDeliveryDisplay() ?: DeliveryDisplay.PENDING,
                firstVisibleAt = delivery?.firstVisibleAtUtc?.let(Instant::ofEpochMilli),
                evidence = w.observation?.toMeasuredFix(isReferenceOnly = true),
                detail = detail,
                incidentKey = incidentKey,
                detectedAt = Instant.ofEpochMilli(w.detectedAt),
                postedAt = delivery?.postedAtUtc?.let(Instant::ofEpochMilli),
                deliveryDetail = delivery?.postDetail,
                originalDueAt = w.originalDueAt?.let(Instant::ofEpochMilli),
                isHistorical = w.kind == WarningKind.HISTORICAL_OUTSIDE,
            )

            val isCurrent = isOpen && when (w.kind) {
                WarningKind.GPS_STALE -> node in snap.stale && w === latestStale
                WarningKind.NO_VALID_FIX -> node in snap.noFix && w === latestNoFix
                WarningKind.LAUNCH_TIME_UNKNOWN -> record.launchAt == null && w === latestLaunchUnknown
                WarningKind.FIRST_OUTSIDE_PENDING ->
                    (node in snap.outsidePending || node in snap.outsideConfirmed) && w === latestOutside
                WarningKind.CLOCK_CHECK -> (!controller.clockTrusted || !snap.clockTrusted) && w === latestClock
                WarningKind.HISTORICAL_OUTSIDE -> false
            }

            if (isCurrent) active.add(display) else history.add(display)
        }
        return active to history
    }

    private fun buildDepartures(
        controller: FlightControllerState,
        snap: FlightSnapshot?,
        adapter: FlightsAdapterState,
        discoveredNodes: List<MeshNode>,
        excluded: Set<String>,
        canCommit: Boolean,
        labelOf: (String) -> String,
    ): DepartureDisplay {
        val stagedIds = snap?.staged.orEmpty()
        val readyIds = snap?.ready.orEmpty()
        val missingReasons = snap?.missingReady.orEmpty()

        val allStagedCandidates = stagedIds.map { id ->
            val ready = id in readyIds
            val reason = when (missingReasons[id]) {
                null -> "Ready here"
                MissingReadyReason.NEVER_HEARD_HERE -> "Never heard here"
                MissingReadyReason.AWAITING_POST_SELECTION_FIX -> "Awaiting post-selection fix"
                MissingReadyReason.GPS_UNAVAILABLE -> "Heard · GPS unavailable"
                MissingReadyReason.GPS_STALE -> "GPS stale"
                MissingReadyReason.COVERAGE_UNKNOWN -> "Coverage unknown"
            }
            val speedHint = controller.speedHints[id]?.let {
                "Speed cue · %.1f m/s (check departure)".format(it.speedMps)
            }
            CandidateDisplay(id = id, label = labelOf(id), ready = ready, readiness = reason, speedHint = speedHint)
        }.sortedWith(compareBy<CandidateDisplay> { it.label }.thenBy { it.id })

        val frozenLaunchIds = when {
            adapter.inFlightAction?.action?.kind == ActionKind.LAUNCH ->
                adapter.inFlightAction.action.members.mapTo(LinkedHashSet()) { it.node }
            adapter.retryableAction?.action?.kind == ActionKind.LAUNCH ->
                adapter.retryableAction.action.members.mapTo(LinkedHashSet()) { it.node }
            else -> null
        }
        val checkedIds = frozenLaunchIds ?: adapter.draftDepartureIds.intersect(stagedIds)
        val selected = allStagedCandidates.filter { it.id in checkedIds }
        val available = allStagedCandidates.filterNot { it.id in checkedIds }
        val missingReadiness = allStagedCandidates.filterNot { it.ready }

        val discoveredMap = discoveredNodes.associateBy { it.nodeIdHex.lowercase() }
        val otherNodeIds = snap?.otherNodes.orEmpty()
        val activeOrClosedNonVoided = snap?.flights?.values
            ?.filter { it.status != FlightStatus.VOIDED }
            ?.mapTo(HashSet()) { it.member.node }
            .orEmpty()
        val allKnownIds = (discoveredMap.keys + otherNodeIds).filter(::isCanonicalNodeId).toSortedSet()

        val discoveredEligible = allKnownIds
            .filter { it !in excluded && it !in stagedIds && it !in activeOrClosedNonVoided }
            .map { id ->
                val meshNode = discoveredMap[id]
                val readiness = when {
                    meshNode == null -> "Heard · awaiting staged fix"
                    meshNode.hasPosition -> "Heard · GPS available (needs staged fix)"
                    else -> "Heard · GPS unavailable"
                }
                CandidateDisplay(id = id, label = labelOf(id), ready = false, readiness = readiness)
            }
            .sortedWith(compareBy<CandidateDisplay> { it.label }.thenBy { it.id })

        val assignedRx = controller.verification.expectedReceiverNodeId
        val otherNodes = buildList {
            for (id in excluded.sorted()) {
                val role = if (id == assignedRx) "Assigned receiver (excluded)" else "Support / excluded node"
                add(OtherNodeDisplay(id = id, label = labelOf(id), role = role))
            }
            for (id in otherNodeIds.sorted()) {
                if (id !in excluded) {
                    add(OtherNodeDisplay(id = id, label = labelOf(id), role = "Unclassified spare"))
                }
            }
        }

        val committedExpected = snap?.expectedCount
        val committedRosterCount = snap?.selectedRoster?.size ?: 0
        val committedDiscrepancyLabel = if (snap != null && committedExpected != null) {
            val diff = snap.countDiscrepancy
            when {
                diff > 0 -> "$diff short (committed)"
                diff < 0 -> "${-diff} excess (committed)"
                else -> "Count matched (committed)"
            }
        } else null

        val overCapacityWarning = when {
            snap != null && snap.open.size > MAX_SIMULTANEOUS_OPEN_TAGS ->
                "Over limit: ${snap.open.size} open flights (max $MAX_SIMULTANEOUS_OPEN_TAGS). Existing departures preserved."
            snap != null && snap.open.size + selected.size > MAX_SIMULTANEOUS_OPEN_TAGS ->
                "Exceeds $MAX_SIMULTANEOUS_OPEN_TAGS-tag limit (${snap.open.size} open + ${selected.size} selected = ${snap.open.size + selected.size})."
            else -> null
        }

        val pendingActionLabel = (adapter.inFlightAction ?: adapter.retryableAction)?.let { pending ->
            "${pending.action.kind.name} · ${pending.action.id}"
        }

        val pending = adapter.hasPendingCommit
        val retryAvailable = adapter.hasRetryableAction && !pending && adapter.markerFault == null
        val editable = canCommit && !pending && !adapter.hasRetryableAction && adapter.markerFault == null

        return DepartureDisplay(
            expectedCount = committedExpected ?: adapter.draftExpectedCount ?: committedRosterCount,
            selected = selected,
            available = available,
            otherNodes = otherNodes,
            pending = pending,
            error = adapter.lastError ?: adapter.markerFault?.detail,
            retryAvailable = retryAvailable,
            selectionEnabled = editable,
            launchAllowed = editable && overCapacityWarning == null,
            committedRosterCount = committedRosterCount,
            committedExpectedCount = committedExpected,
            committedDiscrepancyLabel = committedDiscrepancyLabel,
            missingReadiness = missingReadiness,
            overCapacityWarning = overCapacityWarning,
            missedDepartureAllowed = editable && snap != null && snap.open.size < MAX_SIMULTANEOUS_OPEN_TAGS,
            rosterEditable = editable,
            pendingActionLabel = pendingActionLabel,
            discoveredEligible = discoveredEligible,
            stagingExpectedCount = committedExpected ?: adapter.draftExpectedCount,
        )
    }

    private fun FlightObservation.toMeasuredFix(isReferenceOnly: Boolean): MeasuredFix? {
        val pt = point ?: return null
        if (!pt.valid) return null
        val measured = measuredAt ?: return null
        if (invalidGpsTime) return null
        return MeasuredFix(
            receiverId = receiver,
            latitude = pt.latitude,
            longitude = pt.longitude,
            at = Instant.ofEpochMilli(measured),
            decimalPlaces = 7,
            sourceLabel = source.name,
            isReferenceOnly = isReferenceOnly,
            observationId = id,
        )
    }

    private fun NotificationPostState.toDeliveryDisplay(): DeliveryDisplay = when (this) {
        NotificationPostState.PENDING -> DeliveryDisplay.PENDING
        NotificationPostState.POSTED -> DeliveryDisplay.POSTED
        NotificationPostState.DISABLED_BY_USER -> DeliveryDisplay.DISABLED
        NotificationPostState.PERMISSION_DENIED -> DeliveryDisplay.DENIED
        NotificationPostState.POST_FAILED -> DeliveryDisplay.FAILED
    }

    private fun formatReceiverStatus(controller: FlightControllerState): String {
        val v = controller.verification
        return when (v.receiverState) {
            ReceiverState.VERIFIED -> "Pocket V3 verified"
            ReceiverState.VERIFIED_REPLACEMENT -> "Replacement receiver verified"
            ReceiverState.WRONG_RECEIVER -> v.rejectionReason?.let { "Wrong receiver · $it" } ?: "Wrong receiver rejected"
            ReceiverState.RECONNECTING -> when {
                controller.recoveryInProgress -> "Receiver verification pending"
                !v.rejectionReason.isNullOrBlank() -> "Link unverified · ${v.rejectionReason}"
                else -> "Link lost · reconnecting"
            }
        }
    }

    private fun formatAgreement(
        controller: FlightControllerState,
        snap: FlightSnapshot?,
        nowUtcMs: Long,
    ): String {
        val ag = controller.agreement
        val isLocalRecorder = snap?.recorder == controller.stationId && !controller.authorityUncertain
        return when {
            !ag.mismatchDetail.isNullOrBlank() -> "Mismatch · ${ag.mismatchDetail}"
            ag.lastVerifiedRevision != null && ag.lastVerifiedAtUtc != null -> {
                val ageSec = ((nowUtcMs - ag.lastVerifiedAtUtc).coerceAtLeast(0L)) / 1000L
                val status = if (ag.currentAgreementKnown) "agreement verified" else "current agreement unknown"
                "Last verified rev ${ag.lastVerifiedRevision} at ${Instant.ofEpochMilli(ag.lastVerifiedAtUtc).utcLabel()} (${ageSec} s ago) · $status"
            }
            controller.authorityUncertain -> "Authority unconfirmed · current agreement unknown"
            isLocalRecorder -> "Recorder · local action record"
            else -> "Current agreement unknown"
        }
    }

    private fun formatStorageFault(controller: FlightControllerState): String? {
        val s = controller.storage
        val parts = mutableListOf<String>()
        s.fault?.let { parts.add(it) }
        if (s.overflowOccurred) {
            val outsideNote = if (s.droppedOutsideOverflowCount > 0) {
                ", ${s.droppedOutsideOverflowCount} outside"
            } else ""
            parts.add("Evidence overflow (${s.droppedOverflowCount} dropped$outsideNote)")
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun formatNotifications(controller: FlightControllerState): String {
        if (!controller.notificationsEnabled) return "Wave notifications disabled"
        val deliveries = controller.alertDeliveries.values
        if (deliveries.isEmpty()) return "Notifications enabled · no warnings posted"
        val failed = deliveries.count { it.postState == NotificationPostState.POST_FAILED }
        val denied = deliveries.count { it.postState == NotificationPostState.PERMISSION_DENIED }
        val disabled = deliveries.count { it.postState == NotificationPostState.DISABLED_BY_USER }
        val visible = deliveries.count { it.isVisibilityConfirmed }
        return buildString {
            append("Notifications enabled · $visible/${deliveries.size} verified visible")
            if (failed > 0) append(" · $failed post failed")
            if (denied > 0) append(" · $denied denied")
            if (disabled > 0) append(" · $disabled disabled")
        }
    }

    private fun formatRecoveryMetrics(controller: FlightControllerState): String? {
        val m = controller.startupMetrics
        val parts = mutableListOf<String>()
        when {
            m.recoveredFromCheckpoint -> parts.add("Checkpoint fast-start")
            !m.checkpointFallbackReason.isNullOrBlank() -> parts.add("Full replay (${m.checkpointFallbackReason})")
            m.replayWallMs != null -> parts.add("Replay ${m.replayWallMs} ms")
        }
        if (m.catchUpBudgetMissed) parts.add("Catch-up deadline missed (>5 s)")
        if (m.selectiveFramesLoaded > 0) parts.add("${m.selectiveFramesLoaded} selective frame(s) loaded")
        if (!m.historyHydrated) parts.add("History loading in background")
        if (controller.selectiveResolutionPending) parts.add("Resolving historical tie")
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}
