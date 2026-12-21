package com.meshand.app.domain.geofence

import com.meshand.app.domain.model.LatLon
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

/**
 * Pure XML parser that extracts a closed [GeofenceBoundary.Polygon] from a GPX document.
 * Prefers `<trkpt>`, falling back to `<rtept>`, then `<wpt>`.
 */
object GeofenceGpxParser {
    private const val DUPLICATE_EPS_DEG = 1e-9

    fun parse(gpxXml: String, fallbackName: String = "Geofence"): Result<GeofenceBoundary.Polygon> {
        return try {
            val trimmed = gpxXml.trim()
            if (trimmed.isEmpty()) {
                return Result.failure(IllegalArgumentException("GPX file is empty"))
            }
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                trySetFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                trySetFeature("http://xml.org/sax/features/external-general-entities", false)
                trySetFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }
            val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(trimmed)))
            val rawPoints = extractPoints(doc, "trkpt")
                .ifEmpty { extractPoints(doc, "rtept") }
                .ifEmpty { extractPoints(doc, "wpt") }
            val vertices = stripClosingDuplicate(rawPoints)
            if (vertices.size < 3) {
                return Result.failure(
                    IllegalArgumentException("GPX geofence needs at least 3 distinct points (found ${vertices.size})"),
                )
            }
            val name = extractName(doc, fallbackName)
            Result.success(GeofenceBoundary.Polygon(name = name, vertices = vertices))
        } catch (e: Exception) {
            Result.failure(IllegalArgumentException("Failed to parse GPX geofence: ${e.message}", e))
        }
    }

    private fun extractPoints(doc: Document, tagName: String): List<LatLon> {
        val nodes = doc.getElementsByTagName(tagName)
        val result = ArrayList<LatLon>(nodes.length)
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as? Element ?: continue
            val lat = el.getAttribute("lat").toDoubleOrNull() ?: continue
            val lon = el.getAttribute("lon").toDoubleOrNull() ?: continue
            if (lat !in -90.0..90.0 || lon !in -180.0..180.0) continue
            result.add(LatLon(lat, lon))
        }
        return result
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

    private fun DocumentBuilderFactory.trySetFeature(feature: String, value: Boolean) {
        try {
            setFeature(feature, value)
        } catch (_: Exception) {
            // Android's XML parser may not support every Xerces security feature.
        }
    }
}
