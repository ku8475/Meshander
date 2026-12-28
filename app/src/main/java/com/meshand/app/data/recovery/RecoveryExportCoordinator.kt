package com.meshand.app.data.recovery

import com.meshand.app.domain.recovery.PreparedExportResult
import com.meshand.app.domain.recovery.RecoveryExportOutcome
import com.meshand.app.domain.recovery.RecoveryExporter
import com.meshand.app.domain.recovery.RecoveryReviewSnapshot
import com.meshand.app.domain.recovery.ReviewValidation
import com.meshand.app.ui.flights.FlightsDisplay
import java.io.File
import java.io.IOException

/** Transient in-memory payload for an active Save GPX document-picker request. */
data class PendingGpxSave(
    val snapshot: RecoveryReviewSnapshot,
    val fileName: String,
    val gpxXml: String,
)

/** Transient handle for a prepared temporary GPX share file awaiting final pre-launch check. */
data class PreparedGpxShare(
    val snapshot: RecoveryReviewSnapshot,
    val file: File,
    val fileName: String,
)

fun interface GpxShareLauncher {
    fun share(file: File, fileName: String): RecoveryExportOutcome
}

fun interface GpxSaveWriter {
    fun writeToDestination(gpxXml: String, fileName: String): RecoveryExportOutcome
}

fun interface ClipboardWriter {
    fun copyCoordinates(coordinates: String): RecoveryExportOutcome
}

/**
 * Coordinates review revalidation, GPX file creation, cleanup, and outcome reporting
 * without mutating flight logs or claiming unverified delivery.
 */
object RecoveryExportCoordinator {
    fun copyCoordinates(
        snapshot: RecoveryReviewSnapshot,
        latestState: FlightsDisplay,
        clipboardWriter: ClipboardWriter,
    ): RecoveryExportOutcome {
        if (snapshot.records.size != 1) {
            return RecoveryExportOutcome.Failed("Copy Coordinates requires a single selected tag.")
        }
        val finalSnapshot = when (val prepared = RecoveryExporter.prepareExportSnapshot(snapshot, latestState)) {
            is PreparedExportResult.Ready -> prepared.snapshot
            is PreparedExportResult.Invalidated -> {
                return RecoveryExportOutcome.Failed(
                    "Coordinates superseded — refresh or reselect before copying. ${prepared.validation.reasons.joinToString(" ")}",
                )
            }
        }
        val coords = RecoveryExporter.formatClipboard(finalSnapshot.records.single())
        return try {
            clipboardWriter.copyCoordinates(coords)
        } catch (error: SecurityException) {
            RecoveryExportOutcome.Failed("Could not copy coordinates: ${error.message ?: "access denied"}")
        } catch (error: RuntimeException) {
            RecoveryExportOutcome.Failed("Could not copy coordinates: ${error.message ?: "clipboard error"}")
        }
    }

    /**
     * Stage 1 of GPX share: validates [snapshot] against one consistent [latestState],
     * formats GPX using the final export timestamp and age, and writes a unique temp file.
     */
    fun prepareShareGpx(
        snapshot: RecoveryReviewSnapshot,
        latestState: FlightsDisplay,
        fileStore: RecoveryExportFileStore,
        nowMs: Long,
    ): Pair<PreparedGpxShare?, RecoveryExportOutcome.Failed?> {
        val finalSnapshot = when (val prepared = RecoveryExporter.prepareExportSnapshot(snapshot, latestState)) {
            is PreparedExportResult.Ready -> prepared.snapshot
            is PreparedExportResult.Invalidated -> {
                return null to RecoveryExportOutcome.Failed(
                    "Review invalidated — refresh or reselect before sharing. ${prepared.validation.reasons.joinToString(" ")}",
                )
            }
        }
        val fileName = RecoveryExporter.gpxFileName(finalSnapshot.exportUtc, finalSnapshot.records.size)
        val gpxXml = RecoveryExporter.formatGpx(finalSnapshot)
        val file = try {
            fileStore.writeUniqueGpx(fileName, gpxXml)
        } catch (error: IOException) {
            return null to RecoveryExportOutcome.Failed(
                "Could not write GPX export file: ${error.message ?: "storage failure"}.",
            )
        } catch (error: IllegalArgumentException) {
            return null to RecoveryExportOutcome.Failed("Invalid GPX export filename.")
        }
        fileStore.cleanupExpired(nowMs = nowMs, keepDir = file.parentFile)
        return PreparedGpxShare(snapshot = snapshot, file = file, fileName = fileName) to null
    }

