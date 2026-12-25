package com.garmin.android.apps.connectiq.sample.comm

import com.garmin.android.apps.connectiq.sample.comm.link.LoadLog
import com.garmin.android.apps.connectiq.sample.comm.link.LocalServer
import com.garmin.android.apps.connectiq.sample.comm.link.Protocol
import com.garmin.android.apps.connectiq.sample.comm.link.RoadsFirst
import com.garmin.android.apps.connectiq.sample.comm.link.PositionSource
import com.garmin.android.apps.connectiq.sample.comm.link.WatchOptions
import com.garmin.android.apps.connectiq.sample.comm.link.WatchStyles
import com.garmin.android.apps.connectiq.sample.comm.map.MapFile
import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import com.garmin.android.apps.connectiq.sample.comm.route.Route
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.Base64

class MapAndRouteTest {
    // Written by: python3 tools/tests/test_prepare_map.py --write-sample
    private val sample = File(javaClass.getResource("/hill.nwgmap")!!.toURI())
    private val home = Tiles.project(51.801, 10.601).let { it.x.toInt() to it.y.toInt() }

    private fun open(file: File) = MapFile(FileInputStream(file).channel)

    private fun kinds(tile: ByteArray): List<Int> {
        val kinds = mutableListOf<Int>()
        var pos = 0
        while (pos < tile.size) {
            kinds += tile[pos].toInt()
            pos += 2 + 2 * (tile[pos + 1].toInt() and 255)
        }
        return kinds
    }

    private fun gpx(body: String) = Route.parse("<?xml version=\"1.0\"?><gpx>$body</gpx>".byteInputStream())

    @Test
    fun readsMapsWrittenByTheScript() {
        open(sample).use { map ->
            assertEquals("hill", map.info.getString("name"))
            val tile = map.tile(home.first, home.second)!!
            assertTrue(kinds(tile).containsAll(listOf(64, 68, 3, 14)))
            assertNotNull(map.tile(home.first + 2, home.second))
            assertNull(map.tile(home.first + 3, home.second))
            assertNull(map.tile(5, 5))
        }
    }

    @Test
    fun refusesOtherAndDamagedFiles() {
        val file = File.createTempFile("map", null)
        file.writeText("something else entirely")
        assertThrows(IOException::class.java) { open(file) }
        file.writeBytes(sample.readBytes().copyOf(sample.length().toInt() - 20))
        open(file).use { map ->
            assertThrows(IOException::class.java) { map.tile(home.first, home.second) }
        }
        file.delete()
    }

    @Test
    fun zoomedOutTilesLeaveOutBuildings() {
        open(sample).use { map ->
            val tile = map.tile(home.first, home.second)!!
            assertEquals(listOf(64, 3), kinds(Tiles.select(tile, false, 4000)))
            assertArrayEquals(tile, Tiles.select(tile, true, 4000))
            assertEquals(kinds(tile) - 14, kinds(Tiles.select(tile, true, 4000, buildings = false)))
            assertEquals(1, kinds(Tiles.select(tile, true, 7)).size)
        }
    }

    @Test
    fun routeCrossesTilesWithoutGaps() {
        val route = gpx(
            """<trk><name>Hill</name><trkseg><trkpt lat="51.801" lon="10.601"/>
               <trkpt lat="51.801" lon="10.614"/></trkseg></trk>"""
        )
        assertEquals("Hill", route.name)
        assertEquals(895.0, route.lengthMetres, 5.0)
        val left = route.tile(home.first, home.second)!!
        val right = route.tile(home.first + 1, home.second)!!
        assertEquals(255, left[4].toInt() and 255)
        assertEquals(0, right[2].toInt())
        assertEquals(left[5], right[3])
        assertNull(route.tile(home.first, home.second + 1))
    }

    @Test
    fun separateSegmentsAreNotJoined() {
        val route = gpx(
            """<trk><trkseg><trkpt lat="51.801" lon="10.601"/><trkpt lat="51.802" lon="10.601"/></trkseg>
               <trkseg><trkpt lat="51.803" lon="10.604"/><trkpt lat="51.804" lon="10.604"/></trkseg></trk>"""
        )
        assertEquals(listOf(1, 1), kinds(route.tile(home.first, home.second)!!))
    }

