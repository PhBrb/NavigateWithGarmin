package com.garmin.android.apps.connectiq.sample.comm.link

import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * How the watch draws the map. The watch app knows only lines, areas, symbols and texts and gets everything
 * else from here, so a new look or a new class needs no new watch app. docs/FORMATS.md describes the bytes.
 */
object WatchStyles {
    /** A class for texts on the map: the first point is the place, the other bytes are UTF-8. */
    const val LABEL = 100

    /** No class of shapes: the watch marks where its compass sees north. The symbol is for older watch apps. */
    const val COMPASS_NORTH = 120

    // Made when needed, for any options. Several threads ask for them.
    private val tables = ConcurrentHashMap<Pair<Boolean, WatchOptions>, ByteArray>()

    /** The table as the watch reads it. Older watch apps only know widths in pixels, not [inMetres]. */
    fun bytes(inMetres: Boolean = true, options: WatchOptions = WatchOptions()): ByteArray =
        tables.getOrPut(inMetres to options) { StyleTable(inMetres, options).bytes }
}

private const val LINE = 0
private const val AREA = 1
private const val SYMBOL = 2
private const val TEXT = 3
private const val FINE = 4 // added to AREA: corners like those of buildings
private const val METRES = 8 // added to LINE: the width is in units of 0.1 m
private const val UPRIGHT = 16 // added to SYMBOL: does not turn with the map, which costs time for each picture

private const val POLYGON = 0
private const val STROKE = 1
private const val DISC = 2
private const val CIRCLE = 3

// Each layer costs the watch another walk over its shapes, so there are only a few.
private const val FIELDS = 0
private const val FORESTS = 1
private const val SURROUNDINGS = 2
private const val ROADS = 3
private const val WAYS = 4
private const val EDGE = 5
private const val TOP = 6
private const val LAYERS = 7

private class StyleTable(private val inMetres: Boolean, private val options: WatchOptions) {
    private val out = ByteArrayOutputStream()
    private val styles = mutableListOf<ByteArray>()

    val bytes: ByteArray

    init {
        line(1, EDGE, 0x000000, 10)         // planned route, with a dark edge
        line(1, TOP, 0xFF00AA, 6)
        line(2, WAYS, 0xFFAA00, 3)          // marked trail
        line(3, WAYS, 0xFF5500)             // path
        line(4, WAYS, 0xAA5500)             // track
        hard(Tiles.DIFFICULT, 0xFFFFFF)     // path rated T3
        hard(Tiles.ALPINE, 0xFFFF00)        // T4
        hard(Tiles.EXTREME, 0x000000)       // T5, T6
        hard(Tiles.FERRATA, 0x000000)
        for (kind in listOf(5, 17, 18, 22)) road(kind, 0x787878)    // minor road
        area(23, ROADS, 0x787878)           // square
        for (kind in listOf(6, 19, 20)) road(kind, 0x9C8430)        // major road
        line(7, SURROUNDINGS, 0x55AAFF)     // stream, river
        area(8, SURROUNDINGS, 0x0055AA)     // lake
        line(9, ROADS, 0xB8B8D0)            // railway, lift
        line(10, SURROUNDINGS, 0xAA0000)    // cliff
        area(11, FORESTS, 0x003C14)         // forest
        area(Tiles.FIELD, FIELDS, 0x2C2C00) // field, meadow
        line(12, SURROUNDINGS, 0x2E5000)    // other area
        line(13, SURROUNDINGS, 0x505068)    // power line
        area(14, SURROUNDINGS, 0x3C3C3C)    // building
        line(15, SURROUNDINGS, 0x505068)    // other
        line(21, SURROUNDINGS, 0x5A2020, 1) // fence, hedge, wall
        line(16, WAYS, 0xAA55FF)            // cycle path
        upright(64, triangle(0xFFFFFF, -8, 6, 8))                                                // peak, saddle
        upright(65, triangle(0xFF0000, -9, -1, 8), box(0xFF0000, 6, -1, 7))                      // hut, shelter
        symbol(66, disc(0x00FFFF, 5))                                                           // water source
        symbol(67, stroke(0xFFFF55, 2, -7, 0, 7, 0), stroke(0xFFFF55, 2, 0, -7, 0, 7),
            stroke(0xFFFF55, 2, -5, -5, 5, 5), stroke(0xFFFF55, 2, -5, 5, 5, -5))               // viewpoint
        symbol(68, box(0xFFFF55, 4, -4, 4))                                                     // guidepost
        symbol(69, triangle(0x00AA55, -7, 6, 8))                                                // camp site
        symbol(70, box(0x0055AA, 6, -6, 6))                                                     // parking
        symbol(71, stroke(0xFFFFFF, 3, 0, -6, 0, 6), stroke(0xFFFFFF, 3, -6, 0, 6, 0))         // landmark
        symbol(72, part(CIRCLE, 0xAAAAAA, 2, 0, 0, 6, 0))                                       // cave
        symbol(73, disc(0x00A03C, 7), disc(0xFFDD00, 4))                                        // bus or train stop
        symbol(74, disc(0xAAAAAA, 3))                                                           // gate, stile
        if (options.compassNorth) symbol(WatchStyles.COMPASS_NORTH, part(CIRCLE, 0x00FFFF, 4, 0, 0, 13, 0))
        add(WatchStyles.LABEL, TOP, TEXT, 0xFFFFFF, 0, emptyList())

        out.write(1)            // version of this table
        out.write(LAYERS)
        color(out, 0x000000)    // background
        // Seconds after which the watch asks for news, even if it has all tiles. The answer brings the position.
        // It is also how the phone notices that the app is gone, see SilenceTimer.
        short(if (options.source != PositionSource.WATCH) 4 else if (options.notifyClosed) 30 else 60)
        out.write(1)            // zoom level at the start
        out.write(4)
        zoom(60, 50, 0)
        zoom(120, 100, 0)
        zoom(250, 200, 1)
        zoom(500, 500, 1)
        out.write(styles.size)
        styles.forEach(out::write)
        out.write(options.source.ordinal)
        out.write(if (options.ignoreCompass) 1 else 0) // older watch apps do not read this far
        bytes = out.toByteArray()
    }

