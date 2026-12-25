package com.meshand.app.data.geofence

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.meshand.app.R
import com.meshand.app.data.repository.NodeRepository
import com.meshand.app.data.settings.AppSettings
import com.meshand.app.data.storage.LocalStore
import com.meshand.app.data.storage.StoreCodec
import com.meshand.app.domain.Geo
import com.meshand.app.domain.NodeColors
import com.meshand.app.domain.geofence.BreachEvent
import com.meshand.app.domain.geofence.FanConfig
import com.meshand.app.domain.geofence.FleetExporter
import com.meshand.app.domain.geofence.FleetRoster
import com.meshand.app.domain.geofence.FlightEnduranceState
import com.meshand.app.domain.geofence.FlightEnduranceTracker
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.geofence.GeofenceConfig
import com.meshand.app.domain.geofence.GeofenceGpxParser
import com.meshand.app.domain.geofence.GeofenceManager
import com.meshand.app.domain.geofence.GeofenceZoneState
import com.meshand.app.domain.geofence.NodeGeofenceState
import com.meshand.app.domain.geofence.PredictiveFan
import com.meshand.app.domain.geofence.PredictiveFanEngine
import com.meshand.app.domain.model.LatLon
import com.meshand.app.ui.team.TeamActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val TAG = "MeshAnd/Geofence"

/**
 * Coordinates geofence containment checks, flight endurance timers, predictive ToF search fans,
 * boundary persistence, and high-priority breach notifications.
 */
