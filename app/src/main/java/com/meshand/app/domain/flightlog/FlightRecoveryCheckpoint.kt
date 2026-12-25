package com.meshand.app.domain.flightlog

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32

/**
 * Compact sorted measurement-time -> frame-sequence index for admitted observations omitted from
 * `activeEvidence`. Enables O(log n) lookup and selective pre-dispatch loading of conflicting or
 * out-of-order frames without reading the whole journal.
 */
data class OmittedNodeIndex(
    val node: String,
    val maxPreCheckpointReceivedAt: Long,
    val measuredAt: LongArray,
    val frameSeqs: LongArray,
)

/**
 * Validated recovery checkpoint referencing an exact prefix of committed journal frames.
 * Raw `.frame` files remain the permanent source of truth; any missing, corrupt, or mismatched
 * checkpoint automatically falls back to full frame-by-frame replay.
 */
data class FlightCheckpoint(
    val wave: String,
    val station: String,
    val throughSequence: Long,
    val tailFrameCrc32: Int,
    val frameSizesDigest: String,
    val lastDurableAt: Long?,
    val lastDurableSession: String?,
    val assignedReceiver: String,
    val retiredSessions: Set<String>,
    val actions: List<FlightJournalEntry.Action>,
    val conflicts: List<FlightJournalEntry.Conflict>,
    val gaps: List<FlightJournalEntry.Gap>,
    val warnings: List<FlightJournalEntry.Warning>,
    val seen: Set<String>,
    val activeEvidence: List<FlightJournalEntry.Evidence>,
    val warningDeliveries: List<FlightJournalEntry.WarningDelivery> = emptyList(),
    val activeEvidenceOrder: LongArray = LongArray(0),
    val omittedNodeIndices: List<OmittedNodeIndex> = emptyList(),
)

interface FlightCheckpointStore {
    fun read(): FlightCheckpoint?
    fun readWithReason(): Pair<FlightCheckpoint?, String?> = read()?.let { it to null } ?: (null to "checkpoint_unavailable")
    fun write(checkpoint: FlightCheckpoint): Boolean
    fun hasInterruptedPending(): Boolean = false
    fun pendingFaults(): List<String> = emptyList()
}

/**
 * Atomic CRC32-protected checkpoint sidecar stored beside a wave's frame directory.
 * Writes to `<name>.<uuid>.pending`, fsyncs, and replaces via `Files.move(..., REPLACE_EXISTING)`.
 * The previous valid checkpoint is never deleted before replacement.
 */
class FileFlightCheckpointStore(private val file: File) : FlightCheckpointStore {
    @Synchronized
    override fun read(): FlightCheckpoint? = readWithReason().first

    @Synchronized
    override fun readWithReason(): Pair<FlightCheckpoint?, String?> {
        if (!file.isFile) return null to "checkpoint_missing"
        return try {
            val len = file.length()
            if (len !in 12L..MAX_CHECKPOINT_BYTES.toLong()) return null to "checkpoint_corrupt"
            decodeCheckpoint(file.readBytes()) to null
        } catch (e: IncompatibleCheckpointVersionException) {
            null to "checkpoint_incompatible_version"
        } catch (_: Exception) {
            null to "checkpoint_corrupt"
        }
    }

