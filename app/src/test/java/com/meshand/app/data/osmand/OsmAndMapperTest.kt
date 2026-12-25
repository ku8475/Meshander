package com.meshand.app.data.osmand

import com.meshand.app.domain.NodeColors
import com.meshand.app.domain.model.MeshNode
import com.meshand.app.domain.model.Pin
import com.meshand.app.domain.model.RadioInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class OsmAndMapperTest {
    private val now = Instant.parse("2026-10-01T12:00:00Z")
    private val utc = ZoneOffset.UTC

    private fun node(
        lat: Double? = 41.7151,
        lon: Double? = 44.8271,
        lastSeen: Instant? = now.minusSeconds(60),
        fixTime: Instant? = now.minusSeconds(60),
        own: Boolean = false,
    ) = MeshNode(
        id = 0x12345678L, shortName = "GIO", longName = "Giorgi",
        latitude = lat, longitude = lon, altitude = 850, batteryLevel = 78,
        snr = 7.5f, hopsAway = 1, lastSeen = lastSeen, fixTime = fixTime, isOwnNode = own,
    )

    @Test
    fun `node without position is not drawn`() {
        assertNull(OsmAndMapper.toSpec(node(lat = null), now, utc))
        assertNull(OsmAndMapper.toSpec(node(lon = null), now, utc))
    }

    @Test
    fun `maps node to point`() {
        val spec = OsmAndMapper.toSpec(node(), now, utc)!!
        assertEquals("!12345678", spec.id)
        assertEquals("GIO", spec.shortName)
        assertEquals("Giorgi", spec.fullName)
        assertEquals(41.7151, spec.latitude, 0.0)
        assertEquals(44.8271, spec.longitude, 0.0)
        assertEquals(NodeColors.colorForId(0x12345678L), spec.color)
        assertEquals(
            listOf("Altitude: 850 m MSL", "Battery: 78%", "SNR: 7.5 dB", "Hops: 1", "Position from: 11:59:00", "Last seen: 11:59:00"),
            spec.details,
        )
        assertFalse(spec.stale)
    }

    @Test
    fun `own node uses its own color`() {
        val spec = OsmAndMapper.toSpec(node(own = true), now, utc)!!
        assertEquals(NodeColors.OWN, spec.color)
        assertTrue(spec.typeName.contains("this radio"))
    }

    @Test
    fun `missing names fall back to node id`() {
        val spec = OsmAndMapper.toSpec(node().copy(shortName = null, longName = null), now, utc)!!
        assertEquals("5678", spec.shortName)
        assertEquals("5678", spec.fullName)
    }

    @Test
    fun `stale after threshold or when never heard`() {
        val old = now.minus(OsmAndMapper.STALE_AFTER).minus(Duration.ofSeconds(1))
        assertTrue(OsmAndMapper.toSpec(node(lastSeen = old, fixTime = old), now, utc)!!.stale)
        assertTrue(OsmAndMapper.toSpec(node(lastSeen = null, fixTime = null), now, utc)!!.stale)
        // Non-own node with fresh telemetry but stale GPS fix (121s) is stale on map!
        assertTrue(OsmAndMapper.toSpec(node(lastSeen = now, fixTime = now.minusSeconds(121)), now, utc)!!.stale)
        assertFalse(OsmAndMapper.toSpec(node(lastSeen = now, fixTime = now.minusSeconds(120)), now, utc)!!.stale)
        // Own node uses lastSeen threshold
        assertFalse(OsmAndMapper.toSpec(node(lastSeen = now.minus(OsmAndMapper.STALE_AFTER), fixTime = null, own = true), now, utc)!!.stale)
        assertTrue(OsmAndMapper.toSpec(node(lastSeen = old, fixTime = null, own = true), now, utc)!!.stale)
        assertFalse(OsmAndMapper.isStale(now.minus(OsmAndMapper.STALE_AFTER), now))
    }

    @Test
    fun `last seen on another day includes the date`() {
        val spec = OsmAndMapper.toSpec(node(lastSeen = Instant.parse("2026-09-30T08:15:00Z")), now, utc)!!
        assertEquals("Last seen: 2026-09-30 08:15", spec.details.last())
    }

    @Test
    fun `externally powered battery`() {
        val spec = OsmAndMapper.toSpec(node().copy(batteryLevel = MeshNode.BATTERY_POWERED), now, utc)!!
        assertTrue("Battery: powered" in spec.details)
    }

    @Test
    fun `pin is drawn in the sender's colour with who and when`() {
        val pin = Pin("pin-1", 41.75002, 44.77124, "Camp", 0x12345678L, now.minusSeconds(600), mine = false)
        val spec = OsmAndMapper.pinSpec(pin, node(), now, utc)
        assertEquals("pin-1", spec.id)
        assertEquals("Camp", spec.fullName)
        assertEquals("Camp", spec.shortName)
        assertEquals("Pin from Giorgi · 11:50:00", spec.typeName)
        assertEquals(NodeColors.colorFor(node()), spec.color)
        assertEquals("Pin from you · 11:50:00", OsmAndMapper.pinSpec(pin.copy(mine = true), null, now, utc).typeName)
    }

    @Test
    fun `isFreshTag requires valid coords and plausible fixTime within 120s`() {
        val fresh = node(lastSeen = now.minusSeconds(30)).copy(fixTime = now.minusSeconds(120))
        assertTrue(OsmAndMapper.isFreshTag(fresh, now))
        assertFalse(OsmAndMapper.isFreshTag(fresh.copy(fixTime = now.minusSeconds(121)), now))
        assertFalse(OsmAndMapper.isFreshTag(fresh.copy(fixTime = null), now))
        assertFalse(OsmAndMapper.isFreshTag(fresh.copy(latitude = null), now))
        assertFalse(OsmAndMapper.isFreshTag(fresh.copy(isOwnNode = true), now))
        // Telemetry-only lastSeen must NOT refresh GPS age!
        assertFalse(
            OsmAndMapper.isFreshTag(
                node(lastSeen = now.minusSeconds(5)).copy(fixTime = now.minusSeconds(180)),
                now,
            ),
        )
    }

    @Test
    fun `teamWidgetSpec and chUtilWidgetSpec format live counts and utilization`() {
        val emptySpec = OsmAndMapper.teamWidgetSpec(emptyList(), null, now)
        assertEquals("UNARMED", emptySpec.text)
        assertEquals("0 seen", emptySpec.description)

        val nodes = listOf(
            node(lastSeen = now.minusSeconds(30)).copy(id = 1L, fixTime = now.minusSeconds(30)),
            node(lastSeen = now.minusSeconds(100)).copy(id = 2L, fixTime = now.minusSeconds(110)),
            node(lastSeen = now.minusSeconds(125)).copy(id = 3L, fixTime = now.minusSeconds(125)),
            node(lastSeen = now, own = true).copy(id = 4L, fixTime = now),
            // Active relay with no position must NOT be counted!
            node(lat = null, lon = null, lastSeen = now.minusSeconds(5)).copy(id = 5L),
        )
        val radioInfo = RadioInfo(channelUtilization = 17.6f, airUtilTx = 2.8f)
        val unarmedSpec = OsmAndMapper.teamWidgetSpec(nodes, radioInfo, now)
        assertEquals("UNARMED", unarmedSpec.text)
        assertEquals("2 seen · Ch 18%", unarmedSpec.description)

        val roster = com.meshand.app.domain.geofence.FleetRoster(
            listOf(
                com.meshand.app.domain.geofence.RosterEntry("AF1", 1L),
                com.meshand.app.domain.geofence.RosterEntry("AF2", 2L),
                com.meshand.app.domain.geofence.RosterEntry("AF3", 3L),
            ),
            "W3",
        )
        val armedSpec = OsmAndMapper.teamWidgetSpec(nodes, radioInfo, now, roster)
        assertEquals("2/3", armedSpec.text)
        assertEquals("Ch 18%", armedSpec.description)

        val chSpec = OsmAndMapper.chUtilWidgetSpec(radioInfo)
        assertEquals("18%", chSpec.text)
        assertEquals("Tx 3%", chSpec.description)

        val noRadio = OsmAndMapper.chUtilWidgetSpec(null)
        assertEquals("--", noRadio.text)
        assertEquals("ChUtil", noRadio.description)
    }
}
