
package com.meshand.app.ui.flights

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.format.DateTimeParseException

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeparturePane(state: FlightsDisplay, onIntent: (FlightIntent) -> Unit, modifier: Modifier) {
    if (state.flightListMissing) {
        LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
            item { FlightContext(state) }
        }
        return
    }

    val departures = state.departures
    val editable = departures.selectionEnabled && !departures.pending
    val rosterEditable = departures.rosterEditable && !departures.pending
    var knownId by rememberSaveable { mutableStateOf("") }
    var checkedForStaging by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var stageReview by remember { mutableStateOf<StageGroupReview?>(null) }
    val visibleStageIds = departures.discoveredEligible.mapTo(LinkedHashSet()) { it.id }
    val selectedStageIds = visibleStageIds.intersect(checkedForStaging.toSet())
    var showMissedDialog by rememberSaveable { mutableStateOf(false) }
    var showMarkerRecovery by rememberSaveable { mutableStateOf(false) }
    var count by rememberSaveable(departures.expectedCount) { mutableStateOf(departures.expectedCount.toString()) }
    val expected = count.toIntOrNull()
    val countValid = expected != null && expected in 0..90

    Column(modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "__dep_header__") {
                FlightContext(state)
                if (state.recovering || state.storageFault != null || state.loadError != null ||
                    state.loading || state.checkingPendingMarker || !state.clockTrusted
                ) {
                    FlightHealth(state)
                }
            }
            if (state.pendingActionReview != null || state.pendingMarkerFault != null) {
                item(key = "__pending_action_review__") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        PendingActionHealth(state, showDetails = true)
                        if (state.pendingMarkerFault != null) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    enabled = !departures.pending,
                                    onClick = { onIntent(FlightIntent.RetryPendingMarkerRead) },
                                ) { Text("Retry marker read") }
                                if (state.canArchivePendingMarker) {
                                    OutlinedButton(onClick = { showMarkerRecovery = true }) {
                                        Text("Review recovery")
                                    }
                                }
                            }
                        }
                    }
                }
            }
            departures.overCapacityWarning?.let { warning ->
                item(key = "__over_capacity__") { Attention(warning) }
            }
            // ── Section A: Departure subset (draft selection, distinct from committed roster) ──
            item(key = "__subset_header__") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeading("Departure subset (launch now)")
                    Text(
                        "${departures.selected.size} checked · ${departures.readyCount}/${departures.selected.size} ready here " +
                            "· ${state.openCount} currently open",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (departures.selected.size == departures.expectedCount && departures.committedDiscrepancyLabel == null) {
                        Text(departures.discrepancyLabel)
                    } else if (departures.committedDiscrepancyLabel != null) {
                        Text("Committed roster: ${departures.committedDiscrepancyLabel} · expected ${departures.committedExpectedCount ?: 0}")
                    } else {
                        Attention("${departures.discrepancyLabel} · expected ${departures.expectedCount}")
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            enabled = editable && departures.available.isNotEmpty(),
                            onClick = { onIntent(FlightIntent.SelectEligible) },
                        ) { Text("Select all staged") }
                        OutlinedButton(
                            enabled = editable && departures.selected.isNotEmpty(),
                            onClick = { onIntent(FlightIntent.ClearSelection) },
                        ) { Text("Clear selection") }
                        if (departures.missedDepartureAllowed) {
                            OutlinedButton(
                                enabled = editable,
                                onClick = { showMissedDialog = true },
                            ) { Text("Record missed departure") }
                        }
                    }
                }
            }
            item(key = "__exact_set_heading__") {
                SectionHeading("Exact departure set (${departures.selected.size})")
                if (departures.selected.isEmpty()) Text("Check staged tags below to prepare a departure group.")
            }
            items(departures.selected, key = { "sel|${it.id}" }) { candidate ->
                CandidateRow(
                    candidate = candidate,
                    selected = true,
                    editable = editable,
                    onToggle = { onIntent(FlightIntent.ToggleTag(candidate.id)) },
                    onRemoveFromRoster = if (rosterEditable && departures.committedRosterCount > 0) {
                        { onIntent(FlightIntent.RemoveStagedTag(candidate.id)) }
                    } else null,
                )
            }
            if (departures.available.isNotEmpty()) {
                item(key = "__avail_heading__") {
                    SectionHeading("Staged · remaining on ground (${departures.available.size})")
                }
                items(departures.available, key = { "avail|${it.id}" }) { candidate ->
                    CandidateRow(
                        candidate = candidate,
                        selected = false,
                        editable = editable,
                        onToggle = { onIntent(FlightIntent.ToggleTag(candidate.id)) },
                        onRemoveFromRoster = if (rosterEditable && departures.committedRosterCount > 0) {
                            { onIntent(FlightIntent.RemoveStagedTag(candidate.id)) }
                        } else null,
                    )
                }
            }
            // ── Section B: Committed wave roster & staging amendments ──
            item(key = "__roster_header__") {
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeading("Wave roster & staging")
                    if (departures.committedRosterCount > 0) {
                        Text(
                            "${departures.committedRosterCount} committed on roster · " +
                                "${state.stagedReadyCount}/${state.stagedCount} staged ready here",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    if (departures.missingReadiness.isNotEmpty()) {
                        Text(
                            "Not ready here (${departures.missingReadiness.size}): " +
                                departures.missingReadiness.joinToString(", ") { "${it.label} (${it.readiness})" },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    OutlinedTextField(
                        value = count,
                        onValueChange = { value ->
                            if (value.length <= 2 && value.all { it in '0'..'9' }) {
                                count = value
                            }
                        },
                        enabled = rosterEditable,
                        label = { Text("Expected tag count (0–90)") },
                        isError = !countValid,
                        supportingText = if (countValid) null else ({ Text("Enter a count from 0 to 90") }),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (countValid && expected != departures.expectedCount && rosterEditable) {
                        OutlinedButton(onClick = { onIntent(FlightIntent.SetExpectedCount(expected)) }) {
                            Text("Save expected count ($expected)")
                        }
                    }
                    OutlinedTextField(
                        value = knownId,
                        onValueChange = { knownId = it },
                        enabled = rosterEditable,
                        label = { Text("Add known missing node ID") },
                        placeholder = { Text("!000000ab") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                    )
                    OutlinedButton(
                        enabled = rosterEditable && knownId.isNotBlank(),
                        onClick = {
                            onIntent(FlightIntent.AddKnownTag(knownId))
                            knownId = ""
                        },
                    ) { Text("Stage known tag") }
                }
            }
            if (departures.discoveredEligible.isNotEmpty()) {
                item(key = "__disc_heading__") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SectionHeading("Discovered nodes (${departures.discoveredEligible.size})")
                        Text("Check the tags for this wave. Leave unused spares unchecked.")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                enabled = rosterEditable && selectedStageIds.isNotEmpty(),
                                onClick = { checkedForStaging = arrayListOf() },
                            ) { Text("Clear staging selection") }
                            Button(
                                enabled = rosterEditable && selectedStageIds.isNotEmpty(),
                                onClick = {
                                    stageReview = departures.reviewStageGroup(selectedStageIds, state.durableRevision)
                                },
                            ) { Text("Review staging (${selectedStageIds.size})") }
                        }
                    }
                }
                items(departures.discoveredEligible, key = { "disc|${it.id}" }) { candidate ->
                    val checked = candidate.id in selectedStageIds
                    CandidateRow(
                        candidate = candidate,
                        selected = checked,
                        editable = rosterEditable,
                        onToggle = {
                            val updated = if (checked) selectedStageIds - candidate.id else selectedStageIds + candidate.id
                            checkedForStaging = ArrayList(updated)
                        },
                    )
                }
            }
            item(key = "__other_nodes__") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SectionHeading("Other nodes (excluded / unclassified)")
                    if (departures.otherNodes.isEmpty()) Text("No other nodes")
                    for (node in departures.otherNodes) Text("${node.label}  ${node.id} · ${node.role}")
                }
            }
        }
        HorizontalDivider()
        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                departures.error?.takeUnless { it == state.pendingMarkerFault }?.let { Attention(it) }
                if (state.archivingPendingMarker) {
                    Text("Archiving the marker and saving the recovery decision…")
                } else if (departures.pending && !state.checkingPendingMarker) {
                    Text(
                        "Saving ${departures.pendingActionLabel ?: "action"} · last durable revision ${state.durableRevision ?: state.revision}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (departures.retryAvailable) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !departures.pending && !state.recovering && !state.authorityUncertain,
                            onClick = { onIntent(FlightIntent.RetryLaunch) },
                            modifier = Modifier.weight(1f),
                        ) { Text("Retry action") }
                        OutlinedButton(
                            enabled = !departures.pending,
                            onClick = { onIntent(FlightIntent.DiscardPendingAction) },
                        ) { Text("Discard") }
                    }
                } else {
                    Button(
                        enabled = departures.canConfirm && countValid,
                        onClick = {
                            onIntent(FlightIntent.ConfirmLaunch(departures.selected.map { it.id }.toSet()))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Confirm launch (${departures.selected.size})") }
                }
            }
        }
    }
    stageReview?.let { review ->
        val confirmation = review.confirmation(state)
        AlertDialog(
            onDismissRequest = { stageReview = null },
            title = { Text("Stage ${review.candidates.size} tags") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("Expected wave count · ${review.expectedWaveCount}")
                    if (confirmation == null) Attention("Staging changed. Close this review and check the group again.")
                    for (candidate in review.candidates) {
                        Text("${candidate.label}  ${candidate.id}")
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = confirmation != null,
                    onClick = {
                        confirmation?.let(onIntent)
                        checkedForStaging = arrayListOf()
                        stageReview = null
                    },
                ) { Text("Confirm staging") }
            },
            dismissButton = {
                TextButton(onClick = { stageReview = null }) { Text("Edit selection") }
            },
        )
    }
    if (showMarkerRecovery && state.canArchivePendingMarker) {
        PendingMarkerRecoveryDialog(
            state = state,
            onDismiss = { showMarkerRecovery = false },
            onResolve = { revision, reason ->
                showMarkerRecovery = false
                onIntent(FlightIntent.ResolveUnreadableMarker(revision, reason))
            },
        )
    }
    if (showMissedDialog) {
        MissedDepartureDialog(
            now = state.at,
            onDismiss = { showMissedDialog = false },
            onSubmit = { nodeId, time, reason ->
                onIntent(FlightIntent.RecordMissedDeparture(nodeId, time, reason))
                showMissedDialog = false
            },
        )
    }
}

