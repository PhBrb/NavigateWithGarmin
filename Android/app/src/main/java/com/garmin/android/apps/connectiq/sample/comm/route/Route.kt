package com.garmin.android.apps.connectiq.sample.comm.route

import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.InputStream
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot

private const val METRES_PER_DEGREE = 111320.0

/** The planned path. [lines] has one entry per GPX segment, so gaps stay gaps. */
class Route(val name: String?, val lines: List<List<LatLon>>) {
    data class LatLon(val lat: Double, val lon: Double)

    val lengthMetres: Double =
        lines.sumOf { line -> line.zipWithNext().sumOf { (a, b) -> distance(a, b) } }

    private val tiles: Map<Long, ByteArray> = HashMap<Long, ByteArray>().also { tiles ->
        for (line in lines) {
            val projected = simplify(line, TOLERANCE_METRES).map { Tiles.project(it.lat, it.lon) }
            for (piece in Tiles.cut(projected)) {
                val key = Tiles.key(piece.x, piece.y)
                tiles[key] = (tiles[key] ?: ByteArray(0)) + Tiles.pack(Tiles.ROUTE, piece)
            }
        }
    }

    fun tile(x: Int, y: Int): ByteArray? = tiles[Tiles.key(x, y)]

    companion object {
        private const val TOLERANCE_METRES = 3.0

        /** Reads tracks, or planned routes if the file has no track. */
        fun parse(input: InputStream): Route {
            val handler = GpxHandler()
            SAXParserFactory.newInstance().newSAXParser().parse(input, handler)
            val lines = handler.tracks.ifEmpty { handler.routes }.filter { it.size > 1 }
            require(lines.isNotEmpty()) { "The file contains no path" }
            return Route(handler.name, lines)
        }

        private fun distance(a: LatLon, b: LatLon) = hypot(
            (b.lat - a.lat) * METRES_PER_DEGREE,
            (b.lon - a.lon) * METRES_PER_DEGREE * cos((a.lat + b.lat) / 2 * PI / 180)
        )

        /** Douglas-Peucker: drops points that change the line by less than [tolerance] metres. */
        fun simplify(line: List<LatLon>, tolerance: Double): List<LatLon> {
            if (line.size < 3) return line
            val lonScale = METRES_PER_DEGREE * cos(line[0].lat * PI / 180)
            val x = DoubleArray(line.size) { (line[it].lon - line[0].lon) * lonScale }
            val y = DoubleArray(line.size) { (line[it].lat - line[0].lat) * METRES_PER_DEGREE }
            val keep = BooleanArray(line.size)
            keep[0] = true
            keep[line.lastIndex] = true
            val open = ArrayDeque(listOf(0 to line.lastIndex))
            while (open.isNotEmpty()) {
                val (first, last) = open.removeLast()
                val dx = x[last] - x[first]
                val dy = y[last] - y[first]
                val length = dx * dx + dy * dy
                var worst = tolerance
                var index = -1
                for (i in first + 1 until last) {
                    val px = x[i] - x[first]
                    val py = y[i] - y[first]
                    val t = if (length == 0.0) 0.0 else ((px * dx + py * dy) / length).coerceIn(0.0, 1.0)
                    val d = hypot(px - t * dx, py - t * dy)
                    if (d > worst) {
                        worst = d
                        index = i
                    }
                }
                if (index >= 0) {
                    keep[index] = true
                    open += first to index
                    open += index to last
                }
            }
            return line.filterIndexed { i, _ -> keep[i] }
        }
    }

    private class GpxHandler : DefaultHandler() {
        val tracks = mutableListOf<List<LatLon>>()
        val routes = mutableListOf<List<LatLon>>()
        var name: String? = null
        private var points = mutableListOf<LatLon>()
        private val parents = ArrayDeque<String>()
        private val text = StringBuilder()

        // A GPX file has no reason to load anything else.
        override fun resolveEntity(publicId: String?, systemId: String?) = InputSource(StringReader(""))

        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            val tag = qName.substringAfter(':')
            parents += tag
            text.setLength(0)
            when (tag) {
                "trkseg", "rte" -> points = mutableListOf()
                "trkpt", "rtept" -> {
                    val lat = attributes.getValue("lat")?.toDoubleOrNull()
                    val lon = attributes.getValue("lon")?.toDoubleOrNull()
                    if (lat != null && lon != null && lat in -90.0..90.0 && lon in -180.0..180.0) {
                        points += LatLon(lat, lon)
                    }
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            text.append(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String) {
            val tag = parents.removeLast()
            when (tag) {
                "trkseg" -> tracks += points
                "rte" -> routes += points
                "name" -> if (name == null && parents.lastOrNull() in setOf("trk", "rte", "metadata")) {
                    name = text.toString().trim().ifEmpty { null }
                }
            }
        }
    }
}
