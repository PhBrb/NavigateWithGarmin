package com.garmin.android.apps.connectiq.sample.comm.make

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.sqrt

internal class Road(val kind: Int, val positions: IntArray, width: Double, val oneway: Boolean) {
    val half = width / 2
}

/**
 * Finds what runs along a road and belongs to it, so that all of it becomes one band. All roads have to
 * be known before. Several threads may ask at the same time.
 */
internal class Roads(private val roads: List<Road>, lat: Int) {
    /** A piece of a path that a road has swallowed: metres to the right of the road, and its length. */
    class Beside(val road: Int, val side: Double, val length: Double)

    private class Run(val swallowed: Boolean, var length: Double, val points: Points)

    private val scaleY = Geometry.METRES_PER_UNIT
    private val scaleX = Geometry.metresPerUnitOfLongitude(lat)
    private val segments = LongList(1024) // road and place of the first point
    private val cells: LongArray          // cell and segment, sorted
    private val beside = HashMap<Int, MutableList<Beside>>()

    init {
        val entries = LongList(1024)
        for ((number, road) in roads.withIndex()) {
            val p = road.positions
            for (i in 0 until p.size / 2 - 1) {
                val ax = p[2 * i + 1] * scaleX
                val ay = p[2 * i] * scaleY
                val bx = p[2 * i + 3] * scaleX
                val by = p[2 * i + 2] * scaleY
                if (ax == bx && ay == by) continue
                for (cx in cell(minOf(ax, bx))..cell(maxOf(ax, bx))) for (cy in cell(minOf(ay, by))..cell(maxOf(ay, by))) {
                    entries.add(key(cx, cy) or segments.size.toLong())
                }
                segments.add((number.toLong() shl 32) or i.toLong())
            }
        }
        cells = entries.toArray()
        cells.sort()
    }

    private fun cell(v: Double) = floor(v / CELL).toInt()

    /** 20 bits for each direction. That is enough for 33000 km, so distant cells only share a key by chance. */
    private fun key(cx: Int, cy: Int) = ((cx and 0xfffff).toLong() shl 43) xor ((cy and 0xfffff).toLong() shl SEGMENT_BITS)

    /** Calls [action] with the road, the distance to the right and the direction of the segments around a point. */
    private inline fun near(x: Double, y: Double, action: (Int, Double, Double, Double) -> Unit) {
        val cx = cell(x)
        val cy = cell(y)
        for (i in cx - 1..cx + 1) for (j in cy - 1..cy + 1) {
            val key = key(i, j)
            var at = cells.binarySearch(key)
            if (at < 0) at = -at - 1
            while (at < cells.size && cells[at] - key in 0 until (1L shl SEGMENT_BITS)) {
                val segment = segments[(cells[at++] - key).toInt()]
                val number = (segment ushr 32).toInt()
                val k = 2 * segment.toInt()
                val p = roads[number].positions
                val ax = p[k + 1] * scaleX
                val ay = p[k] * scaleY
                val ex = p[k + 3] * scaleX - ax
                val ey = p[k + 2] * scaleY - ay
                val length = sqrt(ex * ex + ey * ey)
                val dx = ex / length
                val dy = ey / length
                val along = (x - ax) * dx + (y - ay) * dy
                if (along >= -2 && along <= length + 2) action(number, (x - ax) * dy - (y - ay) * dx, dx, dy)
            }
        }
    }

    /** The parts of a path or fence that do not belong to a road. Adds what the roads swallow to [found]. */
    fun withoutRoadside(kind: Int, positions: IntArray, found: MutableList<Beside>): List<IntArray> {
        val reach = BESIDE.getValue(kind)
        val runs = ArrayList<Run>()
        var firstOnRoad = false
        var lastOnRoad = false
        for (k in 0 until positions.size - 2 step 2) {
            val lat = positions[k]
            val lon = positions[k + 1]
            val dLat = positions[k + 2].toLong() - lat
            val dLon = positions[k + 3].toLong() - lon
            val ax = lon * scaleX
            val ay = lat * scaleY
            val ex = positions[k + 3] * scaleX - ax
            val ey = positions[k + 2] * scaleY - ay
            val length = sqrt(ex * ex + ey * ey)
            val n = maxOf(1, ceil(length / STEP).toInt())
            for (i in 0 until n) {
                val t = (i + 0.5) / n
                var best = -1
                var bestDistance = 0.0
                var bestSide = 0.0
                var bestParallel = false
                near(ax + ex * t, ay + ey * t) { number, side, dx, dy ->
                    val distance = abs(side)
                    val parallel = length != 0.0 && abs(ex * dx + ey * dy) > PARALLEL * length
                    if (distance < roads[number].half + (if (parallel) reach else 1.0) && (best < 0 || distance < bestDistance)) {
                        best = number
                        bestDistance = distance
                        bestSide = side
                        bestParallel = parallel
                    }
                }
                if (best >= 0 && bestParallel && (kind == Kinds.PATH || kind == Kinds.CYCLEWAY)) {
                    found += Beside(best, bestSide, length / n)
                }
                val swallowed = best >= 0
                val onRoad = swallowed && bestDistance < roads[best].half + 1
                if (runs.isEmpty()) firstOnRoad = onRoad
                lastOnRoad = onRoad
                if (runs.isEmpty() || runs.last().swallowed != swallowed) {
                    val start = Points()
                    start.add(lat + (dLat * i).toDouble() / n, lon + (dLon * i).toDouble() / n)
                    runs += Run(swallowed, 0.0, start)
                }
                runs.last().length += length / n
                runs.last().points.add(lat + (dLat * (i + 1)).toDouble() / n, lon + (dLon * (i + 1)).toDouble() / n)
            }
        }
        if (runs.size == 1 && !runs[0].swallowed) return listOf(positions)
        // A path that meets a road runs beside it for a moment. It must still reach the road.
        fun reachesRoad(end: Run, inner: Run, onRoad: Boolean) =
            end.swallowed && end.length < (if (onRoad) 2 * SHORT else SHORT) && !inner.swallowed && inner.length > SHORT
        if (runs.size > 1 && reachesRoad(runs[0], runs[1], firstOnRoad)) {
            runs[1] = joined(runs[0], runs[1])
            runs.removeAt(0)
        }
        val end = runs.size - 1
        if (runs.size > 1 && reachesRoad(runs[end], runs[end - 1], lastOnRoad)) {
            runs[end - 1] = joined(runs[end - 1], runs[end])
            runs.removeAt(end)
        }
        // A short gap between two pavements is a crossing or a bend around a bus stop.
        val lines = mutableListOf<Points>()
        var previous = -2
        for ((i, run) in runs.withIndex()) {
            if (run.swallowed || run.length <= SHORT && i in 1 until runs.size - 1) continue
            if (lines.isNotEmpty() && previous == i - 2 && runs[i - 1].length < SHORT) {
                lines.last().addAll(runs[i - 1].points, 1)
                lines.last().addAll(run.points, 1)
            } else {
                lines += run.points.part(0, run.points.size)
            }
            previous = i
        }
        return lines.map { line -> IntArray(line.size * 2) { round(line.values[it]).toInt() } }
    }