class GeofenceMonitor(
    context: Context,
    private val settings: AppSettings,
    private val repository: NodeRepository,
    private val store: LocalStore,
    private val scope: CoroutineScope,
    private val isFlightWaveActive: () -> Boolean = { false },
) {
    private val appContext = context.applicationContext
    private val manager = GeofenceManager()
    private val endurance = FlightEnduranceTracker()
    private var fanConfig = FanConfig()
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

    private val _boundary = MutableStateFlow<GeofenceBoundary?>(null)
    val boundary: StateFlow<GeofenceBoundary?> = _boundary.asStateFlow()

    private val _roster = MutableStateFlow<FleetRoster?>(null)
    val roster: StateFlow<FleetRoster?> = _roster.asStateFlow()

    private val _nodeStates = MutableStateFlow<Map<Long, NodeGeofenceState>>(emptyMap())
    val nodeStates: StateFlow<Map<Long, NodeGeofenceState>> = _nodeStates.asStateFlow()

    private val _enduranceStates = MutableStateFlow<Map<Long, FlightEnduranceState>>(emptyMap())
    val enduranceStates: StateFlow<Map<Long, FlightEnduranceState>> = _enduranceStates.asStateFlow()

    private val _activeFans = MutableStateFlow<Map<Long, PredictiveFan>>(emptyMap())
    val activeFans: StateFlow<Map<Long, PredictiveFan>> = _activeFans.asStateFlow()

    fun start(scope: CoroutineScope = this.scope) {
        NotificationManagerCompat.from(appContext).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
                .setName("Geofence breach alerts")
                .setDescription("Alerts when a tracked tag exits the loaded geofence boundary")
                .setVibrationEnabled(true)
                .build(),
        )

        // Sync settings into domain models.
        scope.launch {
            settings.geofenceAlertsEnabled.collect {
                manager.updateConfig(manager.config.copy(alertsEnabled = it))
            }
        }
        scope.launch {
            settings.geofenceBufferMeters.collect {
                manager.updateConfig(manager.config.copy(bufferMarginMeters = it.toDouble()))
            }
        }
        scope.launch {
            settings.defaultEnduranceMinutes.collect {
                endurance.defaultEnduranceSeconds = it.toLong() * 60L
                refreshDerived(Instant.now())
            }
        }
        scope.launch {
            settings.glideBufferMeters.collect {
                fanConfig = fanConfig.copy(glideBufferMeters = it.toDouble())
                refreshDerived(Instant.now())
            }
        }
        scope.launch {
            settings.takeoffSpeedMps.collect {
                endurance.takeoffSpeedThresholdMps = it.toDouble()
            }
        }

        // Restore persisted boundary, roster, and active launch timers!
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                store.read(LocalStore.GEOFENCE_FILE)?.let(StoreCodec::decodeGeofence)
            }
            if (saved != null && _boundary.value == null) {
                applyBoundary(saved, persist = false)
            }
            val savedRoster = withContext(Dispatchers.IO) {
                store.read(LocalStore.ROSTER_FILE)?.let { FleetRoster.parseCsv(it).getOrNull() }
            }
            if (savedRoster != null && _roster.value == null) {
                _roster.value = savedRoster
                Log.i(TAG, "Restored fleet roster rev=${savedRoster.rosterRev} (${savedRoster.entries.size} entries)")
            }
            val savedTimers = withContext(Dispatchers.IO) {
                store.read(LocalStore.LAUNCH_TIMERS_FILE)?.let(StoreCodec::decodeLaunchTimers).orEmpty()
            }
            if (savedTimers.isNotEmpty()) {
                endurance.restoreLaunchTimers(savedTimers)
                Log.i(TAG, "Restored ${savedTimers.size} active flight launch timer(s)")
                refreshDerived(Instant.now())
            }
        }

        // Evaluate every incoming live position fix (excluding our own base station radio).
        scope.launch {
            repository.positionFixes.collect { fix ->
                if (fix.nodeId == repository.ownNodeId.value) return@collect
                val activeRoster = _roster.value
                if (activeRoster != null) {
                    val rxEntry = activeRoster.activeAssignmentForNode(fix.nodeId, fix.receivedAt)
                    val fixOk = fix.fixTime == null || rxEntry?.isActiveAt(fix.fixTime) == true
                    if (rxEntry == null || !fixOk) {
                        // Ignore unissued/superseded/pre-assignment fixes for geofence/timer state (already journaled in NodeRepository).
                        return@collect
                    }
                }
                if (endurance.onFix(fix)) {
                    persistLaunchTimers()
                }
                val result = manager.onFix(fix)
                if (result != null) {
                    val suppressLegacy = isFlightWaveActive()
                    if (!suppressLegacy && result.breachEvent != null && settings.geofenceAlertsEnabled.value) {
                        notifyBreach(result.breachEvent, pending = false)
                    } else if (!suppressLegacy && result.pendingOutsideEvent != null && settings.geofenceAlertsEnabled.value) {
                        notifyBreach(result.pendingOutsideEvent, pending = true)
                    }
                    if (result.returnedInside) {
                        Log.i(TAG, "Tag !%08x returned inside geofence".format(fix.nodeId))
                    }
                }
                refreshDerived(Instant.now())
            }
        }

        // Periodic 30 s tick so NOW advances and MAX freezes at T_rem == 0 even during packet dropouts.
        scope.launch {
            while (true) {
                delay(TICK_INTERVAL_MS)
                refreshDerived(Instant.now())
            }
        }
    }

    fun loadBoundaryFromGpx(gpxText: String, fallbackName: String): Result<GeofenceBoundary> =
        GeofenceGpxParser.parse(gpxText, fallbackName).onSuccess { polygon ->
            applyBoundary(polygon, persist = true)
        }

    fun setCircleBoundary(name: String, center: LatLon, radiusMeters: Double) {
        val cleanName = name.trim().ifEmpty { "Circle (${Geo.formatDistance(radiusMeters)})" }
        applyBoundary(GeofenceBoundary.Circle(cleanName, center, radiusMeters), persist = true)
    }

    fun setSquareBoundary(name: String, center: LatLon, halfSideMeters: Double) {
        val cleanName = name.trim().ifEmpty { "Square (${Geo.formatDistance(halfSideMeters * 2.0)})" }
        applyBoundary(GeofenceBoundary.Polygon(cleanName, Geo.squarePolygon(center, halfSideMeters)), persist = true)
    }

    fun clearBoundary() {
        applyBoundary(null, persist = true)
    }

    fun loadRosterFromCsv(csvText: String): Result<FleetRoster> =
        FleetRoster.parseCsv(csvText).onSuccess { parsed ->
            _roster.value = parsed
            scope.launch(Dispatchers.IO) {
                store.write(LocalStore.ROSTER_FILE, csvText)
            }
            Log.i(TAG, "Fleet roster loaded: rev=${parsed.rosterRev} (${parsed.entries.size} entries)")
        }

    fun lockActiveFleet(now: Instant = Instant.now()): Result<FleetRoster> =
        FleetRoster.fromLiveTags(repository.nodes.value, now).onSuccess { locked ->
            _roster.value = locked
            val csvText = locked.toCsv()
            scope.launch(Dispatchers.IO) {
                store.write(LocalStore.ROSTER_FILE, csvText)
            }
            Log.i(TAG, "Fleet locked from live tags: rev=${locked.rosterRev} (${locked.entries.size} tags)")
        }

    fun clearRoster() {
        _roster.value = null
        scope.launch(Dispatchers.IO) { store.delete(LocalStore.ROSTER_FILE) }
    }

    fun exportMeasuredCsv(now: Instant = Instant.now()): String =
        FleetExporter.buildMeasuredCsv(repository.nodes.value, _roster.value, now)

    fun exportMeasuredGpx(now: Instant = Instant.now()): String =
        FleetExporter.buildMeasuredGpx(repository.nodes.value, _roster.value, now)

    fun launchTag(nodeId: Long) {
        endurance.manualLaunch(nodeId, Instant.now())
        persistLaunchTimers()
        refreshDerived(Instant.now())
    }

    fun resetTagTimer(nodeId: Long) {
        endurance.resetTimer(nodeId)
        persistLaunchTimers()
        refreshDerived(Instant.now())
    }

    private fun persistLaunchTimers() {
        val snapshot = endurance.exportLaunchTimers()
        scope.launch(Dispatchers.IO) {
            store.write(LocalStore.LAUNCH_TIMERS_FILE, StoreCodec.encodeLaunchTimers(snapshot))
        }
    }

    private fun applyBoundary(newBoundary: GeofenceBoundary?, persist: Boolean) {
        manager.setBoundary(newBoundary)
        _boundary.value = newBoundary
        refreshDerived(Instant.now())
        if (persist) {
            scope.launch(Dispatchers.IO) {
                if (newBoundary == null) {
                    store.delete(LocalStore.GEOFENCE_FILE)
                } else {
                    store.write(LocalStore.GEOFENCE_FILE, StoreCodec.encodeGeofence(newBoundary))
                }
            }
        }
        Log.i(TAG, "Geofence boundary updated: ${newBoundary?.name ?: "cleared"}")
    }

    private fun refreshDerived(now: Instant) {
        val states = manager.snapshot()
        _nodeStates.value = states

        val trackedIds = HashSet<Long>().apply {
            addAll(endurance.trackedNodeIds())
            addAll(states.keys)
            addAll(repository.nodes.value.map { it.id })
        }
        _enduranceStates.value = trackedIds.associateWith { endurance.stateOf(it, now) }

        val fans = LinkedHashMap<Long, PredictiveFan>()
        for ((nodeId, state) in states) {
            if (state.zoneState == GeofenceZoneState.OUTSIDE) {
                val fan = PredictiveFanEngine.compute(nodeId, state.outsideFixes, endurance, now, fanConfig)
                if (fan != null) {
                    fans[nodeId] = fan
                }
            }
        }
        _activeFans.value = fans
    }

    private fun notifyBreach(event: BreachEvent, pending: Boolean) {
        val managerCompat = NotificationManagerCompat.from(appContext)
        if (!managerCompat.areNotificationsEnabled()) {
            Log.w(TAG, "Notifications disabled; cannot post geofence breach for !%08x".format(event.nodeId))
            return
        }
        val node = repository.nodes.value.firstOrNull { it.id == event.nodeId }
        val callsign = node?.longName ?: node?.shortName ?: "!%08x".format(event.nodeId)
        val color = node?.let(NodeColors::colorFor) ?: NodeColors.colorForId(event.nodeId)
        val eventTime = (event.fix.fixTime ?: event.fix.receivedAt).atZone(ZoneId.systemDefault()).format(timeFormat)
        val detail = buildString {
            append(if (pending) "1st outside fix (pending confirm) at " else "Exited at ").append(eventTime)
            append(" · ").append(Geo.formatDistance(event.distanceOutsideMeters)).append(" outside")
            if (event.bearingDegrees != null) {
                append(" · ").append(Geo.formatBearing(event.bearingDegrees))
            }
            if (event.speedMps != null) {
                append(String.format(Locale.US, " @ %.1f m/s", event.speedMps))
            }
        }
        val title = if (pending) "Pending outside: $callsign" else "Geofence breach: $callsign"
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mesh)
            .setColor(color)
            .setContentTitle(title)
            .setContentText(detail)
            .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(
                PendingIntent.getActivity(
                    appContext, 3,
                    Intent(appContext, TeamActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()
        try {
            managerCompat.notify(NOTIFICATION_ID_BASE + (event.nodeId % 100_000).toInt(), notification)
            Log.i(TAG, "Geofence breach notification posted for $callsign ($detail)")
        } catch (e: SecurityException) {
            Log.w(TAG, "Notification permission missing", e)
        }
    }

    private companion object {
        const val CHANNEL_ID = "geofence_alerts"
        const val NOTIFICATION_ID_BASE = 200_000
        const val TICK_INTERVAL_MS = 30_000L
    }
}
