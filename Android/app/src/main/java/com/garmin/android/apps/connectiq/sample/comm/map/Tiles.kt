package com.garmin.android.apps.connectiq.sample.comm.map

import java.io.ByteArrayOutputStream
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** The tile grid and the shape encoding shared with the watch and tools/prepare_map.py. See docs/FORMATS.md. */
object Tiles {
    const val PER_DEGREE = 200
    const val GRID = 255

    const val ROUTE = 1
    const val FIRST_POI = 64
    private const val BARRIER = 10
    private const val POWER = 13
    const val BUILDING = 14

    /** Steps of a building corner for each step of the grid. */
    const val FINE = 8
    private const val OTHER = 15
    private const val FENCE = 21
    private const val DRIVEWAY = 22
    private const val SQUARE = 23
    const val FIELD = 28
    private const val AREA = 12
    private const val SIGN = 68
    private const val PARKING = 70
    private const val STOP = 73
    private const val GATE = 74

    /** Left out when the watch is zoomed out, to keep the transfer small and the map readable. */
    private val DETAILS = setOf(BARRIER, POWER, BUILDING, OTHER, FENCE, DRIVEWAY, SIGN, PARKING, STOP, GATE)

    /** Width in metres. Roads are drawn as bands together with their pavements and cycle paths. */
    val ROAD_WIDTHS = mapOf(5 to 4, 17 to 8, 18 to 13, DRIVEWAY to 4, 6 to 9, 19 to 14, 20 to 21)

    /** Paths rated T3, paths rated T4, those rated T5 or T6, and via ferratas. */
    const val DIFFICULT = 24
    const val ALPINE = 25
    const val EXTREME = 26
    const val FERRATA = 27
    val HARD = setOf(DIFFICULT, ALPINE, EXTREME, FERRATA)

    /** Filled areas: lakes, forests, fields, buildings and squares. */
    val SOLID = setOf(8, 11, FIELD, BUILDING, SQUARE)

    /** The route, trails, paths, tracks, cycle paths and roads. */
    private val ROADS = setOf(ROUTE, 2, 3, 4, 5, 6, 16, 17, 18, 19, 20) + HARD

    fun isDetail(kind: Int) = kind in DETAILS

    /** Roads of all widths share one entry in the legend, and so do all paths beyond T4. */
    fun legendKind(kind: Int) = when (kind) {
        17, 18, DRIVEWAY, SQUARE -> 5
        19, 20 -> 6
        FERRATA -> EXTREME
        FIELD -> AREA
        else -> kind
    }

    data class Point(val x: Double, val y: Double)
    class Piece(val x: Int, val y: Int, val points: List<Point>)

    fun project(lat: Double, lon: Double) = Point((lon + 180) * PER_DEGREE, (90 - lat) * PER_DEGREE)

    fun key(x: Int, y: Int): Long = (y.toLong() shl 32) or x.toLong()

    /** Splits a line at the tile borders. */
    fun cut(line: List<Point>): List<Piece> {
        val pieces = mutableListOf<Piece>()
        var points = mutableListOf<Point>()
        var tileX = 0
        var tileY = 0
        for ((a, b) in line.zipWithNext()) {
            val cuts = mutableListOf(0.0, 1.0)
            addCrossings(a.x, b.x, cuts)
            addCrossings(a.y, b.y, cuts)
            cuts.sort()
            for ((from, to) in cuts.zipWithNext()) {
                if (to <= from) continue
                val middle = between(a, b, (from + to) / 2)
                val x = floor(middle.x).toInt()
                val y = floor(middle.y).toInt()
                if (points.isEmpty() || x != tileX || y != tileY) {
                    tileX = x
                    tileY = y
                    points = mutableListOf(between(a, b, from))
                    pieces += Piece(x, y, points)
                }
                points += between(a, b, to)
            }
        }
        return pieces
    }

    private fun addCrossings(a: Double, b: Double, cuts: MutableList<Double>) {
        val low = minOf(a, b)
        val high = maxOf(a, b)
        for (border in floor(low).toInt() + 1 until ceil(high).toInt()) cuts += (border - a) / (b - a)
    }

    private fun between(a: Point, b: Point, t: Double) = Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)

    /** Encodes one line of a tile: class, point count, x, y, x, y, ... */
    fun pack(kind: Int, piece: Piece): ByteArray {
        val points = mutableListOf<Pair<Int, Int>>()
        for (p in piece.points) {
            val next = toGrid(p.x - piece.x) to toGrid(p.y - piece.y)
            if (points.lastOrNull() != next) points += next
        }
        if (points.size < 2) return ByteArray(0)
        val out = ByteArrayOutputStream()
        var start = 0
        do {
            val part = points.subList(start, minOf(start + 255, points.size))
            out.write(kind)
            out.write(part.size)
            for ((x, y) in part) {
                out.write(x)
                out.write(y)
            }
            start += 254 // repeat one point so that a long line has no gap
        } while (start < points.size - 1)
        return out.toByteArray()
    }

    private fun toGrid(v: Double) = (v * GRID).roundToInt().coerceIn(0, GRID)

    /**
     * Copies whole shapes from [tile] until [limit] bytes are used. Shapes are sorted by importance,
     * so what falls off the end matters least. [hidden] are classes of the legend to leave out.
     */
    fun select(
        tile: ByteArray, details: Boolean, limit: Int, buildings: Boolean = true, hidden: Set<Int> = emptySet()
    ): ByteArray {
        val out = ByteArrayOutputStream()
        forEachShape(tile) { kind, start, count ->
            val size = 2 + 2 * count
            if ((details || !isDetail(kind)) && (buildings || kind != BUILDING) && legendKind(kind) !in hidden) {
                if (out.size() + size > limit) return out.toByteArray()
                out.write(tile, start - 2, size)
            }
        }
        return out.toByteArray()
    }

    /** Only the route, roads and paths of [tile]. */
    fun roads(tile: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        forEachShape(tile) { kind, start, count -> if (kind in ROADS) out.write(tile, start - 2, 2 + 2 * count) }
        return out.toByteArray()
    }

    /** Calls [action] with the class, the place of the first point in [tile] and the number of points. */
    inline fun forEachShape(tile: ByteArray, action: (kind: Int, start: Int, count: Int) -> Unit) {
        var pos = 0
        while (pos + 2 <= tile.size) {
            val count = tile[pos + 1].toInt() and 255
            val next = pos + 2 + 2 * count
            if (next > tile.size) break
            action(tile[pos].toInt() and 255, pos + 2, count)
            pos = next
        }
    }
}