    /** The level says how much a tile holds: 0 for everything, 1 without the details. */
    private fun zoom(centimetresPerPixel: Int, scaleBarMetres: Int, level: Int) {
        short(centimetresPerPixel)
        short(scaleBarMetres)
        out.write(level)
    }

    private fun short(value: Int) {
        out.write(value shr 8)
        out.write(value)
    }

    private fun color(to: ByteArrayOutputStream, value: Int) {
        to.write(value shr 16)
        to.write(value shr 8)
        to.write(value)
    }

    private fun line(kind: Int, layer: Int, color: Int, width: Int = 2) = add(kind, layer, LINE, color, width, emptyList())

    /** Red edges. The [middle] is drawn after the planned route, so that it is seen there too. */
    private fun hard(kind: Int, middle: Int) {
        line(kind, WAYS, 0xFF0000, 6)
        line(kind, TOP, middle, 2)
    }

    private fun road(kind: Int, color: Int) {
        val width = Tiles.ROAD_WIDTHS.getValue(kind)
        if (inMetres) add(kind, ROADS, LINE + METRES, color, 10 * width, emptyList())
        else line(kind, ROADS, color, 2 + width / 7)
    }

    private fun area(kind: Int, layer: Int, color: Int) =
        add(kind, layer, if (kind == Tiles.BUILDING) AREA + FINE else AREA, color, 0, emptyList())

    private fun upright(kind: Int, vararg parts: ByteArray) = add(kind, TOP, SYMBOL + UPRIGHT, 0, 0, parts.toList())
    private fun symbol(kind: Int, vararg parts: ByteArray) = add(kind, TOP, SYMBOL, 0, 0, parts.toList())

    private fun add(kind: Int, layer: Int, type: Int, color: Int, width: Int, parts: List<ByteArray>) {
        if (Tiles.legendKind(kind) in options.hidden) return
        styles += ByteArrayOutputStream().apply {
            write(kind)
            write(layer)
            write(type)
            write(if (Tiles.isDetail(kind)) 0 else 255) // the highest level that shows it
            color(this, color)
            write(width)
            write(parts.size)
            parts.forEach(::write)
        }.toByteArray()
    }

    private fun part(shape: Int, color: Int, width: Int, vararg points: Int) = ByteArrayOutputStream().apply {
        write(shape)
        color(this, color)
        write(width)
        write(points.size / 2)
        points.forEach(::write)
    }.toByteArray()

    private fun stroke(color: Int, width: Int, vararg points: Int) = part(STROKE, color, width, *points)
    private fun disc(color: Int, radius: Int) = part(DISC, color, 0, 0, 0, radius, 0)
    private fun triangle(color: Int, top: Int, bottom: Int, half: Int) =
        part(POLYGON, color, 0, 0, top, half, bottom, -half, bottom)

    private fun box(color: Int, half: Int, top: Int, bottom: Int) =
        part(POLYGON, color, 0, -half, top, half, top, half, bottom, -half, bottom)
}
