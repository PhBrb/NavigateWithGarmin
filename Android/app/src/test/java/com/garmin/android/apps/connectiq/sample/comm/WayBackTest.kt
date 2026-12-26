package com.garmin.android.apps.connectiq.sample.comm

import com.garmin.android.apps.connectiq.sample.comm.link.LocalServer
import com.garmin.android.apps.connectiq.sample.comm.link.Protocol
import com.garmin.android.apps.connectiq.sample.comm.link.WayGuide
import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import com.garmin.android.apps.connectiq.sample.comm.route.Route
import com.garmin.android.apps.connectiq.sample.comm.route.RouteProgress
import com.garmin.android.apps.connectiq.sample.comm.route.WayBack
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL
import kotlin.math.roundToInt

/** All places are invented, in metres north and east of the point where the equator meets Greenwich. */
class WayBackTest {
    private fun place(north: Number, east: Number) = Route.LatLon(north.toDouble() / 111320, east.toDouble() / 111320)

    /** A route to the north. */
    private val route = Route(null, listOf(listOf(place(0, 0), place(3000, 0))))
    private val routePath = 3 to listOf(0 to 0, 3000 to 0)

    /** The tiles of lines, each with its class. */
    private fun mapOf(vararg lines: Pair<Int, List<Pair<Int, Int>>>): (Int, Int) -> ByteArray? {
        val tiles = HashMap<Long, ByteArray>()
        for ((kind, line) in lines) {
            for (piece in Tiles.cut(line.map { (north, east) -> place(north, east).let { Tiles.project(it.lat, it.lon) } })) {
                val key = Tiles.key(piece.x, piece.y)
                tiles[key] = (tiles[key] ?: ByteArray(0)) + Tiles.pack(kind, piece)
            }
        }
        return { x, y -> tiles[Tiles.key(x, y)] }
    }

    private fun find(map: (Int, Int) -> ByteArray?, north: Int, east: Int, progress: Double? = null, limits: WayBack.Limits = WayBack.Limits()) =
        place(north, east).let { WayBack(map, limits).find(it.lat, it.lon, route, progress) }

    @Test
    fun followsPathsAcrossTileBorders() {
        // One path goes 700 m to the east and has a bend, another one crosses the route further north.
        val map = mapOf(routePath, 3 to listOf(1000 to 0, 1300 to 350, 1000 to 700), 4 to listOf(1000 to 700, 2500 to 700, 2500 to 0))
        val way = find(map, 1000, 700).way!!
        assertEquals(922.0, way.metres, 15.0)
        assertEquals(1000.0, way.joinsAt, 20.0)
        assertTrue(way.line.any { it.lat * 111320 > 1280 })
    }

    @Test
    fun reachesPathsThatEndShortlyBeforeAnotherOne() {
        val map = mapOf(routePath, 5 to listOf(900 to 300, 1100 to 300), 3 to listOf(1000 to 4, 1000 to 290))
        assertEquals(300.0, find(map, 1090, 300).way!!.metres - 90, 15.0)
        val gap = mapOf(routePath, 5 to listOf(900 to 300, 1100 to 300), 3 to listOf(1000 to 4, 1000 to 260))
        assertEquals(WayBack.Failure.NOT_CONNECTED, find(gap, 1090, 300).failure)
    }

    @Test
    fun goesAheadRatherThanFarBack() {
        val ladder = arrayOf(routePath, 3 to listOf(500 to 400, 2500 to 400), 3 to listOf(800 to 0, 800 to 400), 3 to listOf(1600 to 0, 1600 to 400))
        assertEquals(1600.0, find(mapOf(*ladder), 1150, 400, 1200.0).way!!.joinsAt, 20.0)
        assertEquals(800.0, find(mapOf(*ladder), 1000, 400, 600.0).way!!.joinsAt, 20.0)
    }

    @Test
    fun avoidsMajorRoads() {
        val map = mapOf(routePath, 20 to listOf(1000 to 0, 1000 to 400), 3 to listOf(1000 to 400, 1400 to 400, 1400 to 0))
        assertEquals(1400.0, find(map, 1000, 400).way!!.joinsAt, 20.0)
    }

