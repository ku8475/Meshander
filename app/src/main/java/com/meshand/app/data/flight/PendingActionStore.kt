package com.meshand.app.data.flight

import com.meshand.app.domain.flightlog.ActionKind
import com.meshand.app.domain.flightlog.FlightAction
import com.meshand.app.domain.flightlog.FlightMember
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.UUID
import java.util.zip.CRC32

/**
 * Immutable operator action preserved across retries and process restarts so an ambiguous
 * storage fault can be reconciled against the committed journal without changing action IDs.
 */
data class PendingOperatorAction(
    val action: FlightAction,
    val expectedRevision: String?,
    val createdAtUtc: Long,
)

sealed interface PendingMarkerRead {
    data object Absent : PendingMarkerRead
    data class Saved(val pending: PendingOperatorAction) : PendingMarkerRead
    data class Unreadable(val detail: String) : PendingMarkerRead
}

data class PendingMarkerDecision(
    val operatorId: String,
    val recorderTerm: String,
    val atUtc: Long,
    val durableRevision: String?,
    val openNodeIds: Set<String>,
    val reason: String,
)

interface PendingActionStore {
    fun load(stationId: String, waveId: String): PendingOperatorAction?
    fun read(stationId: String, waveId: String): PendingMarkerRead = try {
        load(stationId, waveId)?.let { PendingMarkerRead.Saved(it) } ?: PendingMarkerRead.Absent
    } catch (_: Exception) {
        PendingMarkerRead.Unreadable("Could not read the saved action marker.")
    }
    fun save(pending: PendingOperatorAction): Boolean
    fun clear(stationId: String, waveId: String)
    fun archiveUnreadable(stationId: String, waveId: String, decision: PendingMarkerDecision) {
        throw IOException("Marker recovery storage is unavailable")
    }
}

class InMemoryPendingActionStore : PendingActionStore {
    private val map = LinkedHashMap<String, PendingOperatorAction>()

    @Synchronized
    override fun load(stationId: String, waveId: String): PendingOperatorAction? =
        map[WaveRegistry.waveKey(stationId, waveId)]

    @Synchronized
    override fun save(pending: PendingOperatorAction): Boolean {
        map[WaveRegistry.waveKey(pending.action.originStation, pending.action.wave)] = pending
        return true
    }

    @Synchronized
    override fun clear(stationId: String, waveId: String) {
        map.remove(WaveRegistry.waveKey(stationId, waveId))
    }
}

/**
 * Atomic CRC32-checked binary store for one pending operator action per station/wave.
 * Uses fsync + atomic rename so a torn write never corrupts a previously saved action.
 */
class FilePendingActionStore(private val baseDir: File) : PendingActionStore {
    private fun fileFor(stationId: String, waveId: String): File =
        File(baseDir, "${WaveRegistry.waveKey(stationId, waveId)}.pending-action")

    @Synchronized
    override fun load(stationId: String, waveId: String): PendingOperatorAction? =
        when (val marker = read(stationId, waveId)) {
            PendingMarkerRead.Absent -> null
            is PendingMarkerRead.Saved -> marker.pending
            is PendingMarkerRead.Unreadable -> throw IOException(marker.detail)
        }