@Composable
private fun PendingMarkerRecoveryDialog(
    state: FlightsDisplay,
    onDismiss: () -> Unit,
    onResolve: (String?, String) -> Unit,
) {
    val revision = state.durableRevision
    var notes by rememberSaveable(revision) { mutableStateOf("") }
    var reviewed by rememberSaveable(revision) { mutableStateOf(false) }
    val openTags = state.tags.filter { it.isOpen }.map { it.id }.sorted()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Review damaged action marker") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Durable revision ${revision ?: "0"} · ${openTags.size} open")
                if (openTags.isNotEmpty()) Text(openTags.joinToString(", "))
                Text("Compare the recorded flights on Monitor with the actual departures. Archiving retains the damaged marker and resumes from this revision. Record any confirmed missing departure separately in Departures.")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = reviewed, onCheckedChange = { reviewed = it })
                    Text("I checked the recorded flights and actual departures.")
                }
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("What did you verify?") },
                    supportingText = { Text("These notes stay with the archived marker.") },
                    isError = notes.length > 1_000,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = reviewed && notes.isNotBlank() && notes.length <= 1_000,
                onClick = { onResolve(revision, notes) },
            ) { Text("Archive marker and resume") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun CandidateRow(
    candidate: CandidateDisplay,
    selected: Boolean,
    editable: Boolean,
    onToggle: () -> Unit,
    onRemoveFromRoster: (() -> Unit)? = null,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .toggleable(value = selected, enabled = editable, role = Role.Checkbox, onValueChange = { onToggle() })
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = selected, onCheckedChange = null, enabled = editable)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("${candidate.label}  ${candidate.id}", style = MaterialTheme.typography.titleMedium)
                Text(candidate.readiness)
                candidate.speedHint?.let { Text(it, style = MaterialTheme.typography.labelLarge) }
            }
            if (onRemoveFromRoster != null) {
                TextButton(enabled = editable, onClick = onRemoveFromRoster) {
                    Text("Unstage")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MissedDepartureDialog(
    now: Instant,
    onDismiss: () -> Unit,
    onSubmit: (nodeId: String, time: LaunchTime, reason: String) -> Unit,
) {
    var nodeId by rememberSaveable { mutableStateOf("") }
    var known by rememberSaveable { mutableStateOf(false) }
    var utc by rememberSaveable { mutableStateOf(now.toString()) }
    var reason by rememberSaveable { mutableStateOf("") }
    val parsed = if (known) parseDepartureUtc(utc) else null
    val timeValid = !known || (parsed != null && !parsed.isAfter(now))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Record missed departure") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = nodeId,
                    onValueChange = { nodeId = it },
                    singleLine = true,
                    label = { Text("Canonical node ID") },
                    placeholder = { Text("!000000ab") },
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = known, onClick = { known = true }, label = { Text("Known UTC time") })
                    FilterChip(selected = !known, onClick = { known = false }, label = { Text("Unknown time") })
                }
                if (known) {
                    OutlinedTextField(
                        value = utc,
                        onValueChange = { utc = it },
                        singleLine = true,
                        label = { Text("Departure time (UTC)") },
                        isError = !timeValid,
                        supportingText = {
                            Text(
                                if (timeValid) "ISO 8601 UTC ending in Z"
                                else "Enter a valid UTC time at or before ${now.utcLabel()}",
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Reason") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = nodeId.isNotBlank() && reason.isNotBlank() && timeValid,
                onClick = {
                    val time = if (known && parsed != null) LaunchTime.Known(parsed) else LaunchTime.Unknown
                    onSubmit(nodeId.trim(), time, reason.trim())
                },
            ) { Text("Record") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun parseDepartureUtc(input: String): Instant? {
    val value = input.trim()
    if (!value.endsWith("Z")) return null
    return try {
        Instant.parse(value)
    } catch (_: DateTimeParseException) {
        null
    }
}
