package com.garmin.android.apps.connectiq.sample.comm

import com.garmin.android.apps.connectiq.sample.comm.make.Areas
import com.garmin.android.apps.connectiq.sample.comm.make.Downloads
import com.garmin.android.apps.connectiq.sample.comm.make.Extract
import com.garmin.android.apps.connectiq.sample.comm.make.MapMaker
import com.garmin.android.apps.connectiq.sample.comm.make.OsmFile
import com.garmin.android.apps.connectiq.sample.comm.make.UnusableFile
import com.garmin.android.apps.connectiq.sample.comm.map.MapFile
import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

class MakeMapTest {
    private val folder: File = Files.createTempDirectory("make").toFile()

    // Written by: python3 tools/tests/test_prepare_map.py --write-sample
    private val extract = resource("/town.osm.pbf")
    private val expected = resource("/town.nwgmap")

    private fun resource(name: String) = File(javaClass.getResource(name)!!.toURI())

    @After
    fun cleanUp() {
        folder.deleteRecursively()
    }

    private fun make(source: File, area: MapMaker.Area? = null, threads: Int = 3, isCancelled: () -> Boolean = { false }): File? {
        val target = File(folder, "made.nwgmap")
        val work = File(folder, "work")
        val made = FileInputStream(source).use {
            MapMaker(it.channel, target, work, "town", area, threads, isCancelled).run()
        }
        assertEquals("temporary files are left", 0, work.list()!!.size)
        return target.takeIf { made }
    }

    private fun tiles(file: File): Map<Pair<Int, Int>, List<Byte>> = MapFile(FileInputStream(file).channel).use { map ->
        val box = map.info.getJSONArray("bbox")
        val northWest = Tiles.project(box.getDouble(3), box.getDouble(0))
        val southEast = Tiles.project(box.getDouble(1), box.getDouble(2))
        val found = HashMap<Pair<Int, Int>, List<Byte>>()
        for (x in northWest.x.toInt() - 1..southEast.x.toInt() + 1) for (y in northWest.y.toInt() - 1..southEast.y.toInt() + 1) {
            map.tile(x, y)?.let { found[x to y] = it.toList() }
        }
        assertEquals(map.info.getInt("tiles"), found.size)
        found
    }

    @Test
    fun makesTheSameMapAsTheScript() {
        val want = tiles(expected)
        assertTrue(want.size > 50)
        for (threads in listOf(1, 4)) {
            val got = tiles(make(extract, threads = threads)!!)
            assertEquals(want.keys, got.keys)
            for ((place, tile) in want) assertEquals("tile $place", tile, got[place])
        }
    }

    @Test
    fun areaIsCutOutOfTheExtract() {
        val area = MapMaker.Area(5.012, 47.012, 5.023, 47.018)
        val want = tiles(expected).filterKeys { (x, y) -> x in 37002..37004 && y in 8596..8597 }
        val got = tiles(make(extract, area)!!)
        assertEquals(want.keys, got.keys)
        assertEquals(6, got.size)
        // The town is small, so all of it is near enough to decide about the roads.
        for ((place, tile) in want) assertEquals("tile $place", tile.size.toDouble(), got.getValue(place).size.toDouble(), tile.size * 0.02)
        assertNull(make(extract, MapMaker.Area(8.0, 40.0, 8.1, 40.1)))
    }

    @Test
    fun refusesOtherFilesAndStopsWhenAsked() {
        val other = File(folder, "other").apply { writeText("this is not a map at all, only text") }
        assertThrows(UnusableFile::class.java) { make(other) }
        val broken = File(folder, "broken").apply { writeBytes(extract.readBytes().copyOf(extract.length().toInt() - 9)) }
        assertThrows(UnusableFile::class.java) { make(broken) }
        assertThrows(CancellationException::class.java) { make(extract, isCancelled = { true }) }
    }

