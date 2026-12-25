package com.meshand.app.domain.flightlog

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.util.UUID
import java.util.zip.CRC32

sealed interface FlightJournalEntry {
    data class Action(val value: FlightAction, val appliedAt: Long) : FlightJournalEntry
    data class Conflict(val value: FlightAction) : FlightJournalEntry
    data class Evidence(val value: FlightEvidence) : FlightJournalEntry
    data class Warning(val value: FlightWarning) : FlightJournalEntry
    data class Binding(
        val wave: String, val station: String, val receiver: String, val session: String, val verifiedAt: Long,
    ) : FlightJournalEntry
    data class Gap(val value: FlightGap) : FlightJournalEntry
    data class WarningDelivery(val value: FlightWarningDelivery) : FlightJournalEntry
}

data class SequencedFrame(val sequence: Long, val entries: List<FlightJournalEntry>)

data class SequencedJournalRead(
    val frames: List<SequencedFrame>,
    val faults: List<String> = emptyList(),
    val writable: Boolean = true,
)

data class FlightJournalRead(
    val entries: List<FlightJournalEntry>,
    val faults: List<String> = emptyList(),
    val writable: Boolean = true,
)

interface FlightJournal {
    fun read(): FlightJournalRead

    /** Publish the complete frame together, or throw IOException before publication. */
    @Throws(IOException::class)
    fun append(entries: List<FlightJournalEntry>)
}

class MemoryFlightJournal : FlightJournal {
    private val entries = mutableListOf<FlightJournalEntry>()
    @Synchronized override fun read() = FlightJournalRead(entries.toList())
    @Synchronized override fun append(entries: List<FlightJournalEntry>) {
        this.entries.addAll(entries)
    }
}

/**
 * Single writer per private directory. Each frame lives in a separately published file, so a
 * torn pending write cannot hide later transactions and is retained for diagnosis. Same-directory
 * rename is the publication point. File contents are synced before publication.
 */
open class FileFlightJournal(private val directory: File) : FlightJournal {
    private var nextSequence: Long? = null
    private val committedName = Regex("[0-9]{16}\\.frame")

    @Synchronized override fun read(): FlightJournalRead {
        if (!directory.exists()) {
            nextSequence = 1
            return FlightJournalRead(emptyList())
        }
        val files = directory.listFiles() ?: return unreadable(emptyList(), "Cannot list journal")
        val pending = files.filter { it.name.endsWith(".pending") }.sortedBy { it.name }
            .map { "Interrupted or unpublished frame: ${it.name}" }
        val entries = mutableListOf<FlightJournalEntry>()
        var sequence = 1L
        for (file in files.filter { committedName.matches(it.name) }.sortedBy { it.name }) {
            if (file.name != frameName(sequence)) {
                return unreadable(entries, "Missing journal frame ${frameName(sequence)}", pending)
            }
            try {
                if (file.length() !in 12L..MAX_FRAME_BYTES.toLong()) throw IOException("Invalid frame size")
                entries.addAll(decodeFrame(file.readBytes()))
            } catch (e: IOException) {
                return unreadable(entries, "Unreadable frame ${file.name}: ${e.message}", pending)
            } catch (e: IllegalArgumentException) {
                return unreadable(entries, "Invalid frame ${file.name}: ${e.message}", pending)
            }
            sequence++
        }
        nextSequence = sequence
        return FlightJournalRead(entries, pending)
    }

    @Synchronized override fun append(entries: List<FlightJournalEntry>) {
        if (entries.isEmpty()) return
        if (nextSequence == null) read()
        val sequence = nextSequence ?: throw IOException("Journal requires recovery")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create journal directory")
        val destination = File(directory, frameName(sequence))
        val bytes = encodeFrame(entries)
        try {
            RandomAccessFile(File(directory, "writer.lock"), "rw").use { writer ->
                val lock = try {
                    writer.channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                } ?: throw IOException("Journal has another writer")
                lock.use {
                    if (destination.exists()) throw IOException("Journal advanced; reopen the projection")
                    val pending = File(directory, "${destination.name}.${UUID.randomUUID()}.pending")
                    FileOutputStream(pending).use { output ->
                        output.write(bytes)
                        output.fd.sync()
                    }
                    if (!pending.renameTo(destination)) throw IOException("Cannot publish frame ${destination.name}")
                    nextSequence = sequence + 1
                }
            }
        } catch (error: IOException) {
            // A handle close can fail after publication. The action is already committed.
            if (nextSequence == sequence) throw error
        }
    }