    /** A direct path of 400 m to the route, and a normal one that is longer by [north] metres and joins it so much later. */
    private fun choice(kind: Int, north: Int) = find(
        mapOf(routePath, kind to listOf(1000 to 0, 1000 to 400), 3 to listOf(1000 to 400, 1000 + north to 400, 1000 + north to 0)), 1000, 400
    )

    @Test
    fun avoidsDifficultPaths() {
        assertEquals(1000.0, choice(3, 60).way!!.joinsAt, 20.0)
        assertEquals("T3 is worth a small detour", 1060.0, choice(24, 60).way!!.joinsAt, 20.0)
        assertEquals("but no long one", 1000.0, choice(24, 200).way!!.joinsAt, 20.0)
        val around = choice(25, 1000).way!!
        assertEquals(2000.0, around.joinsAt, 20.0)
        assertEquals(0.0, around.alpineMetres, 0.0)
        val alpine = find(mapOf(routePath, 25 to listOf(1000 to 0, 1000 to 400)), 1000, 400).way!!
        assertEquals(400.0, alpine.alpineMetres, 15.0)
    }

    @Test
    fun neverUsesDangerousPaths() {
        for (kind in listOf(26, 27)) {
            // Beside another path, which is much longer.
            val map = mapOf(routePath, kind to listOf(1000 to 0, 1000 to 300), 3 to listOf(1000 to 300, 1000 to 600, 2000 to 600, 2000 to 0))
            assertEquals(2000.0, find(map, 1000, 500).way!!.joinsAt, 20.0)
            // The only way, even if the dangerous part is so short that two paths nearly touch.
            for (length in listOf(300, 11)) {
                val only = mapOf(routePath, 3 to listOf(1000 to 0, 1000 to 300), kind to listOf(1000 to 300, 1000 to 300 + length),
                    3 to listOf(1000 to 300 + length, 1000 to 700))
                assertEquals("$length m", WayBack.Failure.DANGEROUS, find(only, 1000, 680).failure)
            }
            // Somebody who is on it is not led across country, unless another path is right there.
            assertEquals(WayBack.Failure.DANGEROUS, find(map, 1000, 200).failure)
            assertEquals(2000.0, find(map, 1000, 292).way!!.joinsAt, 20.0)
        }
        val unrelated = mapOf(routePath, 3 to listOf(1000 to 100, 1000 to 700), 27 to listOf(1200 to 300, 1200 to 700))
        assertEquals(WayBack.Failure.NOT_CONNECTED, find(unrelated, 1000, 700).failure)
    }

    @Test
    fun saysHowDifficultTheWayIs() {
        fun textFor(kind: Int, isRated: (Int, Int) -> Boolean): Any {
            val walk = Walk(mapOf(routePath, kind to listOf(1000 to 0, 1000 to 900)), isRated)
            walk.to(1000, 800)
            walk.guide.onAnswer(WayGuide.YES)
            walk.search()
            return walk.guide.summary()!![3]
        }
        assertEquals("way", textFor(24) { _, _ -> true })
        assertEquals("way T4 800", textFor(25) { _, _ -> true })
        assertEquals("dangerous", textFor(26) { _, _ -> true })
        assertEquals("way unknown", textFor(3) { x, _ -> x == Tiles.project(0.0, 0.0).x.toInt() })
    }

    @Test
    fun endsWhenTheRouteIsDeselected() {
        val here = place(1000, 800)
        for (answers in listOf(false, true)) {
            val walk = Walk(walkMap)
            walk.to(1000, 780)
            assertEquals(WayGuide.ASK, walk.to(1000, 800))
            if (answers) {
                walk.guide.onAnswer(WayGuide.YES)
                walk.search()
                assertEquals(WayGuide.WAY, walk.state())
            }
            val before = walk.id()
            walk.guide.onPosition(null, here.lat, here.lon, 0.0, null)
            // The watch must hear of it, but has no reason to ask again.
            assertEquals(listOf(WayGuide.NOTHING, 0), walk.guide.summary()!!.take(2))
            assertTrue(walk.id() != before)
        }
    }

