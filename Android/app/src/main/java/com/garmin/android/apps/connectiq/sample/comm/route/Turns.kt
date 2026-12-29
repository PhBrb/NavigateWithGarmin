package com.garmin.android.apps.connectiq.sample.comm.route

import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import java.util.PriorityQueue
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Finds the places on a planned route where one has to choose between paths.
 *
 * The line of the route alone cannot tell a bend from a junction. So this first finds the paths of the map that the
 * route follows, even if it is some metres beside them, and then looks at each place where another path leaves
 * them. Where the map has no path near the route, there are no turns.
 *
 * [tile] returns the shapes of a tile, or null. [isCancelled] ends the search early.
 */
class Turns(
    private val tile: (Int, Int) -> ByteArray?,
    private val isCancelled: () -> Boolean = { false },
    private val limitMilliseconds: Long = 60_000,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    /**
     * A place to choose at, [along] metres from the start of the route. The angles are degrees to the right of the
     * direction in which one arrives, negative to the left: [angle] is where the route goes on, [others] are the other
     * paths. [heading] is the direction in which one arrives, in degrees from north.
     */
    class Turn(val along: Double, val place: Route.LatLon, val angle: Int, val others: List<Int>, val heading: Int)

    /** [followed] is the part of the route, from 0 to 1, for which the map has paths. */
    class Result(val turns: List<Turn>, val hints: List<Hint>, val followed: Double)

    /** A place in metres to the east and south. */
    data class Point(val x: Double, val y: Double)

    /** Another path, from the route to its [end]. */
    class Side(val start: Point, val end: Point)

    /**
     * What is announced at once: one turn, or several that follow each other closely. [along] is the first of them and
     * [end] the last, [areLeft] tells for each whether it is to the left, and [line] is the route from before the first to
     * behind the last.
     */
    class Hint(val along: Double, val end: Double, val areLeft: List<Boolean>, val line: List<Point>, val sides: List<Side>)

    private var deadline = 0L

    /** Null if it was cancelled or took too long. */
    fun find(route: Route): Result? {
        deadline = clock() + limitMilliseconds
        val all = route.lines.flatten()
        val scale = WayBack.Scale((all.minOf { it.lat } + all.maxOf { it.lat }) / 2, (all.minOf { it.lon } + all.maxOf { it.lon }) / 2)
        return try {
            var start = 0.0
            val lines = route.lines.map { line -> Steps(line, scale, start).also { start += it.length } }
            val network = WayBack.Network(readLines(scale, lines), WayBack.Lines(), ::check, MAX_NODES)
            val candidates = lines.map { line -> line.x.indices.map { candidatesAt(network, line.x[it], line.y[it]) } }
            network.link()
            val turns = lines.zip(candidates).flatMap { (line, places) ->
                follow(network, line, places).map { path -> path to turnsOf(network, path).filter { fits(line, it) } }
            }
            val count = candidates.sumOf { it.size }
            val missing = candidates.sumOf { places -> places.count { it.isEmpty() } }
            Result(
                turns.flatMap { it.second }.map { Turn(it.along, scale.latLon(it.x, it.y), it.angle, it.others, it.heading) },
                turns.flatMap { (path, found) -> hintsOf(network, path, found) }, 1.0 - missing.toDouble() / count
            )
        } catch (e: WayBack.LimitReached) {
            null
        }
    }

    private fun check() {
        if (isCancelled() || clock() > deadline) throw WayBack.LimitReached()
    }

    /** A line of the route in steps of the same length, in metres to the east and south. */
    private class Steps(line: List<Route.LatLon>, scale: WayBack.Scale, start: Double) {
        val x = ArrayList<Double>()
        val y = ArrayList<Double>()
        val along = ArrayList<Double>()
        val length: Double

        init {
            var done = 0.0
            var next = 0.0
            var ax = 0.0
            var ay = 0.0
            for ((i, point) in line.withIndex()) {
                val at = Tiles.project(point.lat, point.lon)
                val bx = scale.x(at.x)
                val by = scale.y(at.y)
                if (i > 0) {
                    val part = hypot(bx - ax, by - ay)
                    while (part > 0 && next <= done + part) {
                        val t = (next - done) / part
                        add(ax + (bx - ax) * t, ay + (by - ay) * t, start + next)
                        next += STEP
                    }
                    done += part
                }
                ax = bx
                ay = by
            }
            length = done
            add(ax, ay, start + done)
        }

        private fun add(px: Double, py: Double, at: Double) {
            x += px
            y += py
            along += at
        }
    }

    /** The roads and paths near the route. */
    private fun readLines(scale: WayBack.Scale, route: List<Steps>): WayBack.Lines {
        val near = HashSet<Long>()
        val tiles = HashSet<Pair<Int, Int>>()
        for (line in route) for (i in line.x.indices) {
            val cx = floor(line.x[i] / CELL).toInt()
            val cy = floor(line.y[i] / CELL).toInt()
            for (dx in -CELLS..CELLS) for (dy in -CELLS..CELLS) near += cell(cx + dx, cy + dy)
            for (dx in listOf(-REACH, REACH)) for (dy in listOf(-REACH, REACH)) {
                tiles += floor((line.x[i] + dx) / scale.tileWidth + scale.origin.x).toInt() to
                    floor((line.y[i] + dy) / scale.tileHeight + scale.origin.y).toInt()
            }
        }
        val lines = WayBack.Lines()
        // In the order of the blocks of the map file, so that each of them is unpacked only once.
        for ((tx, ty) in tiles.sortedWith(compareBy({ it.first shr 4 }, { it.second shr 4 }, { it.first }, { it.second }))) {
            check()
            val shapes = tile(tx, ty) ?: continue
            Tiles.forEachShape(shapes) { kind, start, count ->
                if (kind in WALKABLE || kind == DRIVEWAY) {
                    var isOpen = false
                    var ax = 0.0
                    var ay = 0.0
                    for (i in 0 until count) {
                        // Counted in steps of the whole grid, so that both sides of a tile border give exactly the same.
                        val bx = scale.x((tx * Tiles.GRID + (shapes[start + 2 * i].toInt() and 255)) / Tiles.GRID.toDouble())
                        val by = scale.y((ty * Tiles.GRID + (shapes[start + 2 * i + 1].toInt() and 255)) / Tiles.GRID.toDouble())
                        if (i > 0 && isNear(near, ax, ay, bx, by)) {
                            if (!isOpen) {
                                lines.starts += lines.x.size
                                lines.factors += if (kind == DRIVEWAY) MINOR else 1.0
                                lines.x.add(ax)
                                lines.y.add(ay)
                            }
                            lines.x.add(bx)
                            lines.y.add(by)
                            isOpen = true
                        } else {
                            isOpen = false
                        }
                        ax = bx
                        ay = by
                    }
                }
            }
        }
        return lines
    }

    private fun cell(x: Int, y: Int) = (x.toLong() shl 32) xor (y.toLong() and 0xffffffffL)

    private fun isNear(near: Set<Long>, ax: Double, ay: Double, bx: Double, by: Double): Boolean {
        val steps = ceil(hypot(bx - ax, by - ay) / CELL).toInt().coerceAtLeast(1)
        return (0..steps).any {
            cell(floor((ax + (bx - ax) * it / steps) / CELL).toInt(), floor((ay + (by - ay) * it / steps) / CELL).toInt()) in near
        }
    }

    private class Candidate(val node: Int, val distance: Double)

    /** The places on paths of the map that a point of the route may mean. */
    private fun candidatesAt(network: WayBack.Network, x: Double, y: Double): List<Candidate> {
        val found = HashMap<Int, Double>()
        network.around(x, y, OFF_PATH) { node, distance -> found[node] = minOf(found[node] ?: Double.MAX_VALUE, distance) }
        return found.map { Candidate(it.key, it.value) }.sortedBy { it.distance }.take(MAX_CANDIDATES)
    }

    /** The way so far to a candidate: the best one before it, and the nodes from there. */
    private class Step(val candidate: Candidate, val cost: Double, val before: Step?, val nodes: List<Int>)

    /** Nodes of the network, each with its place along the route. */
    private class Path {
        val nodes = ArrayList<Int>()
        val along = ArrayList<Double>()
    }

    /**
     * Finds the ways through the network that fit the route best: not far beside it, and about as long. There are
     * several where the map has no path for a part of the route.
     */
    private fun follow(network: WayBack.Network, line: Steps, places: List<List<Candidate>>): List<Path> {
        val paths = ArrayList<Path>()
        var steps = emptyList<Step>()
        var first = 0
        fun finish(end: Int) {
            val best = steps.minByOrNull { it.cost }
            if (best != null && end > first) paths += pathTo(network, best, line, end)
        }
        for (i in places.indices) {
            if (i and 15 == 0) check()
            val here = places[i]
            val next = if (steps.isEmpty()) emptyList() else {
                val straight = hypot(line.x[i] - line.x[i - 1], line.y[i] - line.y[i - 1])
                val best = HashMap<Int, Step>()
                for (step in steps) {
                    reach(network, step.candidate.node, here, straight * MAX_DETOUR + MORE) { candidate, metres, nodes ->
                        val cost = step.cost + offPath(candidate) + abs(metres - straight) / LENGTH_ERROR
                        val old = best[candidate.node]
                        if (old == null || cost < old.cost) best[candidate.node] = Step(candidate, cost, step, nodes())
                    }
                }
                best.values.toList()
            }
            if (next.isEmpty()) {
                finish(i - 1)
                first = i
                steps = here.map { Step(it, offPath(it), null, listOf(it.node)) }
            } else {
                steps = next
            }
        }
        finish(places.lastIndex)
        return paths
    }

    private fun offPath(candidate: Candidate) = (candidate.distance / PLACE_ERROR).let { it * it / 2 }

    private class Reached(val metres: Double, val node: Int)

    /** Calls [action] for each of [goals] that is within [limit] metres of walking, with the metres and the nodes there. */
    private fun reach(
        network: WayBack.Network, from: Int, goals: List<Candidate>, limit: Double,
        action: (Candidate, Double, () -> List<Int>) -> Unit
    ) {
        val metres = hashMapOf(from to 0.0)
        val previous = HashMap<Int, Int>()
        val open = goals.associateBy { it.node }.toMutableMap()
        val queue = PriorityQueue<Reached>(compareBy { it.metres })
        queue += Reached(0.0, from)
        while (open.isNotEmpty()) {
            val next = queue.poll() ?: break
            if (next.metres > metres.getValue(next.node)) continue
            open.remove(next.node)?.let { goal ->
                action(goal, next.metres) { generateSequence(goal.node) { previous[it] }.toList().asReversed() }
            }
            network.forEachEdge(next.node) { node, _ ->
                val there = next.metres + distance(network, next.node, node)
                if (there <= limit && there < (metres[node] ?: Double.MAX_VALUE)) {
                    metres[node] = there
                    previous[node] = next.node
                    queue += Reached(there, node)
                }
            }
        }
    }

    private fun distance(network: WayBack.Network, a: Int, b: Int) = hypot(network.x[a] - network.x[b], network.y[a] - network.y[b])

    private fun pathTo(network: WayBack.Network, last: Step, line: Steps, end: Int): Path {
        val steps = generateSequence(last) { it.before }.toList().asReversed()
        val path = Path()
        val removed = ArrayList<Double>() // metres of what was cut off at a node
        fun add(node: Int, along: Double) {
            // An inexact route goes back and forth or into the start of a side path. Such a bit is cut off, but not
            // more than that, because some routes really come back the same way.
            var metres = if (path.nodes.isEmpty()) 0.0 else distance(network, path.nodes.last(), node)
            for (i in path.nodes.indices.reversed()) {
                metres += removed[i]
                if (metres > SPUR) break
                if (path.nodes[i] == node) {
                    while (path.nodes.size > i + 1) {
                        path.nodes.removeAt(path.nodes.size - 1)
                        path.along.removeAt(path.along.size - 1)
                        removed.removeAt(removed.size - 1)
                    }
                    removed[i] = metres
                    return
                }
                if (i > 0) metres += distance(network, path.nodes[i], path.nodes[i - 1])
            }
            path.nodes += node
            path.along += along
            removed += 0.0
        }
        for ((k, step) in steps.withIndex()) {
            val i = end - steps.size + 1 + k
            if (k == 0) {
                add(step.candidate.node, line.along[i])
                continue
            }
            val total = step.nodes.zipWithNext().sumOf { (a, b) -> distance(network, a, b) }
            var done = 0.0
            for ((a, b) in step.nodes.zipWithNext()) {
                done += distance(network, a, b)
                add(b, line.along[i - 1] + (line.along[i] - line.along[i - 1]) * if (total == 0.0) 1.0 else done / total)
            }
        }
        return path
    }

    /** [index]: in the path. [exits]: the ends of the other paths, of all places that belong to this turn. */
    private class Found(
        val index: Int, val along: Double, val x: Double, val y: Double, val angle: Int, val others: List<Int>, val heading: Int,
        val exits: List<Side>
    ) {
        fun with(more: List<Side>) = Found(index, along, x, y, angle, others, heading, exits + more)
    }

    private fun turnsOf(network: WayBack.Network, path: Path): List<Found> {
        val turns = ArrayList<Found>()
        val x = network.x
        val y = network.y
        for (i in 1 until path.nodes.size - 1) {
            if (i and 63 == 0) check()
            val node = path.nodes[i]
            val near = near(network, path, i)
            val onPath = near.mapTo(HashSet()) { path.nodes[it] }
            var leaves = false
            network.forEachEdge(node) { other, _ -> if (other !in onPath) leaves = true }
            if (!leaves) continue
            val from = arm(network, path, i, -1) ?: continue
            val to = arm(network, path, i, 1) ?: continue
            val coming = direction(x[node] - from.first, y[node] - from.second)
            val angle = between(coming, direction(to.first - x[node], to.second - y[node]))
            val exits = exits(network, node, onPath, ARM).filter { exit ->
                // The map often has a road and the marked trail on it as two lines, which are not quite the same.
                val beside = distanceTo(network, path, near, exit)
                beside > BESIDE || beside > SAME && exits(network, node, onPath, LONG_ARM).any {
                    abs(between(direction(exit.x - x[node], exit.y - y[node]), direction(it.x - x[node], it.y - y[node]))) < SIMILAR &&
                        distanceTo(network, path, near, it) > BESIDE
                }
            }
            val directions = exits.map { between(coming, direction(it.x - x[node], it.y - y[node])) to it.isMinor }
            // On a real turn, going on along any other way would be wrong. Straight on, only a path that goes
            // nearly the same way can be mistaken for the right one.
            val matters = if (abs(angle) >= TURN) exits.isNotEmpty() else directions.any { (other, isMinor) ->
                !isMinor && abs(between(angle, other)) < SIMILAR && abs(other) <= AHEAD
            }
            if (!matters) continue
            val others = ArrayList<Int>()
            val sides = ArrayList<Side>()
            for (k in exits.indices.sortedBy { exits[it].isMinor }) {
                val other = directions[k].first
                if (others.size == MAX_OTHERS || others.any { abs(between(it.toDouble(), other)) < 20 }) continue
                others += other.toInt()
                sides += Side(Point(x[node], y[node]), Point(exits[k].x, exits[k].y))
            }
            val turn = Found(i, path.along[i], x[node], y[node], angle.toInt(), others, coming.toInt(), sides)
            val before = turns.lastOrNull()
            // A crossing often consists of several places. But left and then right are two turns, however close.
            if (before == null || turn.along - before.along >= ONE_PLACE ||
                abs(turn.angle) >= TURN && abs(before.angle) >= TURN && (turn.angle < 0) != (before.angle < 0)
            ) turns += turn
            else turns[turns.lastIndex] = if (abs(turn.angle) > abs(before.angle)) turn.with(before.exits) else before.with(turn.exits)
        }
        return turns
    }

    /** Turns that follow each other closely become one hint, because there is no time for a second one. */
    private fun hintsOf(network: WayBack.Network, path: Path, turns: List<Found>): List<Hint> {
        val groups = ArrayList<MutableList<Found>>()
        for (turn in turns) {
            val group = groups.lastOrNull()
            if (group != null && turn.along - group.last().along <= CLOSE && turn.along - group[0].along <= MAX_GROUP) group += turn
            else groups += mutableListOf(turn)
        }
        return groups.map { group ->
            val line = piece(network, path, group[0].index, -1).asReversed() +
                path.nodes.subList(group[0].index, group.last().index + 1).map { Point(network.x[it], network.y[it]) } +
                piece(network, path, group.last().index, 1)
            Hint(group[0].along, group.last().along, group.map { isLeft(it.angle, it.others) }, line, group.flatMap { it.exits })
        }
    }

    /** The path from a node on, without the node itself. */
    private fun piece(network: WayBack.Network, path: Path, from: Int, step: Int): List<Point> {
        val points = ArrayList<Point>()
        var metres = 0.0
        var i = from
        while (i + step in path.nodes.indices && metres < DRAWN) {
            val a = path.nodes[i]
            val b = path.nodes[i + step]
            val part = distance(network, a, b)
            if (metres + part >= DRAWN) between(network, a, b, (DRAWN - metres) / part).let { points += Point(it.first, it.second) }
            else points += Point(network.x[b], network.y[b])
            metres += part
            i += step
        }
        return points
    }

    /** Where the route goes nearly straight on, the side counts on which it leaves the other path. */
    private fun isLeft(angle: Int, others: List<Int>): Boolean {
        val other = others.minByOrNull { abs(it - angle) }
        return if (abs(angle) >= TURN || other == null) angle < 0 else angle < other
    }

    /**
     * Whether the line of the route turns about as much as the path does there. Otherwise the route was followed on the
     * wrong path, and saying nothing is better than sending somebody there. The place may be a little beside the turn.
     */
    private fun fits(line: Steps, turn: Found): Boolean {
        val middle = ((turn.along - line.along[0]) / STEP).roundToInt()
        return listOf(1, 2, 3).any { arm ->
            (middle - 2..middle + 2).any { i ->
                val a = (i - arm).coerceIn(line.x.indices)
                val b = i.coerceIn(line.x.indices)
                val c = (i + arm).coerceIn(line.x.indices)
                a == b || b == c || abs(between(turn.angle.toDouble(), between(
                    direction(line.x[b] - line.x[a], line.y[b] - line.y[a]),
                    direction(line.x[c] - line.x[b], line.y[c] - line.y[b])
                ))) <= UNLIKE
            }
        }
    }

    /** The part of the path around one of its nodes that an exit from there could run beside. */
    private fun near(network: WayBack.Network, path: Path, from: Int): IntRange {
        fun end(step: Int): Int {
            var i = from
            var metres = 0.0
            while (i + step in path.nodes.indices && metres < 1.5 * LONG_ARM) {
                metres += distance(network, path.nodes[i], path.nodes[i + step])
                i += step
            }
            return i
        }
        return end(-1)..end(1)
    }

    private fun distanceTo(network: WayBack.Network, path: Path, part: IntRange, exit: Exit): Double =
        (part.first until part.last).minOf {
            val ax = network.x[path.nodes[it]]
            val ay = network.y[path.nodes[it]]
            val dx = network.x[path.nodes[it + 1]] - ax
            val dy = network.y[path.nodes[it + 1]] - ay
            val square = dx * dx + dy * dy
            val t = if (square == 0.0) 0.0 else (((exit.x - ax) * dx + (exit.y - ay) * dy) / square).coerceIn(0.0, 1.0)
            hypot(ax + t * dx - exit.x, ay + t * dy - exit.y)
        }

    /** The place on the path [ARM] metres before or after a node, or null at its end. */
    private fun arm(network: WayBack.Network, path: Path, from: Int, step: Int): Pair<Double, Double>? {
        var metres = 0.0
        var i = from
        while (i + step in path.nodes.indices) {
            val a = path.nodes[i]
            val b = path.nodes[i + step]
            val part = distance(network, a, b)
            if (part > 0 && metres + part >= ARM) return between(network, a, b, (ARM - metres) / part)
            metres += part
            i += step
        }
        val end = path.nodes[i]
        return if (metres < ARM / 4) null else network.x[end] to network.y[end]
    }

    private fun between(network: WayBack.Network, a: Int, b: Int, t: Double) =
        network.x[a] + (network.x[b] - network.x[a]) * t to network.y[a] + (network.y[b] - network.y[a]) * t

    private class Exit(val x: Double, val y: Double, val isMinor: Boolean)

    /** Where one is after [length] metres on each path that leaves the route at a node. Shorter ones do not count. */
    private fun exits(network: WayBack.Network, start: Int, onPath: Set<Int>, length: Double): List<Exit> {
        val exits = ArrayList<Exit>()
        val metres = hashMapOf(start to 0.0)
        val open = ArrayDeque(listOf(start to false))
        while (open.isNotEmpty()) {
            val (node, wasMinor) = open.removeFirst()
            val done = metres.getValue(node)
            network.forEachEdge(node) { other, cost ->
                val part = distance(network, node, other)
                val isMinor = wasMinor || cost > part * (1 + MINOR) / 2
                if (other !in onPath) {
                    if (done + part >= length) {
                        val (x, y) = between(network, node, other, (length - done) / part)
                        exits += Exit(x, y, isMinor)
                    } else if (done + part < (metres[other] ?: Double.MAX_VALUE)) {
                        metres[other] = done + part
                        open += other to isMinor
                    }
                }
            }
        }
        return exits
    }

    /** Degrees from north, to the right. */
    private fun direction(east: Double, south: Double) = atan2(east, -south) * 180 / PI

    /** How far one has to turn to the right from one direction to the other, -180 to 180. */
    private fun between(from: Double, to: Double) = (to - from + 540).mod(360.0) - 180

    private companion object {
        val WALKABLE = setOf(2, 3, 4, 5, 6, 16, 17, 18, 19, 20) + Tiles.HARD
        const val DRIVEWAY = 22                 // also aisles of parking places
        const val MINOR = 2.0

        const val CELL = 40.0
        const val CELLS = 2
        const val REACH = CELL * (CELLS + 1)
        const val MAX_NODES = 400_000

        // Following the route.
        const val STEP = 15.0
        const val OFF_PATH = 30.0               // the farthest path that the route may mean
        const val PLACE_ERROR = 8.0
        const val LENGTH_ERROR = 6.0
        const val MAX_DETOUR = 2.5
        const val MORE = 40.0
        const val MAX_CANDIDATES = 8
        const val SPUR = 40.0

        // Turns, in metres and degrees.
        const val ARM = 20.0                    // directions are measured over this distance
        const val LONG_ARM = 45.0
        const val SAME = 2.0
        const val BESIDE = 6.0
        const val TURN = 35
        const val SIMILAR = 40
        const val AHEAD = 50
        const val ONE_PLACE = 20.0
        const val CLOSE = 50.0                  // such turns are announced together
        const val MAX_GROUP = 100.0             // or the picture gets too small
        const val DRAWN = 25.0                  // of the route before and after the turns
        const val UNLIKE = 45
        const val MAX_OTHERS = 3
    }
}
