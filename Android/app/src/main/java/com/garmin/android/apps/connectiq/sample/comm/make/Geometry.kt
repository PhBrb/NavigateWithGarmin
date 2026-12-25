package com.garmin.android.apps.connectiq.sample.comm.make

import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.round

/** Simplifies lines and areas and cuts them into tiles. */
internal object Geometry {
    const val METRES_PER_UNIT = 111320.0 / 1e7 // positions are in 1e-7 degrees
    private const val MAX_CORNERS = 60         // the watch fills polygons of up to 64 points
    private const val MAX_JUMP = 127           // largest step between two corners of a building

    fun metresPerUnitOfLongitude(lat: Int) = METRES_PER_UNIT * cos(lat / 1e7 * (PI / 180))

    // Multiplied before the division, so that the result is as exact as in the script.
    fun tileX(lon: Int) = ((lon + 1800000000L) * Tiles.PER_DEGREE).toDouble() / 1e7
    fun tileY(lat: Int) = ((900000000L - lat) * Tiles.PER_DEGREE).toDouble() / 1e7

    /** Douglas-Peucker with a tolerance in metres. The result is in tiles. */
    fun simplified(positions: IntArray, tolerance: Double): Points {
        val n = positions.size / 2
        val scaleX = metresPerUnitOfLongitude(positions[0])
        val xs = DoubleArray(n) { (positions[2 * it + 1].toLong() - positions[1]) * scaleX }
        val ys = DoubleArray(n) { (positions[2 * it].toLong() - positions[0]) * METRES_PER_UNIT }
        val keep = BooleanArray(n)
        keep[0] = true
        keep[n - 1] = true
        var depth = 0
        var stacked = LongArray(32)
        fun push(first: Int, last: Int) {
            if (depth == stacked.size) stacked = stacked.copyOf(depth * 2)
            stacked[depth++] = (first.toLong() shl 32) or last.toLong()
        }
        push(0, n - 1)
        while (depth > 0) {
            val range = stacked[--depth]
            val first = (range ushr 32).toInt()
            val last = range.toInt()
            val ax = xs[first]
            val ay = ys[first]
            val dx = xs[last] - ax
            val dy = ys[last] - ay
            val length = dx * dx + dy * dy
            var worst = tolerance * tolerance
            var index = -1
            for (i in first + 1 until last) {
                var px = xs[i] - ax
                var py = ys[i] - ay
                if (length != 0.0) {
                    val t = ((px * dx + py * dy) / length).coerceIn(0.0, 1.0)
                    px -= t * dx
                    py -= t * dy
                }
                val distance = px * px + py * py
                if (distance > worst) {
                    worst = distance
                    index = i
                }
            }
            if (index >= 0) {
                keep[index] = true
                push(first, index)
                push(index, last)
            }
        }
        val line = Points()
        for (i in 0 until n) if (keep[i]) line.add(tileX(positions[2 * i + 1]), tileY(positions[2 * i]))
        // A ring of less than three corners is smaller than the tolerance.
        val closed = line.x(0) == line.x(line.size - 1) && line.y(0) == line.y(line.size - 1)
        return if (closed && line.size < 4) Points(0) else line
    }

    /** Splits a line at the tile borders. Calls [action] with the tile and the part of the line in it. */
    fun cutLine(line: Points, action: (Int, Int, Points) -> Unit) {
        var piece: Points? = null
        var tileX = 0
        var tileY = 0
        var cuts = DoubleArray(8)
        for (i in 0 until line.size - 1) {
            val x0 = line.x(i)
            val y0 = line.y(i)
            val dx = line.x(i + 1) - x0
            val dy = line.y(i + 1) - y0
            var n = 0
            cuts[n++] = 0.0
            cuts[n++] = 1.0
            for (axis in 0..1) {
                val a = if (axis == 0) x0 else y0
                val b = if (axis == 0) line.x(i + 1) else line.y(i + 1)
                for (border in floor(minOf(a, b)).toInt() + 1 until ceil(maxOf(a, b)).toInt()) {
                    if (n == cuts.size) cuts = cuts.copyOf(n * 2)
                    cuts[n++] = (border - a) / (b - a)
                }
            }
            if (n > 2) cuts.sort(0, n)
            for (j in 0 until n - 1) {
                val from = cuts[j]
                val to = cuts[j + 1]
                if (to <= from) continue
                val middle = (from + to) / 2
                val x = floor(x0 + dx * middle).toInt()
                val y = floor(y0 + dy * middle).toInt()
                var current = piece
                if (current == null || x != tileX || y != tileY) {
                    if (current != null) action(tileX, tileY, current)
                    tileX = x
                    tileY = y
                    current = Points()
                    current.add(x0 + dx * from, y0 + dy * from)
                    piece = current
                }
                current.add(x0 + dx * to, y0 + dy * to)
            }
        }
        piece?.let { action(tileX, tileY, it) }
    }

