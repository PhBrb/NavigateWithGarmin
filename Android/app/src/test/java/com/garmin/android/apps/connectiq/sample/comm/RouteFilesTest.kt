package com.garmin.android.apps.connectiq.sample.comm

import com.garmin.android.apps.connectiq.sample.comm.route.RouteFiles
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RouteFilesTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private lateinit var old: File
    private var selected: String? = null

    @Before
    fun prepare() {
        old = File(temporary.root, "route.gpx")
    }

    private fun open() = RouteFiles(File(temporary.root, "routes"), old, { selected }, { selected = it })

    private fun gpx(name: String?, lat: Double) = "<gpx><trk>" + (if (name == null) "" else "<name>$name</name>") +
        "<trkseg><trkpt lat=\"$lat\" lon=\"10\"/><trkpt lat=\"${lat + 0.01}\" lon=\"10\"/></trkseg></trk></gpx>"

    private fun RouteFiles.add(file: String, name: String?, lat: Double) = add(file) { gpx(name, lat).byteInputStream() }

    @Test
    fun `every added route stays and the last one is selected`() {
        val files = open()
        files.add("a.gpx", "Hill", 51.0)
        files.add("a.gpx", null, 52.0)
        assertEquals(setOf("a.gpx" to "Hill", "a (2).gpx" to "a (2)"), files.list().map { it.fileName to it.name }.toSet())
        assertEquals("a (2).gpx", selected)
        assertEquals(52.0, files.route!!.lines[0][0].lat, 0.0)
        assertEquals(1113.2, files.list()[0].lengthMetres, 1.0)
    }

    @Test
    fun `selecting changes the route, and none is possible`() {
        val files = open()
        files.add("a.gpx", "A", 51.0)
        files.add("b.gpx", "B", 52.0)
        files.list()
        val stamp = files.stamp
        files.select("a.gpx")
        files.list()
        assertEquals("A", files.route!!.name)
        assertNotEquals(stamp, files.stamp)
        val route = files.route
        files.list()
        assertSame(route, files.route) // the progress on it would be lost otherwise
        files.select(null)
        assertEquals(2, files.list().size)
        assertNull(files.route)
        assertEquals(0L, files.stamp)
        assertNull(open().also { it.list() }.route)
    }

    @Test
    fun `removing the selected route selects no other`() {
        val files = open()
        files.add("a.gpx", "A", 51.0)
        files.add("b.gpx", "B", 52.0)
        files.remove("b.gpx")
        assertEquals(listOf("A"), files.list().map { it.name })
        assertNull(files.route)
        files.select("a.gpx")
        files.add("c.gpx", "C", 53.0)
        files.select("a.gpx")
        files.remove("c.gpx")
        files.list()
        assertEquals("A", files.route!!.name)
    }

    @Test
    fun `the same file again is only selected`() {
        val files = open()
        files.add("a.gpx", "A", 51.0)
        files.add("b.gpx", "B", 52.0)
        files.add("copy.gpx", "A", 51.0)
        assertEquals(2, files.list().size)
        assertEquals("A", files.route!!.name)
    }

    @Test
    fun `the route of an earlier version stays selected`() {
        old.writeText(gpx("Old", 51.0))
        assertEquals(listOf("Old"), open().list().map { it.name })
        assertTrue(!old.exists())
        val files = open()
        files.list()
        assertEquals("Old", files.route!!.name)
    }

    @Test
    fun `a file without a path changes nothing`() {
        val files = open()
        files.add("a.gpx", "A", 51.0)
        assertThrows(Exception::class.java) { files.add("b.gpx") { "<gpx/>".byteInputStream() } }
        assertThrows(Exception::class.java) { files.add("../c.gpx") { "no".byteInputStream() } }
        assertEquals(listOf("A"), files.list().map { it.name })
        assertEquals("A", files.route!!.name)
        files.add("../../d.gpx", "D", 52.0)
        assertTrue(!selected!!.contains("/"))
    }
}
