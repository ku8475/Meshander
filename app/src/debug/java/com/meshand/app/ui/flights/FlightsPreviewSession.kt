
package com.meshand.app.ui.flights

import com.meshand.app.data.flight.isCanonicalNodeId
import java.time.Instant
import java.util.Locale

internal enum class PreviewStation { H01, H02 }

internal enum class PreviewCase(val title: String) {
    CASE_02("Case 02 · 10 open"),
    CASE_16("Case 16 · 90 open"),
    DEPARTURES("Stage and launch"),
    LINK_LOST("Receiver link lost"),
    WRITE_FAILURE("Launch write fails once"),
    RESTART("Restart recovery"),
    EXPIRED("90 expired fixes"),
}

@ConsistentCopyVisibility
internal data class PreviewSession private constructor(
    val screen: FlightsDisplay,
    private val candidates: List<CandidateDisplay>,
    private val selected: Set<String>,
    private val nextFlight: Int,
    private val failNextLaunch: Boolean,
    val pending: Set<String>? = null,
    private val retry: Set<String>? = null,
) {
    fun dispatch(intent: FlightIntent): PreviewSession {
        if (pending != null || !screen.actionsEnabled || screen.station != screen.recorder) return this
        return when (intent) {
            is FlightIntent.ToggleTag -> {
                if (candidates.none { it.id == intent.nodeId }) return this
                val next = if (intent.nodeId in selected) selected - intent.nodeId else selected + intent.nodeId
                if (next.size > selected.size && screen.openCount + next.size > MAX_PREVIEW_OPEN_TAGS) {
                    return copy(screen = screen.copy(departures = screen.departures.copy(
                        error = "Cannot exceed $MAX_PREVIEW_OPEN_TAGS simultaneous open flights (${screen.openCount} open).",
                    )))
                }
                updateSelection(next)
            }
            FlightIntent.SelectEligible -> {
                val allIds = candidates.map { it.id }.toSet()
                if (screen.openCount + allIds.size > MAX_PREVIEW_OPEN_TAGS) {
                    return copy(screen = screen.copy(departures = screen.departures.copy(
                        error = "Cannot exceed $MAX_PREVIEW_OPEN_TAGS simultaneous open flights (${screen.openCount} open).",
                    )))
                }
                updateSelection(allIds)
            }
            FlightIntent.ClearSelection -> updateSelection(emptySet())
            is FlightIntent.AddKnownTag -> addKnown(intent.nodeId)
            is FlightIntent.StageNodes -> intent.nodeIds.fold(this) { acc, id -> acc.addKnown(id) }
            is FlightIntent.RemoveStagedTag -> {
                if (candidates.none { it.id == intent.nodeId }) return this
                copy(candidates = candidates.filterNot { it.id == intent.nodeId })
                    .updateSelection(selected - intent.nodeId)
            }
            is FlightIntent.SetExpectedCount -> {
                if (intent.count !in 0..MAX_PREVIEW_OPEN_TAGS) return this
                updateSelection(selected, expected = intent.count)
            }
            is FlightIntent.ConfirmLaunch -> beginWrite(intent.nodeIds)
            FlightIntent.RetryLaunch -> retry?.let(::beginWrite) ?: this
            FlightIntent.RetryPendingMarkerRead, is FlightIntent.ResolveUnreadableMarker -> this
            FlightIntent.DiscardPendingAction -> copy(retry = null, screen = screen.copy(
                departures = screen.departures.copy(retryAvailable = false, error = null),
            ))
            is FlightIntent.RecordLanding -> editFlight(intent.target, TagPhase.OPEN) {
                it.copy(phase = TagPhase.LANDED, currentCoverage = false, boundary = BoundaryDisplay.UNKNOWN,
                    history = it.history + it.warnings, warnings = emptyList(),
                    actionNote = "Landing recorded at ${screen.at.utcLabel()}")
            }
            is FlightIntent.CorrectLanding -> editFlight(intent.target, TagPhase.LANDED) {
                it.copy(actionNote = "Landing corrected · ${intent.reason.trim()}")
            }
            is FlightIntent.RecordRetrieval -> editFlight(intent.target, TagPhase.LANDED) {
                it.copy(phase = TagPhase.RETRIEVED, actionNote = "Physical retrieval recorded at ${screen.at.utcLabel()}")
            }
            is FlightIntent.Restage -> {
                val tag = screen.tags.firstOrNull { it.target == intent.target && it.phase == TagPhase.RETRIEVED }
                    ?: return this
                if (tag.id in selected) return this
                if (screen.openCount + selected.size + 1 > MAX_PREVIEW_OPEN_TAGS) {
                    return copy(screen = screen.copy(departures = screen.departures.copy(
                        error = "Cannot exceed $MAX_PREVIEW_OPEN_TAGS simultaneous open flights (${screen.openCount} open).",
                    )))
                }
                val candidate = CandidateDisplay(tag.id, tag.label, false, "Awaiting new staged fix")
                copy(candidates = candidates.filterNot { it.id == tag.id } + candidate)
                    .updateSelection(selected + tag.id)
            }
            is FlightIntent.CorrectLaunch -> correctLaunch(intent)
            is FlightIntent.RecordMissedDeparture -> this
            is FlightIntent.VoidLaunch -> {
                if (intent.reason.isBlank()) return this
                val changed = editFlight(intent.target, TagPhase.OPEN) {
                    it.copy(phase = TagPhase.VOIDED, currentCoverage = false, boundary = BoundaryDisplay.UNKNOWN,
                        priorFix = it.fix ?: it.priorFix, fix = null, fixAge = FixAge.NO_FIX,
                        history = it.history + it.warnings, warnings = emptyList(),
                        actionNote = "Launch voided · ${intent.reason.trim()}")
                }
                if (changed === this) return this
                val tag = changed.screen.tags.first { it.target == intent.target }
                val candidate = CandidateDisplay(tag.id, tag.label, false, "Awaiting new staged fix")
                changed.copy(candidates = changed.candidates + candidate).updateSelection(selected + tag.id)
            }
        }
    }

    private fun addKnown(rawId: String): PreviewSession {
        val id = rawId.trim().lowercase(Locale.ROOT)
        val other = screen.departures.otherNodes.firstOrNull { it.id == id }
        val error = when {
            !isCanonicalNodeId(id) -> "Enter a node ID such as !000000ab"
            other != null && other.role != "Unclassified" -> "${other.role} is excluded from departures"
            screen.tags.any { it.id == id && it.phase != TagPhase.VOIDED } &&
                candidates.none { it.id == id } -> "Use the flight detail to recover or re-stage this tag"
            id !in selected && screen.openCount + selected.size + 1 > MAX_PREVIEW_OPEN_TAGS ->
                "Cannot exceed $MAX_PREVIEW_OPEN_TAGS simultaneous open flights (${screen.openCount} open)"
            else -> null
        }
        if (error != null) return copy(screen = screen.copy(departures = screen.departures.copy(error = error)))
        if (candidates.any { it.id == id }) return updateSelection(selected + id)
        val row = CandidateDisplay(id, other?.label ?: id, false,
            if (other == null) "Never heard here" else "Awaiting new staged fix")
        return copy(
            candidates = candidates + row,
            screen = screen.copy(departures = screen.departures.copy(
                otherNodes = screen.departures.otherNodes.filterNot { it.id == id })),
        ).updateSelection(selected + id)
    }

    private fun updateSelection(ids: Set<String>, expected: Int = screen.departures.expectedCount): PreviewSession {
        val rows = candidates.sortedWith(compareBy<CandidateDisplay> { it.label }.thenBy { it.id })
        val overLimit = if (screen.openCount + ids.size > MAX_PREVIEW_OPEN_TAGS) {
            "Exceeds $MAX_PREVIEW_OPEN_TAGS-tag limit (${screen.openCount} open + ${ids.size} selected)"
        } else null
        return copy(
            selected = ids,
            retry = null,
            screen = screen.copy(departures = screen.departures.copy(
                selected = rows.filter { it.id in ids },
                available = rows.filterNot { it.id in ids },
                expectedCount = expected,
                error = null,
                retryAvailable = false,
                overCapacityWarning = overLimit,
            )),
        )
    }

    private fun beginWrite(ids: Set<String>): PreviewSession {
        if (!screen.departures.canConfirm || screen.station != screen.recorder ||
            ids != selected || screen.openCount + ids.size > MAX_PREVIEW_OPEN_TAGS
        ) return this
        return copy(
            pending = ids.toSet(),
            retry = null,
            screen = screen.copy(pendingWrites = 1, departures = screen.departures.copy(
                pending = true, error = null, retryAvailable = false)),
        )
    }

    fun finishWrite(): PreviewSession {
        val ids = pending ?: return this
        val staged = screen.departures.copy(pending = false)
        if (failNextLaunch) return copy(
            pending = null, retry = ids, failNextLaunch = false,
            screen = screen.copy(pendingWrites = 0, storageFault = "Launch write failed",
                departures = staged.copy(
                    error = "Launch was not saved. The departure set is still selected.",
                    retryAvailable = true)),
        )
        val launched = staged.selected.mapIndexed { index, candidate ->
            val prior = screen.tags.firstOrNull { it.id == candidate.id }
            TagDisplay(
                id = candidate.id,
                label = candidate.label,
                phase = TagPhase.OPEN,
                target = FlightTarget(candidate.id, "${screen.wave}-F${nextFlight + index}"),
                launchTime = LaunchTime.Known(screen.at),
                priorFix = prior?.fix ?: prior?.priorFix,
                history = prior?.history.orEmpty(),
            )
        }
        return copy(
            nextFlight = nextFlight + launched.size,
            pending = null,
            candidates = candidates.filterNot { it.id in ids },
            screen = revised(screen.tags.filterNot { it.id in ids } + launched).copy(
                pendingWrites = 0, storageFault = null, departures = staged),
        ).updateSelection(emptySet(), expected = (staged.expectedCount - ids.size).coerceAtLeast(0))
    }

    private fun correctLaunch(intent: FlightIntent.CorrectLaunch): PreviewSession {
        if (intent.reason.isBlank() || (intent.time as? LaunchTime.Known)?.at?.isAfter(screen.at) == true) return this
        return editFlight(intent.target, TagPhase.OPEN) {
            it.copy(
                launchTime = intent.time,
                priorFix = it.fix ?: it.priorFix,
                fix = null,
                fixAge = FixAge.NO_FIX,
                currentCoverage = false,
                boundary = BoundaryDisplay.UNKNOWN,
                history = it.history + it.warnings,
                warnings = if (intent.time == LaunchTime.Unknown)
                    listOf(WarningDisplay("Launch time unknown", screen.at, DeliveryDisplay.PENDING))
                else emptyList(),
                actionNote = "Launch corrected · ${intent.reason.trim()}",
            )
        }
    }

    private fun editFlight(target: FlightTarget, phase: TagPhase, edit: (TagDisplay) -> TagDisplay): PreviewSession {
        val tag = screen.tags.firstOrNull { it.target == target && it.phase == phase } ?: return this
        return copy(screen = revised(screen.tags.map { if (it.target == target) edit(tag) else it }))
    }

    private fun revised(tags: List<TagDisplay>): FlightsDisplay {
        val revision = (screen.revision.toInt() + 1).toString()
        return screen.copy(
            revision = revision, durableRevision = revision, tags = tags,
            measuredInsideCount = tags.count { it.isOpen && it.boundary == BoundaryDisplay.INSIDE },
        )
    }

    companion object {
        fun start(case: PreviewCase, station: PreviewStation): PreviewSession {
            val count = if (case == PreviewCase.CASE_16 || case == PreviewCase.EXPIRED) 90 else 10
            val at = when (case) {
                PreviewCase.CASE_16, PreviewCase.EXPIRED -> Instant.parse("2027-01-15T15:42:06Z")
                else -> Instant.parse("2027-01-15T12:02:36Z")
            }
            val wave = if (count == 90) "JAN-16" else "JAN-02"
            val receiver = if (station == PreviewStation.H01) "!ffffff01" else "!ffffff02"
            val recovering = case == PreviewCase.RESTART
            val linkLost = case == PreviewCase.LINK_LOST
            val coverage = !recovering && !linkLost
            val tags = (1..count).map { number ->
                previewTag(number, case, station, wave, receiver, at, coverage)
            }
            val candidates = if (case == PreviewCase.DEPARTURES || case == PreviewCase.WRITE_FAILURE) {
                (11..18).map { number ->
                    val ready = number != 14
                    CandidateDisplay(nodeId(number), label(number), ready,
                        if (ready) "Ready here" else "Heard · GPS unavailable",
                        if (number == 12) "Speed cue · check departure" else null)
                }
            } else emptyList()
            val selected = candidates.take(if (case == PreviewCase.DEPARTURES) 4 else 3).map { it.id }.toSet()
            val revision = if (count == 90) "16" else "2"
            val display = FlightsDisplay(
                at = at, station = station.name, wave = wave, recorder = "H01", revision = revision,
                agreement = if (station == PreviewStation.H02)
                    "Current agreement unknown · last verified rev ${if (count == 90) "15" else "2"}"
                else "Recorder · local action record",
                receiverId = receiver,
                receiverStatus = when {
                    linkLost -> "Link lost · reconnecting"
                    recovering -> "Receiver verification pending"
                    else -> "Pocket V3 verified"
                },
                localCoverageCurrent = coverage,
                boundaryName = "January boundary · v1",
                allInsideAllowed = station == PreviewStation.H01 && coverage && tags.all {
                    it.boundary == BoundaryDisplay.INSIDE
                },
                authorityUncertain = recovering || station == PreviewStation.H02,
                measuredInsideCount = tags.count { it.boundary == BoundaryDisplay.INSIDE },
                tags = tags,
                departures = DepartureDisplay(
                    expectedCount = if (candidates.isEmpty()) 0 else 3,
                    selected = emptyList(), available = emptyList(),
                    otherNodes = listOf(
                        OtherNodeDisplay(receiver, station.name, "Assigned receiver"),
                        OtherNodeDisplay(if (station == PreviewStation.H01) "!ffffff02" else "!ffffff01",
                            if (station == PreviewStation.H01) "H02" else "H01", "Other station receiver"),
                        OtherNodeDisplay("!ffffff10", "G01", "Support node"),
                        OtherNodeDisplay("!ffffff20", "Spare 1", "Unclassified"),
                    ),
                    selectionEnabled = !recovering && station == PreviewStation.H01,
                    launchAllowed = !recovering && station == PreviewStation.H01,
                ),
                notifications = when (case) {
                    PreviewCase.WRITE_FAILURE -> "Notification post failed"
                    PreviewCase.RESTART -> "Notifications disabled"
                    else -> "Notifications enabled · post status is per warning"
                },
                storageFault = if (recovering) "Previous write was not confirmed" else null,
                recovering = recovering,
                recoveryDetail = if (recovering) "Last durable revision retained · coverage unknown during recovery" else null,
                durableRevision = revision,
                actionsEnabled = !recovering && station == PreviewStation.H01,
            )
            return PreviewSession(display, candidates, selected, count + 1,
                failNextLaunch = case == PreviewCase.WRITE_FAILURE).updateSelection(selected)
        }
    }
}

