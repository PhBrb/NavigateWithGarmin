package com.garmin.android.apps.connectiq.sample.comm.route

import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import java.util.PriorityQueue
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Finds a way along roads and paths from a place beside the planned route back to it.
 *
 * The map holds lines for drawing and not a network: they are simplified, cut at the tile borders and do not say
 * where one can change from one to another. So lines are connected where they cross, and where one of them ends at
 * another one. This also connects a bridge with what is below it, because the map does not know the difference.
 *
 * Paths rated T5 or T6 and via ferratas are never used, T4 only if there is hardly another way, and T3 a little less
 * than others. A path without a rating counts as a normal one, and so do all paths of maps from before the ratings.
 *
 * [tile] returns the shapes of a tile, or null. [limits] keep the search from taking too long or too much memory,
 * and [isCancelled] ends it early.
 */
class WayBack(
    private val tile: (Int, Int) -> ByteArray?,
    private val limits: Limits = Limits(),
    private val isCancelled: () -> Boolean = { false },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    /** [straightMetres] is the largest distance from the route at which a search makes sense. */
    class Limits(
        val milliseconds: Long = 10_000,
        val straightMetres: Double = 5_000.0,
        val tiles: Int = 600,
        val segments: Int = 120_000,
        val nodes: Int = 400_000
    )

    /**
     * [line] leads from the position to the route, [metres] is its length and [joinsAt] the metres from the start of
     * the route. [alpineMetres] of it are rated T4. [cost] compares ways of the same search.
     */
    class Way(val line: List<Route.LatLon>, val metres: Double, val joinsAt: Double, val alpineMetres: Double, val cost: Double)

    /** DANGEROUS: there would be a way, but only with T5, T6 or a via ferrata. */
    enum class Failure { TOO_FAR, NO_PATH_HERE, NOT_CONNECTED, LIMIT, DANGEROUS }

    /** One of [way] and [failure] is null. */
    class Result(val way: Way?, val failure: Failure?)

    internal class LimitReached : Exception()

    private var deadline = 0L
    private var hasDangers = false

    /**
     * [progress] is how far along the route the person has come, in metres, or null if this is not known. Then
     * the closest point counts. The way may lead further ahead if that is shorter, but does not skip more than needed.
     */
    fun find(lat: Double, lon: Double, route: Route, progress: Double? = null): Result {
        deadline = clock() + limits.milliseconds
        val scale = Scale(lat, lon)
        val along = RoutePoints(route, scale)
        val closest = along.closest() ?: return Result(null, Failure.TOO_FAR)
        val straight = hypot(along.x[closest], along.y[closest])
        if (straight > limits.straightMetres) return Result(null, Failure.TOO_FAR)
        val reference = progress ?: along.metres[closest]
        var best = Result(null, Failure.NOT_CONNECTED)
        // A small area is quick and nearly always enough. The bigger one is for detours, such as to the next bridge.
        val widest = widestMargin(scale, abs(along.x[closest]), abs(along.y[closest]))
        if (widest < SMALLEST_MARGIN) return Result(null, Failure.TOO_FAR)
        val margins = listOf(maxOf(SMALLEST_MARGIN, straight * 0.75), maxOf(1500.0, straight * 2)).map { minOf(it, widest) }
        fun areaOf(margin: Double) = Area(
            minOf(0.0, along.x[closest]) - margin, minOf(0.0, along.y[closest]) - margin,
            maxOf(0.0, along.x[closest]) + margin, maxOf(0.0, along.y[closest]) + margin
        )
        for (margin in margins.distinct()) {
            val result = try {
                search(scale, areaOf(margin), along, reference)
            } catch (e: LimitReached) {
                return if (best.way != null) best else Result(null, Failure.LIMIT)
            }
            val old = best.way
            if (old == null || result.way != null && result.way.cost < old.cost) best = result
            if (result.failure == Failure.DANGEROUS) return result
            val way = best.way
            // A shorter one cannot leave the area, but one without T4 may.
            if (way != null && way.metres < 2 * margin && way.alpineMetres == 0.0) break
        }
        if (best.way != null || !hasDangers) return best
        // Tell apart whether there is no way at all.
        return try {
            val dangerous = search(scale, areaOf(margins.last()), along, reference, evenDangerous = true)
            if (dangerous.way != null) Result(null, Failure.DANGEROUS) else best
        } catch (e: LimitReached) {
            best
        }
    }

    /** How much can be added on all sides of [width] times [height] metres before there are too many tiles. */
    private fun widestMargin(scale: Scale, width: Double, height: Double): Double {
        // Places on the borders of the area touch up to one more tile in each direction.
        val a = width / scale.tileWidth + 2
        val b = height / scale.tileHeight + 2
        if (a * b > limits.tiles) return 0.0
        // (a + 2 m / tile width) * (b + 2 m / tile height) = tiles
        val p = 2 / scale.tileWidth
        val q = 2 / scale.tileHeight
        val half = (a * q + b * p) / (2 * p * q)
        return sqrt(half * half - (a * b - limits.tiles) / (p * q)) - half
    }

    private fun search(scale: Scale, area: Area, along: RoutePoints, reference: Double, evenDangerous: Boolean = false): Result {
        val dangers = Lines()
        val lines = readLines(scale, area, dangers, evenDangerous)
        val network = Network(lines, dangers, ::check, limits.nodes)
        if (dangers.starts.isNotEmpty()) hasDangers = true
        // Leading somebody who is on such a path across country to another one would be no better.
        if (network.isOnlyOnDanger()) return Result(null, Failure.DANGEROUS)
        val starts = network.start() ?: return Result(null, Failure.NO_PATH_HERE)
        val penalties = HashMap<Int, Pair<Double, Double>>() // node -> cost of joining the route there, and where that is
        for (i in along.x.indices) {
            if (!area.contains(along.x[i], along.y[i])) continue
            val at = along.metres[i]
            val penalty = if (at < reference) (reference - at) * AGAIN else (at - reference) * SKIPPED
            if (i and 63 == 0) check()
            network.around(along.x[i], along.y[i], ON_ROUTE) { node, distance ->
                val cost = penalty + distance * OFF_PATH
                val old = penalties[node]
                if (old == null || cost < old.first) penalties[node] = cost to at
            }
        }
        network.link()
        val path = network.cheapest(starts, penalties) ?: return Result(null, Failure.NOT_CONNECTED)
        val nodes = path.nodes
        val x = DoubleArray(nodes.size + 1) { if (it == 0) 0.0 else network.x[nodes[it - 1]] }
        val y = DoubleArray(nodes.size + 1) { if (it == 0) 0.0 else network.y[nodes[it - 1]] }
        val metres = (1 until x.size).sumOf { hypot(x[it] - x[it - 1], y[it] - y[it - 1]) }
        val points = x.indices.map { scale.latLon(x[it], y[it]) }
        val joinsAt = penalties.getValue(nodes.last()).second
        return Result(Way(Route.simplify(points, TOLERANCE), metres, joinsAt, path.alpineMetres, path.cost), null)
    }

    private fun check() {
        if (isCancelled() || clock() > deadline) throw LimitReached()
    }

    /** Metres to the east and south of the position. */
    internal class Scale(lat: Double, lon: Double) {
        val origin = Tiles.project(lat, lon)
        val tileHeight = METRES_PER_DEGREE / Tiles.PER_DEGREE
        val tileWidth = tileHeight * cos(lat * PI / 180)

        fun x(tiles: Double) = (tiles - origin.x) * tileWidth
        fun y(tiles: Double) = (tiles - origin.y) * tileHeight
        fun latLon(x: Double, y: Double) = Route.LatLon(
            90 - (y / tileHeight + origin.y) / Tiles.PER_DEGREE, (x / tileWidth + origin.x) / Tiles.PER_DEGREE - 180
        )
    }

    private class Area(val west: Double, val north: Double, val east: Double, val south: Double) {
        fun contains(x: Double, y: Double) = x in west..east && y in north..south
    }

    /** The route in short steps. Between the parts of a route nobody walks, so gaps have no points and no length. */
    private class RoutePoints(route: Route, scale: Scale) {
        val x: DoubleArray
        val y: DoubleArray
        val metres: DoubleArray

        init {
            val xs = ArrayList<Double>()
            val ys = ArrayList<Double>()
            val at = ArrayList<Double>()
            var done = 0.0
            for (line in route.lines) {
                val points = line.map { Tiles.project(it.lat, it.lon) }
                for (i in points.indices) {
                    val bx = scale.x(points[i].x)
                    val by = scale.y(points[i].y)
                    if (i > 0) {
                        val ax = scale.x(points[i - 1].x)
                        val ay = scale.y(points[i - 1].y)
                        val length = hypot(bx - ax, by - ay)
                        val steps = ceil(length / ROUTE_STEP).toInt()
                        for (k in 1 until steps) {
                            xs += ax + (bx - ax) * k / steps
                            ys += ay + (by - ay) * k / steps
                            at += done + length * k / steps
                        }
                        done += length
                    }
                    xs += bx
                    ys += by
                    at += done
                }
            }
            x = xs.toDoubleArray()
            y = ys.toDoubleArray()
            metres = at.toDoubleArray()
        }

        fun closest() = x.indices.minByOrNull { x[it] * x[it] + y[it] * y[it] }
    }

    /** Lines of the map in metres. A line is the points from its place in [starts] to the next one. */
    internal class Lines {
        val x = Doubles()
        val y = Doubles()
        val starts = ArrayList<Int>()
        val factors = ArrayList<Double>()
    }

    /** Puts what must not be used into [dangers], unless [evenDangerous]. */
    private fun readLines(scale: Scale, area: Area, dangers: Lines, evenDangerous: Boolean): Lines {
        val columns = floor(area.west / scale.tileWidth + scale.origin.x).toInt()..floor(area.east / scale.tileWidth + scale.origin.x).toInt()
        val rows = floor(area.north / scale.tileHeight + scale.origin.y).toInt()..floor(area.south / scale.tileHeight + scale.origin.y).toInt()
        if (columns.count().toLong() * rows.count() > limits.tiles) throw LimitReached()
        val usable = Lines()
        // In the order of the blocks of the map file, so that each of them is unpacked only once.
        val places = columns.flatMap { tx -> rows.map { ty -> tx to ty } }.sortedWith(compareBy({ it.first shr 4 }, { it.second shr 4 }))
        for ((tx, ty) in places) {
            check()
            val shapes = tile(tx, ty) ?: continue
            Tiles.forEachShape(shapes) { kind, start, count ->
                val isDanger = kind == Tiles.EXTREME || kind == Tiles.FERRATA
                val factor = if (isDanger) ALPINE_FACTOR else FACTORS[kind]
                val lines = if (isDanger && !evenDangerous) dangers else usable
                if (factor > 0 && count > 1) {
                    lines.starts += lines.x.size
                    lines.factors += factor
                    for (i in 0 until count) addPoint(lines, scale, tx, ty, shapes, start + 2 * i)
                    if (kind == SQUARE) addPoint(lines, scale, tx, ty, shapes, start)
                }
            }
            if (usable.x.size + dangers.x.size > limits.segments) throw LimitReached()
        }
        return usable
    }

    private fun addPoint(lines: Lines, scale: Scale, tx: Int, ty: Int, shapes: ByteArray, at: Int) {
        // Counted in steps of the whole grid, so that both sides of a tile border give exactly the same.
        lines.x.add(scale.x((tx * Tiles.GRID + (shapes[at].toInt() and 255)) / Tiles.GRID.toDouble()))
        lines.y.add(scale.y((ty * Tiles.GRID + (shapes[at + 1].toInt() and 255)) / Tiles.GRID.toDouble()))
    }

    internal class Doubles {
        var values = DoubleArray(1024)
        var size = 0

        operator fun get(i: Int) = values[i]
        fun add(value: Double) {
            if (size == values.size) values = values.copyOf(size * 2)
            values[size++] = value
        }
    }

    internal class Ints {
        var values = IntArray(1024)
        var size = 0

        operator fun get(i: Int) = values[i]
        fun add(value: Int) {
            if (size == values.size) values = values.copyOf(size * 2)
            values[size++] = value
        }
    }

    /** The lines as nodes with connections. First everything adds its nodes to the segments, then [link] connects them. */
    internal class Network(lines: Lines, private val dangers: Lines, private val check: () -> Unit, private val maxNodes: Int) {
        val x = Doubles()
        val y = Doubles()

        // Segments by number: the nodes at both ends, the line and what a metre costs.
        private val from = Ints()
        private val to = Ints()
        private val line = Ints()
        private val factor = Doubles()

        // Nodes inside of segments, as lists: the place along the segment, the node, and the next entry.
        private var firstInside = IntArray(0)
        private val insideAt = Doubles()
        private val insideNode = Ints()
        private val insideNext = Ints()

        // Connections of the nodes, as lists.
        private var firstEdge = IntArray(0)
        private val edgeTo = Ints()
        private val edgeCost = Doubles()
        private val edgeAlpine = Doubles() // metres rated T4
        private val edgeNext = Ints()
        private val gaps = ArrayList<IntArray>()

        private val cells = HashMap<Long, Ints>()
        private var seen = IntArray(0)
        private var round = 0

        init {
            val byPlace = HashMap<Long, Int>()
            val ends = ArrayList<IntArray>() // node, line
            val uses = Ints()
            for (number in lines.starts.indices) {
                val first = lines.starts[number]
                val last = if (number + 1 < lines.starts.size) lines.starts[number + 1] else lines.x.size
                var before = -1
                for (i in first until last) {
                    val node = byPlace.getOrPut(key(lines.x[i], lines.y[i])) {
                        uses.add(0)
                        addNode(lines.x[i], lines.y[i])
                    }
                    if (before >= 0 && before != node) {
                        from.add(before)
                        to.add(node)
                        line.add(number)
                        factor.add(lines.factors[number])
                        uses.values[before]++
                        uses.values[node]++
                    }
                    if (i == first || i == last - 1) ends += intArrayOf(node, number)
                    before = node
                }
            }
            firstInside = IntArray(from.size) { -1 }
            seen = IntArray(from.size)
            for (s in 0 until from.size) {
                if (s and 1023 == 0) check()
                forCells(minOf(ax(s), bx(s)), minOf(ay(s), by(s)), maxOf(ax(s), bx(s)), maxOf(ay(s), by(s))) {
                    cells.getOrPut(it) { Ints().apply { values = IntArray(8) } }.add(s)
                }
            }
            cross()
            for ((i, end) in ends.withIndex()) {
                if (i and 255 == 0) check()
                val (node, number) = end
                var found = false
                nearest(x[node], y[node], TOUCHING, number, node) { s, t, _ ->
                    connect(node, s, t)
                    found = true
                }
                // Paths beside a road are part of it and left out, so a path may end some metres before the road.
                // Where a dangerous path goes on, the next line is not that gap.
                if (!found && uses[node] == 1 && distanceToDanger(x[node], y[node]) > TOUCHING) {
                    var best = -1
                    var bestAt = 0.0
                    var bestDistance = Double.MAX_VALUE
                    nearest(x[node], y[node], BEFORE_ROAD, number, node) { s, t, distance ->
                        if (distance < bestDistance) {
                            best = s
                            bestAt = t
                            bestDistance = distance
                        }
                    }
                    if (best >= 0) connect(node, best, bestAt)
                }
            }
        }

        private fun distanceToDanger(px: Double, py: Double): Double {
            var least = Double.MAX_VALUE
            for (number in dangers.starts.indices) {
                val last = if (number + 1 < dangers.starts.size) dangers.starts[number + 1] else dangers.x.size
                for (i in dangers.starts[number] + 1 until last) {
                    val dx = dangers.x[i] - dangers.x[i - 1]
                    val dy = dangers.y[i] - dangers.y[i - 1]
                    val square = dx * dx + dy * dy
                    val t = if (square == 0.0) 0.0 else (((px - dangers.x[i - 1]) * dx + (py - dangers.y[i - 1]) * dy) / square).coerceIn(0.0, 1.0)
                    least = minOf(least, hypot(dangers.x[i - 1] + t * dx - px, dangers.y[i - 1] + t * dy - py))
                }
            }
            return least
        }

        /** Whether the position is on a dangerous path and clearly not on another one. */
        fun isOnlyOnDanger(): Boolean {
            val danger = distanceToDanger(0.0, 0.0)
            if (danger > ON_DANGER) return false
            var other = false
            near(0.0, 0.0, danger + POSITION_ERROR) { _, _, _ -> other = true }
            return !other
        }

        private fun ax(s: Int) = x[from[s]]
        private fun ay(s: Int) = y[from[s]]
        private fun bx(s: Int) = x[to[s]]
        private fun by(s: Int) = y[to[s]]

        /** Half a grid step is about half a metre, so points of the grid stay apart. */
        private fun key(px: Double, py: Double) = (Math.round(px * 4) shl 32) xor (Math.round(py * 4) and 0xffffffffL)

        private fun addNode(px: Double, py: Double): Int {
            if (x.size >= maxNodes) throw LimitReached()
            x.add(px)
            y.add(py)
            return x.size - 1
        }

        private fun addInside(s: Int, t: Double, node: Int) {
            insideAt.add(t)
            insideNode.add(node)
            insideNext.add(firstInside[s])
            firstInside[s] = insideNode.size - 1
        }

        private inline fun forCells(west: Double, north: Double, east: Double, south: Double, action: (Long) -> Unit) {
            for (cx in floor(west / CELL).toInt()..floor(east / CELL).toInt()) {
                for (cy in floor(north / CELL).toInt()..floor(south / CELL).toInt()) {
                    action((cx.toLong() shl 32) xor (cy.toLong() and 0xffffffffL))
                }
            }
        }

        /** Connects lines that cross. */
        private fun cross() {
            var count = 0
            for (s in 0 until from.size) {
                if (s and 255 == 0) check()
                round++
                forCells(minOf(ax(s), bx(s)), minOf(ay(s), by(s)), maxOf(ax(s), bx(s)), maxOf(ay(s), by(s))) { cell ->
                    val others = cells[cell]
                    if (others != null) for (i in 0 until others.size) {
                        val o = others[i]
                        if (o <= s || seen[o] == round) continue
                        seen[o] = round
                        if (from[o] == from[s] || from[o] == to[s] || to[o] == from[s] || to[o] == to[s]) continue
                        if (++count and 4095 == 0) check()
                        val sx = bx(s) - ax(s)
                        val sy = by(s) - ay(s)
                        val ox = bx(o) - ax(o)
                        val oy = by(o) - ay(o)
                        val area = sx * oy - sy * ox
                        if (abs(area) < 1e-9) continue
                        val dx = ax(o) - ax(s)
                        val dy = ay(o) - ay(s)
                        val t = (dx * oy - dy * ox) / area
                        val u = (dx * sy - dy * sx) / area
                        if (t < 0 || t > 1 || u < 0 || u > 1) continue
                        val node = addNode(ax(s) + sx * t, ay(s) + sy * t)
                        addInside(s, t, node)
                        addInside(o, u, node)
                    }
                }
            }
        }

        /** Calls [action] with the segments within [reach], the place along them and the distance. */
        private inline fun near(px: Double, py: Double, reach: Double, action: (Int, Double, Double) -> Unit) {
            round++
            val now = round
            forCells(px - reach, py - reach, px + reach, py + reach) { cell ->
                val found = cells[cell]
                if (found != null) for (i in 0 until found.size) {
                    val s = found[i]
                    if (seen[s] == now) continue
                    seen[s] = now
                    val dx = bx(s) - ax(s)
                    val dy = by(s) - ay(s)
                    val t = (((px - ax(s)) * dx + (py - ay(s)) * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
                    val distance = hypot(ax(s) + t * dx - px, ay(s) + t * dy - py)
                    if (distance <= reach) action(s, t, distance)
                }
            }
        }

        /** Like [near] for the end of a line, without the line itself and lines that have the same [node]. */
        private inline fun nearest(px: Double, py: Double, reach: Double, own: Int, node: Int, action: (Int, Double, Double) -> Unit) {
            near(px, py, reach) { s, t, distance ->
                if (line[s] != own && from[s] != node && to[s] != node) action(s, t, distance)
            }
        }

        private fun nodeAt(s: Int, t: Double): Int {
            if (t <= 0.0) return from[s]
            if (t >= 1.0) return to[s]
            val node = addNode(ax(s) + (bx(s) - ax(s)) * t, ay(s) + (by(s) - ay(s)) * t)
            addInside(s, t, node)
            return node
        }

        private fun connect(node: Int, s: Int, t: Double) {
            gaps += intArrayOf(node, nodeAt(s, t))
        }

        /** Adds nodes on all segments within [reach] of a place. */
        fun around(px: Double, py: Double, reach: Double, action: (Int, Double) -> Unit) {
            val found = ArrayList<Triple<Int, Double, Double>>()
            near(px, py, reach) { s, t, distance -> found += Triple(s, t, distance) }
            for ((s, t, distance) in found) action(nodeAt(s, t), distance)
        }

        /** Where one can get on a path from the position, with what that costs. */
        fun start(): Map<Int, Double>? {
            var closest = Double.MAX_VALUE
            near(0.0, 0.0, TO_PATH) { _, _, distance -> closest = minOf(closest, distance) }
            if (closest == Double.MAX_VALUE) return null
            val starts = HashMap<Int, Double>()
            around(0.0, 0.0, closest + POSITION_ERROR) { node, distance ->
                starts[node] = minOf(starts[node] ?: Double.MAX_VALUE, distance * OFF_PATH)
            }
            return starts
        }

        fun link() {
            firstEdge = IntArray(x.size) { -1 }
            val order = ArrayList<Int>()
            for (s in 0 until from.size) {
                if (s and 1023 == 0) check()
                order.clear()
                var i = firstInside[s]
                while (i >= 0) {
                    order += i
                    i = insideNext[i]
                }
                order.sortBy { insideAt[it] }
                var before = from[s]
                for (entry in order) {
                    addEdge(before, insideNode[entry], factor[s])
                    before = insideNode[entry]
                }
                addEdge(before, to[s], factor[s])
            }
            for ((a, b) in gaps) addEdge(a, b, 1.0)
        }

        /** Calls [action] with every node that [node] is connected to, and what the way there costs. Only after [link]. */
        fun forEachEdge(node: Int, action: (Int, Double) -> Unit) {
            var edge = firstEdge[node]
            while (edge >= 0) {
                action(edgeTo[edge], edgeCost[edge])
                edge = edgeNext[edge]
            }
        }

        private fun addEdge(a: Int, b: Int, factor: Double) {
            if (a == b) return
            val dx = x[a] - x[b]
            val dy = y[a] - y[b]
            val length = sqrt(dx * dx + dy * dy)
            val cost = length * factor
            for ((start, end) in arrayOf(a to b, b to a)) {
                edgeTo.add(end)
                edgeCost.add(cost)
                edgeAlpine.add(if (factor == ALPINE_FACTOR) length else 0.0)
                edgeNext.add(firstEdge[start])
                firstEdge[start] = edgeTo.size - 1
            }
        }

        class Path(val nodes: List<Int>, val cost: Double, val alpineMetres: Double)

        private class Reached(val cost: Double, val node: Int)

        /** Dijkstra from [starts] to the node where the way and the cost of joining the route there are the least. */
        fun cheapest(starts: Map<Int, Double>, joining: Map<Int, Pair<Double, Double>>): Path? {
            val costs = DoubleArray(x.size) { Double.MAX_VALUE }
            val previous = IntArray(x.size) { -1 }
            val alpine = DoubleArray(x.size)
            val queue = PriorityQueue<Reached>(compareBy { it.cost })
            for ((node, cost) in starts) {
                costs[node] = cost
                queue += Reached(cost, node)
            }
            var best = -1
            var bestCost = Double.MAX_VALUE
            var count = 0
            while (true) {
                val next = queue.poll() ?: break
                if (next.cost >= bestCost) break
                if (next.cost > costs[next.node]) continue
                if (++count and 1023 == 0) check()
                val end = joining[next.node]
                if (end != null && next.cost + end.first < bestCost) {
                    best = next.node
                    bestCost = next.cost + end.first
                }
                var edge = firstEdge[next.node]
                while (edge >= 0) {
                    val cost = next.cost + edgeCost[edge]
                    val node = edgeTo[edge]
                    if (cost < costs[node]) {
                        costs[node] = cost
                        previous[node] = next.node
                        alpine[node] = alpine[next.node] + edgeAlpine[edge]
                        queue += Reached(cost, node)
                    }
                    edge = edgeNext[edge]
                }
            }
            if (best < 0) return null
            val nodes = generateSequence(best) { node -> previous[node].takeIf { it >= 0 } }.toList().asReversed()
            return Path(nodes, bestCost, alpine[best])
        }
    }

    companion object {
        private const val METRES_PER_DEGREE = 111320.0
        private const val TOLERANCE = 3.0
        private const val CELL = 40.0
        private const val SQUARE = 23

        private const val SMALLEST_MARGIN = 400.0
        private const val ROUTE_STEP = 15.0
        private const val ON_ROUTE = 12.0       // metres between the route and a path that is the same
        private const val TOUCHING = 5.5        // lines are simplified by 5 m and rounded to 2 m
        private const val BEFORE_ROAD = 14.0
        private const val TO_PATH = 250.0       // the farthest path one can start on
        private const val POSITION_ERROR = 15.0
        private const val ON_DANGER = 25.0

        private const val OFF_PATH = 3.0        // a metre without a path costs as much as three on one
        private const val ALPINE_FACTOR = 10.0  // T4: rather ten times as far on other paths
        private const val AGAIN = 0.9           // walking a part of the route twice, which must not cost more than a path beside it
        private const val SKIPPED = 0.25        // leaving out a part of the route

        /** What a metre costs, by class. Major roads include motorways, the widest most often. 0: not for walking. */
        private val FACTORS = DoubleArray(256).also {
            for (kind in listOf(2, 3, 4)) it[kind] = 1.0
            for (kind in listOf(5, 16, 17, 18, SQUARE)) it[kind] = 1.1
            it[Tiles.DIFFICULT] = 1.3
            it[Tiles.ALPINE] = ALPINE_FACTOR
            it[22] = 1.5
            it[6] = 2.0
            it[19] = 4.0
            it[20] = 8.0
        }
    }
}
