package com.garmin.android.apps.connectiq.sample.comm.make

import com.garmin.android.apps.connectiq.sample.comm.map.MapFile
import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/** The tiles that belong to a map, including the last ones. */
internal class TileLimits(val west: Int, val north: Int, val east: Int, val south: Int)

/** Shapes made by one thread, waiting for their turn in the [ShapeStore]. */
internal class Shapes(private val limits: TileLimits?) {
    val bytes = Bytes()
    val keys = LongList()
    val ends = LongList()

    fun add(tileX: Int, tileY: Int, kind: Int, encode: (Bytes) -> Unit) {
        if (limits != null && (tileX < limits.west || tileX > limits.east || tileY < limits.north || tileY > limits.south)) return
        val before = bytes.size
        encode(bytes)
        if (bytes.size == before) return
        keys.add(ShapeStore.key(tileX, tileY, kind))
        ends.add(bytes.size.toLong())
    }
}

/**
 * Collects the shapes of all tiles in a temporary file and sorts them at the end. The memory only holds
 * one number for the place and one for the order of each shape.
 */
internal class ShapeStore(folder: File) : Closeable {
    private val file = TempFile(File(folder, "shapes"))
    private val keys = LongList(1024)
    private val ends = LongList(1024)

    fun add(shapes: Shapes) {
        if (keys.size + shapes.keys.size > 1 shl ORDER_BITS) throw UnusableFile("The area is too big")
        val before = file.size
        file.put(shapes.bytes.data, shapes.bytes.size)
        for (i in 0 until shapes.keys.size) {
            keys.add((shapes.keys[i] shl ORDER_BITS) or keys.size.toLong())
            ends.add(before + shapes.ends[i])
        }
    }

    /** Writes the map file. Returns false if there is nothing to write. */
    fun write(target: File, name: String, timestamp: Long?, now: Long, tolerance: Double, progress: (Double) -> Unit): Boolean {
        file.finish()
        val count = keys.size
        if (count == 0) return false
        val sorted = keys.items
        sorted.sort(0, count)

        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = 0
        var maxY = 0
        var tiles = 0
        var blocks = 0
        for (i in 0 until count) {
            val key = sorted[i]
            if (i == 0 || tileOf(key) != tileOf(sorted[i - 1])) {
                tiles++
                minX = minOf(minX, x(key))
                maxX = maxOf(maxX, x(key))
                minY = minOf(minY, y(key))
                maxY = maxOf(maxY, y(key))
            }
            if (i == 0 || blockOf(key) != blockOf(sorted[i - 1])) blocks++
        }
        val size = Tiles.PER_DEGREE.toDouble()
        val header = JSONObject()
            .put("name", name)
            .put("bbox", JSONArray(listOf(minX / size - 180, 90 - (maxY + 1) / size, (maxX + 1) / size - 180, 90 - minY / size)))
            .put("tiles", tiles)
            .put("osm_timestamp", timestamp ?: JSONObject.NULL)
            .put("created", now)
            .put("eps_m", tolerance)
            .put("attribution", "© OpenStreetMap contributors")
            .toString().toByteArray()

        RandomAccessFile(target, "rw").use { out ->
            out.setLength(0)
            out.write(MapFile.MAGIC)
            out.writeInt(header.size)
            out.write(header)
            out.writeInt(blocks)
            val indexAt = out.filePointer
            val index = ByteBuffer.allocate(Math.multiplyExact(blocks, MapFile.ENTRY_SIZE))
            var offset = indexAt + index.capacity()
            out.seek(offset)
            var from = 0
            while (from < count) {
                var to = from + 1
                while (to < count && blockOf(sorted[to]) == blockOf(sorted[from])) to++
                val raw = block(sorted, from, to)
                val packed = pack(raw)
                out.write(packed)
                index.putShort((x(sorted[from]) / MapFile.BLOCK).toShort()).putShort((y(sorted[from]) / MapFile.BLOCK).toShort())
                index.putLong(offset).putInt(packed.size).putInt(raw.size)
                offset += packed.size
                from = to
                progress(from.toDouble() / count)
            }
            out.seek(indexAt)
            out.write(index.array())
            out.fd.sync()
        }
        return true
    }

    /** All tiles of a block, in the layout of the map file but not compressed. */
    private fun block(sorted: LongArray, start: Int, end: Int): ByteArray {
        val places = ByteArrayOutputStream()
        val bodies = ByteArrayOutputStream()
        var count = 0
        var from = start
        while (from < end) {
            val before = bodies.size()
            val tile = tileOf(sorted[from])
            while (from < end && tileOf(sorted[from]) == tile) {
                var to = from + 1
                while (to < end && sorted[to] ushr ORDER_BITS == sorted[from] ushr ORDER_BITS) to++
                val shapes = read(sorted, from, to)
                bodies.write(if (rank(sorted[from]) == BUILDING_RANK) Geometry.biggestFirst(shapes) else shapes)
                from = to
            }
            val size = bodies.size() - before
            places.write((tile and 255).toInt())
            for (shift in 24 downTo 0 step 8) places.write(size shr shift)
            count++
        }
        return byteArrayOf((count shr 8).toByte(), count.toByte()) + places.toByteArray() + bodies.toByteArray()
    }

    private fun read(sorted: LongArray, from: Int, to: Int): ByteArray {
        fun start(order: Int) = if (order == 0) 0L else ends[order - 1]
        val orders = IntArray(to - from) { (sorted[from + it] and (1L shl ORDER_BITS) - 1).toInt() }
        val out = ByteBuffer.allocate(orders.sumOf { (ends[it] - start(it)).toInt() })
        var i = 0
        while (i < orders.size) { // shapes that lie side by side in the file are read together
            var last = i
            while (last + 1 < orders.size && orders[last + 1] == orders[last] + 1) last++
            out.limit(out.position() + (ends[orders[last]] - start(orders[i])).toInt())
            file.read(start(orders[i]), out.slice())
            out.position(out.limit())
            i = last + 1
        }
        return out.array()
    }

    private fun pack(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(raw.size / 2)
        val deflater = Deflater(9)
        DeflaterOutputStream(out, deflater).use { it.write(raw) }
        deflater.end()
        return out.toByteArray()
    }

    override fun close() = file.close()

    companion object {
        // From the left: block y (12), block x (13), place of the tile in the block (8), rank (6), order (24).
        private const val ORDER_BITS = 24
        private const val RANK_BITS = 6
        private val BUILDING_RANK = Kinds.RANK[Kinds.BUILDING]

        fun key(tileX: Int, tileY: Int, kind: Int): Long {
            val block = ((tileY / MapFile.BLOCK).toLong() shl 13) or (tileX / MapFile.BLOCK).toLong()
            val place = tileY % MapFile.BLOCK * MapFile.BLOCK + tileX % MapFile.BLOCK
            return (((block shl 8) or place.toLong()) shl RANK_BITS) or Kinds.RANK[kind].toLong()
        }

        private fun rank(key: Long) = (key ushr ORDER_BITS).toInt() and (1 shl RANK_BITS) - 1
        private fun tileOf(key: Long) = key ushr (ORDER_BITS + RANK_BITS)
        private fun blockOf(key: Long) = tileOf(key) ushr 8
        private fun x(key: Long) = (blockOf(key).toInt() and 0x1fff) * MapFile.BLOCK + (tileOf(key).toInt() and 255) % MapFile.BLOCK
        private fun y(key: Long) = (blockOf(key) ushr 13).toInt() * MapFile.BLOCK + (tileOf(key).toInt() and 255) / MapFile.BLOCK
    }
}