    @Test
    fun plannedRoutesWorkAndEmptyFilesDoNot() {
        assertEquals(1, gpx("""<rte><rtept lat="1" lon="1"/><rtept lat="2" lon="2"/></rte>""").lines.size)
        assertThrows(IllegalArgumentException::class.java) { gpx("<wpt lat=\"1\" lon=\"1\"/>") }
    }

    @Test
    fun answersRequests() {
        val request = Protocol.parseRequest(listOf(listOf("q", 2, 99, 0, 2560, 5248, 10, 20, 11, 20, 12, 20)))!!
        assertEquals(listOf(10 to 20, 11 to 20, 12 to 20), request.tiles)
        assertEquals(Tiles.Point(10.0, 20.5), request.position)
        val line = byteArrayOf(3, 2, 0, 0, 9, 9)
        val big = (1..400).fold(ByteArray(0)) { all, _ -> all + line }
        val encode = { b: ByteArray -> Base64.getEncoder().encodeToString(b) }

        val small = Protocol.answer(99, request, { _, _ -> line }, encode)
        assertEquals(listOf("t", 99, 0, 10, 20, "AwIAAAkJ"), small.take(6))
        assertEquals(3 + 3 * 3, small.size)

        val large = Protocol.answer(99, request, { _, _ -> big }, encode)
        assertEquals("one tile per message when they are large", 3 + 3, large.size)
        val empty = Protocol.answer(99, request, { _, _ -> ByteArray(0) }, encode)
        assertEquals("", empty[5])
    }

    @Test
    fun sendsRoadsOfTheTilesAroundFirst() {
        val path = byteArrayOf(3, 2, 0, 0, 9, 9)
        val forest = byteArrayOf(11, 3, 0, 0, 9, 9, 0, 9)
        val tile = (1..150).fold(path) { all, _ -> all + forest }
        val encode = { b: ByteArray -> Base64.getEncoder().encodeToString(b) }
        // In the north-west of tile 10, 20, so the tiles around are 9 and 10, 19 and 20.
        val request = Protocol.parseRequest(listOf("q", 4, 99, 0, 2600, 5130, 10, 20, 9, 20, 10, 19, 9, 19, 11, 20))!!
        val roadsFirst = RoadsFirst()
        val ask = { Protocol.answer(99, request, { _, _ -> tile }, encode, roadsFirst = roadsFirst) }

        val first = ask()
        assertEquals(listOf("t", 99, RoadsFirst.LEVEL, 10, 20, encode(path)), first.take(6))
        assertEquals("only the four tiles around", 3 + 4 * 3, first.size)
        assertEquals(listOf("t", 99, 0, 10, 20, encode(tile)), ask().take(6))

        roadsFirst.clear()
        assertEquals(first, ask())
        roadsFirst.clear()
        val small = Protocol.answer(99, request, { _, _ -> path + forest }, encode, roadsFirst = roadsFirst)
        assertEquals("small tiles fit in one message", 0, small[2])
    }

    @Test
    fun measuresLoading() {
        var now = 0L
        val log = LoadLog({ now }, { 0L })
        val request = { tiles: List<Int> -> Protocol.parseRequest(listOf("q", 4, 99, 0, 2600, 5130) + tiles + -300)!! }
        fun load(tiles: List<Int>, sent: Int, prepare: Long, transfer: Long) {
            val entry = log.onRequest(request(tiles), byMessage = false, "screen on")
            now += prepare
            log.onAnswer(entry, listOf<Any>("t", 99, 0) + (1..sent).flatMap { listOf(10, 20, "x".repeat(992)) })
            now += transfer
        }
        assertNull(log.summary())
        load(listOf(10, 20, 11, 20, 12, 20), sent = 1, prepare = 10, transfer = 1000)
        assertNull("news are not measured", log.onRequest(request(emptyList()), byMessage = false, ""))
        load(listOf(11, 20, 12, 20), sent = 1, prepare = 20, transfer = 3000)
        load(listOf(12, 20), sent = 1, prepare = 30, transfer = 50_000) // now the watch has everything
        load(listOf(13, 20, 14, 20), sent = 1, prepare = 40, transfer = 100_000) // too long, the watch app was closed
        load(listOf(14, 20), sent = 1, prepare = 50, transfer = 0)

        val summary = log.summary()!!
        assertEquals(2, summary.answers)
        assertEquals(3000L, summary.slowestMs)
        assertEquals(500, summary.bytesPerSecond, 10)
        val text = log.text()
        assertEquals(1 + 5, text.lines().size)
        assertTrue(text.lines()[2].endsWith("web,tiles,0,2,1,1006,20,,3000,yes,-300,screen on"))
    }