    /**
     * Stage 2 of GPX share: revalidates immediately before launching the share chooser.
     * Deletes the staged temporary folder if the review became invalid while preparing the file.
     */
    fun launchPreparedShareGpx(
        prepared: PreparedGpxShare,
        latestState: FlightsDisplay,
        shareLauncher: GpxShareLauncher,
    ): RecoveryExportOutcome {
        when (val validation = RecoveryExporter.validateReview(prepared.snapshot, latestState)) {
            ReviewValidation.Valid -> Unit
            is ReviewValidation.Invalidated -> {
                deleteQuietly(prepared.file.parentFile)
                return RecoveryExportOutcome.Failed(
                    "Review changed before share opened — refresh or reselect. ${validation.reasons.joinToString(" ")}",
                )
            }
        }
        return try {
            shareLauncher.share(prepared.file, prepared.fileName)
        } catch (error: SecurityException) {
            RecoveryExportOutcome.Failed(
                "Could not open share chooser (permission denied). Use QR Code or Save GPX instead.",
            )
        } catch (error: RuntimeException) {
            RecoveryExportOutcome.Failed(
                "Could not open share chooser: ${error.message ?: "no compatible app"}. Use QR Code or Save GPX instead.",
            )
        }
    }

    fun shareGpx(
        snapshot: RecoveryReviewSnapshot,
        latestState: FlightsDisplay,
        fileStore: RecoveryExportFileStore,
        shareLauncher: GpxShareLauncher,
        nowMs: Long,
    ): RecoveryExportOutcome {
        val (prepared, error) = prepareShareGpx(snapshot, latestState, fileStore, nowMs)
        if (prepared == null) {
            return error ?: RecoveryExportOutcome.Failed("Could not prepare GPX export.")
        }
        return launchPreparedShareGpx(prepared, latestState, shareLauncher)
    }

    fun prepareSaveGpx(
        snapshot: RecoveryReviewSnapshot,
        latestState: FlightsDisplay,
    ): Pair<PendingGpxSave?, RecoveryExportOutcome.Failed?> {
        val finalSnapshot = when (val prepared = RecoveryExporter.prepareExportSnapshot(snapshot, latestState)) {
            is PreparedExportResult.Ready -> prepared.snapshot
            is PreparedExportResult.Invalidated -> {
                return null to RecoveryExportOutcome.Failed(
                    "Review invalidated — refresh or reselect before saving. ${prepared.validation.reasons.joinToString(" ")}",
                )
            }
        }
        val fileName = RecoveryExporter.gpxFileName(finalSnapshot.exportUtc, finalSnapshot.records.size)
        val gpxXml = RecoveryExporter.formatGpx(finalSnapshot)
        return PendingGpxSave(snapshot = snapshot, fileName = fileName, gpxXml = gpxXml) to null
    }

    fun completeSaveGpx(
        pending: PendingGpxSave,
        latestState: FlightsDisplay,
        destinationSelected: Boolean,
        writer: GpxSaveWriter,
    ): RecoveryExportOutcome {
        if (!destinationSelected) {
            return RecoveryExportOutcome.Cancelled("Save GPX cancelled.")
        }
        val finalSnapshot = when (val prepared = RecoveryExporter.prepareExportSnapshot(pending.snapshot, latestState)) {
            is PreparedExportResult.Ready -> prepared.snapshot
            is PreparedExportResult.Invalidated -> {
                return RecoveryExportOutcome.Failed(
                    "Review changed while choosing a destination — file was not written. ${prepared.validation.reasons.joinToString(" ")}",
                )
            }
        }
        val finalGpxXml = RecoveryExporter.formatGpx(finalSnapshot)
        return try {
            writer.writeToDestination(finalGpxXml, pending.fileName)
        } catch (error: IOException) {
            RecoveryExportOutcome.Failed("Failed to save GPX: ${error.message ?: "storage error"}.")
        } catch (error: SecurityException) {
            RecoveryExportOutcome.Failed("Failed to save GPX: destination permission denied.")
        } catch (error: RuntimeException) {
            RecoveryExportOutcome.Failed("Failed to save GPX: ${error.message ?: "storage error"}.")
        }
    }

    private fun deleteQuietly(dir: File?) {
        if (dir == null) return
        try {
            dir.deleteRecursively()
        } catch (_: SecurityException) {
            // Best-effort cleanup of stale temporary share file.
        }
    }
}
