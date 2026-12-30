package com.garmin.android.apps.connectiq.sample.comm.make

import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos

/**
 * A part of OpenStreetMap that can be downloaded. BBBike has cities, which are small. Geofabrik has regions that
 * cover the whole world. Only the name of the extract is sent to them, never the chosen area.
 */
class Extract(val name: String, val source: String, val url: String, private val rings: List<DoubleArray>) {
    /** Size of the rectangle around it in square degrees. Only good enough for sorting. */
    val extent: Double by lazy {
        val lons = rings.flatMap { ring -> ring.filterIndexed { i, _ -> i % 2 == 0 } }
        val lats = rings.flatMap { ring -> ring.filterIndexed { i, _ -> i % 2 == 1 } }
        if (lons.isEmpty()) 0.0 else (lons.max() - lons.min()) * (lats.max() - lats.min())
    }

    fun contains(lat: Double, lon: Double): Boolean {
        var inside = false
        for (ring in rings) {
            var j = ring.size - 2
            for (i in ring.indices step 2) {
                val crosses = (ring[i + 1] > lat) != (ring[j + 1] > lat)
                if (crosses && lon < ring[i] + (lat - ring[i + 1]) * (ring[j] - ring[i]) / (ring[j + 1] - ring[i + 1])) inside = !inside
                j = i
            }
        }
        return inside
    }

    /** Which part of an area it covers, from 0 to 1. */
    fun coverage(area: MapMaker.Area): Double {
        var hits = 0
        for (i in 0 until SAMPLES) for (j in 0 until SAMPLES) {
            val lat = area.south + (area.north - area.south) * (i + 0.5) / SAMPLES
            val lon = area.west + (area.east - area.west) * (j + 0.5) / SAMPLES
            if (contains(lat, lon)) hits++
        }
        return hits.toDouble() / (SAMPLES * SAMPLES)
    }

    companion object {
        const val BBBIKE = "BBBike"
        const val GEOFABRIK = "Geofabrik"
        const val BBBIKE_LIST = "https://download.bbbike.org/bbbike/data-osm/cities.csv"
        const val GEOFABRIK_PAGE = "https://download.geofabrik.de/"
        const val GEOFABRIK_LIST = "https://download.geofabrik.de/index-v1.json"
        private const val SAMPLES = 15
        private const val MAX_FROM_EACH = 3

        /** Lines of "Name:other names:-:language:country:continent:west south east north:...". */
        fun parseBbbike(text: String): List<Extract> = text.lineSequence().mapNotNull { line ->
            val columns = line.split(':')
            val name = columns[0]
            val box = columns.getOrNull(6)?.trim()?.split(' ')?.mapNotNull { it.toDoubleOrNull() }
            if (box?.size != 4 || !name.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return@mapNotNull null
            val (west, south, east, north) = box
            Extract(
                name, BBBIKE, "https://download.bbbike.org/osm/bbbike/$name/$name.osm.pbf",
                listOf(doubleArrayOf(west, south, east, south, east, north, west, north))
            )
        }.toList()

        /** GeoJSON with all regions. It is big, so the regions are taken out of the text one by one. */
        fun parseGeofabrik(text: String): List<Extract> {
            val list = text.indexOf('[', text.indexOf("\"features\"").coerceAtLeast(0))
            require(list >= 0) { "No list of regions" }
            return objects(text, list + 1).mapNotNull { (from, to) ->
                val feature = JSONObject(text.substring(from, to))
                val properties = feature.optJSONObject("properties")
                val url = properties?.optJSONObject("urls")?.optString("pbf").orEmpty()
                val geometry = feature.optJSONObject("geometry")
                val coordinates = geometry?.optJSONArray("coordinates")
                if (!url.startsWith("https://") || coordinates == null) return@mapNotNull null
                val rings = mutableListOf<DoubleArray>()
                collectRings(coordinates, rings)
                Extract(properties!!.optString("name", url), GEOFABRIK, url, rings)
            }.toList()
        }

        /** Start and end of every {...} in a list. */
        private fun objects(text: String, start: Int) = sequence {
            var depth = 0
            var from = 0
            var quoted = false
            var i = start
            while (i < text.length) {
                val c = text[i]
                when {
                    quoted -> if (c == '\\') i++ else if (c == '"') quoted = false
                    c == '"' -> quoted = true
                    c == '{' -> if (depth++ == 0) from = i
                    c == '}' -> if (--depth == 0) yield(from to i + 1)
                    c == ']' && depth == 0 -> return@sequence
                }
                i++
            }
        }

        /** Polygons and multipolygons are nested differently. */
        private fun collectRings(array: org.json.JSONArray, rings: MutableList<DoubleArray>) {
            val isRing = array.optJSONArray(0)?.opt(0) is Number
            if (isRing) {
                rings += DoubleArray(array.length() * 2) { array.getJSONArray(it / 2).getDouble(it % 2) }
            } else {
                for (i in 0 until array.length()) array.optJSONArray(i)?.let { collectRings(it, rings) }
            }
        }

        /** The smallest extracts that have the middle of the area, a few from each source. */
        fun candidates(all: List<Extract>, area: MapMaker.Area): List<Extract> {
            val lat = (area.south + area.north) / 2
            val lon = (area.west + area.east) / 2
            return all.filter { it.contains(lat, lon) }.groupBy { it.source }.values
                .flatMap { found -> found.sortedBy { it.extent }.take(MAX_FROM_EACH) }
        }
    }
}

/** Rectangles for the map to make. */
object Areas {
    private const val KM_PER_DEGREE = 111.32

    fun around(lat: Double, lon: Double, sizeKm: Double) = grown(lat, lat, lon, lon, sizeKm / 2)

    /** The rectangle around all points, with some space on every side. */
    fun around(points: List<Pair<Double, Double>>, marginKm: Double): MapMaker.Area {
        val lats = points.map { it.first }
        val lons = points.map { it.second }
        return grown(lats.min(), lats.max(), lons.min(), lons.max(), marginKm)
    }

    private fun grown(south: Double, north: Double, west: Double, east: Double, km: Double): MapMaker.Area {
        val lat = km / KM_PER_DEGREE
        val lon = lat / cos((south + north) / 2 * PI / 180)
        return MapMaker.Area(west - lon, south - lat, east + lon, north + lat)
    }

    fun widthKm(area: MapMaker.Area) = (area.east - area.west) * KM_PER_DEGREE * cos((area.south + area.north) / 2 * PI / 180)
    fun heightKm(area: MapMaker.Area) = (area.north - area.south) * KM_PER_DEGREE

    /** Reads "48.0, 7.8" typed by hand, or null if it is something else. */
    fun parseCoordinates(text: String): Pair<Double, Double>? {
        val match = Regex("""\s*(-?\d{1,2}(?:\.\d+)?)\s*[,; ]\s*(-?\d{1,3}(?:\.\d+)?)\s*""").matchEntire(text) ?: return null
        val lat = match.groupValues[1].toDouble()
        val lon = match.groupValues[2].toDouble()
        return if (lat in -85.0..85.0 && lon in -180.0..180.0) lat to lon else null
    }

    /** A name for a map file, without anything a file system does not like. */
    fun fileName(text: String): String =
        text.map { if (it.isLetterOrDigit() || it in " -_.") it else '-' }.joinToString("").trim(' ', '.').take(60)
}
