package com.garmin.android.apps.connectiq.sample.comm.route

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min

/**
 * Follows a walk along the route. The closest point alone does not tell how far one has come where the route
 * passes the same place twice, such as on the way back or at the start of a loop. So a point near the expected
 * place on the route counts as closer than one far from it. Give it every position, also while nobody asks.
 *
 * [along] is the last known place in metres from the start, or null to find it. Can be used on any thread.
 */
class RouteProgress(route: Route, along: Double? = null) {
    private class Part(val a: Route.LatLon, val b: Route.LatLon, val start: Double, val length: Double)

    private val parts: List<Part>
    private val total: Double
    private var last: Route.LatLon? = null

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
        val expected = (along ?: 0.0) + (last?.let { distance(it, here) } ?: 0.0)
        val lonScale = METRES_PER_DEGREE * cos(lat * PI / 180)
        var best = Double.MAX_VALUE
        var bestAlong = 0.0
        var closest = Double.MAX_VALUE
        for (part in parts) {
            val ax = (part.a.lon - lon) * lonScale
            val ay = (part.a.lat - lat) * METRES_PER_DEGREE
            val dx = (part.b.lon - part.a.lon) * lonScale
            val dy = (part.b.lat - part.a.lat) * METRES_PER_DEGREE
            val square = dx * dx + dy * dy
            val t = if (square == 0.0) 0.0 else (-(ax * dx + ay * dy) / square).coerceIn(0.0, 1.0)
            val place = part.start + t * part.length
            val away = hypot(ax + t * dx, ay + t * dy)
            closest = min(closest, away)
            val cost = away + min(abs(place - expected) * JUMP_COST, MAX_JUMP_COST)
            if (cost < best) {
                best = cost
                bestAlong = place
            }
        }
        along = bestAlong
        distance = closest
        last = here
    }

    private companion object {
        const val METRES_PER_DEGREE = 111320.0

        /** Metres that a place on the route seems farther away for each metre it is from the expected one. */
        const val JUMP_COST = 0.1

        /** So far beside the last place, another part of the route that is right here wins. */
        const val MAX_JUMP_COST = 50.0

        fun distance(a: Route.LatLon, b: Route.LatLon) = hypot(
            (b.lat - a.lat) * METRES_PER_DEGREE,
            (b.lon - a.lon) * METRES_PER_DEGREE * cos((a.lat + b.lat) / 2 * PI / 180)
        )
    }
}