    private fun onGrid(v: Double, grid: Int) = round(v * grid).toInt().coerceIn(0, grid)

    /** Encodes one line or point inside a tile: class, count, x, y, x, y, ... */
    fun packShape(kind: Int, tileX: Int, tileY: Int, points: Points, out: Bytes) {
        val flat = IntArray(points.size)
        var n = 0
        for (i in 0 until points.size) {
            val p = (onGrid(points.x(i) - tileX, Tiles.GRID) shl 8) or onGrid(points.y(i) - tileY, Tiles.GRID)
            if (n == 0 || flat[n - 1] != p) flat[n++] = p
        }
        if (n < 2 && points.size > 1) return
        var start = 0
        do {
            val end = minOf(start + 255, n)
            out.put(kind)
            out.put(end - start)
            for (i in start until end) {
                out.put(flat[i] shr 8)
                out.put(flat[i])
            }
            start += 254 // repeat one point so that a long line has no gap
        } while (start < n - 1)
    }

    /** Joins lines that share end points. Returns the closed rings and the lines left over. */
    fun joinRings(lines: List<IntArray>): Pair<List<IntArray>, List<IntArray>> {
        val rings = mutableListOf<IntArray>()
        val ends = LinkedHashMap<Long, IntArray>()
        for (next in lines) {
            if (next.size < 4) continue
            var line = next
            while (true) {
                val first = start(line)
                val last = end(line)
                if (first == last) {
                    rings += line
                    break
                }
                var other = ends[first] ?: ends[last]
                if (other == null) {
                    ends[first] = line
                    ends[last] = line
                    break
                }
                ends.remove(start(other))
                ends.remove(end(other))
                if (start(other) == first || start(other) == last) other = reversed(other)
                if (end(other) != first) line = reversed(line)
                line = other + line.copyOfRange(2, line.size)
            }
        }
        val rest = mutableListOf<IntArray>()
        for (line in ends.values) if (rest.none { it === line }) rest += line
        return rings to rest
    }

    private fun key(line: IntArray, i: Int) = (line[i].toLong() shl 32) or (line[i + 1].toLong() and 0xffffffffL)
    private fun start(line: IntArray) = key(line, 0)
    private fun end(line: IntArray) = key(line, line.size - 2)

    private fun reversed(line: IntArray) = IntArray(line.size) { line[line.size - 2 - (it and 1.inv()) + (it and 1)] }

    fun twiceArea(ring: Points): Double {
        var sum = 0.0
        for (i in 0 until ring.size) {
            val j = if (i + 1 == ring.size) 0 else i + 1
            sum += ring.x(i) * ring.y(j) - ring.x(j) * ring.y(i)
        }
        return sum
    }

    private fun collinear(ax: Double, ay: Double, bx: Double, by: Double, cx: Double, cy: Double) =
        (bx - ax) * (cy - ay) == (by - ay) * (cx - ax)

    /**
     * Drops corners that lie on a straight line with their neighbours. This also removes the lines of no
     * width that [clip] leaves along a border.
     */
    fun withoutSpikes(ring: Points): Points {
        val out = Points(ring.size)
        for (i in 0 until ring.size) {
            val x = ring.x(i)
            val y = ring.y(i)
            while (out.size > 0) {
                val n = out.size
                val same = out.x(n - 1) == x && out.y(n - 1) == y
                if (!same && !(n > 1 && collinear(out.x(n - 2), out.y(n - 2), out.x(n - 1), out.y(n - 1), x, y))) break
                out.dropLast()
            }
            out.add(x, y)
        }
        var first = 0
        while (out.size - first > 2) {
            val n = out.size
            val ax = out.x(first)
            val ay = out.y(first)
            val same = out.x(n - 1) == ax && out.y(n - 1) == ay
            if (same || collinear(out.x(n - 2), out.y(n - 2), out.x(n - 1), out.y(n - 1), ax, ay)) {
                out.dropLast()
            } else if (collinear(out.x(n - 1), out.y(n - 1), ax, ay, out.x(first + 1), out.y(first + 1))) {
                first++
            } else {
                return if (first == 0) out else out.part(first, n)
            }
        }
        return Points(0)
    }

