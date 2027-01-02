package com.garmin.android.apps.connectiq.sample.comm.link

import com.garmin.android.apps.connectiq.sample.comm.map.Tiles

/** The messages between phone and watch, described in docs/FORMATS.md. */
object Protocol {
    /**
     * Version 1 of the watch app has its own styles and cannot read the buildings, so it gets none.
     * Version 2 cannot draw lines whose width is given in metres. Version 3 cannot use the phone's position.
     */
    private const val VERSION = 4
    private const val MAX_TILES = 16

    /** Tile bytes per message. A message always carries at least one tile. */
    private const val MESSAGE_BYTES = 3000
    private const val TILE_BYTES = 4000

    /** Instead of a level, tells which route is finished. */
    private const val ENDED_LEVEL = 5

    /** Instead of a level, asks for the turns of the route. */
    private const val TURNS_LEVEL = 6

    /** Instead of a level, asks for the way back to the route. */
    private const val WAY_LEVEL = 7

    /** Instead of a level, asks for the lines of the info page. */
    private const val INFO_LEVEL = 8

    /**
     * [level] 0 asks for everything. [position] is where the watch is, in tiles, once it knows.
     * [webError] is why the last web request of the watch failed, a code of Toybox.Communications.
     */
    data class Request(
        val version: Int,
        val dataId: Int,
        val level: Int,
        val position: Tiles.Point?,
        val tiles: List<Pair<Int, Int>>,
        val webError: Int? = null,
        /** The person is closing the watch app. */
        val goodbye: Boolean = false,
        /** Goes with [lastRun]: seconds since the last pulse or -1, and since the screen went on or off, GPS quality, battery, memory in kB, seconds in the background. */
        val runDetails: List<Int>? = null,
        /** How the watch app ended before: how, seconds it ran, seconds since then, flags, swipes to the right. */
        val lastRun: List<Int>? = null,
        /** Goes with [lastRun]: what the watch app did and noticed right before, the newest first. */
        val lastSteps: List<String>? = null,
        val speedCm: Int? = null,
        /** What the person has chosen about the way back, see [WayGuide.onAnswer]. */
        val wayAnswer: Int? = null,
        /** Asks for the turns of the route from this byte on, see [TurnGuide.message]. */
        val turnsFrom: Int? = null,
        /** The route whose destination the watch has reached, see [TurnGuide.routeId]. */
        val endedRoute: Int? = null
    ) {
        val wantsInfo get() = level == INFO_LEVEL && tiles.isEmpty()

        /** Metres per second while walking, comes with [wantsInfo]. */
        val speed get() = speedCm?.takeIf { it > 0 }?.let { it / 100.0 }
    }

    /** The message that the watch app sends before the person closes it. Web requests carry b=1 instead. */
    fun isGoodbye(message: List<*>?) = ((message?.singleOrNull() as? List<*>) ?: message) == listOf("b")

    /**
     * Understands a message from the watch, or returns null if it is not a valid request.
     * A request without tiles only asks whether the data is still current.
     */
    fun parseRequest(message: List<*>?): Request? {
        // The SDK wraps the transmitted array in another list.
        val fields = (message?.singleOrNull() as? List<*>) ?: message ?: return null
        if (fields.size < 4 || fields[0] != "q") return null
        val numbers = fields.drop(1).map { (it as? Number)?.toInt() ?: return null }
        val version = numbers[0]
        val header = if (version == 1) 3 else 5
        if (version !in 1..VERSION || numbers.size < header) return null
        val tiles = numbers.drop(header).chunked(2).filter { it.size == 2 }.map { it[0] to it[1] }
        if (tiles.any { (x, y) -> x !in 0 until 360 * Tiles.PER_DEGREE || y !in 0 until 180 * Tiles.PER_DEGREE }) return null
        val level = if (version == 1) 1 - numbers[2] else numbers[2]
        val position = if (version == 1 || numbers[3] < 0) null else Tiles.Point(numbers[3] / 256.0, numbers[4] / 256.0)
        // Tiles come in pairs. A single value after them is the error, or what goes with one of the special levels.
        val extra = numbers.last().takeIf { (numbers.size - header) % 2 == 1 }
        return Request(version, numbers[1], level, position, tiles.take(MAX_TILES), extra.takeIf { level !in ENDED_LEVEL..INFO_LEVEL },
            speedCm = extra.takeIf { level == INFO_LEVEL }, wayAnswer = extra.takeIf { level == WAY_LEVEL && tiles.isEmpty() },
            turnsFrom = extra.takeIf { level == TURNS_LEVEL && tiles.isEmpty() },
            endedRoute = extra.takeIf { level == ENDED_LEVEL && tiles.isEmpty() })
    }

