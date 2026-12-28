
package com.meshand.app.ui.flights

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meshand.app.domain.recovery.RecoveryQrSnapshotCodec
import com.meshand.app.domain.recovery.RecoveryReviewSnapshot
import java.time.Instant
import java.time.format.DateTimeParseException

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecoveryPane(
    state: FlightsDisplay,
    tag: TagDisplay,
    onIntent: (FlightIntent) -> Unit,
    onBack: (() -> Unit)? = null,
    onExceptions: (() -> Unit)? = null,
    onWarningVisible: (incidentKey: String, source: String) -> Unit = { _, _ -> },
    recoveryExportHandler: RecoveryExportHandler? = null,
) {
    var editing by rememberSaveable(tag.target?.flightId) { mutableStateOf<LaunchEdit?>(null) }
    var landingEdit by rememberSaveable(tag.target?.flightId) { mutableStateOf<LandingEdit?>(null) }
    var qrSnapshot by rememberSaveable(tag.rowKey, stateSaver = RecoveryQrSnapshotSaver) {
        mutableStateOf<RecoveryReviewSnapshot?>(null)
    }
    val actionsEnabled = state.actionsEnabled && state.pendingWrites == 0

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (onBack != null) item(key = "__back__") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack) { Text("All tags") }
                if (onExceptions != null) {
                    TextButton(onClick = onExceptions) { Text("Exceptions (${state.activeExceptions.size})") }
                }
            }
            Text("${state.openCount} open · ${state.freshCount} fresh here", style = MaterialTheme.typography.titleMedium)
            Text("${state.station} · ${state.wave} · Recorder ${state.recorder} · Rev ${state.revision}")
            Text(state.agreement)
            Text(state.receiverStatus)
            if (state.recovering || state.pendingWrites > 0 || state.storageFault != null || state.loadError != null || !state.clockTrusted) {
                FlightHealth(state)
            }
            HorizontalDivider()
        }
        item(key = "__identity__") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionHeading(tag.label)
                SelectionContainer {
                    Column {
                        Text("Node ${tag.id}")
                        tag.target?.let { Text("Flight ${it.flightId}") }
                        Text("Assigned receiver ${state.receiverId ?: "Unknown"}")
                    }
                }
                Text(tag.phase.label, style = MaterialTheme.typography.titleMedium)
                if (tag.isOpen) {
                    Text("GPS age status · ${tag.fixAge.label}")
                    Text(if (tag.currentCoverage) "Coverage current here" else "Current coverage unknown")
                    if (tag.isUncertain) Attention("Selective historical frame check pending · coverage held unknown")
                    Text(tag.boundary.label, style = MaterialTheme.typography.titleMedium)
                }
                Text(
                    when (val time = tag.launchTime) {
                        is LaunchTime.Known -> "Launch · ${time.at.utcLabel()}"
                        LaunchTime.Unknown -> "Launch time unknown"
                    },
                )
                tag.actionNote?.let { Text(it) }
            }
        }
        item(key = "__evidence__") {
            val fix = tag.fix
            if (fix == null) {
                Text("No measured fix for this flight", style = MaterialTheme.typography.titleMedium)
            } else {
                val heading = when {
                    !tag.isOpen -> "Last measured fix · closed flight (reference)"
                    !tag.currentCoverage -> "Last measured fix · current location unknown (reference)"
                    else -> "Last measured fix"
                }
                EvidenceBlock(heading, fix, state.at)
            }
            tag.priorFix?.let { EvidenceBlock("Prior evidence · reference only", it, state.at) }
        }
        item(key = "__recovery_handoff__") {
            RecoveryHandoffSection(
                state = state,
                tag = tag,
                handler = recoveryExportHandler,
                onOpenQr = { snapshot ->
                    qrSnapshot = snapshot
                },
            )
        }
        val target = tag.target
        if (target != null) item(key = "__actions__") {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                when (tag.phase) {
                    TagPhase.OPEN -> {
                        Button(enabled = actionsEnabled, onClick = { landingEdit = LandingEdit.CONFIRM }) {
                            Text("Confirm landed")
                        }
                        OutlinedButton(enabled = actionsEnabled, onClick = { editing = LaunchEdit.CORRECT }) {
                            Text("Correct launch")
                        }
                        OutlinedButton(enabled = actionsEnabled, onClick = { editing = LaunchEdit.VOID }) {
                            Text("Void launch")
                        }
                    }
                    TagPhase.LANDED -> {
                        Button(enabled = actionsEnabled, onClick = {
                            onIntent(FlightIntent.RecordRetrieval(target))
                        }) { Text("Confirm retrieved") }
                        OutlinedButton(enabled = actionsEnabled, onClick = { landingEdit = LandingEdit.CORRECT }) {
                            Text("Correct landing")
                        }
                    }
                    TagPhase.RETRIEVED -> {
                        val staged = state.departures.selected.any { it.id == tag.id } ||
                            state.departures.available.any { it.id == tag.id }
                        Button(enabled = actionsEnabled && !staged, onClick = { onIntent(FlightIntent.Restage(target)) }) {
                            Text(if (staged) "Staged for another flight" else "Re-stage tag")
                        }
                        OutlinedButton(enabled = actionsEnabled, onClick = { landingEdit = LandingEdit.CORRECT }) {
                            Text("Correct landing")
                        }
                    }
                    TagPhase.VOIDED -> Unit
                }
            }
        }
        if (tag.warnings.isNotEmpty()) {
            item(key = "__cur_warn_hdr__") { SectionHeading("Current warnings") }
            items(tag.warnings, key = { it.incidentKey ?: "cur|${it.title}|${it.at.toEpochMilli()}" }) { warning ->
                WarningEntry(warning, state.at, reportVisibility = true, onWarningVisible = onWarningVisible)
            }
        }
        if (tag.history.isNotEmpty()) {
            item(key = "__hist_warn_hdr__") { SectionHeading("Warning history") }
            items(tag.history, key = { it.incidentKey ?: "hist|${it.title}|${it.at.toEpochMilli()}" }) { warning ->
                WarningEntry(warning, state.at, reportVisibility = false, onWarningVisible = onWarningVisible)
            }
        }
    }

    val target = tag.target
    val edit = editing
    if (edit != null && target != null && tag.isOpen && actionsEnabled) {
        EditLaunchDialog(edit, tag, target, state.at, onDismiss = { editing = null }) {
            onIntent(it)
            editing = null
        }
    }
    val landEdit = landingEdit
    if (landEdit != null && target != null && actionsEnabled) {
        LandingDialog(landEdit, tag, target, state.at, onDismiss = { landingEdit = null }) {
            onIntent(it)
            landingEdit = null
        }
    }
    val activeQrSnapshot = RecoveryQrSnapshotCodec.restoreForTag(qrSnapshot, tag)
    LaunchedEffect(qrSnapshot, activeQrSnapshot) {
        if (qrSnapshot != null && activeQrSnapshot == null) {
            qrSnapshot = null
        }
    }
    if (activeQrSnapshot != null) {
        RecoveryQrDialog(
            initialSnapshot = activeQrSnapshot,
            latestState = state,
            handler = recoveryExportHandler,
            onSnapshotRefreshed = { qrSnapshot = it },
            onDismiss = { qrSnapshot = null },
        )
    }
}

