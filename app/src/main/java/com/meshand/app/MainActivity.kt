package com.meshand.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import android.os.Bundle
import androidx.annotation.DrawableRes
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.meshand.app.data.flight.AndroidWarningPresenter
import com.meshand.app.data.flight.WaveLifecycleState
import com.meshand.app.domain.ChatRules
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.geofence.GeofenceZoneState
import com.meshand.app.domain.model.ChatThread
import com.meshand.app.domain.model.ConnectionStatus
import com.meshand.app.domain.model.LatLon
import com.meshand.app.domain.model.OsmAndStatus
import com.meshand.app.domain.model.PhoneGpsStatus
import com.meshand.app.service.MeshConnectionService
import com.meshand.app.ui.chat.ChatListPage
import com.meshand.app.ui.chat.ConversationPage
import com.meshand.app.ui.common.UpdateBanner
import com.meshand.app.ui.connection.ConnectionScreen
import com.meshand.app.ui.flights.FlightNotificationTarget
import com.meshand.app.ui.flights.FlightsLiveHost
import com.meshand.app.ui.nodes.NodesPage
import com.meshand.app.ui.nodes.PinsPage
import com.meshand.app.ui.nodes.StatusPage
import com.meshand.app.ui.settings.SettingsScreen
import com.meshand.app.ui.theme.MeshAndTheme
import com.meshand.app.ui.team.TeamActivity

