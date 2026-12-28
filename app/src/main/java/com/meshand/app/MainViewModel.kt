package com.meshand.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.meshand.app.data.flight.FlightControllerState
import com.meshand.app.data.flight.FlightsAdapterState
import com.meshand.app.data.flight.ReceiverBinding
import com.meshand.app.data.flight.StationRole
import com.meshand.app.data.flight.WaveActivationConfig
import com.meshand.app.data.repository.PipelineStats
import com.meshand.app.data.settings.ThemeMode
import com.meshand.app.domain.flightlog.ActionResult
import com.meshand.app.domain.geofence.FleetRoster
import com.meshand.app.ui.flights.FlightIntent
import com.meshand.app.ui.flights.FlightNotificationTarget
import com.meshand.app.ui.flights.FlightsDisplay
import com.meshand.app.ui.flights.FlightsDisplayMapper
import java.util.concurrent.CompletableFuture
import com.meshand.app.domain.geofence.FlightEnduranceState
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.geofence.NodeGeofenceState
import com.meshand.app.domain.geofence.PredictiveFan
import com.meshand.app.domain.model.ChatChannel
import com.meshand.app.domain.model.ChatMessage
import com.meshand.app.domain.model.ChatThread
import com.meshand.app.domain.model.ConnectionStatus
import com.meshand.app.domain.model.DiscoveredRadio
import com.meshand.app.domain.model.LatLon
import com.meshand.app.domain.model.MeshNode
import com.meshand.app.domain.model.OsmAndStatus
import com.meshand.app.domain.model.PhoneGpsStatus
import com.meshand.app.domain.model.Pin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class EnvironmentState(
    val permissions: Map<String, Boolean> = emptyMap(),
    /** Nice to have, not required (notification permission on Android 13+). */
    val optionalPermissions: Map<String, Boolean> = emptyMap(),
    val bluetoothOn: Boolean = false,
    /** Null when the Android version doesn't need Location on for BLE scans. */
    val locationServicesOn: Boolean? = null,
) {
    val allPermissionsGranted: Boolean get() = permissions.isNotEmpty() && permissions.values.all { it }
}

data class UiState(
    val environment: EnvironmentState = EnvironmentState(),
    val status: ConnectionStatus = ConnectionStatus.Disconnected,
    val radios: List<DiscoveredRadio> = emptyList(),
    val nodes: List<MeshNode> = emptyList(),
    val filterByService: Boolean = true,
    val osmAnd: OsmAndStatus = OsmAndStatus.Off,
    /** Last radio, offered for one-tap reconnect while not connected. */
    val savedRadio: DiscoveredRadio? = null,
    /** Nodes known but not heard within 24 h (hidden from every list and the map). */
    val hiddenNodeCount: Int = 0,
    /** "Teammate not heard" alert threshold; 0 = off. */
    val silenceAlertMinutes: Int = 0,
    /** How much history each trail keeps. */
    val trailMinutes: Int = 60,
    /** Whether our own radio is drawn on the OsmAnd map. */
    val showOwnRadioOnMap: Boolean = false,
    /** "Use phone GPS for my radio" switch, and what it is doing. */
    val usePhoneGps: Boolean = false,
    val phoneGps: PhoneGpsStatus = PhoneGpsStatus.Off,
    /** Ask GitHub for new MeshAnd versions when the app opens. */
    val checkForUpdates: Boolean = true,
    /** Pins shared over the mesh, newest first. */
    val pins: List<Pin> = emptyList(),
    /** Size of the saved trails, pins and messages on this phone. */
    val savedDataBytes: Long = 0,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
)

private data class Extras(
    val all: List<MeshNode>,
    val checkForUpdates: Boolean,
    val pins: List<Pin>,
    val savedBytes: Long,
    val themeMode: ThemeMode,
)

private data class Prefs(
    val silenceMinutes: Int,
    val trailMinutes: Int,
    val showOwnRadio: Boolean,
    val usePhoneGps: Boolean,
    val phoneGps: PhoneGpsStatus,
)

