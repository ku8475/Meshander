package com.meshand.app.domain.geofence

import com.meshand.app.domain.model.LatLon
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.security.MessageDigest
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * Strict XML parser that extracts a single validated, non-self-intersecting
 * [GeofenceBoundary.Polygon] from a GPX document, with SHA-256 digest.
 *
 * Rejects:
 * - multi-segment `<trkseg>` / `<trk>` / `<rte>` files
 * - mixed `<trkpt>` and `<rtept>` geometry
 * - ANY malformed, non-numeric, NaN/Inf, or out-of-range vertex (never silently skips!)
 * - duplicate consecutive vertices, self-intersecting rings, and zero-area degenerate rings
 */
object GeofenceGpxParser {
    private const val DUPLICATE_EPS_DEG = 1e-9
    private const val EARTH_RADIUS_M = 6_371_000.0

    fun parse(gpxXml: String, fallbackName: String = "Geofence"): Result<GeofenceBoundary.Polygon> {
        return try {
            val trimmed = gpxXml.replace("\r\n", "\n").replace("\r", "\n").trim()
            if (trimmed.isEmpty()) {
                return Result.failure(IllegalArgumentException("GPX file is empty"))
            }
            if (trimmed.contains("<!DOCTYPE", ignoreCase = true) || trimmed.contains("<!ENTITY", ignoreCase = true)) {
                return Result.failure(IllegalArgumentException("GPX must not contain DTD or ENTITY declarations"))
            }
            val sha256 = sha256Hex(trimmed)

            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                trySetFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                trySetFeature("http://xml.org/sax/features/external-general-entities", false)
                trySetFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(trimmed)))

            val trks = doc.getElementsByTagName("trk").length
            val trksegs = doc.getElementsByTagName("trkseg").length
            val rtes = doc.getElementsByTagName("rte").length
            if (trks > 1) return Result.failure(IllegalArgumentException("GPX must contain at most 1 <trk> (found $trks)"))
            if (trksegs > 1) return Result.failure(IllegalArgumentException("GPX must contain exactly 1 <trkseg> (found $trksegs)"))
            if (rtes > 1) return Result.failure(IllegalArgumentException("GPX must contain at most 1 <rte> (found $rtes)"))

            val hasTrkpt = doc.getElementsByTagName("trkpt").length > 0
            val hasRtept = doc.getElementsByTagName("rtept").length > 0
            val hasWpt = doc.getElementsByTagName("wpt").length > 0
            if (hasTrkpt && hasRtept) {
                return Result.failure(IllegalArgumentException("GPX mixes <trkpt> and <rtept>; provide a single ring"))
            }
            val tagName = when {
                hasTrkpt -> "trkpt"
                hasRtept -> "rtept"
                hasWpt -> "wpt"
                else -> return Result.failure(IllegalArgumentException("GPX contains no vertices"))
            }

            val rawPoints = extractPointsStrict(doc, tagName)
            val vertices = stripClosingDuplicate(rawPoints)
            if (vertices.size < 3) {
                return Result.failure(
                    IllegalArgumentException("GPX geofence needs at least 3 distinct points (found ${vertices.size})"),
                )
            }

            val n = vertices.size
            for (i in 0 until n) {
                val next = (i + 1) % n
                if (abs(vertices[i].latitude - vertices[next].latitude) <= DUPLICATE_EPS_DEG &&
                    abs(vertices[i].longitude - vertices[next].longitude) <= DUPLICATE_EPS_DEG
                ) {
                    return Result.failure(IllegalArgumentException("GPX contains duplicate consecutive vertex at index $i"))
                }
            }

            val refLat = vertices.sumOf { it.latitude } / n
            val refLon = vertices.sumOf { it.longitude } / n
            val cosLat = cos(Math.toRadians(refLat))
            val xy = vertices.map { p ->
                Math.toRadians(p.longitude - refLon) * EARTH_RADIUS_M * cosLat to
                    Math.toRadians(p.latitude - refLat) * EARTH_RADIUS_M
            }

            // Check self-intersection BEFORE area so bowties report the right error!
            for (i in 0 until n) {
                val a = xy[i]
                val b = xy[(i + 1) % n]
                for (j in i + 1 until n) {
                    if (j == i || j == (i + 1) % n || i == (j + 1) % n) continue
                    val c = xy[j]
                    val d = xy[(j + 1) % n]
                    if (segmentsIntersect(a, b, c, d)) {
                        return Result.failure(IllegalArgumentException("GPX boundary is self-intersecting (edges $i and $j)"))
                    }
                }
            }