    private fun assertEquals(expected: Int, actual: Int, delta: Int) = assertEquals(expected.toDouble(), actual.toDouble(), delta.toDouble())

    @Test
    fun watchGetsTheStylesFirst() {
        val encode = { b: ByteArray -> Base64.getEncoder().encodeToString(b) }
        val request = Protocol.parseRequest(listOf("q", 3, 0, 0, -1, -1, 10, 20))!!
        val answer = Protocol.answer(99, request, { _, _ -> ByteArray(0) }, encode)
        assertEquals(listOf("s", 99, encode(WatchStyles.bytes())), answer)
        checkStyles(WatchStyles.bytes(), inMetres = true)

        val older = Protocol.parseRequest(listOf("q", 2, 0, 0, -1, -1, 10, 20))!!
        assertEquals(listOf("s", 99, encode(WatchStyles.bytes(inMetres = false))), Protocol.answer(99, older, { _, _ -> ByteArray(0) }, encode))
        checkStyles(WatchStyles.bytes(inMetres = false), inMetres = false)
    }

    @Test
    fun compassNorthIsAStyleOfItsOwn() {
        val kind = WatchStyles.COMPASS_NORTH
        val without = checkStyles(WatchStyles.bytes(), inMetres = true)
        assertEquals(without + kind, checkStyles(WatchStyles.bytes(options = WatchOptions(compassNorth = true)), inMetres = true, extra = kind))
        assertNotEquals("the watch has to ask for the styles", Protocol.dataId(7, WatchOptions(compassNorth = true)), Protocol.dataId(7))
    }

    /** Walks through the table like the watch does. */
    private fun checkStyles(table: ByteArray, inMetres: Boolean, extra: Int? = null): Set<Int> {
        val bytes = table.map { it.toInt() and 255 }
        assertEquals(1, bytes[0])
        var pos = 9 + 5 * bytes[8]
        val kinds = mutableListOf<Int>()
        repeat(bytes[pos++]) {
            kinds += bytes[pos]
            assertTrue(bytes[pos + 1] < bytes[1])
            assertEquals(inMetres && bytes[pos] in Tiles.ROAD_WIDTHS, bytes[pos + 2] and 8 != 0)
            val parts = bytes[pos + 8]
            pos += 9
            repeat(parts) { pos += 6 + 2 * bytes[pos + 5] }
        }
        assertEquals("the position source comes last", bytes.size, pos + 1)
        assertEquals(((1..23) + (64..74) + WatchStyles.LABEL + listOfNotNull(extra)).toSet(), kinds.toSet())
        return kinds.toSet()
    }

    @Test
    fun olderWatchAppGetsNoStylesAndNoBuildings() {
        val request = Protocol.parseRequest(listOf("q", 1, 0, 1, 10, 20))!!
        val tile = byteArrayOf(14, 3, 0, 0, 0, 0, 1, 1, 3, 2, 0, 0, 9, 9)
        val answer = Protocol.answer(99, request, { _, _ -> tile }, { Base64.getEncoder().encodeToString(it) })
        assertEquals(listOf("t", 99, 1, 10, 20, "AwIAAAkJ"), answer)
    }

