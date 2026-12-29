package com.garmin.android.apps.connectiq.sample.comm.link

import com.garmin.android.apps.connectiq.sample.comm.route.Turns.Hint
import com.garmin.android.apps.connectiq.sample.comm.route.Turns.Point
import com.garmin.android.apps.connectiq.sample.comm.route.Turns.Side
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * The shape of the route at a hint, simple enough for a small drawing on the watch. North is up, and everything is inside
 * a circle with the radius [SIZE] around 0, so that the watch can turn it like the map. The end of [line] is the tip of an
 * arrow, and the last part before it is straight.
 */
class HintPicture(hint: Hint) {
    val line: List<Point>
    val sides: List<Side>

    init {
        val whole = Circle(hint.line + hint.sides.flatMap { listOf(it.start, it.end) })
        val open = opened(simplify(hint.line, TOLERANCE * whole.radius / SIZE), hint.sides)
        val circle = Circle(open + hint.sides.flatMap { listOf(it.start, it.end) })
        fun place(point: Point) =
            Point((point.x - circle.middle.x) * SIZE / circle.radius, (point.y - circle.middle.y) * SIZE / circle.radius)
        line = withStraightEnd(open.map(::place))
        sides = hint.sides.take(MAX_SIDES).map { Side(place(it.start), place(it.end)) }
    }

    /** The smallest one around all points, nearly. */
    private inner class Circle(points: List<Point>) {
        val middle: Point
        val radius: Double

        init {
            var at = Point((points.minOf { it.x } + points.maxOf { it.x }) / 2, (points.minOf { it.y } + points.maxOf { it.y }) / 2)
            for (i in 1..100) { // towards the farthest point in ever smaller steps
                at = between(at, points.maxByOrNull { distance(it, at) }!!, 1.0 / (i + 1))
            }
            middle = at
            radius = points.maxOf { distance(it, at) }.coerceAtLeast(1.0)
        }
    }

    /**
     * Where the route turns back sharply, the way out would cover the way in. So the part behind the last such corner is
     * turned away from it, unless there are other paths, which would no longer fit.
     */
    private fun opened(line: List<Point>, sides: List<Side>): List<Point> {
        val (i, angle) = (1 until line.lastIndex).map { it to corner(line, it) }.lastOrNull { abs(it.second) < SHARP } ?: return line
        if (sides.any { side -> line.indices.minByOrNull { distance(line[it], side.start) }!! > i }) return line
        val turn = if (angle >= 0) angle - SHARP else angle + SHARP
        return line.take(i + 1) + line.drop(i + 1).map {
            val x = it.x - line[i].x
            val y = it.y - line[i].y
            Point(line[i].x + x * cos(turn) - y * sin(turn), line[i].y + x * sin(turn) + y * cos(turn))
        }
    }

    /** The angle between the ways to a point and on from there: 0 straight back, positive if that is on the right. */
    private fun corner(line: List<Point>, i: Int): Double {
        val x = line[i - 1].x - line[i].x
        val y = line[i - 1].y - line[i].y
        val nextX = line[i + 1].x - line[i].x
        val nextY = line[i + 1].y - line[i].y
        return -atan2(x * nextY - y * nextX, x * nextX + y * nextY)
    }

    private fun withStraightEnd(line: List<Point>): List<Point> {
        val tip = line.last()
        val last = line.indexOfLast { distance(it, tip) >= ARROW }
        if (last < 0) return listOf(line.first(), tip)
        // Where the line comes within that distance of the tip.
        var near = 1.0
        var far = 0.0
        repeat(20) {
            val t = (near + far) / 2
            if (distance(between(line[last], line[last + 1], t), tip) >= ARROW) far = t else near = t
        }
        val start = between(line[last], line[last + 1], far)
        return line.take(last + 1) + (if (distance(start, line[last]) > 1) listOf(start) else emptyList()) + tip
    }

    /** Drops points that hardly change the line. */
    private fun simplify(line: List<Point>, tolerance: Double): List<Point> {
        if (line.size < 3) return line
        val a = line.first()
        val b = line.last()
        val square = (b.x - a.x) * (b.x - a.x) + (b.y - a.y) * (b.y - a.y)
        fun beside(p: Point): Double {
            val t = if (square == 0.0) 0.0 else (((p.x - a.x) * (b.x - a.x) + (p.y - a.y) * (b.y - a.y)) / square).coerceIn(0.0, 1.0)
            return distance(p, between(a, b, t))
        }
        val worst = (1 until line.lastIndex).maxByOrNull { beside(line[it]) }!!
        if (beside(line[worst]) <= tolerance) return listOf(a, b)
        return simplify(line.subList(0, worst + 1), tolerance).dropLast(1) + simplify(line.subList(worst, line.size), tolerance)
    }

    private fun between(a: Point, b: Point, t: Double) = Point(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)

    private fun distance(a: Point, b: Point) = hypot(a.x - b.x, a.y - b.y)

    companion object {
        const val SIZE = 115.0          // fits into a signed byte
        private const val ARROW = 50.0
        private const val SHARP = 40 * PI / 180
        private const val TOLERANCE = 6.0
        private const val MAX_SIDES = 12
    }
}
