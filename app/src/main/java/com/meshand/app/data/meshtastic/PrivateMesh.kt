package com.meshand.app.data.meshtastic

import org.meshtastic.proto.Channel
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum
import java.security.MessageDigest

/**
 * Trust the configured, bonded Pocket to report the channel on decoded broadcasts.
 * Never infer membership from NodeDB, labels, RF slots, direct messages or sender history.
 * Only a digest of the first accepted network is persisted, never the channel key.
 */
internal class PrivateMesh(
    private val readPin: () -> String?,
    private val storePin: (String) -> Boolean,
) {
    private var active: Channel? = null

    fun close() { active = null }

    // Called only after a fresh handshake, on the same thread as packet delivery.
    fun open(channels: List<Channel>?): Boolean {
        close()
        val primary = primary(channels) ?: return false
        val settings = primary.settings ?: return false
        if (settings.name != NAME || settings.psk.size != 32) return false
        // Refuse blank / single repeated byte placeholders as well as public one-byte keys.
        if ((1 until settings.psk.size).all { settings.psk[it] == settings.psk[0] }) return false
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(settings.psk.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val stored = readPin()
        if (stored == null) {
            if (!storePin(fingerprint)) return false
        } else if (stored != fingerprint) return false
        active = primary
        return true
    }

    fun matches(channels: List<Channel>?): Boolean =
        active != null && active == primary(channels)

    private fun primary(channels: List<Channel>?): Channel? {
        val first = channels?.singleOrNull { it.index == 0 } ?: return null
        return first.takeIf { it.role == Channel.Role.PRIMARY && channels.count { c -> c.role == Channel.Role.PRIMARY } == 1 }
    }

    fun accepts(channels: List<Channel>?, packet: MeshPacket): Boolean {
        if (!matches(channels) || packet.channel != 0 || packet.via_mqtt || packet.pki_encrypted) return false
        if (packet.to != -1 || packet.from == 0 || packet.from == -1 || packet.encrypted != null) return false
        return when (packet.decoded?.portnum) {
            PortNum.POSITION_APP, PortNum.NODEINFO_APP, PortNum.TELEMETRY_APP, PortNum.TEXT_MESSAGE_APP -> true
            else -> false
        }
    }

    companion object {
        const val NAME = "BLOODHOUND"
    }
}
