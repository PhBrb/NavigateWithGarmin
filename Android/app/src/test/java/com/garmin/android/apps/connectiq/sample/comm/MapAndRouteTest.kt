package com.garmin.android.apps.connectiq.sample.comm

import com.garmin.android.apps.connectiq.sample.comm.link.InfoPage
import com.garmin.android.apps.connectiq.sample.comm.link.LoadLog
import com.garmin.android.apps.connectiq.sample.comm.link.LocalServer
import com.garmin.android.apps.connectiq.sample.comm.link.PositionSource
import com.garmin.android.apps.connectiq.sample.comm.link.Protocol
import com.garmin.android.apps.connectiq.sample.comm.link.RoadsFirst
import com.garmin.android.apps.connectiq.sample.comm.link.Sunset
import com.garmin.android.apps.connectiq.sample.comm.link.WatchOptions
import com.garmin.android.apps.connectiq.sample.comm.link.WatchStyles
import com.garmin.android.apps.connectiq.sample.comm.map.MapFile
import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import com.garmin.android.apps.connectiq.sample.comm.route.Route
import com.garmin.android.apps.connectiq.sample.comm.route.RouteProgress
import com.garmin.android.apps.connectiq.sample.comm.view.MapPainter
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.util.Base64
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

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
    fun opensOlderMapsAndKnowsThatTheyLackRatings() {
        val file = File.createTempFile("map", null)
        for ((version, isRated) in listOf('4' to false, '5' to false, '6' to true)) {
            file.writeBytes(sample.readBytes().also { it[6] = version.code.toByte() })
            open(file).use {
                assertEquals(isRated, it.isRated)
                assertNotNull(it.tile(home.first, home.second))
            }
        }
        file.delete()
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

    @Test
    fun whatTheLegendHidesDisappearsOnTheWatch() {
        val hidden = WatchOptions(hidden = setOf(5, 12, 70))
        val gone = setOf(5, 17, 18, 22, 23, 12, 28, 70)
        assertEquals(checkStyles(WatchStyles.bytes(), true) - gone, checkStyles(WatchStyles.bytes(options = hidden), true, without = gone))
        assertNotEquals("the watch has to load its map again", Protocol.dataId(7, hidden), Protocol.dataId(7))
        val tile = byteArrayOf(3, 2, 0, 0, 9, 9, 70, 1, 4, 4, 17, 2, 0, 0, 9, 9, 28, 3, 0, 0, 9, 0, 9, 9, 64, 1, 5, 5)
        val request = Protocol.parseRequest(listOf("q", 4, 99, 0, -1, -1, 10, 20))!!
        val answer = Protocol.answer(99, request, { _, _ -> tile }, { it.joinToString() }, hidden)
        assertEquals(listOf("t", 99, 0, 10, 20, "3, 2, 0, 0, 9, 9, 64, 1, 5, 5"), answer)
    }

    /** Walks through the table like the watch does. */
    private fun checkStyles(table: ByteArray, inMetres: Boolean, extra: Int? = null, without: Set<Int> = emptySet()): Set<Int> {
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
        assertEquals("the position source and the flags come last", bytes.size, pos + 2)
        assertEquals(((1..28) + (64..74) + WatchStyles.LABEL + listOfNotNull(extra)).toSet() - without, kinds.toSet())
        return kinds.toSet()
    }

    @Test
    fun `there are styles for all options`() {
        val both = listOf(false, true)
        for (source in PositionSource.values()) for (north in both) for (roads in both) for (reopen in both) {
            val options = WatchOptions(source, north, roads, reopen)
            Protocol.dataId(1, options)
            for (inMetres in both) assertTrue(WatchStyles.bytes(inMetres, options).isNotEmpty())
        }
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
        assertEquals(1, WatchStyles.bytes(options = phone).let { it[it.size - 2] }.toInt())
        assertEquals(listOf(0, 1), listOf(false, true).map { WatchStyles.bytes(options = WatchOptions(ignoreCompass = it)).last().toInt() })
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
        var saved = emptyList<String>()
        val log = LoadLog({ 0L }, { 10_000_000L }, saveRuns = { saved = it })
        val request = Protocol.parseRequest(listOf("q", 4, 0, 0, -1, -1))!!
        fun report(vararg run: Int) = log.onRequest(request.copy(lastRun = run.toList()), false, "screen on")
        report(2, 1500, 60, 3, 0)
        assertTrue(log.lastRun()!!.matches(Regex("Watch app: told to stop on \\d+ [A-Z][a-z]+ ..:.. after 25 min, screen off, compass on")))
        report(2, 1500, 60, 1 + 8 + 8 * 64 + (3 shl 24), 0)
        assertTrue(log.lastRun()!!.endsWith("after 25 min, screen off, switched off: GPS of the watch + pulse, recorded as indoor walking"))
        report(1, 65, 60, 0, 2)
        assertTrue(log.lastRun()!!.endsWith("after 1 min, swipes to the right: 2"))
        report(0, 0, 60, 0, 0)
        assertTrue(log.lastRun()!!.contains("nothing noted after that"))
        log.onRequest(request.copy(lastRun = listOf(0, 1300, 90, 1, 0), runDetails = listOf(45, 200, 4, 61, 310)), false, "screen on")
        assertTrue(log.lastRun()!!.endsWith("after 21 min, no end noted, screen off, last pulse 45 s before, screen changed 200 s before, " +
            "GPS quality 4 of 4, battery 61 %, memory 310 kB"))
        log.onRequest(request.copy(lastRun = listOf(2, 200, 90, 1, 0), runDetails = listOf(75, 190, 4, 61, 310, 70, 236)), false, "screen on")
        assertTrue(log.lastRun()!!.contains(" after 2 min, told to stop 70 s later, screen off when checked at the stop, last pulse 5 s before, screen changed 120 s before"))
        assertTrue(log.lastRun()!!.endsWith("memory 310 kB, watch app 2.36"))
        assertEquals(6, log.text().lines().indexOfFirst { it.startsWith("time,") })
        assertEquals(6, saved.size)
        val steps = listOf("App stopped, 0.0 s before", "Calculating, 0.3 s before, took 12 ms")
        log.onRequest(request.copy(lastRun = listOf(2, 60, 90, 0, 0), lastSteps = steps), false, "screen on")
        assertTrue(log.lastRun()!!.endsWith(". Last steps, the newest first, with the time before the last note: App stopped, 0.0 s before; Calculating, 0.3 s before, took 12 ms"))
        assertEquals(saved.last(), LoadLog({ 0L }, savedRuns = saved).lastRun())
        log.clear()
        assertTrue(saved.isEmpty())
    }

    /** A walk along these places, in metres north and east, with the distance left after each. */
    private fun walk(progress: RouteProgress, vararg places: Pair<Int, Int>) = places.map { (north, east) ->
        progress.onPosition(north / 111320.0, east / 111320.0)
        progress.left!!.roundToInt()
    }

    private fun routeOf(vararg places: Pair<Int, Int>) =
        Route(null, listOf(places.map { (north, east) -> Route.LatLon(north / 111320.0, east / 111320.0) }))

    @Test
    fun knowsTheWayBackFromTheWayOut() {
        val progress = RouteProgress(routeOf(0 to 0, 1000 to 0, 0 to 0))
        assertEquals(listOf(2000, 1500, 1050, 1000, 900, 500, 0), walk(progress, 0 to 5, 500 to 5, 950 to 5, 1000 to 0, 900 to 5, 500 to 5, 0 to 0))
    }

    @Test
    fun noticesAStartOnTheWayBack() {
        val route = routeOf(0 to 0, 1000 to 0, 0 to 0)
        assertEquals(listOf(1400, 1430, 550, 200, 0), walk(RouteProgress(route), 600 to 5, 570 to 5, 550 to 5, 200 to 5, 0 to 0))
        // The same for somebody who turns back early, and out again.
        val progress = RouteProgress(route)
        assertEquals(listOf(2000, 1400, 550, 500, 1450, 1400), walk(progress, 0 to 0, 600 to 5, 550 to 5, 500 to 5, 550 to 5, 600 to 5))
        // Without a way back on the same path, one really walks backwards, and later forward again.
        val oneWay = RouteProgress(routeOf(0 to 0, 1000 to 0, 1000 to 300, 0 to 300))
        assertEquals(listOf(2300, 1700, 1800, 2100, 2000, 1700), walk(oneWay, 0 to 0, 600 to 0, 500 to 0, 200 to 0, 300 to 0, 600 to 0))
    }

    @Test
    fun startsALoopAtItsStartAndEndsItAtItsEnd() {
        val loop = routeOf(0 to 0, 1000 to 0, 1000 to 1000, 0 to 1000, 0 to 0)
        val progress = RouteProgress(loop)
        assertEquals(listOf(3995, 3000, 2000, 1000, 100, 0), walk(progress, 5 to 0, 1000 to 0, 1000 to 1000, 0 to 1000, 0 to 100, 0 to 0))
        assertEquals(listOf(480), walk(RouteProgress(loop, 3500.0), 0 to 480))
    }

    @Test
    fun findsAShortcutToALaterPartOfTheRoute() {
        val progress = RouteProgress(routeOf(0 to 0, 3000 to 0, 3000 to 400, 0 to 400))
        assertEquals(listOf(6400, 5900, 500), walk(progress, 0 to 0, 500 to 0, 500 to 400))
    }

    @Test
    fun answersAWatchThatShowsTheInfoPage() {
        val request = Protocol.parseRequest(listOf("q", 4, 99, 8, 2600, 5130, 140))!!
        assertTrue(request.wantsInfo)
        assertEquals(1.4, request.speed!!, 0.001)
        assertNull(request.webError)
        assertFalse(Protocol.parseRequest(listOf("q", 4, 99, 0, 2600, 5130))!!.wantsInfo)
        assertEquals(listOf("i", 99, "To finish", "5 km"), Protocol.infoMessage(99, listOf("To finish", "5 km")))
        assertEquals(listOf("0 m", "640 m", "990 m"), listOf(4.0, 642.0, 994.0).map(InfoPage::metres))
        assertEquals(listOf("200 of 640 m", "640 m of 11 km"), listOf(InfoPage.ofTotal(200.0, 640.0), InfoPage.ofTotal(640.0, 11_000.0).replace(Regex("[.,]0"), "")))
    }

    /** Compared with published times: Berlin 21 June 2024 21:33, 21 December 2024 15:54; Quito 20 March 2024 18:25. */
    @Test
    fun knowsWhenTheSunSets() {
        fun minutesOff(lat: Double, lon: Double, noonUtc: Long, sunsetUtc: Long) =
            abs(Sunset.of(noonUtc * 1000, lat, lon)!! / 1000 - sunsetUtc) / 60
        assertTrue(minutesOff(52.52, 13.405, 1718967600, 1718998380) <= 2)
        assertTrue(minutesOff(52.52, 13.405, 1734778800, 1734792840) <= 2)
        assertTrue(minutesOff(-0.18, -78.47, 1710954000, 1710977100) <= 2)
        assertNull(Sunset.of(1718967600000, 69.65, 18.96))
    }

    @Test
    fun linesGetThinnerWhenZoomedOut() {
        val path = 3
        assertEquals(1f, MapPainter.lineScale(path, 0.3f), 0f)
        assertEquals(1f, MapPainter.lineScale(path, 2f), 0f)
        assertEquals(0.5f, MapPainter.lineScale(path, 8f), 0.001f)
        assertTrue(MapPainter.lineScale(path, 16f) < MapPainter.lineScale(path, 8f))
        assertTrue(MapPainter.lineScale(Tiles.ROUTE, 16f) > MapPainter.lineScale(path, 16f))
    }
}
