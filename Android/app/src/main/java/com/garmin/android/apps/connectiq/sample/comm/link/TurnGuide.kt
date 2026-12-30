package com.garmin.android.apps.connectiq.sample.comm.link

import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import com.garmin.android.apps.connectiq.sample.comm.route.Route
import com.garmin.android.apps.connectiq.sample.comm.route.Turns
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Finds the turns of the selected route once and gives them to the watch, together with the line of the route. The
 * watch then needs no phone to announce them, and to notice the destination.
 *
 * [tile] returns the map of a tile, [inBackground] runs the search, and [onChange] is called from there when it is
 * done. Can be used on any thread.
 */
class TurnGuide(
    private val tile: (Int, Int) -> ByteArray?,
    private val inBackground: (() -> Unit) -> Unit,
    private val onChange: () -> Unit = {}
) {
    private var route: Route? = null
    private var mapsId = 0
    private var number = 0                      // counts searches, so that one that is no longer needed ends itself
    private var bytes: ByteArray? = NOTHING     // null while searching
    private var line: ByteArray? = NOTHING      // the same without turns

    /** For the phone's own screen. Null while searching, without a route, or if the search failed. */
    @get:Synchronized
    var result: Turns.Result? = null
        private set

    /** Call when the route or the maps may have changed. [mapsId] is different for other maps. */
    @Synchronized
    fun prepare(route: Route?, mapsId: Int) {
        if (route === this.route && mapsId == this.mapsId) return
        this.route = route
        this.mapsId = mapsId
        result = null
        val search = ++number
        bytes = if (route == null) NOTHING else null
        line = bytes
        if (route != null) inBackground {
            val line = encode(route, emptyList())
            onLine(search, line)
            val found = try {
                Turns(tile, { isOutdated(search) }).find(route)
            } catch (e: OutOfMemoryError) {
                null
            } catch (e: RuntimeException) { // a damaged map must not end the app
                null
            }
            if (onFound(search, found, if (found == null) line else encode(route, found.hints))) onChange()
        }
    }

    @Synchronized
    private fun isOutdated(search: Int) = search != number

    @Synchronized
    private fun onLine(search: Int, encoded: ByteArray) {
        if (search == number) line = encoded
    }

    @Synchronized
    private fun onFound(search: Int, found: Turns.Result?, encoded: ByteArray): Boolean {
        if (search != number) return false
        result = found
        bytes = encoded
        return true
    }

    /**
     * The answer to a question of the watch for the bytes from [offset] on: how many there are in total, or -1 if it
     * has to ask again later, the offset, and as many as fit into a message.
     */
    fun message(dataId: Int, route: Route?, mapsId: Int, offset: Int, isOn: Boolean, encode: (ByteArray) -> String): List<Any> {
        prepare(route, mapsId)
        val all = synchronized(this) { if (isOn) bytes else line }
        val from = offset.coerceIn(0, all?.size ?: 0)
        val part = all?.copyOfRange(from, minOf(from + MESSAGE_BYTES, all.size)) ?: NOTHING
        return listOf("n", dataId, all?.size ?: -1, from, encode(part))
    }

    companion object {
        private val NOTHING = ByteArray(0)
        private const val VERSION = 3
        private const val MESSAGE_BYTES = 3000
        private const val MAX_POINTS = 1000
        private const val MAX_HINTS = 500

        /** The points are counted in these parts of a tile. */
        private const val STEPS = 2048
        private const val MAX_STEP = 30_000         // a signed number of two bytes
        private const val MAX_DECIMETRES = 60_000   // an unsigned one
        private const val METRES_PER_DEGREE = 111320.0

        private class Point(val x: Int, val y: Int, val along: Int)

        /** The line of the route and its hints as docs/FORMATS.md describes them. */
        fun encode(route: Route, hints: List<Turns.Hint>): ByteArray {
            val points = pointsFor(route)
            val out = ByteArrayOutputStream()
            fun write(value: Int, count: Int) {
                for (i in count - 1 downTo 0) out.write(value shr 8 * i)
            }
            write(VERSION, 1)
            write(points.size, 2)
            write(points[0].x, 4)
            write(points[0].y, 4)
            for ((a, b) in points.zipWithNext()) {
                write(b.x - a.x, 2)
                write(b.y - a.y, 2)
                write(b.along - a.along, 2)
            }
            for (hint in hints.take(MAX_HINTS)) {
                val picture = HintPicture(hint)
                write((hint.along * 10).roundToInt(), 4)
                write(((hint.end - hint.along) * 10).roundToInt(), 2)
                write(hint.areLeft.size, 1)
                write(hint.areLeft.foldIndexed(0) { i, all, isLeft -> if (isLeft && i < 8) all or (1 shl i) else all }, 1)
                write(picture.line.size, 1)
                write(picture.sides.size, 1)
                for ((x, y) in picture.line + picture.sides.flatMap { listOf(it.start, it.end) }) {
                    write(x.roundToInt().coerceIn(-127, 127), 1)
                    write(y.roundToInt().coerceIn(-127, 127), 1)
                }
            }
            return out.toByteArray()
        }

        /** How the watch names a route whose destination it has reached. Independent of the maps. */
        fun routeId(route: Route): Int = pointsFor(route).let {
            val middle = it[it.size / 2]
            middle.x xor middle.y xor it.last().along
        }

        private fun pointsFor(route: Route): List<Point> {
            var tolerance = 4.0
            var points = pointsOf(route, tolerance)
            while (points.size > MAX_POINTS && tolerance < 1000) {
                tolerance *= 1.5
                points = pointsOf(route, tolerance)
            }
            return points
        }

        private fun pointsOf(route: Route, tolerance: Double): List<Point> {
            val points = ArrayList<Point>()
            var along = 0.0
            for (line in route.lines) {
                val kept = Route.simplify(line, tolerance)
                var next = 0
                for ((i, place) in line.withIndex()) {
                    if (i > 0) along += distance(line[i - 1], place)
                    if (next < kept.size && place === kept[next]) {
                        next++
                        add(points, place, along)
                    }
                }
            }
            return points
        }

        /** Adds points between where the numbers would be too big. */
        private fun add(points: MutableList<Point>, place: Route.LatLon, along: Double) {
            val at = Tiles.project(place.lat, place.lon)
            val end = Point((at.x * STEPS).roundToInt(), (at.y * STEPS).roundToInt(), (along * 10).roundToInt())
            val start = points.lastOrNull()
            if (start != null) {
                val parts = maxOf(
                    ceil(maxOf(abs(end.x - start.x), abs(end.y - start.y)) / MAX_STEP.toDouble()),
                    ceil((end.along - start.along) / MAX_DECIMETRES.toDouble())
                ).toInt()
                for (k in 1 until parts) {
                    fun between(a: Int, b: Int) = a + ((b - a).toLong() * k / parts).toInt()
                    points += Point(between(start.x, end.x), between(start.y, end.y), between(start.along, end.along))
                }
            }
            points += end
        }

        private fun distance(a: Route.LatLon, b: Route.LatLon) = hypot(
            (b.lat - a.lat) * METRES_PER_DEGREE,
            (b.lon - a.lon) * METRES_PER_DEGREE * cos((a.lat + b.lat) / 2 * PI / 180)
        )
    }
}
