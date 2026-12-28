package com.meshand.app.ui.flights

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.meshand.app.data.recovery.ClipboardWriter
import com.meshand.app.data.recovery.GpxSaveWriter
import com.meshand.app.data.recovery.GpxShareLauncher
import com.meshand.app.data.recovery.PendingGpxSave
import com.meshand.app.data.recovery.RecoveryExportCoordinator
import com.meshand.app.data.recovery.RecoveryExportFileStore
import com.meshand.app.domain.recovery.QrEncodeState
import com.meshand.app.domain.recovery.QrMatrix
import com.meshand.app.domain.recovery.RecoveryBatchResult
import com.meshand.app.domain.recovery.RecoveryEligibility
import com.meshand.app.domain.recovery.RecoveryExportOutcome
import com.meshand.app.domain.recovery.RecoveryExporter
import com.meshand.app.domain.recovery.RecoveryQrEncoder
import com.meshand.app.domain.recovery.RecoveryQrRenderState
import com.meshand.app.domain.recovery.RecoveryQrSnapshotCodec
import com.meshand.app.domain.recovery.RecoveryQrStateMachine
import com.meshand.app.domain.recovery.RecoveryRecord
import com.meshand.app.domain.recovery.RecoveryReviewSnapshot
import com.meshand.app.domain.recovery.ReviewValidation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.floor

/**
 * UI bridge for offline recovery export actions (share, save, copy).
 * All file I/O runs off the main thread; no coordinates are logged.
 */
interface RecoveryExportHandler {
    fun copyCoordinates(
        snapshot: RecoveryReviewSnapshot,
        latestState: FlightsDisplay,
        onResult: (RecoveryExportOutcome) -> Unit,
    )

    fun shareGpx(
        snapshot: RecoveryReviewSnapshot,
        latestState: FlightsDisplay,
        onResult: (RecoveryExportOutcome) -> Unit,
    )

    fun saveGpx(
        snapshot: RecoveryReviewSnapshot,
        latestState: FlightsDisplay,
        onResult: (RecoveryExportOutcome) -> Unit,
    )
}

private data class PendingSaveSlot(
    val pending: PendingGpxSave,
    val onResult: (RecoveryExportOutcome) -> Unit,
)

internal val RecoveryQrSnapshotSaver: Saver<RecoveryReviewSnapshot?, Any> = Saver(
    save = { snapshot ->
        snapshot?.let { ArrayList(RecoveryQrSnapshotCodec.toSaveableList(it)) }
    },
    restore = { raw ->
        @Suppress("UNCHECKED_CAST")
        RecoveryQrSnapshotCodec.fromSaveableList(raw as? List<Any?>)
    },
)

