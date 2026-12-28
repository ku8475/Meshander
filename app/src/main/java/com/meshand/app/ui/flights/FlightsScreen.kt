
package com.meshand.app.ui.flights

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meshand.app.domain.recovery.MAX_RECOVERY_EXPORT_TAGS
import com.meshand.app.domain.recovery.RecoveryBatchResult
import com.meshand.app.domain.recovery.RecoveryEligibility
import com.meshand.app.domain.recovery.RecoveryExporter
import com.meshand.app.domain.recovery.RecoveryReviewSnapshot
import kotlinx.coroutines.flow.distinctUntilChanged
import java.time.Instant

/**
 * Pure helper selecting only row keys whose vertical bounds genuinely overlap the visible viewport.
 * Items merely composed off screen (prefetch/overscan) are excluded so visibility is never fabricated.
 */
fun visibleKeysInViewport(
    items: List<Pair<String, Pair<Int, Int>>>,
    viewportStart: Int,
    viewportEnd: Int,
): Set<String> {
    if (viewportEnd <= viewportStart) return emptySet()
    return items.mapNotNullTo(LinkedHashSet()) { (key, bounds) ->
        val (top, bottom) = bounds
        if (bottom > viewportStart && top < viewportEnd) key else null
    }
}

/** Renders a station-local projection inside the caller's MaterialTheme. */
@Composable
fun FlightsScreen(
    state: FlightsDisplay,
    onIntent: (FlightIntent) -> Unit,
    modifier: Modifier = Modifier,
    navigationRequest: FlightNavigationRequest? = null,
    onNavigationConsumed: () -> Unit = {},
    onWarningVisible: (incidentKey: String, source: String) -> Unit = { _, _ -> },
    recoveryExportHandler: RecoveryExportHandler? = null,
) {
    var departures by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(navigationRequest?.nonce) {
        if (navigationRequest != null) {
            departures = false
        }
    }
    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column {
            PrimaryTabRow(selectedTabIndex = if (departures) 1 else 0) {
                Tab(selected = !departures, onClick = { departures = false }, text = { Text("Monitor") })
                Tab(selected = departures, onClick = { departures = true }, text = { Text("Departures") })
            }
            val blockingStatus = when {
                state.recovering && state.storageFault != null -> "Recovery in progress · storage fault"
                state.recovering -> "Recovery in progress"
                state.storageFault != null -> "Storage fault · ${state.storageFault}"
                else -> state.loadError
            }
            blockingStatus?.let { Attention(it) }
            state.overCapacityWarning?.let { Attention(it) }
            state.deepLinkNotice?.let { InfoBanner(it) }
            state.reconciliationNotice?.let { InfoBanner(it) }
            if (!departures && (state.pendingActionReview != null || state.pendingMarkerFault != null)) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    PendingActionHealth(state)
                    OutlinedButton(onClick = { departures = true }) {
                        val tag = state.pendingActionReview?.tagIds?.singleOrNull()
                        Text(if (tag == null) "Review in Departures" else "Review $tag")
                    }
                }
            }
            key(state.station, state.wave) {
                if (departures) {
                    DeparturePane(state, onIntent, Modifier.weight(1f))
                } else {
                    MonitorPane(
                        state = state,
                        onIntent = onIntent,
                        modifier = Modifier.weight(1f),
                        navigationRequest = navigationRequest,
                        onNavigationConsumed = onNavigationConsumed,
                        onWarningVisible = onWarningVisible,
                        recoveryExportHandler = recoveryExportHandler,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MonitorPane(
    state: FlightsDisplay,
    onIntent: (FlightIntent) -> Unit,
    modifier: Modifier,
    navigationRequest: FlightNavigationRequest?,
    onNavigationConsumed: () -> Unit,
    onWarningVisible: (incidentKey: String, source: String) -> Unit,
    recoveryExportHandler: RecoveryExportHandler?,
) {
    if (state.flightListMissing) {
        LazyColumn(
            modifier = modifier.fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { FlightsOverview(state) }
            item {
                Attention("Recovery export unavailable: no flight list loaded on this station.")
            }
        }
        return
    }

    var selectedRowKey by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var exceptionsOnly by rememberSaveable { mutableStateOf(false) }
    var selectingForRecovery by rememberSaveable { mutableStateOf(false) }
    var selectedRecoveryKeys by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var batchSelectionError by remember { mutableStateOf<String?>(null) }
    var batchReviewSnapshot by remember { mutableStateOf<RecoveryReviewSnapshot?>(null) }
    val selectedRecoveryKeySet = selectedRecoveryKeys.toSet()
    val selectedNodeIds = selectedRecoveryKeys.mapNotNullTo(HashSet()) { key ->
        key.substringBefore('|').takeIf { it.isNotEmpty() }
    }
    val listState = rememberLazyListState()
    val rows = state.findTags(query, exceptionsOnly)
    val visibleRowKeys = rows.mapTo(HashSet()) { it.rowKey }
    val hiddenSelectedCount = selectedRecoveryKeySet.count { it !in visibleRowKeys }
    val activeExceptions = state.activeExceptions
    val exceptions = activeExceptions.size

    LaunchedEffect(navigationRequest?.nonce) {
        val req = navigationRequest ?: return@LaunchedEffect
        if (req.exceptionsOnly) {
            selectedRowKey = null
            exceptionsOnly = true
            query = ""
        } else if (req.rowKey != null) {
            selectedRowKey = req.rowKey
            exceptionsOnly = false
            query = ""
        }
        onNavigationConsumed()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    val isResumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    // Report on-screen visibility only for warning rows with real viewport overlap after a drawn frame.
    LaunchedEffect(listState, isResumed, rows) {
        if (!isResumed) return@LaunchedEffect
        val rowsByKey = rows.associateBy { it.rowKey }
        snapshotFlow {
            val info = listState.layoutInfo
            val items = info.visibleItemsInfo.map { item ->
                item.key.toString() to (item.offset to (item.offset + item.size))
            }
            visibleKeysInViewport(items, info.viewportStartOffset, info.viewportEndOffset)
        }.distinctUntilChanged().collect { visibleKeys ->
            if (visibleKeys.isEmpty()) return@collect
            withFrameNanos { }
            for (rowKey in visibleKeys) {
                val tag = rowsByKey[rowKey] ?: continue
                for (warning in tag.warnings) {
                    val key = warning.incidentKey ?: continue
                    if (warning.firstVisibleAt == null) {
                        onWarningVisible(key, "flights_list_viewport")
                    }
                }
            }
        }
    }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val wide = maxWidth >= (840 * LocalDensity.current.fontScale.coerceAtLeast(1f)).dp
        val selected = state.tags.firstOrNull { it.rowKey == selectedRowKey }
            ?: if (wide) activeExceptions.firstOrNull() else null
        Row(Modifier.fillMaxSize()) {
            if (wide || selected == null) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(if (wide) 1.05f else 1f),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    item(key = "__overview__") {
                        FlightsOverview(state)
                    }
                    item(key = "__filters__") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(
                                value = query,
                                onValueChange = { query = it },
                                label = { Text("Search label, node ID, or flight ID") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                FilterChip(
                                    selected = exceptionsOnly,
                                    onClick = {
                                        exceptionsOnly = !exceptionsOnly
                                        query = ""
                                    },
                                    label = { Text("Exceptions ($exceptions)") },
                                )
                                if (!selectingForRecovery) {
                                    OutlinedButton(onClick = {
                                        selectingForRecovery = true
                                        selectedRecoveryKeys = arrayListOf()
                                        batchSelectionError = null
                                    }) {
                                        Text("Select for recovery")
                                    }
                                }
                            }
                            if (selectingForRecovery) {
                                Card(
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    ),
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            buildString {
                                                append("Selected: ${selectedRecoveryKeySet.size} / $MAX_RECOVERY_EXPORT_TAGS")
                                                if (hiddenSelectedCount > 0) {
                                                    append(" ($hiddenSelectedCount hidden by filter)")
                                                }
                                            },
                                            style = MaterialTheme.typography.titleSmall,
                                        )
                                        Text(
                                            "Check exact flights for one GPX file. Selections stay kept through sorting and filtering.",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        batchSelectionError?.let { Attention(it) }
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Button(
                                                enabled = selectedRecoveryKeySet.isNotEmpty(),
                                                onClick = {
                                                    val targets = selectedRecoveryKeys.mapNotNull(::parseRecoveryKey)
                                                    when (val result = RecoveryExporter.createBatchReview(state, targets)) {
                                                        is RecoveryBatchResult.Ready -> {
                                                            batchSelectionError = null
                                                            batchReviewSnapshot = result.snapshot
                                                        }
                                                        is RecoveryBatchResult.Invalid -> {
                                                            batchSelectionError = result.reasons.joinToString("\n")
                                                        }
                                                    }
                                                },
                                            ) {
                                                Text("Share GPX (${selectedRecoveryKeySet.size})")
                                            }
                                            OutlinedButton(
                                                enabled = selectedRecoveryKeySet.isNotEmpty(),
                                                onClick = {
                                                    selectedRecoveryKeys = arrayListOf()
                                                    batchSelectionError = null
                                                },
                                            ) {
                                                Text("Clear")
                                            }
                                            TextButton(onClick = {
                                                selectingForRecovery = false
                                                selectedRecoveryKeys = arrayListOf()
                                                batchSelectionError = null
                                            }) {
                                                Text("Cancel")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (rows.isEmpty()) item(key = "__empty__") {
                        Text(
                            when {
                                state.loading -> "Loading flights…"
                                query.isNotBlank() -> "No matching tags"
                                exceptionsOnly -> "No current exceptions"
                                else -> "No flights to show"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    items(rows, key = { it.rowKey }) { tag ->
                        val eligibility = if (selectingForRecovery) RecoveryExporter.evaluateSingle(state, tag) else null
                        val targetKey = tag.target?.let { "${it.nodeId}|${it.flightId}" }
                        val checked = targetKey != null && targetKey in selectedRecoveryKeySet
                        val ineligibleReason = (eligibility as? RecoveryEligibility.Ineligible)?.reason
                        val duplicateNodeSelected = !checked && tag.id in selectedNodeIds
                        val atLimit = !checked && selectedRecoveryKeySet.size >= MAX_RECOVERY_EXPORT_TAGS
                        val canToggle = checked || (
                            eligibility is RecoveryEligibility.Eligible &&
                                targetKey != null &&
                                !duplicateNodeSelected &&
                                !atLimit
                            )
                        val rowReason = when {
                            ineligibleReason != null -> ineligibleReason
                            duplicateNodeSelected -> "Another flight for ${tag.id} is already selected"
                            atLimit -> "Maximum $MAX_RECOVERY_EXPORT_TAGS distinct tags selected"
                            else -> null
                        }
                        TagRow(
                            tag = tag,
                            selected = tag.rowKey == selected?.rowKey,
                            at = state.at,
                            selectionMode = selectingForRecovery,
                            checked = checked,
                            selectionEnabled = canToggle,
                            ineligibleReason = rowReason,
                            onClick = {
                                if (selectingForRecovery) {
                                    if (targetKey != null && canToggle) {
                                        val next = LinkedHashSet(selectedRecoveryKeys)
                                        if (checked) next.remove(targetKey) else next.add(targetKey)
                                        selectedRecoveryKeys = ArrayList(next)
                                        batchSelectionError = null
                                    } else if (rowReason != null) {
                                        batchSelectionError = "${tag.label} ${tag.id}: $rowReason"
                                    }
                                } else {
                                    selectedRowKey = tag.rowKey
                                }
                            },
                        )
                    }
                }
            }
            if (wide) {
                Surface(
                    modifier = Modifier.weight(1f).fillMaxSize(),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    if (selected == null) {
                        Box(Modifier.padding(24.dp)) {
                            Text("Select a tag or exception to inspect its evidence.")
                        }
                    } else {
                        key(selected.rowKey) {
                            RecoveryPane(
                                state = state,
                                tag = selected,
                                onIntent = onIntent,
                                onWarningVisible = onWarningVisible,
                                recoveryExportHandler = recoveryExportHandler,
                            )
                        }
                    }
                }
            } else if (selected != null) {
                key(selected.rowKey) {
                    RecoveryPane(
                        state = state,
                        tag = selected,
                        onIntent = onIntent,
                        onBack = {
                            selectedRowKey = null
                            exceptionsOnly = false
                            query = ""
                        },
                        onExceptions = {
                            selectedRowKey = null
                            exceptionsOnly = true
                            query = ""
                        },
                        onWarningVisible = onWarningVisible,
                        recoveryExportHandler = recoveryExportHandler,
                    )
                }
            }
        }
    }

    val reviewSnapshot = batchReviewSnapshot
    if (reviewSnapshot != null) {
        RecoveryBatchReviewDialog(
            initialSnapshot = reviewSnapshot,
            latestState = state,
            handler = recoveryExportHandler,
            onReselect = {
                batchReviewSnapshot = null
                selectingForRecovery = true
            },
            onDismiss = { batchReviewSnapshot = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FlightsOverview(state: FlightsDisplay) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlightContext(state)
        if (state.flightListMissing) {
            FlightHealth(state)
            return@Column
        }
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val unknown = state.loading && state.tags.isEmpty()
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Metric(if (unknown) "—" else state.openCount.toString(), "Open")
                    Metric(if (unknown) "—" else state.freshCount.toString(), "Fresh here")
                    Metric(if (unknown) "—" else state.activeExceptions.size.toString(), "Exceptions")
                }
                Text(
                    if (unknown) "Staged — · Landed awaiting retrieval — · Retrieved —"
                    else "${state.stagedCount} staged (${state.stagedReadyCount} ready here) · " +
                        "${state.landedAwaitingRetrievalCount} landed awaiting retrieval · " +
                        "${state.retrievedCount} retrieved",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        Text(state.boundaryName, style = MaterialTheme.typography.labelLarge)
        Text(
            if (state.showAllInside) "All inside · ${state.measuredSummary}"
            else state.measuredSummary,
            style = MaterialTheme.typography.bodyLarge,
        )
        FlightHealth(state)
    }
}

@Composable
internal fun FlightContext(state: FlightsDisplay) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SectionHeading("Flights · ${state.station}")
        Text(
            if (state.flightListMissing) "Wave ${state.wave}"
            else "Wave ${state.wave} · Recorder ${state.recorder} · Rev ${state.revision}",
            style = MaterialTheme.typography.titleMedium,
        )
        if (!state.flightListMissing) Text(state.agreement, style = MaterialTheme.typography.bodyMedium)
        Text(
            "${state.receiverStatus}${state.receiverId?.let { " · $it" }.orEmpty()}",
            style = MaterialTheme.typography.bodyMedium,
        )
        if (state.flightListMissing) {
            Attention("No flight list loaded")
            Text(
                "Receiver status applies to this tablet. H01 departures are unavailable here.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        val uncertainty = if (state.clockUncertaintyMs > 0L) " (±${state.clockUncertaintyMs} ms)" else ""
        Text("${state.at.utcLabel()}$uncertainty", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun FlightHealth(state: FlightsDisplay) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!state.clockTrusted) Attention("Clock check required · timestamps held unverified")
        if (!state.boundaryPresent) Attention("No boundary loaded · inside/outside classification paused")
        if (!state.localCoverageCurrent) Attention("Current coverage unknown · GPS age is shown separately")
        if (state.loading) Attention("Loading flight state…")
        if (state.recovering) Attention(state.recoveryDetail ?: "Recovery in progress")
        state.recoveryMetricsSummary?.let { InfoBanner(it) }
        if (state.authorityUncertain) Attention("Authority or revision agreement unverified")
        if (state.committedDiscrepancy != null && state.committedDiscrepancy != 0) {
            val label = if (state.committedDiscrepancy > 0) "${state.committedDiscrepancy} short"
            else "${-state.committedDiscrepancy} excess"
            Attention("Committed roster discrepancy · $label")
        }
        state.loadError?.let { Attention(it) }
        state.storageFault?.let { Attention("Storage fault · $it") }
        if (state.checkingPendingMarker) Attention("Checking saved action marker…")
        if (state.pendingWrites > 0) Attention("Pending writes (${state.pendingWrites})")
        state.durableRevision?.let { Text("Last durable rev $it", style = MaterialTheme.typography.bodyMedium) }
        Text(state.notifications, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun PendingActionHealth(state: FlightsDisplay, showDetails: Boolean = false) {
    state.pendingActionReview?.let { review ->
        val tags = when (review.tagIds.size) {
            0 -> ""
            1 -> " · ${review.tagIds.single()}"
            else -> " · ${review.tagIds.size} tags"
        }
        Attention("${state.openCount} open · ${review.actionLabel} unsaved$tags")
        Text(review.markerStatus, style = MaterialTheme.typography.bodySmall)
        if (showDetails) {
            Text(review.actionId, style = MaterialTheme.typography.bodySmall)
            if (review.tagIds.size > 1) {
                Text(review.tagIds.joinToString(", "), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    state.pendingMarkerFault?.let { Attention("Saved action marker needs review · $it") }
}

@Composable
private fun Metric(value: String, label: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(value, style = MaterialTheme.typography.headlineMedium)
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

private fun parseRecoveryKey(key: String): FlightTarget? {
    val sep = key.indexOf('|')
    if (sep <= 0 || sep >= key.lastIndex) return null
    val nodeId = key.substring(0, sep)
    val flightId = key.substring(sep + 1)
    return FlightTarget(nodeId, flightId)
}

@Composable
private fun TagRow(
    tag: TagDisplay,
    selected: Boolean,
    at: Instant,
    selectionMode: Boolean = false,
    checked: Boolean = false,
    selectionEnabled: Boolean = true,
    ineligibleReason: String? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val background = when {
        selectionMode && checked -> colors.secondaryContainer
        selected && !selectionMode -> colors.secondaryContainer
        tag.needsAttention -> colors.errorContainer
        else -> colors.surfaceContainerLowest
    }
    Surface(color = background, shape = MaterialTheme.shapes.medium) {
        ListItem(
            leadingContent = if (selectionMode) {
                {
                    Checkbox(
                        checked = checked,
                        enabled = selectionEnabled,
                        onCheckedChange = null,
                    )
                }
            } else {
                null
            },
            headlineContent = {
                Text("${tag.label}  ${tag.id}", style = MaterialTheme.typography.titleMedium)
            },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (tag.isOpen) {
                        Text("${tag.fixAge.label} · ${tag.boundary.label}")
                        if (tag.isUncertain) Text("Historical tie check pending")
                        tag.warnings.firstOrNull()?.title?.takeIf { it != tag.fixAge.label }?.let { Text(it) }
                        tag.fix?.let {
                            val ref = if (it.isReferenceOnly) " (reference)" else ""
                            Text("Last measured ${it.ageAt(at)} ago$ref")
                        }
                    } else {
                        Text(tag.phase.label)
                        tag.endSummary?.let { Text(it) }
                    }
                    tag.target?.let { Text("Flight ${it.flightId}", style = MaterialTheme.typography.bodySmall) }
                    if (selectionMode && ineligibleReason != null && !checked) {
                        Text(ineligibleReason, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            colors = ListItemDefaults.colors(
                containerColor = background,
                headlineColor = when {
                    (selectionMode && checked) || (!selectionMode && selected) -> colors.onSecondaryContainer
                    tag.needsAttention -> colors.onErrorContainer
                    else -> colors.onSurface
                },
                supportingColor = when {
                    (selectionMode && checked) || (!selectionMode && selected) -> colors.onSecondaryContainer
                    tag.needsAttention -> colors.onErrorContainer
                    else -> colors.onSurfaceVariant
                },
            ),
            modifier = Modifier.clickable(
                role = if (selectionMode) Role.Checkbox else Role.Button,
                onClick = onClick,
            ),
        )
    }
}

@Composable
internal fun SectionHeading(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
}

@Composable
internal fun Attention(message: String) {
    val colors = MaterialTheme.colorScheme
    Text(
        message,
        modifier = Modifier.fillMaxWidth().background(colors.errorContainer, MaterialTheme.shapes.small)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        color = colors.onErrorContainer,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
internal fun InfoBanner(message: String) {
    val colors = MaterialTheme.colorScheme
    Text(
        message,
        modifier = Modifier.fillMaxWidth().background(colors.secondaryContainer, MaterialTheme.shapes.small)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        color = colors.onSecondaryContainer,
        style = MaterialTheme.typography.bodyMedium,
    )
}
