package com.garmin.android.apps.connectiq.sample.comm

import com.garmin.android.apps.connectiq.sample.comm.link.HintPicture
import com.garmin.android.apps.connectiq.sample.comm.link.Protocol
import com.garmin.android.apps.connectiq.sample.comm.link.TurnGuide
import com.garmin.android.apps.connectiq.sample.comm.link.WatchOptions
import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import com.garmin.android.apps.connectiq.sample.comm.route.Route
import com.garmin.android.apps.connectiq.sample.comm.route.Turns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Base64

/** All places are invented, in metres north and east of the point where the equator meets Greenwich. */
class TurnsTest {
    private fun place(north: Number, east: Number) = Route.LatLon(north.toDouble() / 111320, east.toDouble() / 111320)
    private fun route(vararg places: Pair<Int, Int>) = Route(null, listOf(places.map { place(it.first, it.second) }))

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

    private fun find(map: (Int, Int) -> ByteArray?, route: Route) = Turns(map).find(route)!!

    private val crossing = arrayOf(3 to listOf(0 to 0, 2000 to 0), 4 to listOf(1000 to -500, 1000 to 500))

    @Test
    fun announcesRealTurns() {
        val turn = find(mapOf(*crossing), route(0 to 0, 1000 to 0, 1000 to 400)).turns.single()
        assertEquals(1000.0, turn.along, 10.0)
        assertEquals(90.0, turn.angle.toDouble(), 5.0)
        assertEquals(listOf(-90, 0), turn.others.map { Math.round(it / 10.0).toInt() * 10 }.sorted())
        assertEquals(-90.0, find(mapOf(*crossing), route(0 to 0, 1000 to 0, 1000 to -400)).turns.single().angle.toDouble(), 5.0)
    }

    @Test
    fun saysNothingWhereNobodyCanGoWrong() {
        assertEquals(0, find(mapOf(*crossing), route(0 to 0, 2000 to 0)).turns.size)
        val bend = mapOf(3 to listOf(0 to 0, 1000 to 0, 1000 to 1000))
        assertEquals(0, find(bend, route(0 to 0, 1000 to 0, 1000 to 1000)).turns.size)
        // The trail and the road below it are not exactly the same line.
        val double = mapOf(3 to listOf(0 to 0, 2000 to 0), 2 to listOf(500 to 0, 1000 to 4, 1500 to 0))
        assertEquals(0, find(double, route(0 to 0, 2000 to 0)).turns.size)
    }

    @Test
    fun announcesForksWithoutATurn() {
        val fork = mapOf(3 to listOf(0 to 0, 2000 to 0), 3 to listOf(1000 to 0, 1500 to 250))
        val turn = find(fork, route(0 to 0, 2000 to 0)).turns.single()
        assertEquals(0.0, turn.angle.toDouble(), 3.0)
        assertEquals(27.0, turn.others.single().toDouble(), 5.0)
        assertEquals(27.0, find(fork, route(0 to 0, 1000 to 0, 1500 to 250)).turns.single().angle.toDouble(), 5.0)
    }

    @Test
    fun followsAnInexactRoute() {
        val beside = route(0 to 9, 300 to -8, 600 to 10, 990 to 5, 1008 to 200, 995 to 400)
        assertEquals(90.0, find(mapOf(*crossing), beside).turns.single().angle.toDouble(), 5.0)
    }

    /** The route goes straight on where the map only has a path with a corner. */
    @Test
    fun saysNothingThatContradictsTheRoute() {
        val map = mapOf(3 to listOf(0 to 0, 1000 to 0, 1000 to 25, 2000 to 25), 3 to listOf(1000 to 0, 1000 to -400))
        assertEquals(0, find(map, route(0 to 12, 2000 to 12)).turns.size)
    }

    @Test
    fun knowsWhereTheMapHasNoPath() {
        val result = find(mapOf(*crossing), route(0 to 0, 1000 to 0, 1000 to 400, 2000 to 1400))
        assertEquals(1, result.turns.size)
        assertEquals(0.53, result.followed, 0.1)
        val nothing = find({ _, _ -> null }, route(0 to 0, 1000 to 0))
        assertEquals(0, nothing.turns.size)
        assertEquals(0.0, nothing.followed, 0.0)
    }