/**
 * Screen state only. The radio connection, node list and OsmAnd bridge live in [AppGraph]
 * (process-wide, kept alive by the foreground service), so they survive this ViewModel.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val graph = application.graph
    private val client = graph.client
    private val repository = graph.repository
    private val osmAnd = graph.osmAnd

    private val environment = MutableStateFlow(EnvironmentState())
    private val filterByService = MutableStateFlow(true)

    /** Chat, read straight from the repository (the screen state above is already wide). */
    val chatMessages: StateFlow<List<ChatMessage>> = graph.chat.messages
    val chatChannels: StateFlow<List<ChatChannel>> = graph.chat.channels
    val chatUnread: StateFlow<Int> = graph.chat.unreadCount

    /** BH-04 flight log integration state for the live Flights screen. */
    val flightState: StateFlow<FlightControllerState> = graph.flightController.state
    val flightsAdapterState: StateFlow<FlightsAdapterState> = graph.flightsAdapter.state

    private val _pendingFlightDeepLink = MutableStateFlow<FlightNotificationTarget?>(null)
    val pendingFlightDeepLink: StateFlow<FlightNotificationTarget?> = _pendingFlightDeepLink

    /** Geofence & ToF state, read straight from [graph.geofence]. */
    val geofenceBoundary: StateFlow<GeofenceBoundary?> = graph.geofence.boundary
    val roster: StateFlow<FleetRoster?> = graph.geofence.roster
    val pipelineStats: StateFlow<PipelineStats> = repository.pipelineStats
    val geofenceStates: StateFlow<Map<Long, NodeGeofenceState>> = graph.geofence.nodeStates
    val enduranceStates: StateFlow<Map<Long, FlightEnduranceState>> = graph.geofence.enduranceStates
    val activeFans: StateFlow<Map<Long, PredictiveFan>> = graph.geofence.activeFans

    val geofenceAlertsEnabled: StateFlow<Boolean> = graph.settings.geofenceAlertsEnabled
    val geofenceBufferMeters: StateFlow<Int> = graph.settings.geofenceBufferMeters
    val defaultEnduranceMinutes: StateFlow<Int> = graph.settings.defaultEnduranceMinutes
    val glideBufferMeters: StateFlow<Int> = graph.settings.glideBufferMeters
    val takeoffSpeedMps: StateFlow<Int> = graph.settings.takeoffSpeedMps
    val skipNodeDb: StateFlow<Boolean> = graph.settings.skipNodeDb
    val autoShowTrails: StateFlow<Boolean> = graph.settings.autoShowTrails

    /** Every known node, also those not heard for 24 h (names for old conversations). */
    val allNodes: StateFlow<List<MeshNode>> = repository.nodes

    val uiState: StateFlow<UiState> = combine(
        combine(environment, client.status, client.radios, repository.activeNodes, filterByService) { env, status, radios, nodes, filter ->
            UiState(env, status, radios, nodes, filter)
        },
        osmAnd.status,
        client.activeRadio,
        // All known nodes (for the hidden count), the update-check switch and pins.
        combine(repository.nodes, graph.settings.checkForUpdates, graph.pins.pins, graph.store.sizeBytes, graph.settings.themeMode, ::Extras),
        combine(
            graph.settings.silenceAlertMinutes,
            graph.settings.trailMinutes,
            graph.settings.showOwnRadioOnMap,
            graph.settings.usePhoneGps,
            graph.phoneGps.status,
            ::Prefs,
        ),
    ) { state, osmAndStatus, activeRadio, (all, checkForUpdates, pins, savedBytes, themeMode), (silenceMinutes, trailMinutes, showOwnRadio, usePhoneGps, phoneGps) ->
        val allCount = all.size
        state.copy(
            checkForUpdates = checkForUpdates,
            pins = pins,
            savedDataBytes = savedBytes,
            themeMode = themeMode,
            trailMinutes = trailMinutes,
            showOwnRadioOnMap = showOwnRadio,
            usePhoneGps = usePhoneGps,
            phoneGps = phoneGps,
            osmAnd = osmAndStatus,
            hiddenNodeCount = allCount - state.nodes.size,
            silenceAlertMinutes = silenceMinutes,
            // Offer a one-tap reconnect to the last radio when idle.
            savedRadio = if (activeRadio == null) client.savedRadio else null,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UiState())

    /** On app start: reconnect to the last radio unless the user disconnected it explicitly. */
    fun autoConnect() {
        refreshEnvironment()
        if (environment.value.allPermissionsGranted && client.isBluetoothEnabled()) client.connectSavedIfWanted()
    }

    /** Re-read permission / adapter state; called on resume and after the permission dialog. */
    fun refreshEnvironment() {
        val app = getApplication<Application>()
        graph.phoneGps.refreshPermission()
        environment.value = EnvironmentState(
            permissions = BluetoothPermissions.status(app),
            optionalPermissions = BluetoothPermissions.optionalStatus(app),
            bluetoothOn = client.isBluetoothEnabled(),
            locationServicesOn = if (BluetoothPermissions.needsLocationServices) {
                BluetoothPermissions.locationServicesEnabled(app)
            } else {
                null
            },
        )
    }

    fun setFilterByService(enabled: Boolean) {
        filterByService.value = enabled
    }

    fun startScan() {
        refreshEnvironment()
        if (environment.value.allPermissionsGranted) client.startScan(filterByService.value)
    }

    fun stopScan() = client.stopScan()

    fun connect(radio: DiscoveredRadio) {
        refreshEnvironment()
        if (environment.value.allPermissionsGranted) client.connect(radio)
    }

    fun disconnect() = client.disconnect()

    fun setOsmAndEnabled(enabled: Boolean) {
        graph.settings.osmAndEnabled = enabled
        if (enabled) osmAnd.enable() else osmAnd.disable()
    }

    fun showOnOsmAnd(node: MeshNode) = osmAnd.showOnMap(node)

    fun setSilenceAlertMinutes(minutes: Int) = graph.settings.setSilenceAlertMinutes(minutes)

    fun setTrailMinutes(minutes: Int) = graph.settings.setTrailMinutes(minutes)

    fun setAutoShowTrails(enabled: Boolean) = graph.settings.setAutoShowTrails(enabled)

    fun resetAllTrails() = graph.trails.reset(null)

    fun setShowOwnRadioOnMap(show: Boolean) = graph.settings.setShowOwnRadioOnMap(show)

    /** Turning it on needs the location permission first; MainActivity asks for it. */
    fun setUsePhoneGps(enabled: Boolean) = graph.settings.setUsePhoneGps(enabled)

    fun showPin(pin: Pin) = osmAnd.showPin(pin)

    fun removePin(pin: Pin) = graph.pins.remove(pin.id)

    fun clearPins() = graph.pins.clear()

    /** Returns null when the message was handed to the radio, or why it wasn't. */
    fun sendChat(thread: ChatThread, text: String): String? = graph.chat.send(thread, text)

    fun setChatOnScreen(thread: ChatThread?) = graph.chat.setOpenThread(thread)

    fun deleteChat(thread: ChatThread) = graph.chat.deleteThread(thread)

    /** Deletes saved trails, pins and messages; trails restart from everyone's current position. */
    fun clearSavedData() {
        graph.trails.clearSaved()
        graph.pins.clear()
        graph.chat.clear()
    }

    fun setThemeMode(mode: ThemeMode) = graph.settings.setThemeMode(mode)

    fun setCheckForUpdates(enabled: Boolean) = graph.settings.setCheckForUpdates(enabled)

    fun loadGeofenceGpx(gpxText: String, fallbackName: String): Result<GeofenceBoundary> =
        graph.geofence.loadBoundaryFromGpx(gpxText, fallbackName)

    fun setCircleGeofence(name: String, lat: Double, lon: Double, radiusMeters: Double) =
        graph.geofence.setCircleBoundary(name, LatLon(lat, lon), radiusMeters)

    fun setSquareGeofence(name: String, lat: Double, lon: Double, halfSideMeters: Double) =
        graph.geofence.setSquareBoundary(name, LatLon(lat, lon), halfSideMeters)

    fun clearGeofence() = graph.geofence.clearBoundary()

    fun lockActiveFleet(): Result<FleetRoster> = graph.geofence.lockActiveFleet()

    fun loadRosterCsv(csvText: String): Result<FleetRoster> = graph.geofence.loadRosterFromCsv(csvText)

    fun clearRoster() = graph.geofence.clearRoster()

    fun exportMeasuredCsv(): String = graph.geofence.exportMeasuredCsv()

    fun exportMeasuredGpx(): String = graph.geofence.exportMeasuredGpx()

    fun setGeofenceAlertsEnabled(enabled: Boolean) = graph.settings.setGeofenceAlertsEnabled(enabled)

    fun setGeofenceBufferMeters(meters: Int) = graph.settings.setGeofenceBufferMeters(meters)

    fun setDefaultEnduranceMinutes(minutes: Int) = graph.settings.setDefaultEnduranceMinutes(minutes)

    fun setGlideBufferMeters(meters: Int) = graph.settings.setGlideBufferMeters(meters)

    fun setTakeoffSpeedMps(speedMps: Int) = graph.settings.setTakeoffSpeedMps(speedMps)

    fun setSkipNodeDb(skip: Boolean) = graph.settings.setSkipNodeDb(skip)

    fun launchTag(nodeId: Long) = graph.geofence.launchTag(nodeId)

    fun resetTagTimer(nodeId: Long) = graph.geofence.resetTagTimer(nodeId)

    // ── BH-03 Flight log integration hooks for the future Flights screen ──
    fun activateFlightWave(config: WaveActivationConfig, confirmAuthority: Boolean = false): CompletableFuture<FlightControllerState> =
        graph.flightController.activateWave(config, confirmAuthority)


    fun confirmFlightAuthority(
        uncertain: Boolean,
        operatorId: String? = null,
        role: StationRole? = null,
        term: String? = null,
    ) = graph.flightController.confirmAuthority(uncertain, operatorId, role, term)

    fun flightNowUtcMs(): Long = graph.flightController.calibratedClock.nowUtcMs()

    /** Builds a live, thread-safe [FlightsDisplay] directly from current process state and calibrated clock. */
    fun currentFlightsDisplay(): FlightsDisplay = FlightsDisplayMapper.map(
        controller = flightState.value,
        nowUtcMs = flightNowUtcMs(),
        adapter = flightsAdapterState.value,
        discoveredNodes = allNodes.value,
    )

    fun existingFlightWaveKeys(): Set<String> = graph.flightWaveRegistry.listExistingWaveKeys()

    fun dispatchFlightIntent(intent: FlightIntent): CompletableFuture<ActionResult?> =
        graph.flightsAdapter.dispatch(intent)

    fun setFlightNotificationsEnabled(enabled: Boolean) =
        graph.flightController.updateNotificationsEnabled(enabled)

    fun queueFlightDeepLink(target: FlightNotificationTarget) {
        _pendingFlightDeepLink.value = target
    }

    fun consumeFlightDeepLink() {
        _pendingFlightDeepLink.value = null
    }

    fun replaceFlightReceiver(binding: ReceiverBinding, operatorId: String, reason: String): CompletableFuture<Boolean> =
        graph.flightController.replaceExpectedReceiver(binding, operatorId, reason)

    fun updateFlightBoundary(boundary: GeofenceBoundary?, boundaryId: String? = boundary?.name, boundaryDigest: String? = null) =
        graph.flightController.updateBoundary(boundary, boundaryId, boundaryDigest)

    fun updateFlightAgreement(lastVerifiedRevision: String?, lastVerifiedAtUtc: Long?, currentAgreementKnown: Boolean, mismatchDetail: String? = null) =
        graph.flightController.updateAgreement(lastVerifiedRevision, lastVerifiedAtUtc, currentAgreementKnown, mismatchDetail)

    fun recordFlightAlertVisible(incidentKey: String, visibleAtUtc: Long, source: String) =
        graph.flightController.recordAlertVisible(incidentKey, visibleAtUtc, source)

    fun calibrateFlightClock(referenceUtcMs: Long, uncertaintyMs: Long = 0L) =
        graph.flightController.calibrateClock(referenceUtcMs, uncertaintyMs)

    fun flushFlightJournal(): CompletableFuture<Boolean> = graph.flightController.flushNow()

    fun deactivateFlightWave() = graph.flightController.deactivateWave()
}
