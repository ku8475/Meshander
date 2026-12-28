package com.meshand.app.ui.flights

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meshand.app.MainViewModel
import com.meshand.app.data.flight.AlertSettings
import com.meshand.app.data.flight.FlightControllerState
import com.meshand.app.data.flight.ReceiverBinding
import com.meshand.app.data.flight.StationRole
import com.meshand.app.data.flight.WaveActivationConfig
import com.meshand.app.data.flight.WaveLifecycleState
import com.meshand.app.data.flight.WaveRegistry
import com.meshand.app.data.flight.isCanonicalNodeId
import com.meshand.app.data.flight.isValidTransportAddress
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.model.ConnectionStatus
import com.meshand.app.domain.model.MeshNode
import com.meshand.app.domain.model.RadioInfo
import com.meshand.app.ui.common.HintText
import com.meshand.app.ui.common.SectionCard
import kotlinx.coroutines.delay
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

data class FlightSetupInput(
    val stationId: String,
    val waveId: String,
    val expectedReceiverNodeId: String,
    val expectedTransportAddress: String,
    val requireBonded: Boolean = true,
    val excludedNodeIdsRaw: String = "",
    val operatorId: String,
    val plannedRole: StationRole,
    val authorityTerm: String = "",
    val confirmAuthorityNow: Boolean = false,
    val boundary: GeofenceBoundary? = null,
    val boundaryId: String? = boundary?.name,
    val boundaryDigest: String? = null,
    val freshSeconds: Int = 120,
    val visibleWithinSeconds: Int = 5,
    val outsideMarginMeters: Double = 20.0,
    val notificationsEnabled: Boolean = true,
)

sealed interface FlightSetupResult {
    data class Valid(val config: WaveActivationConfig, val confirmAuthority: Boolean) : FlightSetupResult
    data class Invalid(val errors: List<String>) : FlightSetupResult
}

/** Pure JVM-testable offline setup validator enforcing canonical IDs and wave uniqueness. */
object FlightSetupValidator {
    private val SAFE_WAVE_ID = Regex("[A-Za-z0-9._-]{1,64}")
    private val TOKEN_SPLIT = Regex("[,\\s;]+")