    @Test
    fun findsTheSmallestExtractAround() {
        val cities = Extract.parseBbbike(
            "# City : Real Name : ...\n#:::::::::\nBasel:::de:CH:eu:7.25 47.24 8.09 47.83:348791::\nbroken\nX::::::1 2:::\n"
        )
        assertEquals(listOf("https://download.bbbike.org/osm/bbbike/Basel/Basel.osm.pbf"), cities.map { it.url })
        fun square(name: String, from: Int, to: Int) =
            """{"type":"Feature","properties":{"name":"$name","urls":{"pbf":"https://example.org/$name.osm.pbf"}},"geometry":
               {"type":"MultiPolygon","coordinates":[[[[$from,$from],[$to,$from],[$to,$to],[$from,$to],[$from,$from]]]]}}"""
        val regions = Extract.parseGeofabrik(
            """{"type":"FeatureCollection","features":[${square("Big [}", 0, 60)},${square("Small \\\"", 7, 48)},
               {"type":"Feature","properties":{"name":"nothing"},"geometry":null}]}"""
        )
        assertEquals(listOf("Big [}", "Small \""), regions.map { it.name })
        val area = Areas.around(47.5, 7.6, 20.0)
        val found = Extract.candidates(cities + regions, area)
        assertEquals(listOf("Basel", "Small \"", "Big [}"), found.map { it.name })
        assertEquals(1.0, found[0].coverage(area), 0.0)
        assertEquals(0.5, found[0].coverage(Areas.around(47.83, 7.6, 20.0)), 0.05)
        assertTrue(Extract.candidates(cities, Areas.around(50.0, 7.6, 20.0)).isEmpty())
    }

    @Test
    fun areasHaveTheChosenSize() {
        val area = Areas.around(60.0, 10.0, 30.0)
        assertEquals(30.0, Areas.widthKm(area), 0.01)
        assertEquals(30.0, Areas.heightKm(area), 0.01)
        assertEquals(6.0, Areas.widthKm(Areas.around(listOf(47.0 to 5.0, 47.1 to 5.0), 3.0)), 0.01)
        assertEquals(48.0 to -7.5, Areas.parseCoordinates(" 48.0, -7.5 "))
        assertNull(Areas.parseCoordinates("Basel 2"))
        assertNull(Areas.parseCoordinates("89, 7"))
        assertEquals("A-B c", Areas.fileName("../A/B c. ".removePrefix("../")))
    }

    /** An .osm.pbf with nothing but a header, for 7 to 8 degrees east and 47 to 48 north. */
    private fun headerOnly(): ByteArray {
        fun varint(v: Long): ByteArray = if (v in 0..127) byteArrayOf(v.toByte()) else byteArrayOf((v and 127 or 128).toByte()) + varint(v ushr 7)
        fun number(field: Int, v: Long) = varint(field * 8L) + varint(v)
        fun bytes(field: Int, v: ByteArray) = varint(field * 8L + 2) + varint(v.size.toLong()) + v
        val box = listOf(7L, 8L, 48L, 47L).mapIndexed { i, degrees -> number(i + 1, degrees * 2_000_000_000) }.reduce { a, b -> a + b }
        val body = bytes(1, bytes(1, box) + number(32, 1700000000))
        val head = bytes(1, "OSMHeader".toByteArray()) + number(3, body.size.toLong())
        return byteArrayOf(0, 0, 0, head.size.toByte()) + head + body
    }

    @Test
    fun findsTheFilesOnThePhone() {
        val target = File(folder, "d").apply { mkdirs() }
        fun add(name: String, content: ByteArray, days: Int = 0) = File(target, name).apply {
            writeBytes(content)
            setLastModified(System.currentTimeMillis() - days * 24 * 3600_000L)
        }
        add("download.bbbike.org_osm_bbbike_Basel_Basel.osm.pbf", headerOnly())
        add("download.geofabrik.de_europe_some-region-latest.osm.pbf", headerOnly(), days = 29)
        val old = add("download.geofabrik.de_europe_old-latest.osm.pbf", headerOnly(), days = 31)
        add("download.geofabrik.de_europe_broken-latest.osm.pbf", "no such thing".toByteArray())
        add("download.geofabrik.de_europe_half-latest.osm.pbf.part", headerOnly())
        val list = add("download.geofabrik.de_index-v1.json", "list".toByteArray(), days = 99)
        val downloads = Downloads(target, "test", 1)
        val known = Extract.parseBbbike("Basel:::de:CH:eu:7.25 47.24 8.09 47.83:348791::\n")
        val found = OsmFile.downloaded(downloads, known).associateBy { it.extract.name }
        assertEquals(setOf("Basel", "some-region"), found.keys)
        assertEquals("https://download.bbbike.org/osm/bbbike/Basel/Basel.osm.pbf", found["Basel"]!!.extract.url)
        assertTrue(found["some-region"]!!.extract.url.startsWith("file:"))
        assertEquals(1700000000L, found["Basel"]!!.date)
        assertEquals(1.0, found["some-region"]!!.coverage(Areas.around(47.5, 7.5, 20.0))!!, 0.0)
        assertEquals(0.0, found["some-region"]!!.coverage(Areas.around(50.0, 7.5, 20.0))!!, 0.0)
        assertFalse("kept for long enough", old.exists())
        assertTrue(list.exists())
        assertEquals("list", downloads.savedText("https://download.geofabrik.de/index-v1.json"))
        val town = FileInputStream(extract).use { OsmFile.read(it.channel, "town.osm.pbf", "content://town", known) }
        assertEquals("town", town.extract.name)
        assertNull("the file does not tell its area", town.coverage(Areas.around(47.0, 5.0, 10.0)))
        assertThrows(UnusableFile::class.java) { FileInputStream(list).use { OsmFile.read(it.channel, "x", "", known) } }
    }

