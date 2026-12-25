package com.meshand.app.data.storage

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException

private const val TAG = "Bloodhound/Store"

/**
 * Trails, pins, chat messages, geofence, roster, launch timers, and append-only packet journal
 * saved in the app's private storage so they survive restarts. Call off the main thread.
 */
class LocalStore(context: Context) {
    private val dir = File(context.filesDir, "store")

    private val _sizeBytes = MutableStateFlow(0L)

    /** Total size of the saved files. */
    val sizeBytes: StateFlow<Long> = _sizeBytes.asStateFlow()

    fun read(name: String): String? = try {
        File(dir, name).takeIf { it.isFile }?.readText()
    } catch (e: IOException) {
        Log.w(TAG, "Reading $name failed", e)
        null
    } finally {
        updateSize()
    }

    /** Writes via a temporary file and a rename, so a crash never leaves a half-written file. */
    @Synchronized
    fun write(name: String, text: String) {
        try {
            dir.mkdirs()
            val tmp = File(dir, "$name.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(File(dir, name))) throw IOException("rename failed")
        } catch (e: IOException) {
            Log.w(TAG, "Saving $name failed", e)
        }
        updateSize()
    }

    /** Appends a single line to an append-only durable journal (returns false on I/O error). */
    @Synchronized
    fun appendLine(name: String, line: String): Boolean = try {
        dir.mkdirs()
        File(dir, name).appendText(line + "\n")
        updateSize()
        true
    } catch (e: IOException) {
        Log.e(TAG, "Appending to $name failed", e)
        false
    }

    @Synchronized
    fun delete(name: String) {
        File(dir, name).delete()
        updateSize()
    }

    private fun updateSize() {
        _sizeBytes.value = dir.listFiles()?.sumOf { it.length() } ?: 0L
    }

    companion object {
        const val TRAILS_FILE = "trails.tsv"
        const val PINS_FILE = "pins.tsv"
        const val CHAT_FILE = "chat.tsv"
        const val GEOFENCE_FILE = "geofence.tsv"
        const val ROSTER_FILE = "roster.csv"
        const val LAUNCH_TIMERS_FILE = "launch_timers.tsv"
        const val PACKETS_JOURNAL_FILE = "packets_journal.csv"
    }
}