    @Synchronized
    override fun write(checkpoint: FlightCheckpoint): Boolean {
        val bytes = try {
            encodeCheckpoint(checkpoint)
        } catch (_: IOException) {
            return false
        }
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) return false
        val pending = File(parent, "${file.name}.${UUID.randomUUID()}.pending")
        return try {
            FileOutputStream(pending).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            try {
                Files.move(
                    pending.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    pending.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            true
        } catch (_: Exception) {
            pending.delete()
            false
        }
    }

    override fun hasInterruptedPending(): Boolean = pendingFaults().isNotEmpty()

    override fun pendingFaults(): List<String> {
        val parent = file.parentFile ?: return emptyList()
        if (!parent.isDirectory) return emptyList()
        val prefix = "${file.name}."
        return parent.listFiles()
            ?.filter { it.name.startsWith(prefix) && it.name.endsWith(".pending") }
            ?.sortedBy { it.name }
            ?.map { "Interrupted checkpoint write: ${it.name}" }
            .orEmpty()
    }
}

internal fun computeFrameSizesDigest(frameSizes: LongArray, throughSequence: Long): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buf = ByteArrayOutputStream()
    DataOutputStream(buf).use { out ->
        out.writeLong(throughSequence)
        for (i in 0 until throughSequence.toInt()) {
            out.writeLong(i.toLong() + 1L)
            out.writeLong(frameSizes[i])
        }
    }
    digest.update(buf.toByteArray())
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private const val CHECKPOINT_VERSION = 0x42480303
private const val MAX_CHECKPOINT_BYTES = 32 * 1024 * 1024
private const val MAX_INDEX_ENTRIES = 2_000_000

private class IncompatibleCheckpointVersionException(version: Int) :
    IOException("Unsupported checkpoint version: 0x${version.toString(16)}")

private fun DataOutputStream.writeZigZagVarLong(value: Long) {
    var v = (value shl 1) xor (value shr 63)
    while ((v and 0x7FL.inv()) != 0L) {
        writeByte(((v and 0x7FL) or 0x80L).toInt())
        v = v ushr 7
    }
    writeByte(v.toInt())
}

private fun DataInputStream.readZigZagVarLong(): Long {
    var result = 0L
    var shift = 0
    while (shift < 70) {
        val b = readUnsignedByte()
        result = result or ((b and 0x7F).toLong() shl shift)
        if ((b and 0x80) == 0) {
            return (result ushr 1) xor -(result and 1L)
        }
        shift += 7
    }
    throw IOException("Malformed varlong in checkpoint")
}

private fun encodeCheckpoint(cp: FlightCheckpoint): ByteArray {
    val buffer = ByteArrayOutputStream()
    DataOutputStream(buffer).use { out ->
        out.writeInt(CHECKPOINT_VERSION)
        out.writeUTF(cp.wave)
        out.writeUTF(cp.station)
        out.writeLong(cp.throughSequence)
        out.writeInt(cp.tailFrameCrc32)
        out.writeUTF(cp.frameSizesDigest)
        out.writeBoolean(cp.lastDurableAt != null)
        if (cp.lastDurableAt != null) out.writeLong(cp.lastDurableAt)
        out.writeBoolean(cp.lastDurableSession != null)
        if (cp.lastDurableSession != null) out.writeUTF(cp.lastDurableSession)
        out.writeUTF(cp.assignedReceiver)
        out.writeInt(cp.retiredSessions.size)
        cp.retiredSessions.sorted().forEach(out::writeUTF)
        out.writeInt(cp.seen.size)
        cp.seen.sorted().forEach(out::writeUTF)
        val combined = buildList<FlightJournalEntry> {
            addAll(cp.actions)
            addAll(cp.conflicts)
            addAll(cp.gaps)
            addAll(cp.warnings)
            addAll(cp.activeEvidence)
            addAll(cp.warningDeliveries)
        }
        out.writeInt(combined.size)
        for (entry in combined) out.writeEntry(entry)
        // Exact journal ordering for activeEvidence entries.
        out.writeInt(cp.activeEvidenceOrder.size)
        var prevOrder = 0L
        for (order in cp.activeEvidenceOrder) {
            out.writeZigZagVarLong(order - prevOrder)
            prevOrder = order
        }
        // Compact sorted omitted-node index (measurement time -> frame sequence).
        out.writeInt(cp.omittedNodeIndices.size)
        for (idx in cp.omittedNodeIndices) {
            out.writeUTF(idx.node)
            out.writeLong(idx.maxPreCheckpointReceivedAt)
            require(idx.measuredAt.size == idx.frameSeqs.size)
            out.writeInt(idx.measuredAt.size)
            var prevTime = 0L
            var prevSeq = 0L
            for (i in idx.measuredAt.indices) {
                val t = idx.measuredAt[i]
                val s = idx.frameSeqs[i]
                out.writeZigZagVarLong(t - prevTime)
                out.writeZigZagVarLong(s - prevSeq)
                prevTime = t
                prevSeq = s
            }
        }
    }
    val payload = buffer.toByteArray()
    if (payload.size > MAX_CHECKPOINT_BYTES - 4) throw IOException("Checkpoint exceeds max size")
    val crc = CRC32().apply { update(payload) }
    DataOutputStream(buffer).use { it.writeInt(crc.value.toInt()) }
    return buffer.toByteArray()
}

private fun decodeCheckpoint(bytes: ByteArray): FlightCheckpoint {
    val payloadLength = bytes.size - 4
    val crc = CRC32().apply { update(bytes, 0, payloadLength) }
    val expected = DataInputStream(ByteArrayInputStream(bytes, payloadLength, 4)).use { it.readInt() }
    if (expected != crc.value.toInt()) throw IOException("Checkpoint checksum mismatch")
    return DataInputStream(ByteArrayInputStream(bytes, 0, payloadLength)).use { input ->
        val version = input.readInt()
        if (version != CHECKPOINT_VERSION) throw IncompatibleCheckpointVersionException(version)
        val wave = input.readUTF()
        val station = input.readUTF()
        val throughSequence = input.readLong()
        val tailCrc = input.readInt()
        val digest = input.readUTF()
        val lastDurableAt = if (input.readBoolean()) input.readLong() else null
        val lastDurableSession = if (input.readBoolean()) input.readUTF() else null
        val assignedReceiver = input.readUTF()
        val retiredCount = input.readInt()
        require(retiredCount in 0..1_000_000)
        val retired = List(retiredCount) { input.readUTF() }.toSet()
        val seenCount = input.readInt()
        require(seenCount in 0..1_000_000)
        val seen = List(seenCount) { input.readUTF() }.toSet()
        val entryCount = input.readInt()
        require(entryCount in 0..1_000_000)
        val actions = mutableListOf<FlightJournalEntry.Action>()
        val conflicts = mutableListOf<FlightJournalEntry.Conflict>()
        val gaps = mutableListOf<FlightJournalEntry.Gap>()
        val warnings = mutableListOf<FlightJournalEntry.Warning>()
        val activeEvidence = mutableListOf<FlightJournalEntry.Evidence>()
        val warningDeliveries = mutableListOf<FlightJournalEntry.WarningDelivery>()
        repeat(entryCount) {
            when (val e = input.readEntry()) {
                is FlightJournalEntry.Action -> actions.add(e)
                is FlightJournalEntry.Conflict -> conflicts.add(e)
                is FlightJournalEntry.Gap -> gaps.add(e)
                is FlightJournalEntry.Warning -> warnings.add(e)
                is FlightJournalEntry.Evidence -> activeEvidence.add(e)
                is FlightJournalEntry.WarningDelivery -> warningDeliveries.add(e)
                is FlightJournalEntry.Binding -> Unit
            }
        }
        val orderCount = input.readInt()
        require(orderCount in 0..MAX_INDEX_ENTRIES)
        require(orderCount == activeEvidence.size)
        val activeOrder = LongArray(orderCount)
        var prevOrder = 0L
        for (i in 0 until orderCount) {
            prevOrder += input.readZigZagVarLong()
            activeOrder[i] = prevOrder
        }
        val nodeIndexCount = input.readInt()
        require(nodeIndexCount in 0..100_000)
        var totalIndexEntries = 0L
        val omittedIndices = ArrayList<OmittedNodeIndex>(nodeIndexCount)
        repeat(nodeIndexCount) {
            val node = input.readUTF()
            val maxRx = input.readLong()
            val count = input.readInt()
            require(count in 0..MAX_INDEX_ENTRIES)
            totalIndexEntries += count
            require(totalIndexEntries <= MAX_INDEX_ENTRIES)
            val times = LongArray(count)
            val seqs = LongArray(count)
            var prevTime = 0L
            var prevSeq = 0L
            for (i in 0 until count) {
                prevTime += input.readZigZagVarLong()
                prevSeq += input.readZigZagVarLong()
                require(prevSeq in 1L..throughSequence)
                times[i] = prevTime
                seqs[i] = prevSeq
            }
            omittedIndices.add(OmittedNodeIndex(node, maxRx, times, seqs))
        }
        if (input.read() != -1) throw IOException("Unexpected trailing checkpoint bytes")
        FlightCheckpoint(
            wave = wave,
            station = station,
            throughSequence = throughSequence,
            tailFrameCrc32 = tailCrc,
            frameSizesDigest = digest,
            lastDurableAt = lastDurableAt,
            lastDurableSession = lastDurableSession,
            assignedReceiver = assignedReceiver,
            retiredSessions = retired,
            actions = actions,
            conflicts = conflicts,
            gaps = gaps,
            warnings = warnings,
            seen = seen,
            activeEvidence = activeEvidence,
            warningDeliveries = warningDeliveries,
            activeEvidenceOrder = activeOrder,
            omittedNodeIndices = omittedIndices,
        )
    }
}