            var area2 = 0.0
            for (i in 0 until n) {
                val cur = xy[i]
                val nxt = xy[(i + 1) % n]
                area2 += cur.first * nxt.second - nxt.first * cur.second
            }
            if (abs(area2) * 0.5 < 1.0) {
                return Result.failure(IllegalArgumentException("GPX boundary polygon is degenerate (area < 1 m²)"))
            }

            val name = extractName(doc, fallbackName)
            Result.success(GeofenceBoundary.Polygon(name = name, vertices = vertices, sha256 = sha256))
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("Failed to parse GPX geofence: ${e.message}", e))
        }
    }

    private fun extractPointsStrict(doc: Document, tagName: String): List<LatLon> {
        val nodes = doc.getElementsByTagName(tagName)
        val result = ArrayList<LatLon>(nodes.length)
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element
                ?: throw IllegalArgumentException("Vertex $i is not an XML element")
            val latStr = el.getAttribute("lat")
            val lonStr = el.getAttribute("lon")
            val lat = latStr.toDoubleOrNull()
                ?: throw IllegalArgumentException("Vertex $i has invalid lat '$latStr'")
            val lon = lonStr.toDoubleOrNull()
                ?: throw IllegalArgumentException("Vertex $i has invalid lon '$lonStr'")
            if (!lat.isFinite() || !lon.isFinite()) {
                throw IllegalArgumentException("Vertex $i coordinate is not finite")
            }
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                throw IllegalArgumentException("Vertex $i out of WGS84 bounds ($lat, $lon)")
            }
            result.add(LatLon(lat, lon))
        }
        return result
    }

    private fun segmentsIntersect(
        a: Pair<Double, Double>,
        b: Pair<Double, Double>,
        c: Pair<Double, Double>,
        d: Pair<Double, Double>,
    ): Boolean {
        fun orient(p: Pair<Double, Double>, q: Pair<Double, Double>, r: Pair<Double, Double>) =
            (q.first - p.first) * (r.second - p.second) - (q.second - p.second) * (r.first - p.first)

        fun onSeg(p: Pair<Double, Double>, q: Pair<Double, Double>, r: Pair<Double, Double>) =
            q.first >= min(p.first, r.first) - 1e-9 && q.first <= max(p.first, r.first) + 1e-9 &&
                q.second >= min(p.second, r.second) - 1e-9 && q.second <= max(p.second, r.second) + 1e-9

        val o1 = orient(a, b, c)
        val o2 = orient(a, b, d)
        val o3 = orient(c, d, a)
        val o4 = orient(c, d, b)
        if ((o1 > 0) != (o2 > 0) && (o3 > 0) != (o4 > 0)) return true
        if (abs(o1) <= 1e-9 && onSeg(a, c, b)) return true
        if (abs(o2) <= 1e-9 && onSeg(a, d, b)) return true
        if (abs(o3) <= 1e-9 && onSeg(c, a, d)) return true
        if (abs(o4) <= 1e-9 && onSeg(c, b, d)) return true
        return false
    }

    private fun stripClosingDuplicate(points: List<LatLon>): List<LatLon> {
        if (points.size < 2) return points
        val first = points.first()
        val last = points.last()
        return if (
            abs(first.latitude - last.latitude) <= DUPLICATE_EPS_DEG &&
            abs(first.longitude - last.longitude) <= DUPLICATE_EPS_DEG
        ) {
            points.dropLast(1)
        } else {
            points
        }
    }

    private fun extractName(doc: Document, fallback: String): String {
        val containers = listOf("metadata", "trk", "rte")
        for (tag in containers) {
            val list = doc.getElementsByTagName(tag)
            for (i in 0 until list.length) {
                val el = list.item(i) as? Element ?: continue
                val childNodes = el.childNodes
                for (j in 0 until childNodes.length) {
                    val child = childNodes.item(j) as? Element ?: continue
                    if (child.tagName == "name") {
                        val text = child.textContent?.trim()
                        if (!text.isNullOrEmpty()) return text
                    }
                }
            }
        }
        return fallback.ifBlank { "Geofence" }
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun DocumentBuilderFactory.trySetFeature(feature: String, value: Boolean) {
        try {
            setFeature(feature, value)
        } catch (_: Exception) {
            // Android's XML parser may not support every Xerces security feature.
        }
    }
}