    /** The part of a ring on one side of a border (Sutherland-Hodgman). */
    private fun clip(ring: Points, axis: Int, border: Double, low: Boolean): Points {
        val out = Points(ring.size + 4)
        var ax = ring.x(ring.size - 1)
        var ay = ring.y(ring.size - 1)
        fun isIn(x: Double, y: Double): Boolean {
            val v = if (axis == 0) x else y
            return if (low) v <= border else v >= border
        }
        var aIn = isIn(ax, ay)
        for (i in 0 until ring.size) {
            val bx = ring.x(i)
            val by = ring.y(i)
            val bIn = isIn(bx, by)
            if (aIn != bIn) {
                // Always from the same end, so that neighbours get exactly the same point.
                val forward = ax < bx || ax == bx && ay < by
                val px = if (forward) ax else bx
                val py = if (forward) ay else by
                val qx = if (forward) bx else ax
                val qy = if (forward) by else ay
                if (axis == 0) {
                    out.add(border, py + (qy - py) * ((border - px) / (qx - px)))
                } else {
                    out.add(px + (qx - px) * ((border - py) / (qy - py)), border)
                }
            }
            if (bIn) out.add(bx, by)
            ax = bx
            ay = by
            aIn = bIn
        }
        return withoutSpikes(out)
    }

    /** Calls [action] with every tile and the rings in it. Halves the area until it is one tile. */
    fun cutArea(area: List<Points>, action: (Int, Int, List<Points>) -> Unit) {
        val stack = ArrayDeque<List<Points>>()
        stack.addLast(area)
        while (stack.isNotEmpty()) {
            val rings = stack.removeLast()
            if (rings.isEmpty()) continue
            val box = Bounds(rings)
            val x0 = floor(box.minX).toInt()
            val y0 = floor(box.minY).toInt()
            val x1 = ceil(box.maxX).toInt()
            val y1 = ceil(box.maxY).toInt()
            if (x1 - x0 <= 1 && y1 - y0 <= 1) {
                action(x0, y0, rings)
                continue
            }
            val axis = if (x1 - x0 > y1 - y0) 0 else 1
            val border = if (axis == 0) (x0 + x1) / 2 else (y0 + y1) / 2
            for (low in SIDES) {
                stack.addLast(rings.map { clip(it, axis, border.toDouble(), low) }.filter { it.size > 0 })
            }
        }
    }

    private class Bounds(rings: List<Points>) {
        var minX = Double.MAX_VALUE
        var minY = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE
        var maxY = -Double.MAX_VALUE

        init {
            for (ring in rings) for (i in 0 until ring.size) {
                minX = minOf(minX, ring.x(i))
                maxX = maxOf(maxX, ring.x(i))
                minY = minOf(minY, ring.y(i))
                maxY = maxOf(maxY, ring.y(i))
            }
        }
    }

    /** Joins rings to one, going to each hole and back on the same line. */
    private fun withHoles(rings: List<Points>): Points {
        var whole = rings[0]
        for (ring in rings.drop(1)) {
            var best = Double.MAX_VALUE
            var from = 0
            var to = 0
            for (i in 0 until whole.size) for (j in 0 until ring.size) {
                val dx = whole.x(i) - ring.x(j)
                val dy = whole.y(i) - ring.y(j)
                val distance = dx * dx + dy * dy
                if (distance < best) {
                    best = distance
                    from = i
                    to = j
                }
            }
            val joined = Points(whole.size + ring.size + 2)
            joined.addAll(whole, 0, from + 1)
            joined.addAll(ring, to)
            joined.addAll(ring, 0, to + 1)
            joined.addAll(whole, from)
            whole = joined
        }
        return whole
    }