    @Test
    fun comesBackTheSameWay() {
        val turns = find(mapOf(*crossing), route(0 to 0, 1000 to 0, 1000 to 400, 1000 to 0, 0 to 0)).turns
        assertEquals(listOf(90, 180, -90), turns.map { Math.round(it.angle / 10.0).toInt() * 10 }.map { if (it == -180) 180 else it })
        assertEquals(listOf(1000.0, 1400.0, 1800.0), turns.map { Math.round(it.along / 50) * 50.0 })
    }

    @Test
    fun joinsCloseTurns() {
        // A road that is crossed 25 m beside, left and then right, and another turn far behind.
        fun map(shift: Int) = mapOf(
            3 to listOf(0 to 0, 1000 to 0), 2 to listOf(1000 to -500, 1000 to 500), 3 to listOf(1000 to -shift, 2000 to -shift),
            3 to listOf(1200 to -shift, 1200 to 500)
        )
        fun route(shift: Int) = route(0 to 0, 1000 to 0, 1000 to -shift, 1200 to -shift, 1200 to 300)
        val hints = find(map(25), route(25)).hints
        assertEquals(listOf(listOf(true, false), listOf(false)), hints.map { it.areLeft })
        assertEquals(1000.0, hints[0].along, 10.0)
        assertEquals(1025.0, hints[0].end, 5.0)
        assertEquals(75.0, hints[0].line.zipWithNext().sumOf { (a, b) -> Math.hypot(a.x - b.x, a.y - b.y) }, 5.0)
        assertEquals(2, hints[0].sides.size)
        assertEquals(listOf(true, false), find(map(12), route(12)).hints[0].areLeft)
        assertEquals(3, find(map(40), route(40)).hints.size)
        assertEquals(3, find(map(80), route(80)).hints.size)
    }

    @Test
    fun drawsHints() {
        fun picture(vararg line: Pair<Int, Int>) =
            HintPicture(Turns.Hint(0.0, 0.0, listOf(false), line.map { Turns.Point(it.first.toDouble(), it.second.toDouble()) }, emptyList())).line
        fun length(a: Turns.Point, b: Turns.Point) = Math.hypot(a.x - b.x, a.y - b.y)
        val step = picture(0 to 25, 0 to 0, -30 to 0, -30 to -25)
        assertTrue(step.all { Math.hypot(it.x, it.y) <= 115.1 })
        assertEquals(-30.0 / 25, (step[2].x - step[1].x) / (step[0].y - step[1].y), 0.1)
        assertEquals(step[2].x, step.last().x, 0.1)
        // There is room for the arrow, also with a small bend at the end or where one turns around.
        val bent = picture(0 to 25, 0 to 0, 20 to 0, 25 to 3)
        assertEquals(50.0, length(bent[bent.size - 2], bent.last()), 1.0)
        val back = picture(0 to 25, 0 to 0, 0 to 25)
        assertTrue(length(back.first(), back.last()) > 60)
        assertTrue(back.last().x > back.first().x)          // on the right, unless the route is a little to the left
        val left = picture(0 to 25, 0 to 0, -2 to 25)
        assertTrue(left.last().x < left.first().x && length(left.first(), left.last()) > 60)
    }

    /** What the watch app does, see Turns.mc. */
    private fun decode(bytes: ByteArray): Pair<List<Triple<Int, Int, Int>>, List<List<Int>>> {
        val data = ByteBuffer.wrap(bytes)
        assertEquals(3, data.get().toInt())
        val count = data.short.toInt()
        val points = mutableListOf(Triple(data.int, data.int, 0))
        while (points.size < count) {
            val (x, y, along) = points.last()
            points += Triple(x + data.short, y + data.short, along + (data.short.toInt() and 0xffff))
        }
        val turns = mutableListOf<List<Int>>()
        while (data.hasRemaining()) {
            val head = listOf(data.int, data.short.toInt()) + List(4) { data.get().toInt() }
            turns += head + List(2 * head[4] + 4 * head[5]) { data.get().toInt() }
        }
        return points to turns
    }