    @Test
    fun givesUpAtItsLimits() {
        val map = mapOf(routePath, 3 to listOf(1000 to 0, 1000 to 700))
        assertEquals(WayBack.Failure.LIMIT, find(map, 1000, 700, limits = WayBack.Limits(milliseconds = -1)).failure)
        assertEquals(WayBack.Failure.LIMIT, find(map, 1000, 700, limits = WayBack.Limits(nodes = 3)).failure)
        assertEquals(WayBack.Failure.LIMIT, find(map, 1000, 700, limits = WayBack.Limits(segments = 3)).failure)
        assertEquals(WayBack.Failure.TOO_FAR, find(map, 1000, 700, limits = WayBack.Limits(tiles = 8)).failure)
        assertEquals(WayBack.Failure.TOO_FAR, find(map, 1000, 5500).failure)
        assertEquals(WayBack.Failure.NO_PATH_HERE, find(map, 2000, 700).failure)
        val cancelled = WayBack(map, isCancelled = { true }).find(1000 / 111320.0, 700 / 111320.0, route)
        assertEquals(WayBack.Failure.LIMIT, cancelled.failure)
        var asked = 0
        find({ x, y -> asked++; map(x, y) }, 1000, 4900)
        assertTrue(asked in 1..2 * WayBack.Limits().tiles)
    }

    /** A person with a watch. The search only runs when the test says so. */
    private inner class Walk(map: (Int, Int) -> ByteArray?, isRated: (Int, Int) -> Boolean = { _, _ -> true }) {
        var now = 0L
        val searches = ArrayDeque<() -> Unit>()
        private val texts = WayGuide.Texts({ "off ${(it / 10).roundToInt() * 10}" }, "searching", { _, alpine, rated ->
            "way" + (if (alpine > 0) " T4 ${(alpine / 10).roundToInt() * 10}" else "") + if (rated) "" else " unknown"
        }, "none", "dangerous", "on route")
        val guide = WayGuide(map, texts, { searches += it }, { now }, isRated = isRated)
        private val progress = RouteProgress(route)

        /** Moves there within 20 seconds and returns the state. */
        fun to(north: Int, east: Int): Int {
            now += 20_000
            val here = place(north, east)
            progress.onPosition(here.lat, here.lon)
            guide.onPosition(route, here.lat, here.lon, progress.distance!!, progress.along)
            return state()
        }

        fun state() = guide.summary()!![0] as Int
        fun id() = guide.summary()!![2] as Int
        fun search() = searches.removeFirst()()
    }

    private val walkMap = mapOf(routePath, 3 to listOf(1000 to 0, 1000 to 900), 3 to listOf(1000 to 500, 1500 to 500))

    @Test
    fun asksOnceForEachDetour() {
        val walk = Walk(walkMap)
        assertNull(walk.guide.summary())
        assertEquals(WayGuide.NOTHING, walk.to(1000, 0))
        assertEquals(WayGuide.NOTHING, walk.to(1000, 95))
        assertEquals(WayGuide.NOTHING, walk.to(1000, 120))      // may be an error of GPS
        assertEquals(WayGuide.NOTHING, walk.to(1000, 80))
        assertEquals(WayGuide.NOTHING, walk.to(1000, 120))
        assertEquals(WayGuide.ASK, walk.to(1000, 150))
        assertEquals("off 150", walk.guide.summary()!![3])
        walk.guide.onAnswer(WayGuide.NO)
        assertEquals(WayGuide.NOTHING, walk.state())
        assertEquals(listOf(0, 0, 0), listOf(walk.to(1000, 300), walk.to(1000, 60), walk.to(1000, 300)))
        walk.to(1000, 20)
        walk.to(1000, 200)
        assertEquals(WayGuide.ASK, walk.to(1000, 250))
        assertEquals(WayGuide.NOTHING, walk.to(1000, 90))       // came back without help
        assertTrue(walk.searches.isEmpty())
    }