private const val MAX_PREVIEW_OPEN_TAGS = 90
private fun nodeId(number: Int) = "!" + number.toString(16).padStart(8, '0')
private fun label(number: Int) = "T" + number.toString().padStart(3, '0')

private fun previewTag(
    number: Int,
    case: PreviewCase,
    station: PreviewStation,
    wave: String,
    receiver: String,
    at: Instant,
    coverage: Boolean,
): TagDisplay {
    val id = nodeId(number)
    val fixAge = when {
        case == PreviewCase.CASE_16 && number == 90 && station == PreviewStation.H02 -> FixAge.NO_FIX
        case == PreviewCase.EXPIRED -> FixAge.STALE
        case == PreviewCase.CASE_16 && number in setOf(7, 90) -> FixAge.STALE
        case == PreviewCase.CASE_02 && number == 7 && station == PreviewStation.H01 -> FixAge.STALE
        case == PreviewCase.WRITE_FAILURE && number == 7 -> FixAge.STALE
        else -> FixAge.FRESH
    }
    val age = when {
        case == PreviewCase.CASE_02 && number == 7 && fixAge == FixAge.STALE -> 125L
        fixAge == FixAge.STALE -> 140L + number
        else -> 8L + number
    }
    val fix = if (fixAge == FixAge.NO_FIX) null else
        MeasuredFix(receiver, 12.1234 + number * 0.00001, -15.4567 - number * 0.00001, at.minusSeconds(age))
    val boundary = when {
        !coverage || fixAge != FixAge.FRESH -> BoundaryDisplay.UNKNOWN
        case == PreviewCase.DEPARTURES && number == 4 -> BoundaryDisplay.OUTSIDE_PENDING
        else -> BoundaryDisplay.INSIDE
    }
    val delivery = when (case) {
        PreviewCase.WRITE_FAILURE -> DeliveryDisplay.FAILED
        PreviewCase.RESTART -> DeliveryDisplay.DISABLED
        else -> DeliveryDisplay.POSTED
    }
    val warning = when {
        fixAge == FixAge.STALE -> WarningDisplay("GPS stale", at, delivery, evidence = fix)
        fixAge == FixAge.NO_FIX -> WarningDisplay("No valid GPS fix", at, delivery)
        boundary == BoundaryDisplay.OUTSIDE_PENDING -> WarningDisplay("First outside fix · pending", at, delivery, evidence = fix)
        else -> null
    }
    val history = if (number == 90 && case == PreviewCase.EXPIRED)
        listOf(WarningDisplay("Historical outside fix", at.minusSeconds(340), delivery,
            evidence = MeasuredFix(receiver, 12.024, -15.515, at.minusSeconds(340))))
    else emptyList()
    return TagDisplay(
        id = id, label = label(number), phase = TagPhase.OPEN, target = FlightTarget(id, "$wave-F$number"),
        launchTime = LaunchTime.Known(at.minusSeconds(600)), fixAge = fixAge, fix = fix,
        currentCoverage = coverage && fixAge == FixAge.FRESH, boundary = boundary,
        warnings = listOfNotNull(warning), history = history,
    )
}