    private fun joined(a: Run, b: Run): Run {
        val points = a.points.part(0, a.points.size)
        points.addAll(b.points, 1)
        return Run(false, a.length + b.length, points)
    }

    /** Remembers what [withoutRoadside] found. Not for several threads. */
    fun widen(found: List<Beside>) {
        for (piece in found) beside.getOrPut(piece.road) { ArrayList(4) } += piece
    }

    /** The class of a road, wide enough for all that belongs to it. Call it after the last [widen]. */
    fun finalKind(number: Int): Int {
        val road = roads[number]
        val p = road.positions
        var length = 0.0
        for (i in 0 until p.size - 2 step 2) {
            val dx = p[i + 3] * scaleX - p[i + 1] * scaleX
            val dy = p[i + 2] * scaleY - p[i] * scaleY
            length += sqrt(dx * dx + dy * dy)
        }
        val swallowed = beside[number].orEmpty()
        var width = maxOf(2 * road.half, reachOf(swallowed, 1, length, road.half) + reachOf(swallowed, -1, length, road.half))
        if (road.oneway) width = maxOf(width, distanceToTwin(number) + 1)
        val widths = Kinds.ROAD_WIDTHS.getValue(road.kind)
        return (widths.firstOrNull { it.first >= width - 1 } ?: widths.last()).second
    }

    /** Metres from the middle of a road to the edge of all that belongs to it on one side. */
    private fun reachOf(swallowed: List<Beside>, sign: Int, length: Double, half: Double): Double {
        val here = swallowed.filter { it.side * sign > 0 }
        if (here.sumOf { it.length } <= 0.3 * length) return half
        return maxOf(half, here.map { it.side * sign }.sorted()[here.size / 2] + 1)
    }

    /** How far away the lanes in the other direction are, or 0. */
    private fun distanceToTwin(number: Int): Double {
        val road = roads[number]
        val p = road.positions
        val found = mutableListOf<Pair<Double, Double>>()
        for (i in 0 until p.size - 2 step 2) {
            val ax = p[i + 1] * scaleX
            val ay = p[i] * scaleY
            val bx = p[i + 3] * scaleX
            val by = p[i + 2] * scaleY
            val length = sqrt((bx - ax) * (bx - ax) + (by - ay) * (by - ay))
            if (length == 0.0) continue
            var best = Double.MAX_VALUE
            near((ax + bx) / 2, (ay + by) / 2) { other, side, dx, dy ->
                if (other != number && abs(side) < TWIN && roads[other].oneway && roads[other].kind == road.kind &&
                    (bx - ax) * dx + (by - ay) * dy < -PARALLEL * length
                ) best = minOf(best, abs(side))
            }
            found += (if (best == Double.MAX_VALUE) 0.0 else best) to length
        }
        found.sortWith(compareBy({ it.first }, { it.second }))
        var half = found.sumOf { it.second } / 2
        for ((distance, length) in found) {
            half -= length
            if (half <= 0) return distance
        }
        return 0.0
    }

    companion object {
        /** Metres from the edge of the road. */
        val BESIDE = mapOf(Kinds.PATH to 9.0, Kinds.CYCLEWAY to 9.0, Kinds.FENCE to 3.0, Kinds.RAIL to 0.0)
        private const val CELL = 32.0
        private val PARALLEL = cos(30.0 * (PI / 180))
        private const val STEP = 12.0  // a way is judged in pieces of this length
        private const val SHORT = 25.0 // shorter parts follow their neighbours
        private const val TWIN = 24.0  // largest distance between the lanes of one road
        private const val SEGMENT_BITS = 23
    }
}
