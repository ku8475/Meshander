package com.meshand.app.domain.geofence

import com.meshand.app.data.meshtastic.MeshtasticMapper
import com.meshand.app.data.osmand.OsmAndMapper
import com.meshand.app.data.repository.NodeRepository
import com.meshand.app.data.storage.StoreCodec
import com.meshand.app.domain.model.AltitudeDatum
import com.meshand.app.domain.model.LatLon
import com.meshand.app.domain.model.MeshNode
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.meshtastic.proto.Data
import org.meshtastic.proto.MeshPacket
import org.meshtastic.proto.PortNum
import org.meshtastic.proto.Position
import java.time.Instant

/** Comprehensive regression suite covering every Rev 6 reproduced bug. */
class Rev6RegressionTest {
    private val now = Instant.parse("2026-12-23T18:00:00Z")

    @Test
    fun `89 valid issued aircraft plus 1 active relay reports 89 of 90 and names AF90`() {
        val entries = (1..90).map { i -> RosterEntry("AF%02d".format(i), i.toLong(), "H%03d".format(i), rosterRev = "R1") }
        val roster = FleetRoster(entries, "R1")
        val nodes = (1..89).map { i ->
            MeshNode(
                id = i.toLong(), shortName = "H%03d".format(i), longName = "AF%02d".format(i),
                latitude = 40.01, longitude = -104.99, altitude = 1500, batteryLevel = 90,
                snr = 6f, hopsAway = 0, lastSeen = now.minusSeconds(30), fixTime = now.minusSeconds(30),
            )
        } + MeshNode(
            id = 999L, shortName = "RLY1", longName = "G01 Relay",
            latitude = null, longitude = null, altitude = null, batteryLevel = 101,
            snr = 10f, hopsAway = 0, lastSeen = now.minusSeconds(5), fixTime = null,
        )

        val snap = roster.evaluateReadiness(nodes, now)
        assertEquals(89, snap.freshCount)
        assertEquals(90, snap.denominator)
        assertEquals(listOf("AF90"), snap.missingIds)
        assertEquals("89/90", OsmAndMapper.teamWidgetSpec(nodes, null, now, roster).text)

        // At 121s silence, every issued tag drops out even if lastSeen stays fresh via telemetry.
        val silentNodes = nodes.map { if (it.id < 900) it.copy(fixTime = now.minusSeconds(121), lastSeen = now.minusSeconds(2)) else it }
        assertEquals("0/90", OsmAndMapper.teamWidgetSpec(silentNodes, null, now, roster).text)
    }

    @Test
    fun `111 kmh produces 30_83 mps and 56_5 km cone not 200_8 km and 18 kmh does not trigger takeoff`() {
        val pos18 = Position.build { latitude_i(400_000_000); longitude_i(-1_050_000_000); ground_speed(18) }
        val speed18 = MeshtasticMapper.groundSpeedOf(pos18)!!
        assertEquals(5.0, speed18, 1e-4)

        val tracker = FlightEnduranceTracker(defaultEnduranceSeconds = 1800L, takeoffSpeedThresholdMps = 12.0)
        assertFalse(tracker.onFix(PositionFix(1L, 40.0, -105.0, null, now, now, groundSpeedMps = speed18)))

        val pos111 = Position.build {
            latitude_i(400_000_000); longitude_i(-1_050_000_000)
            ground_speed(111); ground_track(9_000_000)
        }
        val speed111 = MeshtasticMapper.groundSpeedOf(pos111)!!
        assertEquals(111.0 / 3.6, speed111, 1e-4)

        val fix111 = PositionFix(2L, 40.0, -105.0, null, now, now, groundSpeedMps = speed111, groundTrackDeg = 90.0)
        assertTrue(tracker.onFix(fix111))
        val fan = PredictiveFanEngine.compute(2L, listOf(fix111), tracker, now, FanConfig(glideBufferMeters = 1000.0))!!
        assertEquals(56_500.0, fan.maxRadiusMeters, 50.0) // ~56.5 km, NOT 200.8 km!
    }

    @Test
    fun `altitude_hae is decoded with explicit HAE datum when altitude MSL is absent`() {
        val pos = Position.build { latitude_i(400_000_000); longitude_i(-1_050_000_000); altitude_hae(1620) }
        val pkt = MeshPacket.build {
            from(42)
            decoded(Data.build { portnum(PortNum.POSITION_APP); payload(Position.ADAPTER.encode(pos).toByteString()) })
        }
        val update = MeshtasticMapper.toLiveUpdate(pkt, now)!!
        assertEquals(1620, update.altitude)
        assertEquals(AltitudeDatum.HAE, update.altitudeDatum)
    }