    @Test
    fun doesNotAskFarAwayFromTheRoute() {
        val walk = Walk(walkMap)
        assertEquals(listOf(0, 0, 0), listOf(walk.to(1000, 9000), walk.to(1000, 9000), walk.to(1000, 9000)))
    }

    @Test
    fun showsTheWayUntilThePersonIsBack() {
        val walk = Walk(walkMap)
        walk.to(1000, 300)
        walk.to(1000, 400)
        val question = walk.id()
        walk.guide.onAnswer(WayGuide.YES)
        assertEquals(WayGuide.SEARCHING, walk.state())
        assertNotEquals(question, walk.id())
        walk.search()
        assertEquals(WayGuide.WAY, walk.state())
        val message = walk.guide.message()
        assertEquals(listOf("w", WayGuide.WAY, 10, walk.id(), "way"), message.take(5))
        val end = message.takeLast(2).map { it as Int / 4096.0 }
        assertEquals(Tiles.project(1000 / 111320.0, 0.0).x, end[0], 0.03)

        // Leaving the way too makes a new one, while the old one stays.
        val first = walk.id()
        walk.to(1200, 500)
        assertEquals(WayGuide.WAY, walk.to(1250, 500))
        assertEquals(1, walk.searches.size)
        assertEquals(first, walk.id())
        walk.search()
        assertNotEquals(first, walk.id())

        assertEquals(WayGuide.WAY, walk.to(1000, 100))
        assertEquals(WayGuide.NOTHING, walk.to(1000, 10))
    }

    @Test
    fun saysWhenThereIsNoWay() {
        val walk = Walk(mapOf(routePath, 3 to listOf(1000 to 100, 1000 to 900)))
        walk.to(1000, 300)
        walk.to(1000, 400)
        walk.guide.onAnswer(WayGuide.YES)
        walk.search()
        assertEquals(WayGuide.NONE, walk.state())
        assertEquals("none", walk.guide.summary()!![3])
        assertEquals(WayGuide.NONE, walk.to(1000, 500))
        walk.guide.onAnswer(WayGuide.YES)                       // the person may try again elsewhere
        assertEquals(WayGuide.SEARCHING, walk.state())
    }

    @Test
    fun ignoresAWayThatIsNoLongerNeeded() {
        val walk = Walk(walkMap)
        walk.to(1000, 300)
        walk.guide.onAnswer(WayGuide.YES)
        walk.guide.onAnswer(WayGuide.NO)
        walk.search()
        assertEquals(WayGuide.NOTHING, walk.state())
        val broken = Walk({ _, _ -> throw IllegalStateException() })
        broken.to(1000, 300)
        broken.guide.onAnswer(WayGuide.YES)
        broken.search()
        assertEquals(WayGuide.NONE, broken.state())
    }

    @Test
    fun keepsLongWaysShortEnoughForAMessage() {
        val bends = (0..300).map { 1000 + (it % 2) * 40 to it * 10 }
        val walk = Walk(mapOf(routePath, 3 to bends))
        walk.to(1000, 3000)
        walk.guide.onAnswer(WayGuide.YES)
        walk.search()
        assertEquals(WayGuide.WAY, walk.state())
        assertTrue(walk.guide.message().size <= 7 + 200)
    }

    @Test
    fun understandsTheAnswersOfTheWatch() {
        val request = Protocol.parseRequest(listOf("q", 4, 99, 7, 2600, 5130, 1))!!
        assertEquals(WayGuide.YES, request.wayAnswer)
        assertNull(request.webError)
        assertFalse(request.wantsInfo)
        assertNull(Protocol.parseRequest(listOf("q", 4, 99, 0, 2600, 5130, -104))!!.wayAnswer)
        LocalServer(0, way = { listOf(1, 30, 5, "Go back?") }) { listOf("t", 1, 0) }.use { server ->
            val answer = JSONObject(URL("http://127.0.0.1:${server.port}/tiles?q=4,1,0,5,5").readText())
            assertEquals("[1,30,5,\"Go back?\"]", answer.getJSONArray("w").toString())
        }
    }
}