@Composable
fun rememberAndroidRecoveryExportHandler(
    latestStateProvider: () -> FlightsDisplay,
): RecoveryExportHandler {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentStateProvider by rememberUpdatedState(latestStateProvider)
    val fileStore = remember(context) {
        RecoveryExportFileStore(File(context.cacheDir, RecoveryExportFileStore.EXPORT_SUBDIR))
    }
    // Strictly transient atomic slot so rotation/restart or overlapping taps never mix saves.
    val saveSlot = remember { AtomicReference<PendingSaveSlot?>(null) }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/gpx+xml"),
    ) { uri: Uri? ->
        val slot = saveSlot.getAndSet(null) ?: return@rememberLauncherForActivityResult
        if (uri == null) {
            slot.onResult(
                RecoveryExportCoordinator.completeSaveGpx(
                    pending = slot.pending,
                    latestState = currentStateProvider(),
                    destinationSelected = false,
                    writer = GpxSaveWriter { _, _ -> RecoveryExportOutcome.Cancelled("Save GPX cancelled.") },
                ),
            )
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                RecoveryExportCoordinator.completeSaveGpx(
                    pending = slot.pending,
                    latestState = currentStateProvider(),
                    destinationSelected = true,
                    writer = GpxSaveWriter { gpxXml, fileName ->
                        writeGpxToUri(context, uri, gpxXml, fileName)
                    },
                )
            }
            slot.onResult(outcome)
        }
    }

    return remember(context, scope, fileStore, createDocumentLauncher) {
        object : RecoveryExportHandler {
            override fun copyCoordinates(
                snapshot: RecoveryReviewSnapshot,
                latestState: FlightsDisplay,
                onResult: (RecoveryExportOutcome) -> Unit,
            ) {
                val outcome = RecoveryExportCoordinator.copyCoordinates(
                    snapshot = snapshot,
                    latestState = currentStateProvider(),
                    clipboardWriter = ClipboardWriter { coords ->
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            ?: return@ClipboardWriter RecoveryExportOutcome.Failed("Clipboard service unavailable.")
                        clipboard.setPrimaryClip(ClipData.newPlainText("Bloodhound coordinates", coords))
                        RecoveryExportOutcome.Success("Copied $coords to this tablet's clipboard.")
                    },
                )
                onResult(outcome)
            }

            override fun shareGpx(
                snapshot: RecoveryReviewSnapshot,
                latestState: FlightsDisplay,
                onResult: (RecoveryExportOutcome) -> Unit,
            ) {
                scope.launch {
                    val (prepared, writeError) = withContext(Dispatchers.IO) {
                        RecoveryExportCoordinator.prepareShareGpx(
                            snapshot = snapshot,
                            latestState = currentStateProvider(),
                            fileStore = fileStore,
                            nowMs = System.currentTimeMillis(),
                        )
                    }
                    if (prepared == null) {
                        onResult(writeError ?: RecoveryExportOutcome.Failed("Could not prepare GPX export."))
                        return@launch
                    }
                    val outcome = RecoveryExportCoordinator.launchPreparedShareGpx(
                        prepared = prepared,
                        latestState = currentStateProvider(),
                        shareLauncher = GpxShareLauncher { file, fileName ->
                            launchGpxShareChooser(context, file, fileName)
                        },
                    )
                    onResult(outcome)
                }
            }

            override fun saveGpx(
                snapshot: RecoveryReviewSnapshot,
                latestState: FlightsDisplay,
                onResult: (RecoveryExportOutcome) -> Unit,
            ) {
                val (pending, err) = RecoveryExportCoordinator.prepareSaveGpx(snapshot, currentStateProvider())
                if (pending == null) {
                    onResult(err ?: RecoveryExportOutcome.Failed("Could not prepare GPX save."))
                    return
                }
                val newSlot = PendingSaveSlot(pending = pending, onResult = onResult)
                if (!saveSlot.compareAndSet(null, newSlot)) {
                    onResult(RecoveryExportOutcome.Failed("Another GPX save is already in progress."))
                    return
                }
                try {
                    createDocumentLauncher.launch(pending.fileName)
                } catch (_: ActivityNotFoundException) {
                    saveSlot.compareAndSet(newSlot, null)
                    onResult(
                        RecoveryExportOutcome.Failed("No file picker available on this tablet. Use QR Code instead."),
                    )
                } catch (_: SecurityException) {
                    saveSlot.compareAndSet(newSlot, null)
                    onResult(
                        RecoveryExportOutcome.Failed("File picker permission denied. Use QR Code instead."),
                    )
                } catch (error: RuntimeException) {
                    saveSlot.compareAndSet(newSlot, null)
                    onResult(
                        RecoveryExportOutcome.Failed("Could not open file picker: ${error.message ?: "unexpected error"}."),
                    )
                }
            }
        }
    }
}