    @Synchronized
    override fun read(stationId: String, waveId: String): PendingMarkerRead {
        val path = fileFor(stationId, waveId).toPath()
        return try {
            val attributes = try {
                Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return PendingMarkerRead.Absent
            }
            if (!attributes.isRegularFile) return PendingMarkerRead.Unreadable("Action marker is not a regular file.")
            if (attributes.size() !in 12L..MAX_MARKER_BYTES) {
                return PendingMarkerRead.Unreadable("Action marker has an invalid length.")
            }
            val bytes = ByteArray(attributes.size().toInt())
            DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS)).use { input ->
                input.readFully(bytes)
                if (input.read() != -1) return PendingMarkerRead.Unreadable("Action marker changed while reading.")
            }
            val payloadLen = bytes.size - 4
            val crc = CRC32().apply { update(bytes, 0, payloadLen) }
            val storedCrc = DataInputStream(ByteArrayInputStream(bytes, payloadLen, 4)).use { it.readInt() }
            if (storedCrc != crc.value.toInt()) return PendingMarkerRead.Unreadable("Action marker checksum failed.")
            DataInputStream(ByteArrayInputStream(bytes, 0, payloadLen)).use { input ->
                if (input.readInt() != PENDING_ACTION_VERSION) {
                    return PendingMarkerRead.Unreadable("Action marker version is unsupported.")
                }
                val expectedRev = input.readOptString()
                val createdAtUtc = input.readLong()
                val action = input.readAction()
                if (action.originStation != stationId || action.wave != waveId) {
                    return PendingMarkerRead.Unreadable("Action marker belongs to a different station or wave.")
                }
                if (input.read() != -1 || !validStructure(action, expectedRev)) {
                    return PendingMarkerRead.Unreadable("Action marker has invalid contents.")
                }
                PendingMarkerRead.Saved(PendingOperatorAction(action, expectedRev, createdAtUtc))
            }
        } catch (_: Exception) {
            PendingMarkerRead.Unreadable("Could not read the saved action marker.")
        }
    }

    @Synchronized
    override fun save(pending: PendingOperatorAction): Boolean {
        val action = pending.action
        when (val marker = read(action.originStation, action.wave)) {
            PendingMarkerRead.Absent -> Unit
            is PendingMarkerRead.Saved -> return marker.pending == pending
            is PendingMarkerRead.Unreadable -> return false
        }
        if (!validStructure(action, pending.expectedRevision)) return false
        val file = fileFor(action.originStation, action.wave)
        return try {
            val parent = file.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                throw IOException("Cannot create pending action directory")
            }
            val buffer = ByteArrayOutputStream()
            DataOutputStream(buffer).use { out ->
                out.writeInt(PENDING_ACTION_VERSION)
                out.writeOptString(pending.expectedRevision)
                out.writeLong(pending.createdAtUtc)
                out.writeAction(pending.action)
            }
            val payload = buffer.toByteArray()
            val crc = CRC32().apply { update(payload) }
            DataOutputStream(buffer).use { it.writeInt(crc.value.toInt()) }
            if (buffer.size() > MAX_MARKER_BYTES) return false
            val tmp = File(parent, "${file.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    buffer.writeTo(out)
                    out.fd.sync()
                }
                if (read(action.originStation, action.wave) != PendingMarkerRead.Absent) return false
                try {
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp.toPath(), file.toPath())
                }
            } finally {
                tmp.delete()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    override fun clear(stationId: String, waveId: String) {
        when (val marker = read(stationId, waveId)) {
            PendingMarkerRead.Absent -> Unit
            is PendingMarkerRead.Saved -> Files.delete(fileFor(stationId, waveId).toPath())
            is PendingMarkerRead.Unreadable -> throw IOException(marker.detail)
        }
    }

    @Synchronized
    override fun archiveUnreadable(stationId: String, waveId: String, decision: PendingMarkerDecision) {
        val fault = read(stationId, waveId) as? PendingMarkerRead.Unreadable
            ?: throw IOException("Marker changed during review")
        val source = fileFor(stationId, waveId).toPath()
        if (!Files.readAttributes(source, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) {
            throw IOException("Cannot archive a non-file action marker")
        }
        val waveDirectory = File(baseDir, WaveRegistry.waveKey(stationId, waveId))
        val recovery = Files.createDirectories(File(waveDirectory, "pending-action-recovery").toPath())
        val record = Files.createTempDirectory(recovery, "decision-")
        val note = buildString {
            appendLine("Decision: retain unreadable marker and resume from the durable journal")
            appendLine("Station: $stationId")
            appendLine("Wave: $waveId")
            appendLine("Recorder: ${decision.operatorId}")
            appendLine("Term: ${decision.recorderTerm}")
            appendLine("UTC: ${Instant.ofEpochMilli(decision.atUtc)}")
            appendLine("Durable revision: ${decision.durableRevision ?: "none"}")
            appendLine("Open tags: ${decision.openNodeIds.sorted().joinToString(", ")}")
            appendLine("Read fault: ${fault.detail}")
            appendLine("Operator notes: ${decision.reason}")
        }
        FileOutputStream(record.resolve("decision.txt").toFile()).use { output ->
            output.write(note.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        // The move is the completion point. If it fails, the original still blocks local writes.
        Files.move(source, record.resolve("marker.bin"), StandardCopyOption.ATOMIC_MOVE)
    }

    private fun validStructure(action: FlightAction, expectedRevision: String?): Boolean {
        val sequence = action.sequence ?: return false
        if (sequence <= 0 || action.id != "${action.wave}/${action.originStation}/a$sequence" ||
            action.operator.isNullOrBlank() || action.term.isNullOrBlank() ||
            action.parents != setOfNotNull(expectedRevision) || expectedRevision?.isBlank() == true ||
            action.receiver?.let { !isCanonicalNodeId(it) } == true ||
            action.expectedCount?.let { it !in 0..MAX_SIMULTANEOUS_OPEN_TAGS } == true
        ) return false
        val members = action.members
        if ((action.selected + action.removed + members.map { it.node }).any { !isCanonicalNodeId(it) } ||
            members.any { it.flight.isBlank() } || members.distinctBy { it.node }.size != members.size ||
            members.distinctBy { it.flight }.size != members.size ||
            action.effectiveAt?.let { it > action.authoredAt } == true ||
            action.latestEndAt?.let { end ->
                action.kind !in setOf(ActionKind.LAND, ActionKind.CORRECT_LANDING) ||
                    action.effectiveAt == null || end !in action.effectiveAt..action.authoredAt
            } == true
        ) return false
        return when (action.kind) {
            ActionKind.STAGE -> members.isEmpty() && action.selected.isNotEmpty() && action.removed.isEmpty()
            ActionKind.AMEND -> members.isEmpty() &&
                (action.selected.isNotEmpty() || action.removed.isNotEmpty() || action.expectedCount != null)
            ActionKind.RESTAGE -> members.isEmpty() && action.selected.size == 1 && action.removed.isEmpty()
            ActionKind.AUTHORITY -> members.isEmpty() && action.selected.isEmpty() && action.removed.isEmpty() &&
                !action.reason.isNullOrBlank()
            ActionKind.LAUNCH -> action.selected.isEmpty() && action.removed.isEmpty() &&
                members.isNotEmpty() && action.effectiveAt != null &&
                members.all { it.flight == "${action.id}/${it.node}" }
            else -> members.size == 1 && action.selected.isEmpty() && action.removed.isEmpty()
        }
    }

    private fun DataOutputStream.writeOptString(value: String?) {
        writeBoolean(value != null)
        if (value != null) writeUTF(value)
    }

    private fun DataInputStream.readOptString(): String? = if (readPresence()) readUTF() else null

    private fun DataOutputStream.writeOptLong(value: Long?) {
        writeBoolean(value != null)
        if (value != null) writeLong(value)
    }

    private fun DataInputStream.readOptLong(): Long? = if (readPresence()) readLong() else null

    private fun DataInputStream.readPresence(): Boolean = when (readUnsignedByte()) {
        0 -> false
        1 -> true
        else -> throw IOException("Invalid optional field")
    }

    private fun DataOutputStream.writeStrings(values: Set<String>) {
        writeInt(values.size)
        values.sorted().forEach(::writeUTF)
    }

    private fun DataInputStream.readStrings(): Set<String> {
        val count = readInt()
        if (count !in 0..10_000) throw IOException("Invalid string set count")
        val values = List(count) { readUTF() }.toSet()
        if (values.size != count) throw IOException("Duplicate string set element")
        return values
    }

    private fun DataOutputStream.writeAction(value: FlightAction) {
        writeUTF(value.id)
        writeUTF(value.wave)
        writeUTF(value.originStation)
        writeLong(value.authoredAt)
        writeUTF(value.kind.name)
        writeStrings(value.selected)
        writeStrings(value.removed)
        writeInt(value.members.size)
        for (member in value.members) {
            writeUTF(member.node)
            writeUTF(member.flight)
        }
        writeOptLong(value.effectiveAt)
        writeOptString(value.reason)
        writeOptLong(value.expectedCount?.toLong())
        writeOptLong(value.latestEndAt)
        writeOptString(value.receiver)
        writeOptString(value.operator)
        writeOptString(value.term)
        writeOptLong(value.sequence)
        writeStrings(value.parents)
        writeOptString(value.targetAction)
    }

    private fun DataInputStream.readAction(): FlightAction {
        val id = readUTF()
        val wave = readUTF()
        val station = readUTF()
        val authoredAt = readLong()
        val kind = ActionKind.valueOf(readUTF())
        val selected = readStrings()
        val removed = readStrings()
        val memberCount = readInt()
        if (memberCount !in 0..10_000) throw IOException("Invalid member count")
        val members = List(memberCount) { FlightMember(readUTF(), readUTF()) }
        return FlightAction(
            id = id,
            wave = wave,
            originStation = station,
            authoredAt = authoredAt,
            kind = kind,
            selected = selected,
            removed = removed,
            members = members,
            effectiveAt = readOptLong(),
            reason = readOptString(),
            expectedCount = readOptLong()?.let { Math.toIntExact(it) },
            latestEndAt = readOptLong(),
            receiver = readOptString(),
            operator = readOptString(),
            term = readOptString(),
            sequence = readOptLong(),
            parents = readStrings(),
            targetAction = readOptString(),
        )
    }

    companion object {
        private const val PENDING_ACTION_VERSION = 0x42480401
        private const val MAX_MARKER_BYTES = 4L * 1024 * 1024
    }
}