@Composable
private fun EvidenceBlock(label: String, fix: MeasuredFix, at: Instant) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.titleMedium)
        SelectionContainer {
            Column {
                Text(fix.coordinates, style = MaterialTheme.typography.bodyLarge)
                Text("GPS fix ${fix.at.utcLabel()}")
                Text("Age · ${fix.ageAt(at)}")
                Text("Source · ${fix.sourceLabel}${if (fix.isReferenceOnly) " (reference only)" else ""}")
                Text("Measured via ${fix.receiverId ?: "unknown receiver"}")
            }
        }
    }
}

@Composable
private fun WarningEntry(
    warning: WarningDisplay,
    at: Instant,
    reportVisibility: Boolean,
    onWarningVisible: (incidentKey: String, source: String) -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    val isResumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    var onScreen by remember(warning.incidentKey) { mutableStateOf(false) }

    LaunchedEffect(reportVisibility, isResumed, onScreen, warning.incidentKey, warning.firstVisibleAt) {
        val key = warning.incidentKey ?: return@LaunchedEffect
        if (reportVisibility && isResumed && onScreen && warning.firstVisibleAt == null) {
            withFrameNanos { }
            onWarningVisible(key, "flights_detail_visible")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                onScreen = coords.isAttached && coords.boundsInWindow().let { it.width > 0f && it.height > 0f }
            },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(warning.title, style = MaterialTheme.typography.titleMedium)
        Text("Eligible/threshold · ${warning.at.utcLabel()}")
        warning.detectedAt?.let { Text("Detected · ${it.utcLabel()}") }
        val postTime = warning.postedAt?.let { " at ${it.utcLabel()}" }.orEmpty()
        Text("${warning.delivery.label}$postTime · ${warning.visibilityLabel}")
        warning.deliveryDetail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        warning.originalDueAt?.let { Text("Original due · ${it.utcLabel()}", style = MaterialTheme.typography.bodySmall) }
        warning.detail?.let { Text(it) }
        warning.evidence?.let { EvidenceBlock("Warning observation", it, at) }
    }
}

