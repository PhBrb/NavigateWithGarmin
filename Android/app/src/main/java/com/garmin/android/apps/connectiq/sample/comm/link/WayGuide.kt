package com.garmin.android.apps.connectiq.sample.comm.link

import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import com.garmin.android.apps.connectiq.sample.comm.route.Route
import com.garmin.android.apps.connectiq.sample.comm.route.WayBack
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Offers a way back to somebody who has left the route, and finds it after a yes. The watch only asks the question
 * and draws the way. After a no there is no new question until the person has been back on the route.
 *
 * [tile] returns the map of a tile. [inBackground] runs the search, one at a time, so that the watch gets its map
 * and position meanwhile. [isRated] tells whether the map of a tile knows difficult paths. Can be used on any thread.
 */
class WayGuide(
    private val tile: (Int, Int) -> ByteArray?,
    private val texts: Texts,
    private val inBackground: (() -> Unit) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val limits: WayBack.Limits = WayBack.Limits(),
    private val isRated: (Int, Int) -> Boolean = { _, _ -> true }
) {
    /**
     * What the watch shows. All numbers are metres. [way] gets the length, how much of it is rated T4, and whether
     * the map knows such ratings everywhere along the way.
     */
    class Texts(
        val question: (Double) -> String, val searching: String, val way: (Double, Double, Boolean) -> String,
        val none: String, val dangerous: String, val onRoute: String
    )

    private var route: Route? = null
    private var here: Route.LatLon? = null
    private var distance = 0.0

    /** Where the route was left, in metres from its start. */
    private var leftAt: Double? = null
    private var farSince: Long? = null      // from the route, or from the way while there is one
    private var asked = false               // since the person was on the route
    private var search = 0                  // counts searches, so that one that is no longer needed ends itself
    private var searching = false
    private var searchedAt = 0L

    // What the watch is told. Every change has a new id.
    private var state = NOTHING
    private var id = 1
    private var text = ""
    private var way: List<Route.LatLon> = emptyList()

    /** [distance] and [along] are from the closest point of the route, both in metres. */
    @Synchronized
    fun onPosition(route: Route?, lat: Double, lon: Double, distance: Double, along: Double?) {
        if (route !== this.route) {
            this.route = route
            leftAt = null
            reset()
            if (state != NOTHING) change(NOTHING)   // what was said was about the other route
        }
        val here = Route.LatLon(lat, lon)
        this.here = here
        if (route == null) return
        this.distance = distance
        if (distance <= NEAR) leftAt = along
        val now = clock()
        if (state == WAY) {
            val hasArrived = distance <= ARRIVED || distance <= NEAR && metres(here, way.last()) <= NEAR
            if (hasArrived) reset(texts.onRoute)
            else if (isFar(distanceFrom(way, here) > OFF_WAY, now) && !searching && now - searchedAt > SEARCH_AGAIN_MS) search()
            return
        }
        if (distance <= NEAR) {
            reset()
        } else if (state == ASK && distance < FAR) {
            asked = false
            change(NOTHING)
        } else if (isFar(distance > FAR, now) && !asked && (state == NOTHING || state == NONE) && distance <= limits.straightMetres) {
            asked = true
            change(ASK, texts.question(distance))
        }
    }

    /** One position may be wrong, so it takes a second one some time later. */
    private fun isFar(far: Boolean, now: Long): Boolean {
        val since = farSince ?: now
        farSince = if (far) since else null
        return far && now - since >= SURE_MS
    }

    /** What the person has chosen on the watch: [YES], [NO], or [FETCH] to only get the way. */
    @Synchronized
    fun onAnswer(code: Int) {
        if (code == YES && here != null && route != null && state != WAY && distance <= NEAR) {
            change(NONE, texts.onRoute)
        } else if (code == YES && !searching && here != null && route != null) {
            asked = true
            change(SEARCHING, texts.searching)
            search()
        } else if (code == NO) {
            asked = true
            search++
            searching = false
            change(NOTHING)
        }
    }

    private fun reset(text: String = "") {
        asked = false
        farSince = null
        search++
        searching = false
        // On the route, what was said last may stay until something new happens.
        if (state != NOTHING && state != NONE) change(NOTHING, text)
    }

    private fun change(state: Int, text: String = "") {
        this.state = state
        this.text = text
        if (state != WAY) way = emptyList()
        // Also different after a restart of this app, while the watch still shows something older.
        id = maxOf(id + 1, (System.currentTimeMillis() / 1000 and 0x3fffffff).toInt())
    }

    private fun search() {
        val route = route ?: return
        val here = here ?: return
        val number = ++search
        val progress = leftAt
        searching = true
        searchedAt = clock()
        farSince = null
        inBackground {
            val found = try {
                WayBack(tile, limits, { isOutdated(number) }).find(here.lat, here.lon, route, progress)
            } catch (e: OutOfMemoryError) {
                null
            } catch (e: RuntimeException) { // a damaged map must not end the app
                null
            }
            val way = found?.way
            val text = when {
                way != null -> texts.way(way.metres, way.alpineMetres, isRated(way.line))
                found?.failure == WayBack.Failure.DANGEROUS -> texts.dangerous
                else -> texts.none
            }
            onFound(number, way, text)
        }
    }

    private fun isRated(line: List<Route.LatLon>) =
        Tiles.cut(line.map { Tiles.project(it.lat, it.lon) }).all { isRated(it.x, it.y) }

    @Synchronized
    private fun isOutdated(number: Int) = number != search

    @Synchronized
    private fun onFound(number: Int, found: WayBack.Way?, text: String) {
        if (number != search) return
        searching = false
        if (found == null || found.line.size < 2) {
            change(NONE, if (found == null) text else texts.none)
        } else {
            way = found.line
            change(WAY, text)
        }
    }

    /** The state without the way itself, which goes with every answer: state, seconds until the watch asks again, id, text. */
    @Synchronized
    fun summary(): List<Any>? = if (here == null) null else listOf(state, seconds(), id, text)

    /** The answer to a question of the watch about the way. */
    @Synchronized
    fun message(): List<Any> {
        val summary = listOf<Any>("w") + (summary() ?: listOf(NOTHING, MAX_SECONDS, id, ""))
        if (state != WAY) return summary
        var tolerance = 3.0
        var line = way
        while (line.size > MAX_POINTS) {
            tolerance *= 1.5
            line = Route.simplify(way, tolerance)
        }
        return summary + listOf(COLOR, WIDTH) + line.flatMap {
            val point = Tiles.project(it.lat, it.lon)
            listOf((point.x * STEPS).roundToInt(), (point.y * STEPS).roundToInt())
        }
    }

    /** 0 for no wish. Often enough to notice soon that somebody leaves the route, and rarely while they cannot be far from it. */
    private fun seconds() = when {
        route == null -> 0      // the watch still has to hear that an older way is gone, but need not ask again
        state == SEARCHING -> 2
        state == WAY -> 10
        state == ASK -> 30
        asked || distance > limits.straightMetres -> MAX_SECONDS
        else -> ((FAR - distance) / WALKING).toInt().coerceIn(15, MAX_SECONDS)
    }

    private fun metres(a: Route.LatLon, b: Route.LatLon) = distanceFrom(listOf(a, a), b)

    private fun distanceFrom(line: List<Route.LatLon>, from: Route.LatLon): Double {
        val lonScale = METRES_PER_DEGREE * cos(from.lat * PI / 180)
        return line.zipWithNext().minOf { (a, b) ->
            val ax = (a.lon - from.lon) * lonScale
            val ay = (a.lat - from.lat) * METRES_PER_DEGREE
            val dx = (b.lon - a.lon) * lonScale
            val dy = (b.lat - a.lat) * METRES_PER_DEGREE
            val square = dx * dx + dy * dy
            val t = if (square == 0.0) 0.0 else (-(ax * dx + ay * dy) / square).coerceIn(0.0, 1.0)
            hypot(ax + t * dx, ay + t * dy)
        }
    }

    companion object {
        // Answers of the watch.
        const val NO = 0
        const val YES = 1
        const val FETCH = 2

        // States.
        const val NOTHING = 0
        const val ASK = 1
        const val SEARCHING = 2
        const val WAY = 3
        const val NONE = 4

        /** Metres from the route at which the watch asks. */
        const val FAR = 100.0
        private const val NEAR = 40.0           // on the route again, with some error of GPS
        private const val ARRIVED = 15.0
        private const val OFF_WAY = 60.0
        private const val SURE_MS = 12_000L
        private const val SEARCH_AGAIN_MS = 30_000L
        private const val WALKING = 1.5         // metres per second
        private const val MAX_SECONDS = 60
        private const val MAX_POINTS = 100
        private const val COLOR = 0xFFFF00
        private const val WIDTH = 6
        private const val METRES_PER_DEGREE = 111320.0

        /** The points of the way are counted in these parts of a tile. */
        private const val STEPS = 4096
    }
}