    @Test
    fun describesTheRouteForTheWatch() {
        val far = Route(null, listOf(listOf(place(0, 0), place(1000, 0), place(1000, 20_000)), listOf(place(9000, 20_000), place(9500, 20_000))))
        val line = listOf(Turns.Point(0.0, 25.0), Turns.Point(0.0, 0.0), Turns.Point(25.0, 0.0))
        val turn = Turns.Hint(1000.0, 1030.5, listOf(true, false, true), line, listOf(Turns.Side(line[1], Turns.Point(-20.0, 0.0))))
        val (points, turns) = decode(TurnGuide.encode(far, listOf(turn)))
        assertEquals(215_000.0, points.last().third.toDouble(), 1.0)
        val end = Tiles.project(9500 / 111320.0, 20_000 / 111320.0)
        assertEquals(end.x * 2048, points.last().first.toDouble(), 1.0)
        assertEquals(end.y * 2048, points.last().second.toDouble(), 1.0)
        assertTrue(points.zipWithNext().any { (a, b) -> a.third == b.third && a.second != b.second }) // the gap
        assertEquals(listOf(10_000, 305, 3, 5, 4, 1), turns.single().take(6))
        val (same, none) = decode(TurnGuide.encode(far, emptyList()))
        assertEquals(points, same)
        assertEquals(0, none.size)
        val middle = points[points.size / 2]
        assertEquals(middle.first xor middle.second xor points.last().third, TurnGuide.routeId(far))
    }

    @Test
    fun keepsLongRoutesSmall() {
        val wild = Route(null, listOf(List(20_000) { place(it * 10, if (it % 2 == 0) 0 else 40) }))
        val (points, _) = decode(TurnGuide.encode(wild, listOf(Turns.Hint(0.0, 0.0, listOf(false), listOf(Turns.Point(0.0, 0.0), Turns.Point(0.0, 9.0)), emptyList()))))
        assertTrue(points.size <= 1000)
        assertEquals(wild.lengthMetres * 10, points.last().third.toDouble(), 10.0)
    }

    @Test
    fun answersTheWatchInParts() {
        val request = Protocol.parseRequest(listOf("q", 4, 99, 6, 2600, 5130, 3000))!!
        assertEquals(3000, request.turnsFrom)
        assertNull(request.webError)
        assertNull(Protocol.parseRequest(listOf("q", 4, 99, 0, 2600, 5130, -104))!!.turnsFrom)
        val ended = Protocol.parseRequest(listOf("q", 4, 99, 5, -1, -1, 123456789))!!
        assertEquals(123456789, ended.endedRoute)
        assertNull(ended.turnsFrom)
        assertNull(ended.webError)
        assertNotEquals(Protocol.dataId(5), Protocol.dataId(5, WatchOptions(turns = false)))

        val encode = { bytes: ByteArray -> Base64.getEncoder().encodeToString(bytes) }
        val zigzag = Route(null, listOf(List(900) { place(it * 20, if (it % 2 == 0) 0 else 40) } + place(18_500, 0)))
        val map = mapOf(3 to List(900) { it * 20 to (if (it % 2 == 0) 0 else 40) }, 3 to listOf(400 to 0, 400 to -300))
        var search: (() -> Unit)? = null
        val guide = TurnGuide(map, { search = it })
        assertEquals(listOf("n", 99, -1, 0, ""), guide.message(99, zigzag, 1, 0, true, encode))
        search!!()
        var bytes = ByteArray(0)
        var total: Int
        do {
            val message = guide.message(99, zigzag, 1, bytes.size, true, encode)
            total = message[2] as Int
            assertEquals(bytes.size, message[3])
            bytes += Base64.getDecoder().decode(message[4] as String)
        } while (bytes.size < total)
        assertTrue(total > 3000)
        assertEquals(guide.result!!.hints.size, decode(bytes).second.size)
        // Without turns, the watch still needs the line to notice the destination.
        val line = Base64.getDecoder().decode(guide.message(99, zigzag, 1, 0, false, encode)[4] as String)
        assertTrue(line.contentEquals(bytes.copyOf(line.size)))
        assertTrue(TurnGuide.encode(zigzag, emptyList()).size < bytes.size)
        // Other maps may have other paths.
        assertEquals(-1, guide.message(99, zigzag, 2, 0, true, encode)[2])
        assertEquals(0, guide.message(99, null, 2, 0, true, encode)[2])
    }
}