    /** Joins the state of route and maps with the styles, so that the watch notices when any of them changes. */
    fun dataId(libraryId: Int, options: WatchOptions = WatchOptions()) =
        ((31 * libraryId + WatchStyles.bytes(options = options).contentHashCode() + (if (options.turns) 0 else 1)) and 0x3fffffff).coerceAtLeast(1)

    /** The styles if the watch does not have the current data yet, otherwise the tiles. */
    fun answer(
        dataId: Int,
        request: Request,
        tile: (Int, Int) -> ByteArray,
        encode: (ByteArray) -> String,
        options: WatchOptions = WatchOptions(),
        roadsFirst: RoadsFirst? = null
    ): List<Any> = if (request.version > 1 && request.dataId != dataId) {
        roadsFirst?.clear()
        val usable = if (canUsePhonePosition(request)) options else options.copy(source = PositionSource.WATCH)
        listOf("s", dataId, encode(WatchStyles.bytes(inMetres = request.version > 2, usable)))
    } else {
        tilesMessage(dataId, request, tile, encode, roadsFirst, options.hidden)
    }

    /**
     * Answers with as many of the requested tiles as fit. The watch asks again for the rest.
     * [tile] returns the shapes of a tile, [encode] is Base64.
     */
    private fun tilesMessage(
        dataId: Int,
        request: Request,
        tile: (Int, Int) -> ByteArray,
        encode: (ByteArray) -> String,
        roadsFirst: RoadsFirst?,
        hidden: Set<Int>
    ): List<Any> {
        val whole = { x: Int, y: Int ->
            Tiles.select(tile(x, y), request.level == 0, TILE_BYTES, request.version > 1, hidden)
        }
        val roads = roadsFirst?.takeIf { request.version > 1 }?.choose(request, MESSAGE_BYTES, whole).orEmpty()
        if (roads.isNotEmpty()) {
            return listOf<Any>("t", dataId, RoadsFirst.LEVEL) + roads.flatMap { (x, y, shapes) -> listOf(x, y, encode(shapes)) }
        }
        val message = mutableListOf<Any>("t", dataId, if (request.version == 1) 1 - request.level else request.level)
        var used = 0
        for ((x, y) in request.tiles) {
            val shapes = whole(x, y)
            if (used > 0 && used + shapes.size > MESSAGE_BYTES) break
            used += shapes.size
            message += x
            message += y
            message += encode(shapes)
            roadsFirst?.onSent(x, y)
        }
        return message
    }

    fun canUsePhonePosition(request: Request) = request.version > 3

    /** Brings the position to a watch that asks by message. In answers to web requests it has a place of its own. */
    fun positionMessage(fields: List<Int>): List<Any> = listOf("p") + fields

    /** The lines of the info page, names and values in turn. */
    fun infoMessage(dataId: Int, lines: List<String>): List<Any> = listOf<Any>("i", dataId) + lines

    /** Confirms that the phone knows about the finished route. */
    fun endedMessage(dataId: Int): List<Any> = listOf("e", dataId)

    /** Tells the watch which data the phone has, so that it drops tiles of an older route or map. */
    fun dataMessage(dataId: Int): List<Any> = listOf("r", dataId)
}