private fun writeGpxToUri(
    context: Context,
    uri: Uri,
    gpxXml: String,
    fileName: String,
): RecoveryExportOutcome {
    return try {
        val stream = context.contentResolver.openOutputStream(uri)
            ?: return RecoveryExportOutcome.Failed("Could not open destination for $fileName.")
        stream.use { out ->
            out.write(gpxXml.toByteArray(Charsets.UTF_8))
            out.flush()
        }
        RecoveryExportOutcome.Success("Saved $fileName.")
    } catch (error: IOException) {
        RecoveryExportOutcome.Failed("Failed to save $fileName: ${error.message ?: "storage error"}.")
    } catch (_: SecurityException) {
        RecoveryExportOutcome.Failed("Destination permission denied for $fileName.")
    } catch (error: RuntimeException) {
        RecoveryExportOutcome.Failed("Failed to save $fileName: ${error.message ?: "unexpected error"}.")
    }
}

private fun launchGpxShareChooser(
    context: Context,
    file: File,
    fileName: String,
): RecoveryExportOutcome {
    val authority = "${context.packageName}.recoveryexport"
    val contentUri = try {
        FileProvider.getUriForFile(context, authority, file)
    } catch (_: IllegalArgumentException) {
        return RecoveryExportOutcome.Failed("GPX export path is not allowed by FileProvider.")
    } catch (_: SecurityException) {
        return RecoveryExportOutcome.Failed("Could not grant temporary read access to $fileName.")
    }

    val sendIntent = Intent(Intent.ACTION_SEND).apply {
        type = "application/gpx+xml"
        putExtra(Intent.EXTRA_STREAM, contentUri)
        putExtra(Intent.EXTRA_TITLE, fileName)
        putExtra(Intent.EXTRA_SUBJECT, "Bloodhound Last Known Position GPX")
        clipData = ClipData.newUri(context.contentResolver, fileName, contentUri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(sendIntent, "Share recovery GPX").apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return try {
        context.startActivity(chooser)
        RecoveryExportOutcome.Success(
            "Opened share chooser for $fileName. Delivery is not confirmed until the receiving phone accepts it.",
        )
    } catch (_: ActivityNotFoundException) {
        RecoveryExportOutcome.Failed(
            "No app available to share GPX files. Use QR Code or Save GPX instead.",
        )
    } catch (_: SecurityException) {
        RecoveryExportOutcome.Failed(
            "Could not launch share chooser (permission denied). Use QR Code or Save GPX instead.",
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecoveryHandoffSection(
    state: FlightsDisplay,
    tag: TagDisplay,
    handler: RecoveryExportHandler?,
    onOpenQr: (RecoveryReviewSnapshot) -> Unit,
) {
    val eligibility = RecoveryExporter.evaluateSingle(state, tag)
    var feedback by remember(tag.rowKey) { mutableStateOf<RecoveryExportOutcome?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionHeading("Recovery handoff (ATAK)")
        when (eligibility) {
            is RecoveryEligibility.Ineligible -> {
                Attention("Recovery export disabled · ${eligibility.reason}")
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(enabled = false, onClick = {}) { Text("Show QR Code") }
                    OutlinedButton(enabled = false, onClick = {}) { Text("Share GPX") }
                    OutlinedButton(enabled = false, onClick = {}) { Text("Save GPX") }
                    OutlinedButton(enabled = false, onClick = {}) { Text("Copy Coordinates") }
                }
            }
            is RecoveryEligibility.Eligible -> {
                val record = eligibility.record
                val flagsText = record.statusFlags.joinToString(" · ")
                Text(
                    "LAST KNOWN POSITION${if (flagsText.isNotEmpty()) " · $flagsText" else ""}",
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    "Snapshot only — never changes flight status or confirms a crash location.",
                    style = MaterialTheme.typography.bodySmall,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(onClick = {
                        feedback = null
                        onOpenQr(RecoveryExporter.snapshotOf(record))
                    }) {
                        Text("Show QR Code")
                    }
                    OutlinedButton(
                        enabled = handler != null,
                        onClick = {
                            val snap = RecoveryExporter.snapshotOf(record)
                            handler?.shareGpx(snap, state) { feedback = it }
                        },
                    ) {
                        Text("Share GPX")
                    }
                    OutlinedButton(
                        enabled = handler != null,
                        onClick = {
                            val snap = RecoveryExporter.snapshotOf(record)
                            handler?.saveGpx(snap, state) { feedback = it }
                        },
                    ) {
                        Text("Save GPX")
                    }
                    OutlinedButton(
                        enabled = handler != null,
                        onClick = {
                            val snap = RecoveryExporter.snapshotOf(record)
                            handler?.copyCoordinates(snap, state) { feedback = it }
                        },
                    ) {
                        Text("Copy Coordinates")
                    }
                }
                feedback?.let { OutcomeBanner(it) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecoveryQrDialog(
    initialSnapshot: RecoveryReviewSnapshot,
    latestState: FlightsDisplay,
    handler: RecoveryExportHandler?,
    onSnapshotRefreshed: (RecoveryReviewSnapshot) -> Unit = {},
    onDismiss: () -> Unit,
) {
    var frozenSnapshot by remember(initialSnapshot) {
        mutableStateOf(initialSnapshot)
    }
    var encodeState by remember { mutableStateOf<QrEncodeState>(QrEncodeState.Idle) }
    var feedback by remember { mutableStateOf<RecoveryExportOutcome?>(null) }

    val renderState = RecoveryQrStateMachine.resolve(frozenSnapshot, latestState, encodeState)
    val isValid = renderState !is RecoveryQrRenderState.Superseded
    val activePayload = if (isValid) RecoveryExporter.formatQrText(frozenSnapshot.records.single()) else null

    LaunchedEffect(activePayload) {
        if (activePayload == null) {
            encodeState = QrEncodeState.Idle
            return@LaunchedEffect
        }
        encodeState = QrEncodeState.Encoding(activePayload)
        encodeState = try {
            val matrix = withContext(Dispatchers.Default) {
                RecoveryQrEncoder.encode(activePayload)
            }
            QrEncodeState.Ready(activePayload, matrix)
        } catch (error: IllegalArgumentException) {
            QrEncodeState.Failed(activePayload, error.message ?: "QR payload could not be encoded.")
        } catch (error: RuntimeException) {
            QrEncodeState.Failed(activePayload, error.message ?: "QR encoding failed.")
        }
    }

    val headerWaypoint = frozenSnapshot.records.single().waypointName

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .widthIn(max = 920.dp),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "LAST KNOWN POSITION · $headerWaypoint",
                    style = MaterialTheme.typography.titleLarge,
                )
                when (renderState) {
                    is RecoveryQrRenderState.Superseded -> {
                        Attention(
                            "QR code hidden — reviewed data superseded: " +
                                renderState.reasons.joinToString(" "),
                        )
                        Text(
                            "The previous QR code and copyable coordinates were removed so an outdated point cannot be scanned or copied.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (renderState.canRefresh) {
                                Button(onClick = {
                                    val refreshed = RecoveryExporter.refreshReview(frozenSnapshot, latestState)
                                    if (refreshed is RecoveryBatchResult.Ready) {
                                        frozenSnapshot = refreshed.snapshot
                                        encodeState = QrEncodeState.Idle
                                        onSnapshotRefreshed(refreshed.snapshot)
                                        feedback = RecoveryExportOutcome.Success("QR refreshed with latest measured fix.")
                                    } else if (refreshed is RecoveryBatchResult.Invalid) {
                                        feedback = RecoveryExportOutcome.Failed(refreshed.reasons.joinToString(" "))
                                    }
                                }) {
                                    Text("Refresh QR")
                                }
                            }
                            OutlinedButton(onClick = onDismiss) {
                                Text("Reselect tag")
                            }
                        }
                    }
                    is RecoveryQrRenderState.Encoding -> {
                        Surface(
                            modifier = Modifier.fillMaxWidth().widthIn(max = 340.dp).align(Alignment.CenterHorizontally),
                            color = Color.White,
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Box(
                                modifier = Modifier
                                    .aspectRatio(1f)
                                    .padding(16.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    CircularProgressIndicator(color = Color.Black)
                                    Text(
                                        "Preparing QR code for current reviewed snapshot…",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color.Black,
                                    )
                                }
                            }
                        }
                    }
                    is RecoveryQrRenderState.EncodeError -> {
                        Attention("Could not render QR code: ${renderState.message}")
                    }
                    is RecoveryQrRenderState.Ready -> {
                        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                            val sideBySide = maxWidth >= 600.dp
                            val qrContent: @Composable (Modifier) -> Unit = { mod ->
                                Surface(
                                    modifier = mod,
                                    color = Color.White,
                                    shape = MaterialTheme.shapes.medium,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .aspectRatio(1f)
                                            .padding(8.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        QrCodeCanvas(
                                            matrix = renderState.matrix,
                                            contentDesc = "Offline QR code for ${renderState.record.waypointName} last known position",
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                            }
                            val textContent: @Composable (Modifier) -> Unit = { mod ->
                                Column(mod, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    SelectionContainer {
                                        Text(renderState.payloadText, style = MaterialTheme.typography.bodyLarge)
                                    }
                                    Text(
                                        "Scan with a phone camera or offline QR reader to expose the text for manual ATAK entry. " +
                                            "Automatic ATAK import from QR is not promised. Read coordinates aloud if the scanner cannot copy text.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (sideBySide) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    qrContent(Modifier.sizeIn(minWidth = 240.dp, maxWidth = 340.dp).weight(1f))
                                    textContent(Modifier.weight(1.2f))
                                }
                            } else {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    qrContent(Modifier.fillMaxWidth().widthIn(max = 340.dp))
                                    textContent(Modifier.fillMaxWidth())
                                }
                            }
                        }
                    }
                }
                feedback?.let { OutcomeBanner(it) }
                HorizontalDivider()
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        enabled = handler != null && isValid,
                        onClick = { handler?.shareGpx(frozenSnapshot, latestState) { feedback = it } },
                    ) {
                        Text("Share GPX")
                    }
                    OutlinedButton(
                        enabled = handler != null && isValid,
                        onClick = { handler?.saveGpx(frozenSnapshot, latestState) { feedback = it } },
                    ) {
                        Text("Save GPX")
                    }
                    OutlinedButton(
                        enabled = handler != null && isValid,
                        onClick = { handler?.copyCoordinates(frozenSnapshot, latestState) { feedback = it } },
                    ) {
                        Text("Copy Coordinates")
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecoveryBatchReviewDialog(
    initialSnapshot: RecoveryReviewSnapshot,
    latestState: FlightsDisplay,
    handler: RecoveryExportHandler?,
    onReselect: () -> Unit,
    onDismiss: () -> Unit,
) {
    var frozenSnapshot by remember(initialSnapshot) { mutableStateOf(initialSnapshot) }
    var feedback by remember { mutableStateOf<RecoveryExportOutcome?>(null) }
    val validation = RecoveryExporter.validateReview(frozenSnapshot, latestState)
    val isValid = validation is ReviewValidation.Valid
    val fileName = RecoveryExporter.gpxFileName(frozenSnapshot.exportUtc, frozenSnapshot.records.size)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .widthIn(max = 760.dp),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "Review recovery GPX · ${frozenSnapshot.records.size} tag(s)",
                    style = MaterialTheme.typography.titleLarge,
                )
                if (isValid) {
                    Text(
                        "$fileName · ${frozenSnapshot.stationId} · Wave ${frozenSnapshot.waveId} · " +
                            "Export ${RecoveryExporter.formatIsoUtc(frozenSnapshot.exportUtc)}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    Text(
                        "Export timestamp and file metadata will be recalculated after refresh or reselection.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    "LAST KNOWN POSITION snapshot only. No flight statuses will change.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (validation is ReviewValidation.Invalidated) {
                    Attention(
                        "Selection changed since review — refresh or reselect before sharing: " +
                            validation.reasons.joinToString(" "),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (validation.canRefresh) {
                            OutlinedButton(onClick = {
                                val refreshed = RecoveryExporter.refreshReview(frozenSnapshot, latestState)
                                if (refreshed is RecoveryBatchResult.Ready) {
                                    frozenSnapshot = refreshed.snapshot
                                    feedback = RecoveryExportOutcome.Success("Review refreshed with latest evidence.")
                                } else if (refreshed is RecoveryBatchResult.Invalid) {
                                    feedback = RecoveryExportOutcome.Failed(refreshed.reasons.joinToString(" "))
                                }
                            }) {
                                Text("Refresh review")
                            }
                        }
                        OutlinedButton(onClick = onReselect) {
                            Text("Reselect")
                        }
                    }
                }
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(
                        items = frozenSnapshot.records,
                        key = { "${it.nodeId}|${it.flightId}" },
                    ) { record ->
                        BatchReviewItem(record)
                    }
                }
                feedback?.let { OutcomeBanner(it) }
                HorizontalDivider()
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        enabled = handler != null && isValid,
                        onClick = { handler?.shareGpx(frozenSnapshot, latestState) { feedback = it } },
                    ) {
                        Text("Share GPX (${frozenSnapshot.records.size})")
                    }
                    OutlinedButton(
                        enabled = handler != null && isValid,
                        onClick = { handler?.saveGpx(frozenSnapshot, latestState) { feedback = it } },
                    ) {
                        Text("Save GPX")
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Cancel")
                    }
                }
            }
        }
    }
}

@Composable
private fun BatchReviewItem(record: RecoveryRecord) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.small,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                "${record.waypointName} | Flight ${record.flightId}",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                RecoveryExporter.formatClipboard(record),
                style = MaterialTheme.typography.bodyMedium,
            )
            val flags = record.statusFlags.joinToString(" | ")
            Text(
                "GPS ${RecoveryExporter.formatIsoUtc(record.gpsUtc)} | Age ${RecoveryExporter.formatAgeAtExport(record)} | " +
                    "RX ${record.receiverId}${if (flags.isNotEmpty()) " | $flags" else ""}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun QrCodeCanvas(
    matrix: QrMatrix,
    contentDesc: String,
    modifier: Modifier = Modifier,
) {
    val totalModules = matrix.size + matrix.quietZoneModules * 2
    Canvas(
        modifier = modifier
            .aspectRatio(1f)
            .background(Color.White)
            .semantics { contentDescription = contentDesc },
    ) {
        val sidePx = floor(minOf(size.width, size.height)).coerceAtLeast(1f)
        val modulePx = sidePx / totalModules.toFloat()
        val offsetX = (size.width - sidePx) / 2f
        val offsetY = (size.height - sidePx) / 2f
        drawRect(color = Color.White, topLeft = Offset.Zero, size = size)
        val qz = matrix.quietZoneModules
        for (y in 0 until matrix.size) {
            val top = offsetY + floor((y + qz) * modulePx)
            val bottom = offsetY + floor((y + qz + 1) * modulePx)
            for (x in 0 until matrix.size) {
                if (matrix.get(x, y)) {
                    val left = offsetX + floor((x + qz) * modulePx)
                    val right = offsetX + floor((x + qz + 1) * modulePx)
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(left, top),
                        size = Size((right - left).coerceAtLeast(1f), (bottom - top).coerceAtLeast(1f)),
                    )
                }
            }
        }
    }
}

@Composable
internal fun OutcomeBanner(outcome: RecoveryExportOutcome) {
    when (outcome) {
        is RecoveryExportOutcome.Success -> InfoBanner(outcome.message)
        is RecoveryExportOutcome.Cancelled -> InfoBanner(outcome.message)
        is RecoveryExportOutcome.Failed -> Attention(outcome.message)
    }
}
