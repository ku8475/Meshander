package com.meshand.app.domain.flightlog

/** Only accepted actions enter this projection. A trial copy validates the complete group. */
internal class FlightActions(
    val selection: MutableSet<String> = linkedSetOf(),
    val deselected: MutableSet<String> = linkedSetOf(),
    val staged: MutableMap<String, Long> = linkedMapOf(),
    val flights: MutableMap<String, FlightRecord> = linkedMapOf(),
    var expectedCount: Int? = null,
    var revision: String? = null,
    var recorder: String? = null,
) {
    fun withAction(action: FlightAction, excluded: Set<String>): FlightActions {
        val result = FlightActions(
            selection.toMutableSet(), deselected.toMutableSet(), staged.toMutableMap(), flights.toMutableMap(),
            expectedCount, action.id, action.originStation,
        )
        result.apply(action, excluded)
        return result
    }

    private fun apply(action: FlightAction, excluded: Set<String>) {
        val ids = action.selected + action.removed + action.members.map { it.node }
        require(ids.all { isNodeId(it) && it !in excluded }) { "Invalid or excluded node" }
        require(action.id.isNotBlank() && action.originStation.isNotBlank()) { "Missing action identity" }
        require(action.expectedCount == null || action.expectedCount >= 0) { "Invalid physical count" }
        require(action.effectiveAt == null || action.effectiveAt <= action.authoredAt) { "Future effective time" }
        require(action.latestEndAt == null || action.kind in setOf(ActionKind.LAND, ActionKind.CORRECT_LANDING) &&
            action.effectiveAt != null && action.latestEndAt in action.effectiveAt..action.authoredAt
        ) { "Invalid landing interval" }
        require(action.members.distinctBy { it.flight }.size == action.members.size &&
            action.members.distinctBy { it.node }.size == action.members.size &&
            action.members.none { it.flight.isBlank() }
        ) { "Duplicate or missing group member" }
        require(action.sequence == null || action.sequence > 0) { "Invalid author sequence" }
        if (action.kind in setOf(ActionKind.STAGE, ActionKind.AMEND, ActionKind.RESTAGE, ActionKind.AUTHORITY)) {
            require(action.members.isEmpty()) { "Unexpected flight members" }
        } else {
            require(action.members.isNotEmpty() && action.selected.isEmpty() && action.removed.isEmpty()) {
                "Expected flight members only"
            }
        }
        when (action.kind) {
            ActionKind.STAGE -> {
                require(selection.isEmpty() && flights.isEmpty() && action.removed.isEmpty() &&
                    action.selected.isNotEmpty()) { "Wave already staged or empty" }
                addSelection(action.selected, action.authoredAt)
            }
            ActionKind.AMEND -> {
                require(
                    action.selected.isNotEmpty() || action.removed.isNotEmpty() ||
                        (action.expectedCount != null && action.expectedCount != expectedCount),
                ) { "Empty amendment" }
                require(action.removed.all { it in staged } && action.selected.none { it in selection }) {
                    "Can only remove staged nodes or add unselected nodes"
                }
                staged.keys.removeAll(action.removed)
                selection.removeAll(action.removed)
                deselected.addAll(action.removed)
                addSelection(action.selected, action.authoredAt)
            }
            ActionKind.RESTAGE -> {
                require(action.selected.isNotEmpty() && action.removed.isEmpty())
                for (node in action.selected) {
                    require(node !in staged && flights.values.lastOrNull {
                        it.member.node == node && it.status != FlightStatus.VOIDED
                    }?.status == FlightStatus.RETRIEVED) { "Retrieve before re-staging" }
                }
                addSelection(action.selected, action.authoredAt)
            }
            ActionKind.LAUNCH, ActionKind.CORRECT_LAUNCH -> {
                val correction = action.kind == ActionKind.CORRECT_LAUNCH
                require(if (correction) !action.reason.isNullOrBlank() else action.effectiveAt != null) {
                    "Correction needs a reason and ordinary launch needs a time"
                }
                for (member in action.members) {
                    val existing = flights[member.flight]
                    require(existing == null || correction && existing.member == member &&
                        existing.status != FlightStatus.VOIDED &&
                        action.targetAction == existing.launchAction) { "Invalid launch or correction target" }
                    require(existing != null || correction || member.node in staged) { "Node is not staged" }
                    val next = existing?.copy(launchAt = action.effectiveAt, authoredAt = action.authoredAt)
                        ?: FlightRecord(member, action.effectiveAt, action.authoredAt, action.id, staged[member.node])
                    require(next.endAt == null || next.launchAt == null || next.endAt >= next.launchAt) {
                        "Landing must follow launch"
                    }
                    require(flights.values.none { other ->
                        other.member.node == member.node && other.member.flight != member.flight &&
                            other.status != FlightStatus.VOIDED && overlaps(next, other)
                    }) { "Overlapping flights for the same node" }
                    flights[member.flight] = next
                    if (existing == null) staged.remove(member.node)
                }
            }
            ActionKind.VOID -> {
                require(action.members.size == 1 && !action.reason.isNullOrBlank()) { "Void one flight with a reason" }
                val flight = find(action.members.single())
                require(flight.status == FlightStatus.OPEN && action.targetAction == flight.launchAction) {
                    "Invalid void target"
                }
                flights[flight.member.flight] = flight.copy(status = FlightStatus.VOIDED)
                if (flight.member.node in selection) {
                    staged[flight.member.node] = flight.selectionFloor ?: action.authoredAt
                }
            }
            ActionKind.AUTHORITY -> require(
                action.selected.isEmpty() && action.removed.isEmpty() && !action.reason.isNullOrBlank(),
            ) { "Authority action requires a reason" }
            ActionKind.LAND, ActionKind.CORRECT_LANDING -> for (member in action.members) {
                val flight = find(member)
                val correction = action.kind == ActionKind.CORRECT_LANDING
                val validStatus = if (correction) {
                    flight.status in setOf(FlightStatus.LANDED, FlightStatus.RETRIEVED) &&
                        action.targetAction == flight.endAction && !action.reason.isNullOrBlank()
                } else flight.status == FlightStatus.OPEN
                require(validStatus && (
                    action.effectiveAt == null || flight.launchAt == null || action.effectiveAt >= flight.launchAt
                )) { "Invalid landing" }
                val end = action.latestEndAt ?: action.effectiveAt
                require(flight.retrievedAt == null || end != null && end <= flight.retrievedAt) {
                    "Landing must precede retrieval"
                }
                val amended = flight.copy(
                    status = if (correction) flight.status else FlightStatus.LANDED,
                    endAt = action.effectiveAt, latestEndAt = action.latestEndAt, endAction = action.id,
                )
                require(flights.values.none { other ->
                    other.member.node == member.node && other.member.flight != member.flight &&
                        other.status != FlightStatus.VOIDED && overlaps(amended, other)
                }) { "Overlapping flights for the same node" }
                flights[member.flight] = amended
            }
            ActionKind.RETRIEVE -> for (member in action.members) {
                val flight = find(member)
                require(flight.status == FlightStatus.LANDED && (flight.endAt == null ||
                    action.authoredAt >= (flight.latestEndAt ?: flight.endAt))) { "Confirm landing before retrieval" }
                flights[member.flight] = flight.copy(status = FlightStatus.RETRIEVED, retrievedAt = action.authoredAt)
            }
        }
        action.expectedCount?.let { expectedCount = it }
    }

    private fun addSelection(nodes: Set<String>, at: Long) {
        selection.addAll(nodes)
        deselected.removeAll(nodes)
        nodes.forEach { staged[it] = at }
    }

    private fun find(member: FlightMember): FlightRecord {
        val existing = flights[member.flight]
        require(existing?.member == member) { "Unknown or mismatched flight" }
        return checkNotNull(existing)
    }

    private fun overlaps(left: FlightRecord, right: FlightRecord): Boolean {
        // An unknown confirmed ending does not establish the historical boundary for the next flight.
        val leftEnd = left.latestEndAt ?: left.endAt ?: Long.MAX_VALUE
        val rightEnd = right.latestEndAt ?: right.endAt ?: Long.MAX_VALUE
        return (left.launchAt ?: Long.MIN_VALUE) < rightEnd && (right.launchAt ?: Long.MIN_VALUE) < leftEnd
    }
}