    /** Answers like a server that supports ranges, but hangs up after [limit] bytes. */
    private class Server(val content: ByteArray, val limit: Int, var tag: String = "\"1\"") : AutoCloseable {
        private val socket = ServerSocket(0)
        val url = "http://127.0.0.1:${socket.localPort}/a/b.osm.pbf"
        val ranges = mutableListOf<String?>()

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) try {
                    socket.accept().use(::answer)
                } catch (e: java.io.IOException) {
                    // the test is over, or the client has hung up
                }
            }
        }

        private fun answer(client: java.net.Socket) {
            val lines = generateSequence(client.getInputStream().bufferedReader()::readLine).takeWhile { it.isNotEmpty() }.toList()
            fun header(name: String) = lines.firstOrNull { it.startsWith("$name: ") }?.substringAfter(": ")
            val range = header("Range")
            ranges += range
            val from = if (range != null && header("If-Range") == tag) range.removePrefix("bytes=").removeSuffix("-").toInt() else 0
            val status = if (from > 0) "206 Partial Content" else "200 OK"
            val head = "HTTP/1.1 $status\r\nETag: $tag\r\nContent-Length: ${content.size - from}\r\nConnection: close\r\n\r\n"
            client.getOutputStream().apply {
                write(head.toByteArray())
                if (!lines[0].startsWith("HEAD")) write(content, from, minOf(limit, content.size - from))
                flush()
            }
        }

        override fun close() = socket.close()
    }

    @Test
    fun downloadGoesOnAfterTheConnectionBreaks() {
        val content = ByteArray(250_000) { (it * 7 / 3).toByte() }
        Server(content, 100_000).use { server ->
            val downloads = Downloads(File(folder, "d"), "test", 1)
            assertEquals(250_000L, downloads.remoteSize(server.url))
            var last = 0L
            val file = downloads.fetch(server.url, { false }) { done, size ->
                assertEquals(250_000L, size)
                assertTrue(done > last)
                last = done
            }
            assertArrayEquals(content, file.readBytes())
            assertEquals(listOf(null, null, "bytes=100000-", "bytes=200000-"), server.ranges)
            downloads.fetch(server.url, { false }) { _, _ -> }     // the copy is used
            assertEquals(4, server.ranges.size)
            assertEquals(250_000L, downloads.usedBytes())
            downloads.delete(server.url)
            assertEquals(0L, downloads.usedBytes())
            downloads.clear()
            assertNull(downloads.existing(server.url))
        }
    }

    @Test
    fun partsOfTwoVersionsAreNotMixed() {
        val content = ByteArray(150_000) { (it * 5 / 3).toByte() }
        Server(content, 200_000).use { server ->
            val target = File(folder, "d")
            val downloads = Downloads(target, "test", 1)
            assertThrows(CancellationException::class.java) {
                var stop = false
                downloads.fetch(server.url, { stop }) { _, _ -> stop = true }
            }
            assertFalse(target.list()!!.isEmpty())
            server.tag = "\"2\""
            assertArrayEquals(content, downloads.fetch(server.url, { false }) { _, _ -> }.readBytes())
        }
    }
}