@OptIn(ExperimentalMaterial3Api::class)
class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    /** Conversation to open, from a message notification or the team list. */
    private var pendingChat by mutableStateOf<String?>(null)
    /** Flight screen trigger from a warning notification tap. */
    private var pendingOpenFlights by mutableStateOf(false)

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            viewModel.refreshEnvironment()
            viewModel.autoConnect()
        }

    private val locationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            viewModel.refreshEnvironment()
            if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
                viewModel.setUsePhoneGps(true)
            } else {
                Toast.makeText(
                    this,
                    "Phone GPS needs precise location. Allow it in Android Settings → Apps → MeshAnd → Permissions.",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }

    private val gpxPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importGeofenceFromUri(uri)
        }

    private val rosterPickerLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importRosterFromUri(uri)
        }

    private val exportGpxLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/gpx+xml")) { uri ->
            if (uri != null) writeExportToUri(uri, viewModel.exportMeasuredGpx(), "GPX")
        }

    private val exportCsvLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
            if (uri != null) writeExportToUri(uri, viewModel.exportMeasuredCsv(), "CSV")
        }

    private fun importRosterFromUri(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() }
                ?: run {
                    Toast.makeText(this, "Could not read selected roster CSV", Toast.LENGTH_LONG).show()
                    return
                }
            viewModel.loadRosterCsv(text).onSuccess { roster ->
                Toast.makeText(
                    this,
                    "Locked roster ${roster.rosterRev} (${roster.entries.size} airframes)",
                    Toast.LENGTH_LONG,
                ).show()
            }.onFailure { err ->
                Toast.makeText(this, err.message ?: "Invalid roster CSV", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Failed to read roster CSV: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun writeExportToUri(uri: Uri, content: String, kind: String) {
        try {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: run {
                Toast.makeText(this, "Could not open export destination", Toast.LENGTH_LONG).show()
                return
            }
            Toast.makeText(this, "Exported measured $kind", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Failed to export $kind: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun importGeofenceFromUri(uri: Uri) {
        try {
            val text = contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() }
                ?: run {
                    Toast.makeText(this, "Could not read selected file", Toast.LENGTH_LONG).show()
                    return
                }
            val displayName = resolveFileName(uri)?.removeSuffix(".gpx")?.ifBlank { null } ?: "Geofence"
            val result = viewModel.loadGeofenceGpx(text, displayName)
            result.onSuccess { boundary ->
                val count = (boundary as? GeofenceBoundary.Polygon)?.vertices?.size ?: 0
                Toast.makeText(this, "Loaded geofence \"${boundary.name}\" ($count vertices)", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                Toast.makeText(this, err.message ?: "Invalid GPX geofence file", Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Failed to read GPX: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun resolveFileName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private var pendingPhoneLocationCallback: ((LatLon?) -> Unit)? = null

    private val geofenceLocationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            viewModel.refreshEnvironment()
            val cb = pendingPhoneLocationCallback
            pendingPhoneLocationCallback = null
            cb?.invoke(readLastKnownPhoneLocation())
        }

    private fun requestPhoneLocationForBoundary(onResult: (LatLon?) -> Unit) {
        val loc = readLastKnownPhoneLocation()
        if (loc != null) {
            onResult(loc)
            return
        }
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (fine || coarse) {
            onResult(null)
            Toast.makeText(this, "No recent phone GPS fix available yet", Toast.LENGTH_SHORT).show()
        } else {
            pendingPhoneLocationCallback = onResult
            geofenceLocationPermissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            )
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun readLastKnownPhoneLocation(): LatLon? {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        val lm = getSystemService(LocationManager::class.java) ?: return null
        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
        )
        var best: Location? = null
        for (provider in providers) {
            val candidate = try {
                lm.getLastKnownLocation(provider)
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } ?: continue
            if (best == null || candidate.time > best.time) best = candidate
        }
        return best?.let { LatLon(it.latitude, it.longitude) }
    }

    /** Switching phone GPS on asks for the location permission first, if needed. */
    private fun setUsePhoneGps(enabled: Boolean) {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!enabled || granted) {
            viewModel.setUsePhoneGps(enabled)
        } else {
            locationPermissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            viewModel.autoConnect()
            pendingChat = intent.getStringExtra(EXTRA_OPEN_CHAT)
            handleFlightIntent(intent)
        }
        setContent {
            MeshAndTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                val update by applicationContext.graph.updates.available.collectAsStateWithLifecycle()
                val radioInfo by applicationContext.graph.radioInfo.info.collectAsStateWithLifecycle()
                val chatMessages by viewModel.chatMessages.collectAsStateWithLifecycle()
                val chatChannels by viewModel.chatChannels.collectAsStateWithLifecycle()
                val chatUnread by viewModel.chatUnread.collectAsStateWithLifecycle()
                val allNodes by viewModel.allNodes.collectAsStateWithLifecycle()
                val geofenceBoundary by viewModel.geofenceBoundary.collectAsStateWithLifecycle()
                val roster by viewModel.roster.collectAsStateWithLifecycle()
                val pipelineStats by viewModel.pipelineStats.collectAsStateWithLifecycle()
                val geofenceStates by viewModel.geofenceStates.collectAsStateWithLifecycle()
                val enduranceStates by viewModel.enduranceStates.collectAsStateWithLifecycle()
                val flightState by viewModel.flightState.collectAsStateWithLifecycle()
                val geofenceAlertsEnabled by viewModel.geofenceAlertsEnabled.collectAsStateWithLifecycle()
                val geofenceBufferMeters by viewModel.geofenceBufferMeters.collectAsStateWithLifecycle()
                val defaultEnduranceMinutes by viewModel.defaultEnduranceMinutes.collectAsStateWithLifecycle()
                val glideBufferMeters by viewModel.glideBufferMeters.collectAsStateWithLifecycle()
                val takeoffSpeedMps by viewModel.takeoffSpeedMps.collectAsStateWithLifecycle()
                val skipNodeDb by viewModel.skipNodeDb.collectAsStateWithLifecycle()
                val autoShowTrails by viewModel.autoShowTrails.collectAsStateWithLifecycle()
                val breachedCount = geofenceStates.values.count { it.zoneState == GeofenceZoneState.OUTSIDE }
                val ownPosition = state.nodes.firstOrNull { it.isOwnNode && it.hasPosition }?.let { LatLon(it.latitude!!, it.longitude!!) }
                var tab by rememberSaveable { mutableStateOf(Tab.Radio) }
                var showFlights by rememberSaveable { mutableStateOf(false) }
                var showWaveManageDialog by remember { mutableStateOf(false) }
                // The open conversation on the Chat tab (ChatThread.key), or null for the list.
                var chatKey by rememberSaveable { mutableStateOf<String?>(null) }
                val chatThread = chatKey?.let(ChatThread::fromKey)
                val inConversation = !showFlights && tab == Tab.Chat && chatThread != null
                var confirmDelete by remember { mutableStateOf(false) }
                LaunchedEffect(pendingChat) {
                    pendingChat?.let {
                        showFlights = false
                        chatKey = it
                        tab = Tab.Chat
                        pendingChat = null
                    }
                }
                LaunchedEffect(pendingOpenFlights) {
                    if (pendingOpenFlights) {
                        showFlights = true
                        tab = Tab.Radio
                        pendingOpenFlights = false
                    }
                }
                // Back from Flights or another page returns to Radio before leaving the app.
                BackHandler(enabled = showFlights) { showFlights = false }
                BackHandler(enabled = !showFlights && tab != Tab.Radio) { tab = Tab.Radio }
                BackHandler(enabled = inConversation) { chatKey = null }
                val openChat = { thread: ChatThread ->
                    chatKey = thread.key
                    tab = Tab.Chat
                }
                val status = state.status
                val connected = status is ConnectionStatus.Connected || status is ConnectionStatus.Reconnecting
                val osmAndShowing = state.osmAnd is OsmAndStatus.Showing
                val openTeam = { startActivity(Intent(this@MainActivity, TeamActivity::class.java)) }
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    topBar = {
                        TopAppBar(
                            title = {
                                Text(
                                    when {
                                        showFlights -> "Flights"
                                        chatThread != null && inConversation -> ChatRules.title(chatThread, chatChannels, allNodes)
                                        tab == Tab.Radio -> "Bloodhound"
                                        else -> tab.label
                                    },
                                    maxLines = 1,
                                )
                            },
                            navigationIcon = {
                                if (showFlights) {
                                    IconButton(onClick = { showFlights = false }) {
                                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "Back to Radio")
                                    }
                                } else if (inConversation) {
                                    IconButton(onClick = { chatKey = null }) {
                                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = "All conversations")
                                    }
                                }
                            },
                            actions = {
                                if (showFlights && flightState.lifecycle != WaveLifecycleState.INACTIVE) {
                                    IconButton(onClick = { showWaveManageDialog = true }) {
                                        Icon(painterResource(R.drawable.ic_settings), contentDescription = "Wave and receiver settings")
                                    }
                                } else if (inConversation && chatMessages.any { it.thread == chatThread }) {
                                    IconButton(onClick = { confirmDelete = true }) {
                                        Icon(painterResource(R.drawable.ic_delete), contentDescription = "Delete conversation")
                                    }
                                } else if (!showFlights && connected) {
                                    IconButton(onClick = openTeam) {
                                        Icon(painterResource(R.drawable.ic_group), contentDescription = "Team list")
                                    }
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                        )
                    },
                    bottomBar = {
                        // A conversation or Flights gets the full height.
                        if (!inConversation && !showFlights) NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest) {
                            Tab.entries.forEach { t ->
                                NavigationBarItem(
                                    selected = tab == t,
                                    onClick = { tab = t },
                                    label = { Text(t.label) },
                                    icon = {
                                        val count = when (t) {
                                            Tab.Pins -> state.pins.size
                                            Tab.Chat -> chatUnread
                                            else -> 0
                                        }
                                        BadgedBox(badge = { if (count > 0) Badge { Text(count.toString()) } }) {
                                            Icon(painterResource(t.icon), contentDescription = null)
                                        }
                                    },
                                )
                            }
                        }
                    },
                ) { padding ->
                    Column(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
                        update?.let {
                            UpdateBanner(
                                update = it,
                                onDownload = { openUrl(it.pageUrl) },
                                onLater = applicationContext.graph.updates::dismiss,
                            )
                        }
                        if (showFlights) {
                            FlightsLiveHost(
                                viewModel = viewModel,
                                radioInfo = radioInfo,
                                showManageDialog = showWaveManageDialog,
                                onDismissManageDialog = { showWaveManageDialog = false },
                                modifier = Modifier.weight(1f),
                            )
                        } else when (tab) {
                            Tab.Radio -> if (connected) {
                                StatusPage(
                                    status = status,
                                    nodes = state.nodes,
                                    osmAnd = state.osmAnd,
                                    pinCount = state.pins.size,
                                    phoneGps = state.phoneGps,
                                    radioInfo = radioInfo,
                                    onUsePhoneGpsChange = ::setUsePhoneGps,
                                    onDisconnect = viewModel::disconnect,
                                    onOsmAndEnabledChange = viewModel::setOsmAndEnabled,
                                    onOpenTeam = openTeam,
                                    onOpenNodes = { tab = Tab.Nodes },
                                    onOpenPins = { tab = Tab.Pins },
                                    geofenceBoundary = geofenceBoundary,
                                    breachedCount = breachedCount,
                                    roster = roster,
                                    pipelineStats = pipelineStats,
                                    onLockFleet = {
                                        viewModel.lockActiveFleet().onSuccess { locked ->
                                            Toast.makeText(
                                                this@MainActivity,
                                                "ARMED ${locked.rosterRev} (${locked.entries.size} tags)",
                                                Toast.LENGTH_LONG,
                                            ).show()
                                        }.onFailure { err ->
                                            Toast.makeText(
                                                this@MainActivity,
                                                err.message ?: "Could not lock fleet",
                                                Toast.LENGTH_LONG,
                                            ).show()
                                        }
                                    },
                                    onClearRoster = viewModel::clearRoster,
                                    flightState = flightState,
                                    onOpenFlights = { showFlights = true },
                                )
                            } else {
                                ConnectionScreen(
                                    state = state,
                                    onRequestPermissions = {
                                        permissionLauncher.launch(
                                            (BluetoothPermissions.required + BluetoothPermissions.optional).toTypedArray(),
                                        )
                                    },
                                    onStartScan = viewModel::startScan,
                                    onStopScan = viewModel::stopScan,
                                    onFilterChange = viewModel::setFilterByService,
                                    onConnect = viewModel::connect,
                                    onCancel = viewModel::disconnect,
                                    skipNodeDb = skipNodeDb,
                                    onSkipNodeDbChange = viewModel::setSkipNodeDb,
                                    flightState = flightState,
                                    onOpenFlights = { showFlights = true },
                                )
                            }
                            Tab.Nodes -> NodesPage(
                                nodes = state.nodes,
                                hiddenNodeCount = state.hiddenNodeCount,
                                osmAndShowing = osmAndShowing,
                                onShowOnOsmAnd = viewModel::showOnOsmAnd,
                                onMessage = { openChat(ChatThread.Direct(it.id)) },
                                geofenceStates = geofenceStates,
                                enduranceStates = enduranceStates,
                                onLaunchTag = viewModel::launchTag,
                                onResetTagTimer = viewModel::resetTagTimer,
                            )
                            Tab.Chat -> if (chatThread == null) {
                                ChatListPage(
                                    conversations = ChatRules.conversations(chatMessages, chatChannels, allNodes),
                                    onOpen = openChat,
                                )
                            } else {
                                // Each conversation keeps its own draft.
                                key(chatThread.key) {
                                    ConversationPage(
                                        thread = chatThread,
                                        messages = chatMessages.filter { it.thread == chatThread },
                                        nodes = allNodes,
                                        connected = status is ConnectionStatus.Connected,
                                        onVisible = viewModel::setChatOnScreen,
                                        onSend = { viewModel.sendChat(chatThread, it) },
                                    )
                                }
                            }
                            Tab.Pins -> PinsPage(
                                pins = state.pins,
                                nodes = state.nodes,
                                osmAndShowing = osmAndShowing,
                                onShow = viewModel::showPin,
                                onRemove = viewModel::removePin,
                                onClear = viewModel::clearPins,
                            )
                            Tab.Settings -> SettingsScreen(
                                themeMode = state.themeMode,
                                onThemeModeChange = viewModel::setThemeMode,
                                showOwnRadioOnMap = state.showOwnRadioOnMap,
                                onShowOwnRadioChange = viewModel::setShowOwnRadioOnMap,
                                usePhoneGps = state.usePhoneGps,
                                onUsePhoneGpsChange = ::setUsePhoneGps,
                                silenceAlertMinutes = state.silenceAlertMinutes,
                                onSilenceAlertMinutesChange = viewModel::setSilenceAlertMinutes,
                                trailMinutes = state.trailMinutes,
                                onTrailMinutesChange = viewModel::setTrailMinutes,
                                autoShowTrails = autoShowTrails,
                                onAutoShowTrailsChange = viewModel::setAutoShowTrails,
                                onResetTrails = viewModel::resetAllTrails,
                                savedDataBytes = state.savedDataBytes,
                                onClearSavedData = viewModel::clearSavedData,
                                checkForUpdates = state.checkForUpdates,
                                onCheckForUpdatesChange = viewModel::setCheckForUpdates,
                                geofenceBoundary = geofenceBoundary,
                                ownPosition = ownPosition,
                                geofenceAlertsEnabled = geofenceAlertsEnabled,
                                onGeofenceAlertsEnabledChange = viewModel::setGeofenceAlertsEnabled,
                                geofenceBufferMeters = geofenceBufferMeters,
                                onGeofenceBufferMetersChange = viewModel::setGeofenceBufferMeters,
                                defaultEnduranceMinutes = defaultEnduranceMinutes,
                                onDefaultEnduranceMinutesChange = viewModel::setDefaultEnduranceMinutes,
                                glideBufferMeters = glideBufferMeters,
                                onGlideBufferMetersChange = viewModel::setGlideBufferMeters,
                                takeoffSpeedMps = takeoffSpeedMps,
                                onTakeoffSpeedMpsChange = viewModel::setTakeoffSpeedMps,
                                onLoadGeofenceGpx = { gpxPickerLauncher.launch(arrayOf("*/*")) },
                                onRequestPhoneLocation = ::requestPhoneLocationForBoundary,
                                onSetCircleGeofence = viewModel::setCircleGeofence,
                                onSetSquareGeofence = viewModel::setSquareGeofence,
                                onClearGeofence = viewModel::clearGeofence,
                                roster = roster,
                                onLoadRosterCsv = { rosterPickerLauncher.launch(arrayOf("*/*")) },
                                onClearRoster = viewModel::clearRoster,
                                onExportMeasuredGpx = { exportGpxLauncher.launch("bloodhound_measured.gpx") },
                                onExportMeasuredCsv = { exportCsvLauncher.launch("bloodhound_measured.csv") },
                            )
                        }
                    }
                }
                if (confirmDelete && chatThread != null) {
                    AlertDialog(
                        onDismissRequest = { confirmDelete = false },
                        title = { Text("Delete this conversation?") },
                        text = { Text("Its messages are deleted from this phone. Others keep theirs.") },
                        confirmButton = {
                            TextButton(onClick = {
                                confirmDelete = false
                                viewModel.deleteChat(chatThread)
                                chatKey = null
                            }) { Text("Delete") }
                        },
                        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(EXTRA_OPEN_CHAT)?.let { pendingChat = it }
        handleFlightIntent(intent)
    }

    private fun handleFlightIntent(intent: Intent) {
        if (!intent.getBooleanExtra(AndroidWarningPresenter.EXTRA_OPEN_FLIGHTS, false)) return
        val waveId = intent.getStringExtra(AndroidWarningPresenter.EXTRA_FLIGHT_WAVE_ID).orEmpty()
        val stationId = intent.getStringExtra(AndroidWarningPresenter.EXTRA_FLIGHT_STATION_ID).orEmpty()
        if (waveId.isNotBlank() && stationId.isNotBlank()) {
            viewModel.queueFlightDeepLink(
                FlightNotificationTarget(
                    waveId = waveId,
                    stationId = stationId,
                    incidentKey = intent.getStringExtra(AndroidWarningPresenter.EXTRA_FLIGHT_INCIDENT_KEY),
                    nodeId = intent.getStringExtra(AndroidWarningPresenter.EXTRA_FLIGHT_NODE_ID),
                    flightId = intent.getStringExtra(AndroidWarningPresenter.EXTRA_FLIGHT_ID),
                    isGroupSummary = intent.getBooleanExtra(AndroidWarningPresenter.EXTRA_FLIGHT_GROUP_SUMMARY, false),
                ),
            )
        }
        pendingOpenFlights = true
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshEnvironment()
        applicationContext.graph.updates.checkIfDue()
        // Android refused location in the background; now that we're in front, the service can retry.
        if (applicationContext.graph.phoneGps.status.value == PhoneGpsStatus.NeedsApp) MeshConnectionService.start(this)
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        /** Intent extra: a ChatThread.key to open on the Chat tab. */
        const val EXTRA_OPEN_CHAT = "com.meshand.app.OPEN_CHAT"
    }
}

/** Bottom-bar pages of the main screen. */
private enum class Tab(val label: String, @param:DrawableRes val icon: Int) {
    Radio("Radio", R.drawable.ic_stat_mesh),
    Nodes("Nodes", R.drawable.ic_list),
    Pins("Pins", R.drawable.ic_pin),
    Chat("Chat", R.drawable.ic_chat),
    Settings("Settings", R.drawable.ic_settings),
}