    @Test
    fun `launch timer survives export and restore across restart`() {
        val t1 = FlightEnduranceTracker(defaultEnduranceSeconds = 1800L)
        t1.manualLaunch(7L, now.minusSeconds(1200))
        assertEquals(600.0, t1.remainingSeconds(7L, now), 0.1)

        val encoded = StoreCodec.encodeLaunchTimers(t1.exportLaunchTimers())
        val t2 = FlightEnduranceTracker(defaultEnduranceSeconds = 1800L)
        t2.restoreLaunchTimers(StoreCodec.decodeLaunchTimers(encoded))
        assertEquals(600.0, t2.remainingSeconds(7L, now), 0.1) // 600s stays 600s!
    }

    @Test
    fun `future timestamp poison is rejected so real exit breach fires`() {
        assertEquals("FUTURE_GPS_TIME", NodeRepository.validatePositionTimestamp(now.plusSeconds(240), now))
        assertEquals("IMPLAUSIBLE_PAST_GPS_TIME", NodeRepository.validatePositionTimestamp(Instant.ofEpochSecond(1), now))
        assertEquals("MISSING_GPS_TIME", NodeRepository.validatePositionTimestamp(null, now))
        assertEquals("", NodeRepository.validatePositionTimestamp(now.plusSeconds(10), now))

        val mgr = GeofenceManager(GeofenceBoundary.Circle("Field", LatLon(40.0, -105.0), 500.0))
        // Simulate repository blocking +240s poison before GeofenceManager: real +60s outside fires breach!
        val exitFix = PositionFix(1L, 40.01, -105.0, null, now.plusSeconds(60), now.plusSeconds(60))
        val res = mgr.onFix(exitFix)!!
        assertNotNull(res.breachEvent)
        assertEquals(GeofenceZoneState.OUTSIDE, res.state.zoneState)
    }

    @Test
    fun `strict GPX rejects multi-segment, malformed vertex, and self-intersecting bowtie`() {
        val multi = "<gpx><trk><trkseg><trkpt lat=\"40\" lon=\"-105\"/><trkpt lat=\"40\" lon=\"-104.9\"/></trkseg>" +
            "<trkseg><trkpt lat=\"40.1\" lon=\"-104.9\"/><trkpt lat=\"40.1\" lon=\"-105\"/></trkseg></trk></gpx>"
        assertTrue(GeofenceGpxParser.parse(multi).isFailure)

        val badVertex = "<gpx><trk><trkseg><trkpt lat=\"40\" lon=\"-105\"/><trkpt lat=\"BAD\" lon=\"-104.9\"/>" +
            "<trkpt lat=\"40.1\" lon=\"-104.9\"/><trkpt lat=\"40.1\" lon=\"-105\"/></trkseg></trk></gpx>"
        assertTrue(GeofenceGpxParser.parse(badVertex).isFailure)

        val bowtie = "<gpx><trk><trkseg><trkpt lat=\"40.00\" lon=\"-105.00\"/><trkpt lat=\"40.02\" lon=\"-104.98\"/>" +
            "<trkpt lat=\"40.00\" lon=\"-104.98\"/><trkpt lat=\"40.02\" lon=\"-105.00\"/></trkseg></trk></gpx>"
        val bowtieRes = GeofenceGpxParser.parse(bowtie)
        assertTrue(bowtieRes.isFailure)
        assertTrue(bowtieRes.exceptionOrNull()!!.message!!.contains("self-intersecting"))
    }

    @Test
    fun `older fixTime never overwrites newer coords in LiveUpdate or merge`() {
        val newer = MeshtasticMapper.toLiveUpdate(
            MeshPacket.build {
                from(5)
                decoded(
                    Data.build {
                        portnum(PortNum.POSITION_APP)
                        payload(
                            Position.ADAPTER.encode(
                                Position.build {
                                    latitude_i(402_000_000); longitude_i(-1_050_000_000)
                                    timestamp((now.epochSecond).toInt())
                                },
                            ).toByteString(),
                        )
                    },
                )
            },
            now,
        )!!
        val older = MeshtasticMapper.toLiveUpdate(
            MeshPacket.build {
                from(5)
                decoded(
                    Data.build {
                        portnum(PortNum.POSITION_APP)
                        payload(
                            Position.ADAPTER.encode(
                                Position.build {
                                    latitude_i(400_000_000); longitude_i(-1_050_000_000)
                                    timestamp((now.minusSeconds(60).epochSecond).toInt())
                                },
                            ).toByteString(),
                        )
                    },
                )
            },
            now.plusSeconds(5),
        )!!
        val merged = newer.mergedWith(older)
        assertEquals(40.2, merged.latitude!!, 1e-6)
        assertEquals(now, merged.fixTime)
    }
}