    fun computeBoundaryDigest(boundary: GeofenceBoundary?): String? {
        if (boundary == null) return null
        val canonical = when (boundary) {
            is GeofenceBoundary.Polygon -> {
                if (boundary.sha256.isNotBlank()) return boundary.sha256
                buildString {
                    append("polygon|").append(boundary.name)
                    for (v in boundary.vertices) {
                        append("|").append(String.format(Locale.ROOT, "%.7f,%.7f", v.latitude, v.longitude))
                    }
                }
            }
            is GeofenceBoundary.Circle -> buildString {
                append("circle|").append(boundary.name)
                append("|").append(String.format(Locale.ROOT, "%.7f,%.7f,%.2f", boundary.center.latitude, boundary.center.longitude, boundary.radiusMeters))
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun generateWaveId(nowUtcMs: Long, stationId: String): String {
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)
            .withZone(ZoneOffset.UTC)
            .format(Instant.ofEpochMilli(nowUtcMs))
        val safeStation = WaveRegistry.sanitize(stationId.ifBlank { "H01" })
        return "W-$stamp-$safeStation"
    }

    fun validate(input: FlightSetupInput, existingWaveKeys: Set<String>): FlightSetupResult {
        val errors = mutableListOf<String>()
        val station = input.stationId.trim().uppercase(Locale.ROOT)
        val wave = input.waveId.trim()
        val rxNode = input.expectedReceiverNodeId.trim().lowercase(Locale.ROOT)
        val rxAddr = input.expectedTransportAddress.trim().uppercase(Locale.ROOT)
        val operator = input.operatorId.trim()

        if (station.isBlank()) errors.add("Station ID is required (for example H01 or H02).")
        if (!SAFE_WAVE_ID.matches(wave)) {
            errors.add("Wave ID must be 1–64 characters using letters, digits, '.', '_' or '-'.")
        } else if (station.isNotBlank() && WaveRegistry.waveKey(station, wave) in existingWaveKeys) {
            errors.add("Wave '$wave' already exists on $station. Choose a new wave ID to avoid mixing flight records.")
        }
        if (!isCanonicalNodeId(rxNode)) {
            errors.add("Expected Pocket V3 node ID must be lowercase 8-hex with '!' (e.g. !0000f001).")
        }
        if (!isValidTransportAddress(rxAddr)) {
            errors.add("Paired Bluetooth transport address must be a valid MAC (e.g. AA:BB:CC:DD:EE:01).")
        }
        if (operator.isBlank()) {
            errors.add("Operator ID is required.")
        }
        if (input.freshSeconds <= 0) errors.add("Fresh threshold must be positive.")
        if (input.visibleWithinSeconds <= 0) errors.add("Warning visibility window must be positive.")
        if (!input.outsideMarginMeters.isFinite() || input.outsideMarginMeters < 0.0) {
            errors.add("Outside margin must be zero or positive.")
        }

        val excludedTokens = input.excludedNodeIdsRaw
            .split(TOKEN_SPLIT)
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
        val invalidExcluded = excludedTokens.filterNot(::isCanonicalNodeId)
        if (invalidExcluded.isNotEmpty()) {
            errors.add("Invalid excluded support ID(s): ${invalidExcluded.joinToString(", ")}.")
        }
        val excludedSet = buildSet {
            addAll(excludedTokens.filter(::isCanonicalNodeId))
            if (isCanonicalNodeId(rxNode)) add(rxNode)
        }
        if (input.confirmAuthorityNow && input.plannedRole != StationRole.RECORDER) {
            errors.add("Only the planned recorder station can confirm recorder authority at setup.")
        }

        if (errors.isNotEmpty()) return FlightSetupResult.Invalid(errors)

        val effectiveTerm = input.authorityTerm.trim().ifBlank { "term-$station-1" }
        val effectiveDigest = input.boundaryDigest?.takeIf { it.isNotBlank() } ?: computeBoundaryDigest(input.boundary)
        val config = WaveActivationConfig(
            waveId = wave,
            stationId = station,
            receiverBinding = ReceiverBinding(
                expectedReceiverNodeId = rxNode,
                expectedTransportAddress = rxAddr,
                requireBonded = input.requireBonded,
            ),
            excludedNodeIds = excludedSet,
            boundary = input.boundary,
            boundaryId = input.boundaryId?.takeIf { it.isNotBlank() } ?: input.boundary?.name,
            boundaryDigest = effectiveDigest,
            alerts = AlertSettings(
                freshMs = input.freshSeconds * 1_000L,
                visibleWithinMs = input.visibleWithinSeconds * 1_000L,
                outsideMarginMeters = input.outsideMarginMeters,
                notificationsEnabled = input.notificationsEnabled,
            ),
            operatorId = operator,
            plannedRole = input.plannedRole,
            authorityTerm = effectiveTerm,
        )
        return FlightSetupResult.Valid(config, confirmAuthority = input.confirmAuthorityNow)
    }
}

/**
 * Live host connecting [MainViewModel.flightState] to [FlightsScreen] or [FlightWaveSetupScreen].
 * Contains zero simulation code, sample station switches, or synthetic observations.
 */
@Composable
fun FlightsLiveHost(
    viewModel: MainViewModel,
    radioInfo: RadioInfo?,
    showManageDialog: Boolean,
    onDismissManageDialog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val flightState by viewModel.flightState.collectAsStateWithLifecycle()
    val adapterState by viewModel.flightsAdapterState.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val allNodes by viewModel.allNodes.collectAsStateWithLifecycle()
    val geofenceBoundary by viewModel.geofenceBoundary.collectAsStateWithLifecycle()
    val geofenceAlertsEnabled by viewModel.geofenceAlertsEnabled.collectAsStateWithLifecycle()
    val geofenceBufferMeters by viewModel.geofenceBufferMeters.collectAsStateWithLifecycle()
    val pendingDeepLink by viewModel.pendingFlightDeepLink.collectAsStateWithLifecycle()

    // Tick calibrated time every second so ages stay live even on a silent channel.
    val nowUtcMs by produceState(viewModel.flightNowUtcMs()) {
        while (true) {
            delay(1_000L)
            value = viewModel.flightNowUtcMs()
        }
    }

    var deepLinkNotice by remember { mutableStateOf<String?>(null) }
    var navNonce by remember { mutableLongStateOf(0L) }
    var navRequest by remember { mutableStateOf<FlightNavigationRequest?>(null) }

    val display = remember(flightState, nowUtcMs, adapterState, allNodes, deepLinkNotice) {
        FlightsDisplayMapper.map(
            controller = flightState,
            nowUtcMs = nowUtcMs,
            adapter = adapterState,
            discoveredNodes = allNodes,
            deepLinkNotice = deepLinkNotice,
        )
    }
    val recoveryExportHandler = rememberAndroidRecoveryExportHandler(
        latestStateProvider = viewModel::currentFlightsDisplay,
    )

    // Route cold & warm notification deep links only after recovery completes.
    LaunchedEffect(pendingDeepLink, flightState.lifecycle, flightState.recoveryInProgress, display.tags.size) {
        val target = pendingDeepLink ?: return@LaunchedEffect
        when (val outcome = FlightDeepLinkRouter.resolve(target, flightState, display)) {
            DeepLinkOutcome.PendingRecovery -> {
                deepLinkNotice = "Waiting for wave recovery to open notification target…"
            }
            DeepLinkOutcome.OpenExceptionsGroup -> {
                navNonce++
                deepLinkNotice = null
                navRequest = FlightNavigationRequest(nonce = navNonce, exceptionsOnly = true)
                viewModel.consumeFlightDeepLink()
            }
            is DeepLinkOutcome.OpenActiveIncident -> {
                navNonce++
                deepLinkNotice = null
                navRequest = FlightNavigationRequest(nonce = navNonce, rowKey = outcome.rowKey)
                viewModel.consumeFlightDeepLink()
            }
            is DeepLinkOutcome.OpenResolvedHistory -> {
                navNonce++
                deepLinkNotice = outcome.notice
                navRequest = FlightNavigationRequest(nonce = navNonce, rowKey = outcome.rowKey, notice = outcome.notice)
                viewModel.consumeFlightDeepLink()
            }
            is DeepLinkOutcome.StaleTarget -> {
                deepLinkNotice = outcome.reason
                viewModel.consumeFlightDeepLink()
            }
        }
    }

    if (flightState.lifecycle == WaveLifecycleState.INACTIVE) {
        val connectedRadio = (uiState.status as? ConnectionStatus.Connected)?.radio
            ?: (uiState.status as? ConnectionStatus.Reconnecting)?.radio
            ?: uiState.savedRadio
        val ownNodeId = radioInfo?.nodeIdHex
            ?: allNodes.firstOrNull { it.isOwnNode }?.nodeIdHex
        FlightWaveSetupScreen(
            defaultReceiverNodeId = ownNodeId.orEmpty(),
            defaultTransportAddress = connectedRadio?.address.orEmpty(),
            defaultBonded = connectedRadio?.bonded ?: true,
            boundary = geofenceBoundary,
            defaultAlertsEnabled = geofenceAlertsEnabled,
            defaultMarginMeters = geofenceBufferMeters.toDouble(),
            existingWaveKeys = remember(flightState.lifecycle) { viewModel.existingFlightWaveKeys() },
            nowUtcMs = nowUtcMs,
            storageFault = flightState.storage.fault ?: flightState.recoveryDetail,
            deepLinkNotice = deepLinkNotice,
            onActivate = { config, confirmAuthority ->
                deepLinkNotice = null
                viewModel.activateFlightWave(config, confirmAuthority)
            },
            modifier = modifier,
        )
    } else {
        FlightsScreen(
            state = display,
            onIntent = { viewModel.dispatchFlightIntent(it) },
            modifier = modifier,
            navigationRequest = navRequest,
            onNavigationConsumed = { navRequest = null },
            onWarningVisible = { incidentKey, source ->
                viewModel.recordFlightAlertVisible(incidentKey, viewModel.flightNowUtcMs(), source)
            },
            recoveryExportHandler = recoveryExportHandler,
        )
    }

    if (showManageDialog && flightState.lifecycle != WaveLifecycleState.INACTIVE) {
        FlightWaveManageDialog(
            state = flightState,
            boundary = geofenceBoundary,
            nowUtcMs = nowUtcMs,
            onDismiss = onDismissManageDialog,
            onConfirmAuthority = { uncertain, operatorId, role, term ->
                viewModel.confirmFlightAuthority(uncertain, operatorId, role, term)
            },
            onReplaceReceiver = { binding, operatorId, reason ->
                viewModel.replaceFlightReceiver(binding, operatorId, reason)
            },
            onSyncBoundary = {
                viewModel.updateFlightBoundary(
                    boundary = geofenceBoundary,
                    boundaryId = geofenceBoundary?.name,
                    boundaryDigest = FlightSetupValidator.computeBoundaryDigest(geofenceBoundary),
                )
            },
            onNotificationsChanged = { viewModel.setFlightNotificationsEnabled(it) },
            onCalibrateClock = { refMs, uncMs -> viewModel.calibrateFlightClock(refMs, uncMs) },
            onFlushNow = { viewModel.flushFlightJournal() },
            onDeactivate = {
                viewModel.deactivateFlightWave()
                onDismissManageDialog()
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlightWaveSetupScreen(
    defaultReceiverNodeId: String,
    defaultTransportAddress: String,
    defaultBonded: Boolean,
    boundary: GeofenceBoundary?,
    defaultAlertsEnabled: Boolean,
    defaultMarginMeters: Double,
    existingWaveKeys: Set<String>,
    nowUtcMs: Long,
    storageFault: String?,
    deepLinkNotice: String?,
    onActivate: (WaveActivationConfig, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    var stationId by rememberSaveable { mutableStateOf("H01") }
    var plannedRole by rememberSaveable { mutableStateOf(StationRole.RECORDER.name) }
    var waveId by rememberSaveable { mutableStateOf(FlightSetupValidator.generateWaveId(nowUtcMs, "H01")) }
    var rxNodeId by rememberSaveable { mutableStateOf(defaultReceiverNodeId.lowercase(Locale.ROOT)) }
    var rxAddress by rememberSaveable { mutableStateOf(defaultTransportAddress.uppercase(Locale.ROOT)) }
    var requireBonded by rememberSaveable { mutableStateOf(defaultBonded) }
    var excludedRaw by rememberSaveable { mutableStateOf("") }
    var operatorId by rememberSaveable { mutableStateOf("") }
    var authorityTerm by rememberSaveable { mutableStateOf("") }
    var confirmAuthorityNow by rememberSaveable { mutableStateOf(false) }
    var freshSeconds by rememberSaveable { mutableStateOf("120") }
    var visibleSeconds by rememberSaveable { mutableStateOf("5") }
    var marginMeters by rememberSaveable { mutableStateOf(defaultMarginMeters.toInt().toString()) }
    var notificationsEnabled by rememberSaveable { mutableStateOf(defaultAlertsEnabled) }
    var errors by remember { mutableStateOf<List<String>>(emptyList()) }

    val role = StationRole.entries.firstOrNull { it.name == plannedRole } ?: StationRole.OBSERVER
    val digest = remember(boundary) { FlightSetupValidator.computeBoundaryDigest(boundary) }

    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                SectionHeading("Set up offline flight wave")
                HintText("Each tablet operates independently offline. Verify the assigned Pocket V3 ID and Bluetooth pairing before activating.")
            }
            deepLinkNotice?.let { item { InfoBanner(it) } }
            storageFault?.let { item { Attention("Previous setup/storage fault · $it") } }
            if (errors.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        errors.forEach { Attention(it) }
                    }
                }
            }
            item {
                SectionCard(title = "Station & role") {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = stationId == "H01",
                            onClick = {
                                stationId = "H01"
                                plannedRole = StationRole.RECORDER.name
                            },
                            label = { Text("H01 · Planned recorder") },
                        )
                        FilterChip(
                            selected = stationId == "H02",
                            onClick = {
                                stationId = "H02"
                                plannedRole = StationRole.OBSERVER.name
                                confirmAuthorityNow = false
                            },
                            label = { Text("H02 · Observer") },
                        )
                    }
                    OutlinedTextField(
                        value = waveId,
                        onValueChange = { waveId = it },
                        label = { Text("Wave ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(onClick = {
                        waveId = FlightSetupValidator.generateWaveId(nowUtcMs, stationId)
                    }) { Text("Generate offline wave ID") }
                    OutlinedTextField(
                        value = operatorId,
                        onValueChange = { operatorId = it },
                        label = { Text("Operator ID") },
                        placeholder = { Text("OP1") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = authorityTerm,
                        onValueChange = { authorityTerm = it },
                        label = { Text("Authority term (optional)") },
                        placeholder = { Text("term-$stationId-1") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (role == StationRole.RECORDER) {
                        Row(
                            Modifier.fillMaxWidth().toggleable(
                                value = confirmAuthorityNow,
                                role = Role.Checkbox,
                                onValueChange = { confirmAuthorityNow = it },
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = confirmAuthorityNow, onCheckedChange = null)
                            Text("Confirm recorder authority for this new wave now", style = MaterialTheme.typography.bodyMedium)
                        }
                    } else {
                        Attention("No flight list loaded")
                        HintText("H02 can verify its own Pocket V3 reception. It has no way to load H01 departures in this build and stays read-only for flight actions.")
                    }
                }
            }
            item {
                SectionCard(title = "Assigned Pocket V3 receiver") {
                    OutlinedTextField(
                        value = rxNodeId,
                        onValueChange = { rxNodeId = it },
                        label = { Text("Expected Pocket V3 node ID") },
                        placeholder = { Text("!0000f001") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = rxAddress,
                        onValueChange = { rxAddress = it },
                        label = { Text("Paired Bluetooth MAC address") },
                        placeholder = { Text("AA:BB:CC:DD:EE:01") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        Modifier.fillMaxWidth().toggleable(
                            value = requireBonded,
                            role = Role.Checkbox,
                            onValueChange = { requireBonded = it },
                        ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = requireBonded, onCheckedChange = null)
                        Text("Require OS Bluetooth bonding", style = MaterialTheme.typography.bodyMedium)
                    }
                    OutlinedTextField(
                        value = excludedRaw,
                        onValueChange = { excludedRaw = it },
                        label = { Text("Excluded support IDs (comma-separated)") },
                        placeholder = { Text("!0000f002, !0000f003") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            item {
                SectionCard(title = "Boundary & alerts") {
                    if (boundary != null) {
                        Text("Saved boundary: ${boundary.name}", style = MaterialTheme.typography.bodyLarge)
                        digest?.let { HintText("SHA-256: ${it.take(16)}…") }
                    } else {
                        Attention("No saved boundary loaded. You can still record departures, but inside/outside classification stays paused until a boundary is loaded in Settings.")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = freshSeconds,
                            onValueChange = { if (it.all(Char::isDigit)) freshSeconds = it },
                            label = { Text("Fresh (s)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = visibleSeconds,
                            onValueChange = { if (it.all(Char::isDigit)) visibleSeconds = it },
                            label = { Text("Warn (s)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = marginMeters,
                            onValueChange = { if (it.all { ch -> ch.isDigit() || ch == '.' }) marginMeters = it },
                            label = { Text("Margin (m)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Enable flight warning notifications", modifier = Modifier.weight(1f))
                        Switch(checked = notificationsEnabled, onCheckedChange = { notificationsEnabled = it })
                    }
                }
            }
            item {
                Button(
                    onClick = {
                        val result = FlightSetupValidator.validate(
                            FlightSetupInput(
                                stationId = stationId,
                                waveId = waveId,
                                expectedReceiverNodeId = rxNodeId,
                                expectedTransportAddress = rxAddress,
                                requireBonded = requireBonded,
                                excludedNodeIdsRaw = excludedRaw,
                                operatorId = operatorId,
                                plannedRole = role,
                                authorityTerm = authorityTerm,
                                confirmAuthorityNow = confirmAuthorityNow,
                                boundary = boundary,
                                boundaryId = boundary?.name,
                                boundaryDigest = digest,
                                freshSeconds = freshSeconds.toIntOrNull() ?: 0,
                                visibleWithinSeconds = visibleSeconds.toIntOrNull() ?: 0,
                                outsideMarginMeters = marginMeters.toDoubleOrNull() ?: -1.0,
                                notificationsEnabled = notificationsEnabled,
                            ),
                            existingWaveKeys = existingWaveKeys,
                        )
                        when (result) {
                            is FlightSetupResult.Invalid -> errors = result.errors
                            is FlightSetupResult.Valid -> {
                                errors = emptyList()
                                onActivate(result.config, result.confirmAuthority)
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Activate flight wave")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlightWaveManageDialog(
    state: FlightControllerState,
    boundary: GeofenceBoundary?,
    nowUtcMs: Long,
    onDismiss: () -> Unit,
    onConfirmAuthority: (uncertain: Boolean, operatorId: String?, role: StationRole?, term: String?) -> Unit,
    onReplaceReceiver: (ReceiverBinding, operatorId: String, reason: String) -> Unit,
    onSyncBoundary: () -> Unit,
    onNotificationsChanged: (Boolean) -> Unit,
    onCalibrateClock: (refUtcMs: Long, uncertaintyMs: Long) -> Unit,
    onFlushNow: () -> Unit,
    onDeactivate: () -> Unit,
) {
    var operatorDraft by rememberSaveable(state.waveId) { mutableStateOf(state.operatorId.orEmpty()) }
    var termDraft by rememberSaveable(state.waveId) { mutableStateOf(state.authorityTerm.orEmpty()) }
    var newRxNode by rememberSaveable(state.waveId) { mutableStateOf(state.verification.expectedReceiverNodeId.orEmpty()) }
    var newRxAddr by rememberSaveable(state.waveId) { mutableStateOf(state.verification.expectedTransportAddress.orEmpty()) }
    var replaceReason by rememberSaveable(state.waveId) { mutableStateOf("") }
    var replaceError by remember { mutableStateOf<String?>(null) }
    var clockRef by rememberSaveable { mutableStateOf(Instant.ofEpochMilli(nowUtcMs).toString()) }
    var clockUnc by rememberSaveable { mutableStateOf(state.clockUncertaintyMs.toString()) }
    var clockError by remember { mutableStateOf<String?>(null) }
    var confirmDeactivate by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Wave & receiver · ${state.stationId.orEmpty()}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Wave: ${state.waveId.orEmpty()}")
                Text("Authority: ${if (state.authorityUncertain) "Unconfirmed (read-only)" else "Confirmed"}")
                Text("Planned role: ${state.plannedRole.name}")
                OutlinedTextField(
                    value = operatorDraft,
                    onValueChange = { operatorDraft = it },
                    label = { Text("Operator ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = termDraft,
                    onValueChange = { termDraft = it },
                    label = { Text("Authority term") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = operatorDraft.isNotBlank() && state.plannedRole == StationRole.RECORDER,
                        onClick = { onConfirmAuthority(false, operatorDraft.trim(), state.plannedRole, termDraft.trim()) },
                    ) { Text("Confirm recorder") }
                    OutlinedButton(onClick = {
                        onConfirmAuthority(true, operatorDraft.trim().takeIf { it.isNotEmpty() }, state.plannedRole, termDraft.trim())
                    }) { Text("Set uncertain") }
                }
                HorizontalDivider()
                Text("Explicit receiver replacement", style = MaterialTheme.typography.titleMedium)
                replaceError?.let { Attention(it) }
                OutlinedTextField(
                    value = newRxNode,
                    onValueChange = { newRxNode = it },
                    label = { Text("New Pocket V3 node ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = newRxAddr,
                    onValueChange = { newRxAddr = it },
                    label = { Text("New Bluetooth MAC") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = replaceReason,
                    onValueChange = { replaceReason = it },
                    label = { Text("Replacement reason") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = {
                    val node = newRxNode.trim().lowercase(Locale.ROOT)
                    val addr = newRxAddr.trim().uppercase(Locale.ROOT)
                    val op = operatorDraft.trim()
                    val reason = replaceReason.trim()
                    when {
                        !isCanonicalNodeId(node) -> replaceError = "Invalid Pocket V3 node ID."
                        !isValidTransportAddress(addr) -> replaceError = "Invalid Bluetooth MAC address."
                        op.isEmpty() -> replaceError = "Operator ID is required."
                        reason.isEmpty() -> replaceError = "Replacement reason is required."
                        else -> {
                            replaceError = null
                            onReplaceReceiver(ReceiverBinding(node, addr, true), op, reason)
                            replaceReason = ""
                        }
                    }
                }) { Text("Replace expected receiver") }
                HorizontalDivider()
                Text("Clock check (${if (state.clockTrusted) "trusted" else "CHECK REQUIRED"})", style = MaterialTheme.typography.titleMedium)
                clockError?.let { Attention(it) }
                OutlinedTextField(
                    value = clockRef,
                    onValueChange = { clockRef = it },
                    label = { Text("Reference UTC (ISO Z)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = clockUnc,
                    onValueChange = { if (it.all(Char::isDigit)) clockUnc = it },
                    label = { Text("Uncertainty (ms)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = {
                    val parsed = try {
                        val v = clockRef.trim()
                        if (v.endsWith("Z")) Instant.parse(v) else null
                    } catch (_: DateTimeParseException) {
                        null
                    }
                    val unc = clockUnc.toLongOrNull()
                    if (parsed == null || unc == null) {
                        clockError = "Enter a valid UTC instant ending in Z and numeric uncertainty."
                    } else {
                        clockError = null
                        onCalibrateClock(parsed.toEpochMilli(), unc)
                    }
                }) { Text("Apply clock calibration") }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Flight notifications", modifier = Modifier.weight(1f))
                    Switch(checked = state.notificationsEnabled, onCheckedChange = onNotificationsChanged)
                }
                val activeBoundary = state.boundaryId ?: "None"
                Text("Active wave boundary: $activeBoundary")
                state.boundaryNotice?.let { Attention(it) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onSyncBoundary) {
                        Text(if (boundary != null) "Sync saved boundary" else "Clear wave boundary")
                    }
                    OutlinedButton(onClick = onFlushNow) { Text("Flush journal") }
                }
                if (confirmDeactivate) {
                    Attention("Closing this wave stops active monitoring after draining pending writes.")
                    Button(onClick = onDeactivate) { Text("Confirm close wave") }
                } else {
                    TextButton(onClick = { confirmDeactivate = true }) { Text("Close wave") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}