    @Test
    fun onlyNewWatchAppsUseThePhonePosition() {
        val phone = WatchOptions(PositionSource.PHONE)
        val encode = { b: ByteArray -> Base64.getEncoder().encodeToString(b) }
        fun styles(version: Int) =
            Protocol.answer(99, Protocol.parseRequest(listOf("q", version, 0, 0, -1, -1))!!, { _, _ -> ByteArray(0) }, encode, phone)[2]
        assertEquals(encode(WatchStyles.bytes(options = phone)), styles(4))
        assertEquals(encode(WatchStyles.bytes()), styles(3))
        assertEquals(1, WatchStyles.bytes(options = phone).last().toInt())
        assertEquals(listOf("p", 1, 2), Protocol.positionMessage(listOf(1, 2)))

        LocalServer(0, { if (Protocol.canUsePhonePosition(it)) listOf(518010000, 106010000, 5, 12, -1, 3) else null }) { listOf("t", 99, 0) }.use { server ->
            fun body(q: String) = URL("http://127.0.0.1:${server.port}/tiles?q=$q").openConnection(java.net.Proxy.NO_PROXY)
                .getInputStream().bufferedReader().readText()
            assertEquals("[518010000,106010000,5,12,-1,3]", JSONObject(body("4,99,0,-1,-1")).getJSONArray("p").toString())
            assertFalse(JSONObject(body("3,99,0,-1,-1")).has("p"))
        }
    }

    @Test
    fun answersWebRequests() {
        LocalServer(0) { Protocol.answer(99, it, { _, _ -> byteArrayOf(3, 2, 0, 0, 9, 9) }, Base64.getEncoder()::encodeToString) }.use { server ->
            fun open(path: String) =
                URL("http://127.0.0.1:${server.port}$path").openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection

            for (comma in listOf(",", "%2C")) {
                val reply = open("/tiles?q=" + listOf(1, 7, 1, 10, 20).joinToString(comma))
                val body = reply.inputStream.readBytes()
                assertEquals(body.size, reply.contentLength)
                assertEquals("""["t",99,1,10,20,"AwIAAAkJ"]""", JSONObject(String(body)).getJSONArray("m").toString())
            }
            for (bad in listOf("/", "/tiles", "/tiles?q=1,7", "/tiles?q=1,7,1,x,2")) {
                assertEquals(400, open(bad).responseCode)
            }
            Socket("127.0.0.1", server.port).use {
                it.getOutputStream().write("GET /tiles?q=1,7,1,10,20 HTTP/1.1\r\nHost: evil.example\r\n\r\n".toByteArray())
                assertTrue(it.getInputStream().bufferedReader().readLine().contains("400"))
            }
        }
    }

    @Test
    fun requestWithoutTilesIsValid() {
        assertNull(Protocol.parseRequest(listOf("q", 2, 7, 1, -1, -1))!!.position)
        assertEquals(1, Protocol.parseRequest(listOf("q", 1, 7, 1))!!.version)
        assertEquals(0, Protocol.parseRequest(listOf("q", 1, 7, 1))!!.tiles.size)
    }

    @Test
    fun ignoresMalformedMessages() {
        for (bad in listOf(null, emptyList<Any>(), listOf("x"), listOf("q", 1, 7), listOf("q", 5, 7, 1, 1, 1), listOf("q", 2, 7, 1),
            listOf("q", 1, 7, 1, "a", 1), listOf("q", 1, 7, 1, -5, 1))) {
            assertNull(Protocol.parseRequest(bad))
        }
    }

    @Test
    fun logsHowTheWatchAppEnded() {
        val log = LoadLog({ 0L }, { 10_000_000L })
        val request = Protocol.parseRequest(listOf("q", 4, 0, 0, -1, -1))!!
        fun report(vararg run: Int) = log.onRequest(request.copy(lastRun = run.toList()), false, "screen on")
        report(2, 1500, 60, 3, 0)
        assertTrue(log.lastRun()!!.matches(Regex("Watch app closed by the watch at ..:.. after 25 min, screen off, compass on")))
        report(1, 65, 60, 0, 2)
        assertTrue(log.lastRun()!!.endsWith("after 1 min, swipes ignored: 2"))
        report(0, 0, 60, 0, 0)
        assertTrue(log.lastRun()!!.contains("crashed"))
        assertEquals(3, log.text().lines().indexOfFirst { it.startsWith("time,") })
    }
}
