package com.meshand.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.meshand.app.BuildConfig
import com.meshand.app.data.settings.AppSettings
import com.meshand.app.data.settings.ThemeMode
import com.meshand.app.domain.Geo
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
    onSetCircleGeofence: (name: String, lat: Double, lon: Double, radiusMeters: Double) -> Unit,
    onClearGeofence: () -> Unit,
) {
    var confirmClear by remember { mutableStateOf(false) }
    var showCircleDialog by remember { mutableStateOf(false) }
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
            SectionCard(title = "Geofence & flight tracking") {
                val boundarySummary = when (geofenceBoundary) {
                    null -> "No boundary loaded. Load a .gpx polygon or define a circle to enable breach alerts and predictive ToF fans."
                    is GeofenceBoundary.Polygon -> "Active polygon: ${geofenceBoundary.name} (${geofenceBoundary.vertices.size} vertices)"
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
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onLoadGeofenceGpx) { Text("Load .gpx") }
                    OutlinedButton(onClick = { showCircleDialog = true }) { Text("Set circle") }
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
                HintText("Unpowered glide buffer added to MAX radius:")
                ChoiceRow(
                    AppSettings.GLIDE_BUFFER_OPTIONS,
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
                HintText("How much of each teammate's path to keep. Show a trail from the Team list, or with \"Trail\" when you tap someone on the OsmAnd map.")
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
                HintText("MeshAnd ${BuildConfig.VERSION_NAME}")
                SwitchRow(
                    title = "Check for updates",
                    subtitle = "Asks GitHub for a newer version when MeshAnd opens. This is MeshAnd's only internet use.",
                    checked = checkForUpdates,
                    onCheckedChange = onCheckForUpdatesChange,
                )
            }
        }
    }
    if (showCircleDialog) {
        CircleGeofenceDialog(
            initialCenter = ownPosition,
            onDismiss = { showCircleDialog = false },
            onConfirm = { name, lat, lon, radius ->
                showCircleDialog = false
                onSetCircleGeofence(name, lat, lon, radius)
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

@Composable
private fun CircleGeofenceDialog(
    initialCenter: LatLon?,
    onDismiss: () -> Unit,
    onConfirm: (name: String, lat: Double, lon: Double, radiusMeters: Double) -> Unit,
) {
    var name by remember { mutableStateOf("Field boundary") }
    var latText by remember { mutableStateOf(initialCenter?.let { String.format(Locale.US, "%.6f", it.latitude) }.orEmpty()) }
    var lonText by remember { mutableStateOf(initialCenter?.let { String.format(Locale.US, "%.6f", it.longitude) }.orEmpty()) }
    var radiusText by remember { mutableStateOf("500") }
    val lat = latText.trim().toDoubleOrNull()
    val lon = lonText.trim().toDoubleOrNull()
    val radius = radiusText.trim().toDoubleOrNull()
    val valid = lat != null && lat in -90.0..90.0 && lon != null && lon in -180.0..180.0 && radius != null && radius > 0.0

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Circle geofence") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = latText,
                    onValueChange = { latText = it },
                    label = { Text("Center latitude") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = lonText,
                    onValueChange = { lonText = it },
                    label = { Text("Center longitude") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = radiusText,
                    onValueChange = { radiusText = it },
                    label = { Text("Radius (metres)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = { onConfirm(name, lat!!, lon!!, radius!!) },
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
