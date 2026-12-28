package com.meshand.app.data.meshtastic

import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test
import org.meshtastic.proto.Channel
import org.meshtastic.proto.ChannelSettings
import org.meshtastic.proto.Data
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum

class PrivateMeshTest {
    private var pin: String? = null
    private fun gate() = PrivateMesh({ pin }, { pin = it; true })
    private val mesh = gate()
    private fun channel(
        name: String = "BLOODHOUND", index: Int = 0, role: Channel.Role = Channel.Role.PRIMARY,
        key: ByteArray = ByteArray(32) { it.toByte() },
    ) = Channel.build {
        index(index)
        role(role)
        settings(ChannelSettings.build { name(name); psk(key.toByteString()) })
    }
    private val network = listOf(channel())
    private fun packet(
        slot: Int = 0, sender: Int = 7, dest: Int = -1, port: PortNum = PortNum.POSITION_APP,
        mqtt: Boolean = false, pki: Boolean = false,
    ) = MeshPacket.build {
        from(sender)
        to(dest)
        channel(slot)
        via_mqtt(mqtt)
        pki_encrypted(pki)
        decoded(Data.build { portnum(port) })
    }

    @Test fun noSessionOrUnknownConfiguration() {
        assertFalse(mesh.accepts(network, packet()))
        assertFalse(mesh.open(null))
        assertFalse(mesh.open(emptyList()))
        assertNull(pin)
    }

    @Test fun rejectOpenDefaultShortAndBlankKeysEvenWithCorrectName() {
        for (key in listOf(byteArrayOf(), byteArrayOf(1), ByteArray(16), ByteArray(32), ByteArray(32) { 1 })) {
            assertFalse(mesh.open(listOf(channel(key = key))))
        }
        assertNull(pin)
    }

    @Test fun roleSlotNameAndUniquenessAllMatter() {
        assertFalse(mesh.open(listOf(channel("LongFast"))))
        assertFalse(mesh.open(listOf(channel("bloodhound"))))
        assertFalse(mesh.open(listOf(channel(index = 1))))
        assertFalse(mesh.open(listOf(channel(role = Channel.Role.DISABLED))))
        assertFalse(mesh.open(listOf(channel(role = Channel.Role.SECONDARY))))
        assertFalse(mesh.open(network + channel()))
        assertFalse(mesh.open(network + channel(index = 1)))
        assertNull(pin)
    }

    @Test fun mixedChannelRadioNeverAdmitsPublicTrafficEvenForKnownNode() {
        val mixed = network + channel("LongFast", 1, Channel.Role.SECONDARY, byteArrayOf(1))
        assertTrue(mesh.open(mixed))
        for (port in listOf(PortNum.NODEINFO_APP, PortNum.POSITION_APP, PortNum.TELEMETRY_APP, PortNum.TEXT_MESSAGE_APP)) {
            assertTrue(mesh.accepts(mixed, packet(port = port)))
            assertFalse(mesh.accepts(mixed, packet(slot = 1, port = port)))
        }
    }

    @Test fun noDirectMqttPkiOrInvalidSource() {
        assertTrue(mesh.open(network))
        for (p in listOf(packet(dest = 42), packet(pki = true), packet(mqtt = true), packet(sender = 0),
            packet(sender = -1), packet(port = PortNum.ADMIN_APP), MeshPacket.build { from(7); to(-1) },
            MeshPacket.build { from(7); to(-1); encrypted(byteArrayOf(1).toByteString()) })) {
            assertFalse(mesh.accepts(network, p))
        }
    }

    @Test fun reconnectAndProcessRestartCheckTheActualNetwork() {
        val other = listOf(channel(key = ByteArray(32) { (it + 1).toByte() }))
        assertTrue(mesh.open(network))
        assertEquals(64, pin?.length)
        assertFalse(mesh.accepts(other, packet()))
        mesh.close()
        assertFalse(mesh.accepts(network, packet()))
        assertFalse(gate().open(other))
        assertTrue(gate().open(network))
        assertTrue(mesh.open(network))
        assertFalse(mesh.open(other))
        assertFalse(mesh.accepts(network, packet()))
    }

    @Test fun cannotTrustWithoutSavingNetwork() {
        val blocked = PrivateMesh({ null }, { false })
        assertFalse(blocked.open(network))
        assertFalse(blocked.accepts(network, packet()))
    }
}
