package com.meshand.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import com.meshand.app.BuildConfig
import com.meshand.app.data.settings.AppSettings
import com.meshand.app.data.settings.ThemeMode
import com.meshand.app.domain.Geo
import com.meshand.app.domain.geofence.FleetRoster
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.model.LatLon
import com.meshand.app.ui.common.ChoiceRow
import com.meshand.app.ui.common.HintText
import com.meshand.app.ui.common.SectionCard
import com.meshand.app.ui.common.SwitchRow
import java.util.Locale

@Composable
fun SettingsScreen(
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    showOwnRadioOnMap: Boolean,
    onShowOwnRadioChange: (Boolean) -> Unit,
    usePhoneGps: Boolean,
    onUsePhoneGpsChange: (Boolean) -> Unit,
    silenceAlertMinutes: Int,
    onSilenceAlertMinutesChange: (Int) -> Unit,
    trailMinutes: Int,
    onTrailMinutesChange: (Int) -> Unit,
    autoShowTrails: Boolean,
    onAutoShowTrailsChange: (Boolean) -> Unit,
    onResetTrails: () -> Unit,
    savedDataBytes: Long,
    onClearSavedData: () -> Unit,
    checkForUpdates: Boolean,
    onCheckForUpdatesChange: (Boolean) -> Unit,
    geofenceBoundary: GeofenceBoundary?,
    ownPosition: LatLon?,
    geofenceAlertsEnabled: Boolean,
    onGeofenceAlertsEnabledChange: (Boolean) -> Unit,
    geofenceBufferMeters: Int,
    onGeofenceBufferMetersChange: (Int) -> Unit,
    defaultEnduranceMinutes: Int,
    onDefaultEnduranceMinutesChange: (Int) -> Unit,
    glideBufferMeters: Int,
    onGlideBufferMetersChange: (Int) -> Unit,
    takeoffSpeedMps: Int,
    onTakeoffSpeedMpsChange: (Int) -> Unit,
    onLoadGeofenceGpx: () -> Unit,
    onRequestPhoneLocation: ((LatLon?) -> Unit) -> Unit,
    onSetCircleGeofence: (name: String, lat: Double, lon: Double, radiusMeters: Double) -> Unit,
    onSetSquareGeofence: (name: String, lat: Double, lon: Double, halfSideMeters: Double) -> Unit,
    onClearGeofence: () -> Unit,
    roster: FleetRoster? = null,
    onLoadRosterCsv: () -> Unit = {},
    onClearRoster: () -> Unit = {},
    onExportMeasuredGpx: () -> Unit = {},
    onExportMeasuredCsv: () -> Unit = {},
) {
    var confirmClear by remember { mutableStateOf(false) }
    var showBoundaryDialog by remember { mutableStateOf(false) }
    LazyColumn(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(title = "Appearance") {
                ChoiceRow(ThemeMode.entries, themeMode, ThemeMode::label, onThemeModeChange)
            }
        }
        item {
            SectionCard(title = "Map") {
                SwitchRow(
                    title = "Show my radio on the map",
                    subtitle = "Useful for debugging. Distances always use your radio's position.",
                    checked = showOwnRadioOnMap,
                    onCheckedChange = onShowOwnRadioChange,
                )
            }
        }
        item {
            SectionCard(title = "Phone GPS") {
                SwitchRow(
                    title = "Use phone GPS for my radio",
                    subtitle = "For when the radio's GPS is stuck. MeshAnd sends the phone's location to your radio, " +
                        "and the radio shares it on its usual schedule. If the radio gets its own fix, both are used.",
                    checked = usePhoneGps,
                    onCheckedChange = onUsePhoneGpsChange,
                )
            }
        }
        item {
            SectionCard(title = "Teammate alerts") {
                HintText("Notify when a teammate you switched \"Alert\" on for (in the Team list) isn't heard for:")
                ChoiceRow(AppSettings.SILENCE_MINUTE_OPTIONS, silenceAlertMinutes, ::minutesLabel, onSilenceAlertMinutesChange)
            }
        }
        item {
            SectionCard(title = "Fleet roster & exports") {
                val rosterText = if (roster != null) {
                    "ARMED: rev ${roster.rosterRev} · ${roster.airframeIds.size} airframe(s) locked."
                } else {
                    "UNARMED: Tap LOCK FLEET on the Radio tab for zero-typing setup, or load a roster .csv below."
                }
                HintText(rosterText)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onLoadRosterCsv) { Text("Load Roster .csv") }
                    if (roster != null) {
                        TextButton(onClick = onClearRoster) { Text("Clear Roster") }
                    }
                }
                HintText("Export last measured WGS84 fixes only (no estimated/predicted geometry):")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onExportMeasuredGpx) { Text("Export Measured GPX") }
                    OutlinedButton(onClick = onExportMeasuredCsv) { Text("Export Measured CSV") }
                }
            }
        }
        item {
            SectionCard(title = "Geofence & flight tracking") {
                val boundarySummary = when (geofenceBoundary) {
                    null -> "No boundary loaded. Load a .gpx polygon or define a circle to enable breach alerts and predictive ToF fans."
                    is GeofenceBoundary.Polygon -> {
                        val sha = geofenceBoundary.sha256.take(8).ifEmpty { "n/a" }
                        "Active polygon: ${geofenceBoundary.name} (${geofenceBoundary.vertices.size} vertices · sha:$sha)"
                    }
                    is GeofenceBoundary.Circle -> String.format(
                        Locale.US,
                        "Active circle: %s (%.5f, %.5f · %s radius)",
                        geofenceBoundary.name,
                        geofenceBoundary.center.latitude,
                        geofenceBoundary.center.longitude,
                        Geo.formatDistance(geofenceBoundary.radiusMeters),
                    )
                }
                HintText(boundarySummary)
                HintText("Tip: In OsmAnd, tap any spot (or a Plan a route track) → Share → Bloodhound geofence.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { showBoundaryDialog = true }) { Text("Circle / Square") }
                    OutlinedButton(onClick = onLoadGeofenceGpx) { Text("Load .gpx") }
                    if (geofenceBoundary != null) {
                        TextButton(onClick = onClearGeofence) { Text("Clear") }
                    }
                }
                SwitchRow(
                    title = "Geofence breach alerts",
                    subtitle = "High-priority sound and vibration alert when a tag exits the boundary.",
                    checked = geofenceAlertsEnabled,
                    onCheckedChange = onGeofenceAlertsEnabledChange,
                )
                HintText("Buffer margin (immediate breach beyond edge):")
                ChoiceRow(
                    AppSettings.GEOFENCE_BUFFER_OPTIONS,
                    geofenceBufferMeters,
                    ::metersLabel,
                    onGeofenceBufferMetersChange,
                )
                HintText("Default flight endurance (ToF budget):")
                ChoiceRow(
                    AppSettings.ENDURANCE_MINUTE_OPTIONS,
                    defaultEnduranceMinutes,
                    ::minutesLabel,
                    onDefaultEnduranceMinutesChange,
                )
                HintText("Unpowered glide buffer added to MAX radius (current: ${metersLabel(glideBufferMeters)}):")
                val glideOptions = remember(glideBufferMeters) {
                    (AppSettings.GLIDE_BUFFER_OPTIONS + glideBufferMeters).distinct().sorted()
                }
                ChoiceRow(
                    glideOptions,
                    glideBufferMeters,
                    ::metersLabel,
                    onGlideBufferMetersChange,
                )
                HintText("Auto-launch ground speed threshold:")
                ChoiceRow(
                    AppSettings.TAKEOFF_SPEED_OPTIONS,
                    takeoffSpeedMps,
                    { "$it m/s" },
                    onTakeoffSpeedMpsChange,
                )
            }
        }
        item {
            SectionCard(title = "Trails") {
                SwitchRow(
                    title = "Show all tag trails automatically",
                    subtitle = "Draws breadcrumb tracks in OsmAnd for every tag as soon as it has 2+ positions.",
                    checked = autoShowTrails,
                    onCheckedChange = onAutoShowTrailsChange,
                )
                HintText("How much of each tag's path to keep. You can still toggle or reset individual trails from the Team list or OsmAnd point menu.")
                ChoiceRow(AppSettings.TRAIL_MINUTE_OPTIONS, trailMinutes, ::minutesLabel, onTrailMinutesChange)
                OutlinedButton(onClick = onResetTrails) { Text("Reset all trails") }
            }
        }
        item {
            SectionCard(title = "Saved data") {
                HintText(
                    "Trails, pins and messages are saved on this phone, so they're still there after MeshAnd or the " +
                        "phone restarts. Using ${formatBytes(savedDataBytes)}.",
                )
                OutlinedButton(onClick = { confirmClear = true }) { Text("Clear saved data") }
            }
        }
        item {
            SectionCard(title = "About") {
                HintText("Bloodhound ${BuildConfig.VERSION_NAME}")
                SwitchRow(
                    title = "Check for updates",
                    subtitle = "Asks GitHub for a newer version when MeshAnd opens. This is MeshAnd's only internet use.",
                    checked = checkForUpdates,
                    onCheckedChange = onCheckForUpdatesChange,
                )
            }
        }
    }
    if (showBoundaryDialog) {
        QuickBoundaryDialog(
            radioPosition = ownPosition,
            onRequestPhoneLocation = onRequestPhoneLocation,
            onDismiss = { showBoundaryDialog = false },
            onConfirmCircle = { name, lat, lon, radius ->
                showBoundaryDialog = false
                onSetCircleGeofence(name, lat, lon, radius)
            },
            onConfirmSquare = { name, lat, lon, halfSide ->
                showBoundaryDialog = false
                onSetSquareGeofence(name, lat, lon, halfSide)
            },
        )
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear saved data?") },
            text = { Text("All trails, pins and messages are deleted from this phone. Trails start again from everyone's current position.") },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; onClearSavedData() }) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            },
        )
    }
}