    private fun unreadable(entries: List<FlightJournalEntry>, fault: String, pending: List<String> = emptyList()): FlightJournalRead {
        nextSequence = null
        return FlightJournalRead(entries.toList(), pending + fault, writable = false)
    }

    private fun frameName(sequence: Long) = sequence.toString().padStart(16, '0') + ".frame"

    data class JournalDirectoryInfo(
        val latestSequence: Long,
        val frameSizes: LongArray,
        val pendingFaults: List<String>,
        val contiguous: Boolean,
    )

    @Synchronized fun currentSequence(): Long = (nextSequence ?: 1L) - 1L

    /** Lightweight directory inspection (no frame bodies decoded). */
    @Synchronized fun inspectDirectory(): JournalDirectoryInfo {
        if (!directory.exists()) {
            return JournalDirectoryInfo(0L, LongArray(0), emptyList(), contiguous = true)
        }
        val files = directory.listFiles() ?: return JournalDirectoryInfo(
            0L, LongArray(0), listOf("Cannot list journal"), contiguous = false,
        )
        val pending = files.filter { it.name.endsWith(".pending") }.sortedBy { it.name }
            .map { "Interrupted or unpublished frame: ${it.name}" }
        val committed = files.filter { committedName.matches(it.name) }.sortedBy { it.name }
        val sizes = LongArray(committed.size)
        var contiguous = true
        for ((idx, file) in committed.withIndex()) {
            val expected = frameName(idx.toLong() + 1L)
            if (file.name != expected) {
                contiguous = false
                break
            }
            sizes[idx] = file.length()
        }
        return JournalDirectoryInfo(committed.size.toLong(), sizes, pending, contiguous)
    }