private enum class LaunchEdit { CORRECT, VOID }
private enum class LandingEdit { CONFIRM, CORRECT }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditLaunchDialog(
    edit: LaunchEdit,
    tag: TagDisplay,
    target: FlightTarget,
    now: Instant,
    onDismiss: () -> Unit,
    onSubmit: (FlightIntent) -> Unit,
) {
    val correcting = edit == LaunchEdit.CORRECT
    val title = if (correcting) "Correct launch" else "Void launch"
    val originalTime = (tag.launchTime as? LaunchTime.Known)?.at
    var known by rememberSaveable { mutableStateOf(originalTime != null) }
    var utc by rememberSaveable { mutableStateOf(originalTime?.toString().orEmpty()) }
    var reason by rememberSaveable { mutableStateOf("") }
    val parsed = if (correcting && known) parseUtc(utc) else null
    val timeValid = !correcting || !known || (parsed != null && !parsed.isAfter(now))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("$title · ${tag.label}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${target.nodeId} · ${target.flightId}")
                if (correcting) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = known, onClick = { known = true }, label = { Text("Known UTC time") })
                        FilterChip(selected = !known, onClick = { known = false }, label = { Text("Unknown time") })
                    }
                    if (known) OutlinedTextField(
                        value = utc, onValueChange = { utc = it }, singleLine = true,
                        label = { Text("Launch time (UTC)") }, isError = !timeValid,
                        supportingText = {
                            Text(
                                if (timeValid) "Use an ISO 8601 UTC time ending in Z"
                                else "Enter a valid UTC time at or before ${now.utcLabel()}",
                            )
                        },
                    )
                }
                OutlinedTextField(
                    value = reason, onValueChange = { reason = it }, label = { Text("Reason") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = reason.isNotBlank() && timeValid,
                onClick = {
                    val input = reason.trim()
                    onSubmit(
                        if (correcting) FlightIntent.CorrectLaunch(
                            target, parsed?.let { LaunchTime.Known(it) } ?: LaunchTime.Unknown, input,
                        )
                        else FlightIntent.VoidLaunch(target, input),
                    )
                },
            ) { Text(title) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LandingDialog(
    edit: LandingEdit,
    tag: TagDisplay,
    target: FlightTarget,
    now: Instant,
    onDismiss: () -> Unit,
    onSubmit: (FlightIntent) -> Unit,
) {
    val correcting = edit == LandingEdit.CORRECT
    val title = if (correcting) "Correct landing" else "Confirm landed"
    var mode by rememberSaveable(edit) { mutableStateOf(if (correcting) "KNOWN" else "NOW") }
    var utc by rememberSaveable { mutableStateOf(now.toString()) }
    var endUtc by rememberSaveable { mutableStateOf(now.toString()) }
    var reason by rememberSaveable { mutableStateOf("") }

    val startParsed = if (mode == "KNOWN" || mode == "RANGE") parseUtc(utc) else null
    val endParsed = if (mode == "RANGE") parseUtc(endUtc) else null
    val timeValid = when (mode) {
        "NOW", "UNKNOWN" -> true
        "KNOWN" -> startParsed != null && !startParsed.isAfter(now)
        "RANGE" -> startParsed != null && endParsed != null && !startParsed.isAfter(endParsed) && !endParsed.isAfter(now)
        else -> false
    }
    val reasonOk = !correcting || reason.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("$title · ${tag.label}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("${target.nodeId} · ${target.flightId}")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!correcting) FilterChip(selected = mode == "NOW", onClick = { mode = "NOW" }, label = { Text("Now") })
                    FilterChip(selected = mode == "KNOWN", onClick = { mode = "KNOWN" }, label = { Text("Known UTC") })
                    FilterChip(selected = mode == "RANGE", onClick = { mode = "RANGE" }, label = { Text("Range") })
                    FilterChip(selected = mode == "UNKNOWN", onClick = { mode = "UNKNOWN" }, label = { Text("Unknown") })
                }
                if (mode == "KNOWN" || mode == "RANGE") {
                    OutlinedTextField(
                        value = utc,
                        onValueChange = { utc = it },
                        singleLine = true,
                        label = { Text(if (mode == "RANGE") "Earliest UTC" else "Landing UTC") },
                        isError = !timeValid,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (mode == "RANGE") {
                    OutlinedTextField(
                        value = endUtc,
                        onValueChange = { endUtc = it },
                        singleLine = true,
                        label = { Text("Latest UTC") },
                        isError = !timeValid,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text(if (correcting) "Reason (required)" else "Notes / reason (optional)") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = timeValid && reasonOk && (!correcting || mode != "NOW"),
                onClick = {
                    val time = when (mode) {
                        "KNOWN" -> LandingTime.Known(checkNotNull(startParsed))
                        "RANGE" -> LandingTime.Range(checkNotNull(startParsed), checkNotNull(endParsed))
                        "UNKNOWN" -> LandingTime.Unknown
                        else -> LandingTime.AtNow
                    }
                    val note = reason.trim()
                    onSubmit(
                        if (correcting) FlightIntent.CorrectLanding(target, time, note)
                        else FlightIntent.RecordLanding(target, time, note.takeIf { it.isNotEmpty() }),
                    )
                },
            ) { Text(title) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private fun parseUtc(input: String): Instant? {
    val value = input.trim()
    if (!value.endsWith("Z")) return null
    return try {
        Instant.parse(value)
    } catch (_: DateTimeParseException) {
        null
    }
}