    /** Encodes the solid part of a tile. Outer rings turn one way and holes the other. */
    fun packArea(kind: Int, tileX: Int, tileY: Int, rings: List<Points>, out: Bytes) {
        val building = kind == Kinds.BUILDING
        val grid = if (building) Tiles.GRID * Tiles.FINE else Tiles.GRID
        val rounded = rings.map { ring ->
            val steps = Points(ring.size)
            for (i in 0 until ring.size) {
                steps.add(onGrid(ring.x(i) - tileX, grid).toDouble(), onGrid(ring.y(i) - tileY, grid).toDouble())
            }
            withoutSpikes(steps)
        }.filter { it.size > 0 }
        val waiting = ArrayDeque(rounded.filter { twiceArea(it) > 0 })
        if (waiting.size < rounded.size) {
            if (rounded.sumOf(::twiceArea) <= 0) return // nothing but a hole
            waiting.clear()
            waiting.addLast(withHoles(rounded.sortedByDescending(::twiceArea)))
        }
        while (waiting.isNotEmpty()) {
            val ring = waiting.removeLast()
            val corners = if (building) withShortSteps(ring) else ring
            if (corners.size > MAX_CORNERS) {
                val box = Bounds(listOf(ring))
                val axis = if (box.maxX - box.minX > box.maxY - box.minY) 0 else 1
                val low = if (axis == 0) box.minX else box.minY
                val high = if (axis == 0) box.maxX else box.maxY
                if (high - low < 2) continue // too small to halve and to see
                val middle = floor((high + low) / 2)
                for (side in SIDES) {
                    val part = clip(ring, axis, middle, side)
                    for (i in 0 until part.size * 2) part.values[i] = round(part.values[i])
                    withoutSpikes(part).let { if (it.size > 0) waiting.addLast(it) }
                }
            } else if (building) {
                out.put(kind)
                out.put(corners.size + 1)
                for (v in intArrayOf(corners.x(0).toInt(), corners.y(0).toInt())) {
                    out.put(v shr 8)
                    out.put(v)
                }
                for (i in 1 until corners.size) {
                    out.put((corners.x(i) - corners.x(i - 1)).toInt())
                    out.put((corners.y(i) - corners.y(i - 1)).toInt())
                }
            } else {
                out.put(kind)
                out.put(ring.size)
                for (i in 0 until ring.size * 2) out.put(ring.values[i].toInt())
            }
        }
    }

    /** Adds points on long walls, because a step between two corners has to fit in a byte. */
    private fun withShortSteps(ring: Points): Points {
        val out = Points(ring.size)
        out.add(ring.x(0), ring.y(0))
        for (i in 1 until ring.size) {
            val x = ring.x(i - 1).toInt()
            val y = ring.y(i - 1).toInt()
            val dx = ring.x(i).toInt() - x
            val dy = ring.y(i).toInt() - y
            val n = (maxOf(abs(dx), abs(dy)) + MAX_JUMP - 1) / MAX_JUMP
            for (j in 1..n) out.add((x + Math.floorDiv(dx * j, n)).toDouble(), (y + Math.floorDiv(dy * j, n)).toDouble())
        }
        return out
    }

    /** Sorts the buildings of a tile, so that the smallest go missing if a tile is too big for the watch. */
    fun biggestFirst(packed: ByteArray): ByteArray {
        val shapes = mutableListOf<Triple<Long, Int, Int>>() // twice the area, start, size
        Tiles.forEachShape(packed) { _, start, count -> shapes += Triple(areaOfBuilding(packed, start, count), start - 2, 2 + 2 * count) }
        shapes.sortByDescending { it.first }
        val out = ByteArray(packed.size)
        var filled = 0
        for ((_, start, size) in shapes) {
            packed.copyInto(out, filled, start, start + size)
            filled += size
        }
        return out
    }

    private fun areaOfBuilding(data: ByteArray, start: Int, count: Int): Long {
        fun short(i: Int) = ((data[i].toInt() and 255) shl 8) or (data[i + 1].toInt() and 255)
        val firstX = short(start)
        val firstY = short(start + 2)
        var x = firstX
        var y = firstY
        var sum = 0L
        for (i in 2 until count) {
            val nextX = x + data[start + 2 * i]
            val nextY = y + data[start + 2 * i + 1]
            sum += x * nextY - nextX * y
            x = nextX
            y = nextY
        }
        return sum + x * firstY - firstX * y
    }

    private val SIDES = booleanArrayOf(true, false)
}

/** Growable array of bytes. */
internal class Bytes {
    var data = ByteArray(1024)
        private set
    var size = 0
        private set

    fun put(value: Int) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = value.toByte()
    }
}