private fun minutesLabel(minutes: Int): String = when {
    minutes == 0 -> "Off"
    minutes % 60 == 0 -> "${minutes / 60}h"
    else -> "${minutes}m"
}

private fun metersLabel(meters: Int): String = when {
    meters == 0 -> "Off"
    meters >= 1000 && meters % 1000 == 0 -> "${meters / 1000} km"
    else -> "${meters}m"
}

private enum class QuickShape(val label: String) { CIRCLE("Circle"), SQUARE("Square") }

@Composable
private fun QuickBoundaryDialog(
    radioPosition: LatLon?,
    onRequestPhoneLocation: ((LatLon?) -> Unit) -> Unit,
    onDismiss: () -> Unit,
    onConfirmCircle: (name: String, lat: Double, lon: Double, radiusMeters: Double) -> Unit,
    onConfirmSquare: (name: String, lat: Double, lon: Double, halfSideMeters: Double) -> Unit,
) {
    var shape by remember { mutableStateOf(QuickShape.CIRCLE) }
    var name by remember { mutableStateOf("Field boundary") }
    var latText by remember { mutableStateOf(radioPosition?.let { String.format(Locale.US, "%.6f", it.latitude) }.orEmpty()) }
    var lonText by remember { mutableStateOf(radioPosition?.let { String.format(Locale.US, "%.6f", it.longitude) }.orEmpty()) }
    var metersFloat by remember { mutableFloatStateOf(500f) }
    var showManualCoords by remember { mutableStateOf(radioPosition == null) }

    val meters = (metersFloat / 50f).roundToInt().coerceAtLeast(2) * 50
    val lat = latText.trim().toDoubleOrNull()
    val lon = lonText.trim().toDoubleOrNull()
    val valid = lat != null && lat in -90.0..90.0 && lon != null && lon in -180.0..180.0

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Create geofence") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ChoiceRow(QuickShape.entries, shape, QuickShape::label) { shape = it }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                HintText("Center point:")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            onRequestPhoneLocation { loc ->
                                if (loc != null) {
                                    latText = String.format(Locale.US, "%.6f", loc.latitude)
                                    lonText = String.format(Locale.US, "%.6f", loc.longitude)
                                }
                            }
                        },
                    ) { Text("My phone GPS") }
                    OutlinedButton(
                        enabled = radioPosition != null,
                        onClick = {
                            radioPosition?.let {
                                latText = String.format(Locale.US, "%.6f", it.latitude)
                                lonText = String.format(Locale.US, "%.6f", it.longitude)
                            }
                        },
                    ) { Text("Base radio") }
                }
                if (valid) {
                    Text(
                        String.format(Locale.US, "%.5f, %.5f", lat, lon),
                        fontFamily = FontFamily.Monospace,
                    )
                } else {
                    HintText("Tap a GPS button above or enter coordinates.")
                }
                TextButton(onClick = { showManualCoords = !showManualCoords }) {
                    Text(if (showManualCoords) "Hide manual coordinates" else "Edit coordinates manually")
                }
                if (showManualCoords) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = latText,
                            onValueChange = { latText = it },
                            label = { Text("Lat") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = lonText,
                            onValueChange = { lonText = it },
                            label = { Text("Lon") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                val sizeLabel = if (shape == QuickShape.CIRCLE) {
                    "Radius: ${Geo.formatDistance(meters.toDouble())}"
                } else {
                    "Half-side: ${Geo.formatDistance(meters.toDouble())} (${Geo.formatDistance(meters * 2.0)} across)"
                }
                HintText(sizeLabel)
                Slider(
                    value = metersFloat,
                    onValueChange = { metersFloat = it },
                    valueRange = 100f..5000f,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(250, 500, 1000, 2000).forEach { preset ->
                        FilterChip(
                            selected = meters == preset,
                            onClick = { metersFloat = preset.toFloat() },
                            label = { Text(if (preset >= 1000) "${preset / 1000}k" else "${preset}m") },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = {
                    if (shape == QuickShape.CIRCLE) {
                        onConfirmCircle(name, lat!!, lon!!, meters.toDouble())
                    } else {
                        onConfirmSquare(name, lat!!, lon!!, meters.toDouble())
                    }
                },
            ) { Text("Set") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes bytes"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
