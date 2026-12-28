package com.meshand.app

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import com.meshand.app.data.alerts.SilenceAlertMonitor
import com.meshand.app.data.flight.AndroidWarningPresenter
import com.meshand.app.data.flight.CalibratedClock
import com.meshand.app.data.flight.ExecutorDeadlineScheduler
import com.meshand.app.data.flight.FilePendingActionStore
import com.meshand.app.data.flight.FileWaveConfigStore
import com.meshand.app.data.flight.FileWaveRegistry
import com.meshand.app.data.flight.FlightJournalFactory
import com.meshand.app.data.flight.FlightLogController
import com.meshand.app.data.flight.FlightLogger
import com.meshand.app.data.flight.FlightsLiveAdapter
import com.meshand.app.data.flight.RadioIngressDispatcher
import com.meshand.app.data.flight.SystemFlightClock
import com.meshand.app.data.flight.WaveLifecycleState
import com.meshand.app.data.geofence.GeofenceMonitor
import com.meshand.app.data.meshtastic.MeshtasticClient
import com.meshand.app.data.osmand.OsmAndBridge
import com.meshand.app.data.phonegps.PhoneGpsFeeder
import com.meshand.app.data.repository.ChatRepository
import com.meshand.app.data.repository.NodeRepository
import com.meshand.app.data.repository.PinRepository
import com.meshand.app.data.repository.RadioInfoRepository
import com.meshand.app.data.repository.TrailRecorder
import com.meshand.app.data.settings.AppSettings
import com.meshand.app.data.storage.LocalStore
import com.meshand.app.data.update.UpdateChecker
import com.meshand.app.domain.flightlog.FileFlightCheckpointStore
import com.meshand.app.domain.flightlog.FileFlightJournal
import com.meshand.app.service.MeshConnectionService
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Owns the long-lived objects (radio connection, node list, OsmAnd bridge) so they outlive
 * activities. [MeshConnectionService] keeps the process alive while a radio is wanted.
 * Manual wiring on purpose: no DI framework.
 */
class MeshAndApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
    }
}

class AppGraph(app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val settings = AppSettings(app)
    val store = LocalStore(app)
    val client = MeshtasticClient(app, settings)
    val repository = NodeRepository(client, scope, store)
    private val flightLogger = FlightLogger { level, message, error ->
        when (level) {
            'E' -> Log.e("Bloodhound/Flight", message, error)
            'W' -> Log.w("Bloodhound/Flight", message, error)
            'D' -> Log.d("Bloodhound/Flight", message, error)
            else -> Log.i("Bloodhound/Flight", message, error)
        }
    }
    private val flightClock = CalibratedClock(SystemFlightClock)
    val flightWaveRegistry = FileWaveRegistry(File(app.filesDir, "flight_waves"))
    private val pendingActionStore = FilePendingActionStore(File(app.filesDir, "flight_waves"))
    val flightController = FlightLogController(
        clock = SystemFlightClock,
        scheduler = ExecutorDeadlineScheduler(SystemFlightClock, threadName = "BH-FlightState"),
        presenter = AndroidWarningPresenter(app, flightClock, flightLogger),
        journalFactory = FlightJournalFactory { wave, station ->
            val safeStation = station.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val safeWave = wave.replace(Regex("[^A-Za-z0-9._-]"), "_")
            FileFlightJournal(File(app.filesDir, "flight_waves/${safeStation}_${safeWave}"))
        },
        configStore = FileWaveConfigStore(File(app.filesDir, "store/flight_wave_config.dat")),
        logger = flightLogger,
        calibratedClock = flightClock,
        checkpointStoreFactory = { wave, station ->
            val safeStation = station.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val safeWave = wave.replace(Regex("[^A-Za-z0-9._-]"), "_")
            FileFlightCheckpointStore(File(app.filesDir, "flight_waves/${safeStation}_${safeWave}.checkpoint"))
        },
    )
    val flightsAdapter = FlightsLiveAdapter(
        controller = flightController,
        pendingStore = pendingActionStore,
        clock = flightClock,
        pendingIo = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "BH-PendingActionIO").apply { isDaemon = true }
        },
    )
    private val radioIngress = RadioIngressDispatcher(
        source = client,
        flightSink = flightController::onRadioEvent,
    )
    val osmAnd = OsmAndBridge(app)
    val trails = TrailRecorder(repository.nodes, settings.trailMinutes, scope, store)
    val updates = UpdateChecker(settings, scope)
    val pins = PinRepository(app, client, repository.nodes, scope, store, osmAnd::findOsmAndPackage)
    val phoneGps = PhoneGpsFeeder(app, settings, client, scope)
    val chat = ChatRepository(app, client, repository.nodes, scope, store)
    val radioInfo = RadioInfoRepository(client, scope)
    val geofence = GeofenceMonitor(
        app, settings, repository, store, scope,
        isFlightWaveActive = { flightController.isWaveActive },
    )
    private val silenceAlerts = SilenceAlertMonitor(
        app, settings, repository.activeNodes, client.status,
        excludedActiveWaveNodes = { flightController.activeTrackedNodeIds },
    )
    private val clockChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            flightController.onSystemClockChanged()
        }
    }

    init {
        // Wire single-ingress radio callbacks BEFORE restoring or connecting.
        client.rawPacketListener = { packet, receivedAt ->
            repository.ingestLivePacket(packet, receivedAt)
            if (packet.decoded?.portnum == org.meshtastic.proto.PortNum.TEXT_MESSAGE_APP) {
                chat.onPrivateText(packet)
                pins.onPrivateText(packet)
            }
        }
        radioIngress.start()
        ContextCompat.registerReceiver(
            app,
            clockChangeReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        // OsmAnd only gets teammates heard within the last 24 h (plus our own radio).
        scope.launch { repository.activeNodes.collect(osmAnd::updateNodes) }
        scope.launch { trails.trails.collect(osmAnd::updateTrails) }
        scope.launch { settings.autoShowTrails.collect(osmAnd::setAutoShowTrails) }
        scope.launch { settings.showOwnRadioOnMap.collect(osmAnd::setShowOwnRadio) }
        scope.launch { pins.pins.collect(osmAnd::updatePins) }
        scope.launch { radioInfo.info.collect(osmAnd::updateRadioInfo) }
        scope.launch { geofence.boundary.collect(osmAnd::updateGeofenceBoundary) }
        scope.launch { geofence.roster.collect(osmAnd::updateRoster) }
        scope.launch { geofence.activeFans.collect(osmAnd::updateFans) }
        osmAnd.onRemovePin = pins::remove
        silenceAlerts.start(scope)
        geofence.start(scope)
        // Only restores a previously saved wave; never hard-codes an active wave.
        flightController.restoreSavedWaveIfPresent()
        if (settings.osmAndEnabled) osmAnd.enable()

        // Run the foreground service while a radio is wanted OR a flight wave is active.
        scope.launch {
            flightController.state.collect(flightsAdapter::syncWithControllerState)
        }
        scope.launch {
            combine(client.activeRadio, flightController.state) { radio, flight ->
                radio != null || flight.lifecycle != WaveLifecycleState.INACTIVE
            }.distinctUntilChanged().collect { wanted ->
                if (wanted) MeshConnectionService.start(app)
            }
        }
    }
}

val Context.graph: AppGraph get() = (applicationContext as MeshAndApp).graph