    /** Verifies CRC32 of a single frame file and returns its stored checksum, or null if invalid. */
    fun frameCrc32(sequence: Long): Int? {
        if (sequence < 1L) return null
        val file = File(directory, frameName(sequence))
        if (!file.isFile || file.length() !in 12L..MAX_FRAME_BYTES.toLong()) return null
        return try {
            val bytes = file.readBytes()
            val payloadLength = bytes.size - 4
            val crc = CRC32().apply { update(bytes, 0, payloadLength) }
            val expected = DataInputStream(ByteArrayInputStream(bytes, payloadLength, 4)).use { it.readInt() }
            if (expected == crc.value.toInt()) expected else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Decodes frames in `[fromSequence..toSequence]` inclusive.
     * When [updateNextSequence] is true, sets the writer sequence to `toSequence + 1` on success.
     */
    fun readRange(fromSequence: Long, toSequence: Long, updateNextSequence: Boolean = false): FlightJournalRead {
        if (fromSequence > toSequence) {
            if (updateNextSequence) synchronized(this) { nextSequence = toSequence + 1L }
            return FlightJournalRead(emptyList())
        }
        val entries = mutableListOf<FlightJournalEntry>()
        for (seq in fromSequence..toSequence) {
            val file = File(directory, frameName(seq))
            if (!file.isFile) {
                return if (updateNextSequence) {
                    synchronized(this) { unreadable(entries, "Missing journal frame ${frameName(seq)}") }
                } else {
                    FlightJournalRead(entries.toList(), listOf("Missing journal frame ${frameName(seq)}"), writable = false)
                }
            }
            try {
                if (file.length() !in 12L..MAX_FRAME_BYTES.toLong()) throw IOException("Invalid frame size")
                entries.addAll(decodeFrame(file.readBytes()))
            } catch (e: IOException) {
                return if (updateNextSequence) {
                    synchronized(this) { unreadable(entries, "Unreadable frame ${file.name}: ${e.message}") }
                } else {
                    FlightJournalRead(entries.toList(), listOf("Unreadable frame ${file.name}: ${e.message}"), writable = false)
                }
            } catch (e: IllegalArgumentException) {
                return if (updateNextSequence) {
                    synchronized(this) { unreadable(entries, "Invalid frame ${file.name}: ${e.message}") }
                } else {
                    FlightJournalRead(entries.toList(), listOf("Invalid frame ${file.name}: ${e.message}"), writable = false)
                }
            }
        }
        if (updateNextSequence) {
            synchronized(this) { nextSequence = toSequence + 1L }
        }
        return FlightJournalRead(entries)
    }

    /**
     * Decodes frames in `[fromSequence..toSequence]` inclusive, preserving each frame's exact sequence number.
     * When [updateNextSequence] is true, sets the writer sequence to `toSequence + 1` on success.
     */
    open fun readWithSequences(fromSequence: Long, toSequence: Long, updateNextSequence: Boolean = false): SequencedJournalRead {
        if (fromSequence > toSequence) {
            if (updateNextSequence) synchronized(this) { nextSequence = toSequence + 1L }
            return SequencedJournalRead(emptyList())
        }
        val frames = mutableListOf<SequencedFrame>()
        for (seq in fromSequence..toSequence) {
            val file = File(directory, frameName(seq))
            if (!file.isFile) {
                return if (updateNextSequence) {
                    synchronized(this) { nextSequence = null }
                    SequencedJournalRead(frames.toList(), listOf("Missing journal frame ${frameName(seq)}"), writable = false)
                } else {
                    SequencedJournalRead(frames.toList(), listOf("Missing journal frame ${frameName(seq)}"), writable = false)
                }
            }
            try {
                if (file.length() !in 12L..MAX_FRAME_BYTES.toLong()) throw IOException("Invalid frame size")
                frames.add(SequencedFrame(seq, decodeFrame(file.readBytes())))
            } catch (e: IOException) {
                if (updateNextSequence) synchronized(this) { nextSequence = null }
                return SequencedJournalRead(frames.toList(), listOf("Unreadable frame ${file.name}: ${e.message}"), writable = false)
            } catch (e: IllegalArgumentException) {
                if (updateNextSequence) synchronized(this) { nextSequence = null }
                return SequencedJournalRead(frames.toList(), listOf("Invalid frame ${file.name}: ${e.message}"), writable = false)
            }
        }
        if (updateNextSequence) {
            synchronized(this) { nextSequence = toSequence + 1L }
        }
        return SequencedJournalRead(frames)
    }

    /**
     * Reads only the requested immutable committed `.frame` files without mutating `nextSequence`
     * or holding the journal writer lock, allowing lock-free selective resolution.
     */
    open fun readFrames(sequences: Collection<Long>): SequencedJournalRead {
        if (sequences.isEmpty()) return SequencedJournalRead(emptyList())
        val sorted = sequences.distinct().sorted()
        val frames = ArrayList<SequencedFrame>(sorted.size)
        for (seq in sorted) {
            if (seq < 1L) {
                return SequencedJournalRead(frames, listOf("Invalid frame sequence $seq"), writable = false)
            }
            val file = File(directory, frameName(seq))
            if (!file.isFile) {
                return SequencedJournalRead(frames, listOf("Missing journal frame ${frameName(seq)}"), writable = false)
            }
            try {
                if (file.length() !in 12L..MAX_FRAME_BYTES.toLong()) throw IOException("Invalid frame size")
                frames.add(SequencedFrame(seq, decodeFrame(file.readBytes())))
            } catch (e: IOException) {
                return SequencedJournalRead(frames, listOf("Unreadable frame ${file.name}: ${e.message}"), writable = false)
            } catch (e: IllegalArgumentException) {
                return SequencedJournalRead(frames, listOf("Invalid frame ${file.name}: ${e.message}"), writable = false)
            }
        }
        return SequencedJournalRead(frames)
    }
}

private const val FRAME_VERSION = 0x42480201
private const val MAX_FRAME_BYTES = 16 * 1024 * 1024
private const val MAX_ITEMS = 100_000

private fun encodeFrame(entries: List<FlightJournalEntry>): ByteArray {
    val buffer = ByteArrayOutputStream()
    DataOutputStream(buffer).use { out ->
        out.writeInt(FRAME_VERSION)
        out.writeCount(entries.size)
        entries.forEach { out.writeEntry(it) }
    }
    val payload = buffer.toByteArray()
    if (payload.size > MAX_FRAME_BYTES - 4) throw IOException("Journal frame is too large")
    val crc = CRC32().apply { update(payload) }
    DataOutputStream(buffer).use { it.writeInt(crc.value.toInt()) }
    return buffer.toByteArray()
}

private fun decodeFrame(bytes: ByteArray): List<FlightJournalEntry> {
    val payloadLength = bytes.size - 4
    val crc = CRC32().apply { update(bytes, 0, payloadLength) }
    val expected = DataInputStream(ByteArrayInputStream(bytes, payloadLength, 4)).use { it.readInt() }
    if (expected != crc.value.toInt()) throw IOException("Frame checksum mismatch")
    return DataInputStream(ByteArrayInputStream(bytes, 0, payloadLength)).use { input ->
        if (input.readInt() != FRAME_VERSION) throw IOException("Unsupported frame version")
        val records = List(input.readCount()) { input.readEntry() }
        if (input.read() != -1) throw IOException("Unexpected frame contents")
        records
    }
}

private fun DataOutputStream.writeCount(count: Int) {
    if (count !in 0..MAX_ITEMS) throw IOException("Invalid item count")
    writeInt(count)
}

private fun DataInputStream.readCount(): Int =
    readInt().also { if (it !in 0..MAX_ITEMS) throw IOException("Invalid item count") }

private fun DataOutputStream.optionalString(value: String?) {
    writeBoolean(value != null)
    if (value != null) writeUTF(value)
}

private fun DataInputStream.optionalString(): String? = if (readBoolean()) readUTF() else null

private fun DataOutputStream.optionalLong(value: Long?) {
    writeBoolean(value != null)
    if (value != null) writeLong(value)
}

private fun DataInputStream.optionalLong(): Long? = if (readBoolean()) readLong() else null

private fun DataOutputStream.strings(values: Set<String>) {
    writeCount(values.size)
    values.sorted().forEach(::writeUTF)
}

private fun DataInputStream.strings(): Set<String> = List(readCount()) { readUTF() }.toSet()

private fun DataOutputStream.member(value: FlightMember) {
    writeUTF(value.node)
    writeUTF(value.flight)
}

private fun DataInputStream.member() = FlightMember(readUTF(), readUTF())

private fun DataOutputStream.action(value: FlightAction) {
    writeUTF(value.id)
    writeUTF(value.wave)
    writeUTF(value.originStation)
    writeLong(value.authoredAt)
    writeUTF(value.kind.name)
    strings(value.selected)
    strings(value.removed)
    writeCount(value.members.size)
    value.members.forEach { member(it) }
    optionalLong(value.effectiveAt)
    optionalString(value.reason)
    optionalLong(value.expectedCount?.toLong())
    optionalLong(value.latestEndAt)
    optionalString(value.receiver)
    optionalString(value.operator)
    optionalString(value.term)
    optionalLong(value.sequence)
    strings(value.parents)
    optionalString(value.targetAction)
}

private fun DataInputStream.action() = FlightAction(
    id = readUTF(), wave = readUTF(), originStation = readUTF(), authoredAt = readLong(),
    kind = ActionKind.valueOf(readUTF()), selected = strings(), removed = strings(),
    members = List(readCount()) { member() }, effectiveAt = optionalLong(), reason = optionalString(),
    expectedCount = optionalLong()?.toInt(), latestEndAt = optionalLong(), receiver = optionalString(),
    operator = optionalString(), term = optionalString(), sequence = optionalLong(), parents = strings(),
    targetAction = optionalString(),
)

private fun DataOutputStream.observation(value: FlightObservation) {
    writeUTF(value.id)
    writeUTF(value.wave)
    writeUTF(value.node)
    writeUTF(value.station)
    optionalString(value.receiver)
    optionalString(value.session)
    optionalLong(value.measuredAt)
    writeLong(value.receivedAt)
    writeUTF(value.source.name)
    writeBoolean(value.point != null)
    value.point?.let {
        writeDouble(it.latitude)
        writeDouble(it.longitude)
        writeUTF(it.zone.name)
    }
    writeLong(value.timeUncertaintyMs)
    optionalString(value.rawGpsTime)
    writeBoolean(value.invalidGpsTime)
    writeLong(value.receiptUncertaintyMs)
}

private fun DataInputStream.observation() = FlightObservation(
    id = readUTF(), wave = readUTF(), node = readUTF(), station = readUTF(), receiver = optionalString(),
    session = optionalString(), measuredAt = optionalLong(), receivedAt = readLong(),
    source = ObservationSource.valueOf(readUTF()),
    point = if (readBoolean()) FlightPoint(readDouble(), readDouble(), PointZone.valueOf(readUTF())) else null,
    timeUncertaintyMs = readLong(), rawGpsTime = optionalString(), invalidGpsTime = readBoolean(),
    receiptUncertaintyMs = readLong(),
)

private fun DataOutputStream.warning(value: FlightWarning) {
    writeUTF(value.kind.name)
    member(value.member)
    writeLong(value.thresholdOrReceiptAt)
    writeLong(value.eligibleAt)
    writeLong(value.detectedAt)
    writeLong(value.dueAt)
    writeBoolean(value.observation != null)
    value.observation?.let { observation(it) }
    optionalLong(value.originalDueAt)
    optionalLong(value.resumedAt)
}

private fun DataInputStream.warning() = FlightWarning(
    kind = WarningKind.valueOf(readUTF()), member = member(), thresholdOrReceiptAt = readLong(),
    eligibleAt = readLong(), detectedAt = readLong(), dueAt = readLong(),
    observation = if (readBoolean()) observation() else null, originalDueAt = optionalLong(), resumedAt = optionalLong(),
)

internal fun DataOutputStream.writeEntry(entry: FlightJournalEntry) {
    when (entry) {
        is FlightJournalEntry.Action -> { writeByte(1); action(entry.value); writeLong(entry.appliedAt) }
        is FlightJournalEntry.Conflict -> { writeByte(2); action(entry.value) }
        is FlightJournalEntry.Evidence -> {
            writeByte(3)
            observation(entry.value.observation)
            optionalString(entry.value.issue?.name)
        }
        is FlightJournalEntry.Warning -> { writeByte(4); warning(entry.value) }
        is FlightJournalEntry.Binding -> {
            writeByte(5)
            writeUTF(entry.wave)
            writeUTF(entry.station)
            writeUTF(entry.receiver)
            writeUTF(entry.session)
            writeLong(entry.verifiedAt)
        }
        is FlightJournalEntry.Gap -> {
            writeByte(6)
            val gap = entry.value
            writeUTF(gap.id)
            writeLong(gap.from)
            writeUTF(gap.cause.name)
            writeUTF(gap.receiver)
            optionalString(gap.retiredSession)
            optionalLong(gap.until)
        }
        is FlightJournalEntry.WarningDelivery -> {
            writeByte(7)
            val d = entry.value
            writeUTF(d.kind.name)
            writeUTF(d.flight)
            writeLong(d.origin)
            optionalString(d.observationId)
            writeUTF(d.outcome.name)
            writeLong(d.updatedAt)
            optionalLong(d.postedAt)
            writeInt(d.attempts)
            optionalString(d.detail)
        }
    }
}

internal fun DataInputStream.readEntry(): FlightJournalEntry = when (readUnsignedByte()) {
    1 -> FlightJournalEntry.Action(action(), readLong())
    2 -> FlightJournalEntry.Conflict(action())
    3 -> FlightJournalEntry.Evidence(FlightEvidence(observation(), optionalString()?.let(EvidenceIssue::valueOf)))
    4 -> FlightJournalEntry.Warning(warning())
    5 -> FlightJournalEntry.Binding(readUTF(), readUTF(), readUTF(), readUTF(), readLong())
    6 -> FlightJournalEntry.Gap(FlightGap(readUTF(), readLong(), GapCause.valueOf(readUTF()), readUTF(), optionalString(), optionalLong()))
    7 -> FlightJournalEntry.WarningDelivery(
        FlightWarningDelivery(
            kind = WarningKind.valueOf(readUTF()),
            flight = readUTF(),
            origin = readLong(),
            observationId = optionalString(),
            outcome = DeliveryOutcome.valueOf(readUTF()),
            updatedAt = readLong(),
            postedAt = optionalLong(),
            attempts = readInt(),
            detail = optionalString(),
        ),
    )
    else -> throw IOException("Unknown journal record type")
}
