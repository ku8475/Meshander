package com.meshand.app.data.recovery

import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Manages temporary GPX export files inside a dedicated cache subfolder exposed by FileProvider.
 * Uses unique per-export subdirectories, atomic temp-file writes, and best-effort expiry cleanup.
 * Never logs file contents or coordinates.
 */
class RecoveryExportFileStore(
    private val exportRootDir: File,
) {
    /**
     * Writes [gpxXml] as UTF-8 into a unique subdirectory under [exportRootDir].
     * Leaves no partial file behind if writing or renaming fails.
     */
    @Throws(IOException::class)
    fun writeUniqueGpx(fileName: String, gpxXml: String): File {
        require(isSafeGpxFileName(fileName)) { "Unsafe GPX export filename: $fileName" }
        if (!exportRootDir.exists() && !exportRootDir.mkdirs()) {
            throw IOException("Could not create recovery export directory.")
        }
        val uniqueDir = File(exportRootDir, UUID.randomUUID().toString())
        if (!uniqueDir.mkdirs()) {
            throw IOException("Could not create unique recovery export folder.")
        }
        val tmpFile = File(uniqueDir, "$fileName.tmp")
        val targetFile = File(uniqueDir, fileName)
        try {
            tmpFile.outputStream().use { out ->
                out.write(gpxXml.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            if (!tmpFile.renameTo(targetFile)) {
                throw IOException("Could not finalize GPX export file.")
            }
            return targetFile
        } catch (error: IOException) {
            tmpFile.delete()
            targetFile.delete()
            uniqueDir.delete()
            throw error
        } catch (error: SecurityException) {
            tmpFile.delete()
            targetFile.delete()
            uniqueDir.delete()
            throw IOException("Storage permission denied while writing GPX export.", error)
        }
    }

    /**
     * Best-effort cleanup of expired export subdirectories, never deleting [keepDir].
     */
    fun cleanupExpired(
        nowMs: Long,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        keepDir: File? = null,
    ): Int {
        if (!exportRootDir.isDirectory) return 0
        val children = try {
            exportRootDir.listFiles()
        } catch (_: SecurityException) {
            return 0
        } ?: return 0

        val keepCanonical = try {
            keepDir?.canonicalFile
        } catch (_: IOException) {
            keepDir
        }
        var deleted = 0
        for (child in children) {
            val childCanonical = try {
                child.canonicalFile
            } catch (_: IOException) {
                child
            }
            if (keepCanonical != null && childCanonical == keepCanonical) continue
            val ageMs = nowMs - child.lastModified()
            if (ageMs >= maxAgeMs) {
                if (deleteQuietly(child)) deleted++
            }
        }
        return deleted
    }

    private fun deleteQuietly(file: File): Boolean = try {
        file.deleteRecursively()
    } catch (_: SecurityException) {
        false
    }

    companion object {
        const val EXPORT_SUBDIR = "recovery_exports"
        const val DEFAULT_MAX_AGE_MS = 2L * 60L * 60L * 1000L
        private val SAFE_FILE_NAME = Regex("[A-Za-z0-9._-]+\\.gpx")

        fun isSafeGpxFileName(name: String): Boolean =
            SAFE_FILE_NAME.matches(name) && !name.contains("..") && !name.contains('/') && !name.contains('\\')
    }
}
