package com.garmin.android.apps.connectiq.sample.comm.route

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Follows a walk along the route. The closest point alone does not tell how far one has come where the route
 * passes the same place twice, such as on the way back or at the start of a loop. So a point near the expected
 * place on the route counts as closer than one far from it. Give it every position, also while nobody asks.
 *
 * Somebody who starts on the way back seems to walk against the route first. Then the part that runs the other way
 * at the same place is the right one. The watch does the same in Turns.mc.
 *
 * [along] is the last known place in metres from the start, or null to find it. Can be used on any thread.
 */
class RouteProgress(route: Route, along: Double? = null) {
    private class Part(val a: Route.LatLon, val b: Route.LatLon, val start: Double, val length: Double)

    private val parts: List<Part>
    private val total: Double
    private var last: Route.LatLon? = null

    /** The farthest place, or while walking backwards the nearest. */
    private var peak = along
    private var isBackwards = false

    var along: Double? = along
        @Synchronized get
        private set

    /** Metres to the closest point of the whole route, or null without a position. */
    var distance: Double? = null
        @Synchronized get
        private set

    init {
        var sum = 0.0
        parts = route.lines.flatMap { line ->
            line.zipWithNext().map { (a, b) ->
                val length = distance(a, b)
                Part(a, b, sum, length).also { sum += length }
            }
        }
        total = sum
    }

    /** Metres from the closest point on the route to its end, or null without a position. */
    @get:Synchronized
    val left: Double? get() = along?.let { total - it }

    @Synchronized
    fun onPosition(lat: Double, lon: Double) {
        val here = Route.LatLon(lat, lon)
        // Most people walk forward. Without a last place the start of the route is the likely one.
        val before = along
        val moved = last?.let { distance(it, here) } ?: 0.0
        val expected = (before ?: 0.0) + moved
        val lonScale = METRES_PER_DEGREE * cos(lat * PI / 180)
        val found = closest(lat, lon, lonScale, expected) ?: return
        along = found.place
        distance = found.closest
        last = here
        if (found.away > OFF_ROUTE) return
        watchDirection(found.place, isJump = before == null || abs(found.place - before) > 1.5 * moved + 50)
        if (isBackwards) {
            closest(lat, lon, lonScale, found.place, against = found)?.let {
                along = it.place
                peak = it.place
                isBackwards = false
            }
        }
    }

    private fun watchDirection(place: Double, isJump: Boolean) {
        val old = peak
        if (old == null || isJump) {
            isBackwards = false
            peak = place
        } else if (if (isBackwards) place > old + FORWARD else place < old - BACK) {
            isBackwards = !isBackwards
            peak = place
        } else {
            peak = if (isBackwards) minOf(old, place) else maxOf(old, place)
        }
    }

    private class Found(val place: Double, val away: Double, val closest: Double, val dx: Double, val dy: Double)

    /**
     * The best place on the route for a position. With [against], only parts count that run the other way than that
     * one and are hardly farther away, and there may be none.
     */
    private fun closest(lat: Double, lon: Double, lonScale: Double, expected: Double, against: Found? = null): Found? {
        var best = Double.MAX_VALUE
        var bestFound: Found? = null
        var closest = Double.MAX_VALUE
        for (part in parts) {
            val ax = (part.a.lon - lon) * lonScale
            val ay = (part.a.lat - lat) * METRES_PER_DEGREE
            val dx = (part.b.lon - part.a.lon) * lonScale
            val dy = (part.b.lat - part.a.lat) * METRES_PER_DEGREE
            val square = dx * dx + dy * dy
            if (against != null &&
                dx * against.dx + dy * against.dy > -0.7 * sqrt(square) * hypot(against.dx, against.dy)) continue
            val t = if (square == 0.0) 0.0 else (-(ax * dx + ay * dy) / square).coerceIn(0.0, 1.0)
            val place = part.start + t * part.length
            val away = hypot(ax + t * dx, ay + t * dy)
            if (against != null && away > against.away + OTHER_LEG) continue
            closest = min(closest, away)
            val cost = away + min(abs(place - expected) * JUMP_COST, MAX_JUMP_COST)
            if (cost < best) {
                best = cost
                bestFound = Found(place, away, closest, dx, dy)
            }
        }
        return bestFound?.let { Found(it.place, it.away, closest, it.dx, it.dy) }
    }

    private companion object {
        const val METRES_PER_DEGREE = 111320.0

        /** Metres that a place on the route seems farther away for each metre it is from the expected one. */
        const val JUMP_COST = 0.1

        /** So far beside the last place, another part of the route that is right here wins. */
        const val MAX_JUMP_COST = 50.0

        const val OFF_ROUTE = 40.0

        /** Metres to walk against the route before that is certain, and forward again. */
        const val BACK = 40.0
        const val FORWARD = 30.0

        /** How much farther away than the closest part another one may be. */
        const val OTHER_LEG = 10.0

        fun distance(a: Route.LatLon, b: Route.LatLon) = hypot(
            (b.lat - a.lat) * METRES_PER_DEGREE,
            (b.lon - a.lon) * METRES_PER_DEGREE * cos((a.lat + b.lat) / 2 * PI / 180)
        )
    }
}
