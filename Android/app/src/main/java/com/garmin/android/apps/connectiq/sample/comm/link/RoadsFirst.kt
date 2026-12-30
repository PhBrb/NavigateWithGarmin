package com.garmin.android.apps.connectiq.sample.comm.link

import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import kotlin.math.floor

/**
 * Sends the route, roads and paths of the four tiles around the position before everything else in them.
 * It costs an extra answer and draws these tiles twice, so it only pays off for messages, which are slow.
 *
 * This needs no help from the watch: a tile with a higher level than it asked for is drawn, but still counts
 * as missing, so the watch asks for the whole tile next. Can be used on any thread.
 */
class RoadsFirst {
    /** Tiles the watch has got something of. Forgetting or keeping too many only changes the order. */
    private val sent = mutableSetOf<Long>()

    /** Call when the watch starts from nothing. */
    @Synchronized
    fun clear() = sent.clear()

    /**
     * The tiles to send with only their roads and paths, or none if the whole tiles are due.
     * [whole] returns what a tile holds otherwise, [limit] is what fits in a message.
     */
    @Synchronized
    fun choose(request: Protocol.Request, limit: Int, whole: (Int, Int) -> ByteArray): List<Triple<Int, Int, ByteArray>> {
        val around = around(request.position ?: return emptyList())
        val new = request.tiles.filter { it in around && Tiles.key(it.first, it.second) !in sent }
        val tiles = new.map { (x, y) -> Triple(x, y, whole(x, y)) }
        // A single message brings all of them anyway.
        if (tiles.sumOf { it.third.size } <= limit) return emptyList()
        val chosen = mutableListOf<Triple<Int, Int, ByteArray>>()
        var used = 0
        for ((x, y, shapes) in tiles) {
            val roads = Tiles.roads(shapes)
            if (used > 0 && used + roads.size > limit) break
            sent += Tiles.key(x, y)
            if (roads.isEmpty()) continue
            used += roads.size
            chosen += Triple(x, y, roads)
        }
        return chosen
    }

    @Synchronized
    fun onSent(x: Int, y: Int) {
        if (sent.size > MAX_REMEMBERED) sent.clear()
        sent += Tiles.key(x, y)
    }

    private fun around(position: Tiles.Point): Set<Pair<Int, Int>> {
        val x = floor(position.x - 0.5).toInt()
        val y = floor(position.y - 0.5).toInt()
        return setOf(x to y, x + 1 to y, x to y + 1, x + 1 to y + 1)
    }

    companion object {
        /** Above all levels the watch asks for. */
        const val LEVEL = 9
        private const val MAX_REMEMBERED = 5000
    }
}
