package com.garmin.android.apps.connectiq.sample.comm.view

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import kotlin.math.floor
import kotlin.math.sqrt

/** The part of the map a picture shows: its centre in tiles, and pixels per tile. */
class Area(val x: Double, val y: Double, val scaleX: Double, val scaleY: Double, val width: Int, val height: Int) {
    val left get() = x - width / 2 / scaleX
    val top get() = y - height / 2 / scaleY
    val right get() = x + width / 2 / scaleX
    val bottom get() = y + height / 2 / scaleY
}

/**
 * Draws tiles for the phone's screen, with the same symbols as Shapes.mc on the watch. The colours
 * are alike too, but made for a bright background that stays readable in the sun.
 */
class MapPainter(private val density: Float) {
    private class Symbol(val kind: Int, val x: Float, val y: Float)

    // The thin edge closes the gaps where an area goes on in the next tile.
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL_AND_STROKE }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val symbol = Paint(Paint.ANTI_ALIAS_FLAG).apply { setShadowLayer(1.5f * density, 0f, 0f, HALO) }

    private var pixelsPerMetre = 0f

    fun draw(canvas: Canvas, area: Area, details: Boolean, hidden: Set<Int>, tile: (Int, Int) -> ByteArray) {
        canvas.drawColor(BACKGROUND)
        val symbols = mutableListOf<Symbol>()
        val tiles = mutableListOf<Array<Path?>>()
        for (y in floor(area.top).toInt()..floor(area.bottom).toInt()) {
            for (x in floor(area.left).toInt()..floor(area.right).toInt()) {
                tiles += read(tile(x, y), x, y, area, details, hidden, symbols)
            }
        }
        pixelsPerMetre = (area.scaleY / TILE_METRES).toFloat()
        for (group in ORDER) {
            // First all edges, so that crossings stay open.
            for (edge in listOf(true, false)) for (kind in group) {
                if (edge && edgeColor(kind) == null) continue
                val paint = paintOf(kind, edge)
                for (paths in tiles) paths[kind]?.let { canvas.drawPath(it, paint) }
            }
        }
        // Once more above the planned route, so that it does not hide how difficult it is.
        for (kind in Tiles.HARD) for (paths in tiles) paths[kind]?.let { canvas.drawPath(it, paintOf(kind)) }
        for (s in symbols) drawSymbol(canvas, s)
    }

    /** Draws an example of a class in the middle of a [width] x [height] field, for the legend. */
    fun drawSample(canvas: Canvas, kind: Int, width: Float, height: Float) {
        when {
            kind >= Tiles.FIRST_POI -> drawSymbol(canvas, Symbol(kind, width / 2, height / 2))
            kind in Tiles.SOLID -> canvas.drawRect(0f, 0f, width, height, paintOf(kind))
            kind == OTHER_AREA -> {  // shares its entry with the fields
                canvas.drawRect(0f, 0f, width, height, paintOf(Tiles.FIELD))
                canvas.drawLine(0f, height - density, width, height - density, paintOf(kind, sample = true))
            }
            else -> for (edge in listOf(true, false)) if (!edge || edgeColor(kind) != null) {
                val inset = 4 * density
                canvas.drawLine(inset, height / 2, width - inset, height / 2, paintOf(kind, edge, sample = true))
            }
        }
    }

    private fun paintOf(kind: Int, edge: Boolean = false, sample: Boolean = false): Paint {
        val paint = if (kind in Tiles.SOLID) fill else line
        paint.color = if (edge) OPAQUE or edgeColor(kind)!! else color(kind)
        val metres = Tiles.ROAD_WIDTHS[kind]
        val shrink = if (sample) 1f else lineScale(kind, density / pixelsPerMetre)
        paint.strokeWidth = when {
            paint === fill -> 1f
            metres == null || sample -> width(kind) * density * shrink
            else -> maxOf(width(kind) * density * shrink / 3, metres * pixelsPerMetre)
        }
        if (edge) paint.strokeWidth += 2 * density * shrink
        return paint
    }

    /** One path for each class of lines and areas. */
    private fun read(
        data: ByteArray, tileX: Int, tileY: Int, area: Area,
        details: Boolean, hidden: Set<Int>, symbols: MutableList<Symbol>
    ): Array<Path?> {
        val paths = arrayOfNulls<Path>(CLASSES)
        val left = (tileX - area.left) * area.scaleX
        val top = (tileY - area.top) * area.scaleY
        Tiles.forEachShape(data) { kind, start, count ->
            if (Tiles.legendKind(kind) in hidden || !details && Tiles.isDetail(kind)) return@forEachShape
            fun x(i: Int) = (left + (data[start + 2 * i].toInt() and 255) * area.scaleX / Tiles.GRID).toFloat()
            fun y(i: Int) = (top + (data[start + 2 * i + 1].toInt() and 255) * area.scaleY / Tiles.GRID).toFloat()
            if (kind >= Tiles.FIRST_POI) {
                if (count > 0) symbols += Symbol(kind, x(0), y(0))
            } else if (kind in 1 until CLASSES && count > 1) {
                val path = paths[kind] ?: Path().also { paths[kind] = it }
                if (kind == Tiles.BUILDING) {
                    addBuilding(path, data, start, count, left, top, area)
                    return@forEachShape
                }
                path.moveTo(x(0), y(0))
                for (i in 1 until count) path.lineTo(x(i), y(i))
                if (kind in Tiles.SOLID) path.close()
            }
        }
        return paths
    }

    /** The first corner has two bytes for x and y each, the others are steps from the one before. */
    private fun addBuilding(path: Path, data: ByteArray, start: Int, count: Int, left: Double, top: Double, area: Area) {
        fun unsigned(i: Int) = data[start + i].toInt() and 255
        val stepX = area.scaleX / Tiles.GRID / Tiles.FINE
        val stepY = area.scaleY / Tiles.GRID / Tiles.FINE
        var x = unsigned(0) * 256 + unsigned(1)
        var y = unsigned(2) * 256 + unsigned(3)
        path.moveTo((left + x * stepX).toFloat(), (top + y * stepY).toFloat())
        for (i in 2 until count) {
            x += data[start + 2 * i]
            y += data[start + 2 * i + 1]
            path.lineTo((left + x * stepX).toFloat(), (top + y * stepY).toFloat())
        }
        path.close()
    }

    private fun drawSymbol(canvas: Canvas, s: Symbol) {
        fun rgb(color: Int) {
            symbol.color = color or OPAQUE
        }

        fun dot(radius: Float) = canvas.drawCircle(s.x, s.y, radius * density, symbol)
        fun box(left: Float, top: Float, right: Float, bottom: Float) = canvas.drawRect(
            s.x + left * density, s.y + top * density, s.x + right * density, s.y + bottom * density, symbol
        )

        fun stroke(x1: Float, y1: Float, x2: Float, y2: Float) = canvas.drawLine(
            s.x + x1 * density, s.y + y1 * density, s.x + x2 * density, s.y + y2 * density, symbol
        )

        fun triangle(top: Float, bottom: Float, half: Float) = canvas.drawPath(Path().apply {
            moveTo(s.x, s.y + top * density)
            lineTo(s.x + half * density, s.y + bottom * density)
            lineTo(s.x - half * density, s.y + bottom * density)
            close()
        }, symbol)

        symbol.style = Paint.Style.FILL
        symbol.strokeWidth = 1.5f * density
        when (s.kind) {
            64 -> { // peak, saddle
                rgb(0x303030)
                triangle(-6f, 5f, 6f)
            }
            65 -> { // hut, shelter
                rgb(0xE00000)
                triangle(-7f, 0f, 6.5f)
                box(-5f, 0f, 5f, 6f)
            }
            66 -> { // water source
                rgb(0x00A5C8)
                dot(4f)
            }
            67 -> { // viewpoint
                rgb(0xC98A00)
                stroke(-6f, 0f, 6f, 0f)
                stroke(0f, -6f, 0f, 6f)
                stroke(-4f, -4f, 4f, 4f)
                stroke(-4f, 4f, 4f, -4f)
            }
            68 -> { // guidepost
                rgb(0x303030)
                box(-4f, -4f, 4f, 4f)
                rgb(0xFFDD00)
                box(-3f, -3f, 3f, 3f)
            }
            69 -> { // camp site
                rgb(0x008A3C)
                triangle(-6f, 5f, 6f)
            }
            70 -> { // parking
                rgb(0x0055AA)
                box(-4.5f, -4.5f, 4.5f, 4.5f)
            }
            71 -> { // landmark
                rgb(0x303030)
                stroke(0f, -5.5f, 0f, 5.5f)
                stroke(-5.5f, 0f, 5.5f, 0f)
            }
            72 -> { // cave
                rgb(0x606060)
                symbol.style = Paint.Style.STROKE
                dot(4.5f)
            }
            73 -> { // bus or train stop
                rgb(0x008A3C)
                dot(5f)
                rgb(0xFFDD00)
                dot(3f)
            }
            else -> { // gate, stile and anything newer than this app
                rgb(0x707070)
                dot(2f)
            }
        }
    }

    companion object {
        private const val OPAQUE = 0xFF shl 24
        const val BACKGROUND = OPAQUE or 0xFAF8F2
        private const val HALO = OPAQUE or 0xFFFFFF

        private const val TILE_METRES = 556.6
        private const val CLASSES = 32
        private const val OTHER_AREA = 12

        /** Drawn first to last: areas, other surroundings, roads, ways, and the planned route on top. */
        private val ORDER = listOf(
            listOf(Tiles.FIELD, 11, 8, 12, 14, 15, 13, 21, 10, 7), listOf(23, 22, 5, 17, 18, 6, 19, 20), listOf(9, 16, 4, 3, 2),
            Tiles.HARD.toList(), listOf(1)
        )

        private fun edgeColor(kind: Int) = when (kind) {
            1 -> 0xFFFFFF
            5, 17, 18, 22 -> 0xA8A8A8
            6, 19, 20 -> 0xC9A300
            in Tiles.HARD -> 0xE00000
            else -> null
        }

        private fun color(kind: Int) = OPAQUE or when (kind) {
            1 -> 0xFF00AA     // planned route
            2 -> 0xF59000     // marked trail
            3 -> 0xE04A00     // path
            4 -> 0xA05A14     // track
            5, 17, 18, 22, 23 -> 0xFFFFFF // minor road
            6, 19, 20 -> 0xFFE27A     // major road
            7 -> 0x3D8FE0     // stream, river
            8 -> 0x8CC4F0     // lake
            9 -> 0x404040     // railway, lift
            10 -> 0xCC0000    // cliff
            11 -> 0xC8E4BA    // forest
            12 -> 0xBCCF9A    // other area
            Tiles.FIELD -> 0xEDF0C4 // field, meadow
            14 -> 0xC4C4C8    // building
            16 -> 0x8A3FC8    // cycle path
            21 -> 0xD9B0A8    // fence, hedge, wall
            Tiles.DIFFICULT -> 0xFFFFFF // path rated T3
            Tiles.ALPINE -> 0xFFE000    // T4
            Tiles.EXTREME, Tiles.FERRATA -> 0x000000
            else -> 0xB0A8B8  // power line, other
        }

        private const val FULL_WIDTH_METRES_PER_DP = 2f
        private const val MIN_ROUTE_SCALE = 0.6f

        /**
         * How much thinner lines without a real width get when zoomed out. They shrink slower than the map,
         * so that they stay visible, and the planned route always stands out.
         */
        internal fun lineScale(kind: Int, metresPerDp: Float): Float {
            val scale = sqrt(FULL_WIDTH_METRES_PER_DP / metresPerDp).coerceAtMost(1f)
            return if (kind == Tiles.ROUTE) maxOf(scale, MIN_ROUTE_SCALE) else scale
        }

        /** In dp, before [lineScale]. */
        private fun width(kind: Int) = when (kind) {
            1 -> 4.5f
            5, 6, 17, 18, 19, 20 -> 4.5f // at least a third of it
            2 -> 2.4f
            22 -> 3f
            3, 4 -> 1.8f
            in Tiles.HARD -> 1.8f
            9, 16 -> 1.5f
            else -> 1.1f
        }
    }
}
