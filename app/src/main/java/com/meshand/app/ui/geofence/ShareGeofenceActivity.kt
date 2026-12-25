package com.meshand.app.ui.geofence

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.meshand.app.domain.Geo
import com.meshand.app.domain.PinText
import com.meshand.app.domain.geofence.GeofenceBoundary
import com.meshand.app.domain.geofence.GeofenceGpxParser
import com.meshand.app.domain.model.LatLon
import com.meshand.app.graph
import com.meshand.app.ui.common.ChoiceRow
import com.meshand.app.ui.common.HintText
import com.meshand.app.ui.theme.MeshAndTheme
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Receives either:
 *  - a shared `.gpx` file (`ACTION_SEND` with `EXTRA_STREAM` or `ACTION_VIEW` with a `content:` URI), e.g.
 *    from OsmAnd's Plan a route / saved track → Share → "Meshander geofence"; or
 *  - shared coordinates (`ACTION_SEND text/plain`), e.g. from OsmAnd: tap a map spot → Share →
 *    "Meshander geofence" to create a circle or square boundary with a size slider.
 */
class ShareGeofenceActivity : ComponentActivity() {
    private enum class BoundaryShape(val label: String) { CIRCLE("Circle"), SQUARE("Square") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val streamUri = extractStreamUri(intent)
        val parsedGpx = streamUri?.let(::readAndParseGpx)
        val sharedText = intent?.takeIf { it.action == Intent.ACTION_SEND }?.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val parsedPoint = if (streamUri == null) PinText.parseShared(sharedText) else null
        val graph = applicationContext.graph

        setContent {
            MeshAndTheme {
                Scaffold(Modifier.fillMaxSize()) { padding ->
                    Column(
                        Modifier
                            .padding(padding)
                            .padding(16.dp)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text("Set geofence boundary", style = MaterialTheme.typography.headlineSmall)

                        when {
                            parsedGpx != null -> {
                                parsedGpx.onSuccess { poly ->
                                    HintText("Polygon loaded from GPX file:")
                                    Text(poly.name, style = MaterialTheme.typography.titleMedium)
                                    HintText("${poly.vertices.size} vertices")
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = {
                                                graph.geofence.loadBoundaryFromGpx(polyRawText(streamUri), poly.name)
                                                Toast.makeText(
                                                    this@ShareGeofenceActivity,
                                                    "Geofence \"${poly.name}\" active (${poly.vertices.size} vertices)",
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                                finish()
                                            },
                                        ) { Text("Set geofence") }
                                        OutlinedButton(onClick = { finish() }) { Text("Cancel") }
                                    }
                                }.onFailure { err ->
                                    Text(err.message ?: "Could not parse GPX file.", color = MaterialTheme.colorScheme.error)
                                    OutlinedButton(onClick = { finish() }) { Text("Close") }
                                }
                            }

                            parsedPoint != null -> {
                                var shape by remember { mutableStateOf(BoundaryShape.CIRCLE) }
                                var name by remember { mutableStateOf(parsedPoint.name ?: "Field boundary") }
                                var metersFloat by remember { mutableFloatStateOf(500f) }
                                val meters = (metersFloat / 50f).roundToInt().coerceAtLeast(2) * 50

                                Text(
                                    String.format(Locale.US, "%.5f, %.5f", parsedPoint.latitude, parsedPoint.longitude),
                                    fontFamily = FontFamily.Monospace,
                                )
                                OutlinedTextField(
                                    value = name,
                                    onValueChange = { name = it },
                                    label = { Text("Boundary name") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                ChoiceRow(BoundaryShape.entries, shape, BoundaryShape::label) { shape = it }
                                val sizeLabel = if (shape == BoundaryShape.CIRCLE) {
                                    "Radius: ${Geo.formatDistance(meters.toDouble())}"
                                } else {
                                    "Half-side: ${Geo.formatDistance(meters.toDouble())} (${Geo.formatDistance(meters * 2.0)} across)"
                                }
                                Text(sizeLabel, style = MaterialTheme.typography.titleMedium)
                                Slider(
                                    value = metersFloat,
                                    onValueChange = { metersFloat = it },
                                    valueRange = 100f..5000f,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(250, 500, 1000, 2000).forEach { preset ->
                                        FilterChip(
                                            selected = meters == preset,
                                            onClick = { metersFloat = preset.toFloat() },
                                            label = { Text(if (preset >= 1000) "${preset / 1000} km" else "${preset}m") },
                                        )
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = {
                                            val center = LatLon(parsedPoint.latitude, parsedPoint.longitude)
                                            if (shape == BoundaryShape.CIRCLE) {
                                                graph.geofence.setCircleBoundary(name, center, meters.toDouble())
                                            } else {
                                                graph.geofence.setSquareBoundary(name, center, meters.toDouble())
                                            }
                                            Toast.makeText(
                                                this@ShareGeofenceActivity,
                                                "${shape.label} geofence set (${Geo.formatDistance(meters.toDouble())})",
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                            finish()
                                        },
                                    ) { Text("Set geofence") }
                                    OutlinedButton(onClick = { finish() }) { Text("Cancel") }
                                }
                            }

                            else -> {
                                Text("No GPX polygon or map coordinates found in what was shared.", color = MaterialTheme.colorScheme.error)
                                HintText(
                                    "In OsmAnd:\n" +
                                        "• Tap any spot on the map → Share → Bloodhound geofence (creates a Circle or Square).\n" +
                                        "• Or draw a polygon in Plan a route, save it, and Share the .gpx → Bloodhound geofence.",
                                )
                                OutlinedButton(onClick = { finish() }) { Text("Close") }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun extractStreamUri(intent: Intent?): Uri? {
        if (intent == null) return null
        if (intent.action == Intent.ACTION_VIEW && intent.data != null) return intent.data
        if (intent.action == Intent.ACTION_SEND) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
        }
        return null
    }

    private fun readAndParseGpx(uri: Uri): Result<GeofenceBoundary.Polygon> = try {
        val text = contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() }
            ?: return Result.failure(IllegalArgumentException("Could not open shared GPX file"))
        val fallback = resolveFileName(uri)?.removeSuffix(".gpx")?.ifBlank { null } ?: "Geofence"
        GeofenceGpxParser.parse(text, fallback)
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun polyRawText(uri: Uri): String =
        contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() }.orEmpty()

    private fun resolveFileName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }
}
