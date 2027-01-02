package com.garmin.android.apps.connectiq.sample.comm.map

import org.json.JSONObject
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** Reads tiles from a .nwgmap file. Only the index and a few blocks are held in memory. */
class MapFile(private val channel: FileChannel, private val owner: Closeable = channel) : Closeable {
    private class Block(val offset: Long, val packedSize: Int, val rawSize: Int)

    val info: JSONObject

    /** Whether the map knows difficult paths and via ferratas. Older ones show them like any other path. */
    val isRated: Boolean

    /** Whether fields and meadows are areas to be filled. Older maps only have their outlines. */
    val hasFields: Boolean
    private val index = HashMap<Long, Block>()
    private val cache = object : LinkedHashMap<Long, Map<Int, ByteArray>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Long, Map<Int, ByteArray>>) = size > CACHED_BLOCKS
    }

    init {
        val start = read(0, MAGIC_SIZE + 4)
        val magic = ByteArray(MAGIC_SIZE) { start[it] }
        if (MAGICS.none { it.contentEquals(magic) }) throw IOException("Not a map file, or made by an older version")
        hasFields = MAGIC.contentEquals(magic)
        isRated = hasFields || VERSION_6.contentEquals(magic)
        val headerSize = start.getInt(MAGIC_SIZE)
        var position = MAGIC_SIZE + 4L
        info = JSONObject(String(read(position, headerSize).array(), Charsets.UTF_8))
        position += headerSize
        val count = read(position, 4).getInt(0)
        val entries = read(position + 4, Math.multiplyExact(count, ENTRY_SIZE))
        repeat(count) {
            val x = entries.short.toInt() and 0xffff
            val y = entries.short.toInt() and 0xffff
            index[Tiles.key(x, y)] = Block(entries.long, entries.int, entries.int)
        }
    }

    /** The shapes of a tile, or null if the map has nothing there. */
    @Synchronized
    fun tile(x: Int, y: Int): ByteArray? {
        val key = Tiles.key(x / BLOCK, y / BLOCK)
        val block = index[key] ?: return null
        val tiles = cache.getOrPut(key) { load(block) }
        return tiles[(y % BLOCK) * BLOCK + x % BLOCK]
    }

    private fun load(block: Block): Map<Int, ByteArray> {
        if (block.rawSize !in 2..MAX_READ) throw IOException("Damaged map file")
        val raw = ByteArray(block.rawSize)
        val inflater = Inflater()
        try {
            inflater.setInput(read(block.offset, block.packedSize).array())
            var filled = 0
            while (filled < raw.size) {
                val n = inflater.inflate(raw, filled, raw.size - filled)
                if (n == 0) throw IOException("Damaged map file")
                filled += n
            }
        } catch (e: DataFormatException) {
            throw IOException("Damaged map file", e)
        } finally {
            inflater.end()
        }
        val buffer = ByteBuffer.wrap(raw)
        val count = buffer.short.toInt() and 0xffff
        var body = 2 + 5 * count
        val tiles = HashMap<Int, ByteArray>(count * 2)
        repeat(count) {
            val local = buffer.get().toInt() and 255
            val size = buffer.int
            if (size < 0 || body + size > raw.size) throw IOException("Damaged map file")
            tiles[local] = raw.copyOfRange(body, body + size)
            body += size
        }
        return tiles
    }

    private fun read(position: Long, size: Int): ByteBuffer {
        if (size !in 0..MAX_READ) throw IOException("Damaged map file")
        val buffer = ByteBuffer.allocate(size)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) throw EOFException("Map file is cut off")
        }
        buffer.flip()
        return buffer
    }

    override fun close() = owner.close()

    companion object {
        private const val MAGIC_SIZE = 8

        val MAGIC = "NWGMAP7\n".toByteArray()
        private val VERSION_6 = "NWGMAP6\n".toByteArray()

        /** Versions 5 to 7 only added classes. */
        private val MAGICS = listOf(MAGIC, VERSION_6, "NWGMAP5\n".toByteArray(), "NWGMAP4\n".toByteArray())
        const val ENTRY_SIZE = 20
        const val BLOCK = 16
        private const val CACHED_BLOCKS = 12     // as many as the map screen shows when zoomed out
        private const val MAX_READ = 64 shl 20
    }
}
