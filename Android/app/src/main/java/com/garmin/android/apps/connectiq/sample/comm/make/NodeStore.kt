package com.garmin.android.apps.connectiq.sample.comm.make

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel

/** Positions of nodes in temporary files, because there are too many for the memory of an app. */
internal class NodeStore(folder: File) : Closeable {
    private val idFile = TempFile(File(folder, "nodes.ids"))
    private val positionFile = TempFile(File(folder, "nodes.positions"))
    private var ids = emptyList<LongBuffer>()
    private var positions = emptyList<IntBuffer>()
    private val samples = LongList()
    private var last = Long.MIN_VALUE
    var count = 0
        private set

    fun add(newIds: LongList, newPositions: LongList) {
        for (i in 0 until newIds.size) {
            val id = newIds[i]
            if (id <= last) throw UnusableFile("The nodes in this PBF are not sorted")
            last = id
            if (count and (SAMPLE - 1) == 0) samples.add(id)
            idFile.putLong(id)
            positionFile.putLong(newPositions[i])
            count++
        }
    }

    fun finish() {
        ids = idFile.map().map { it.asLongBuffer() }
        positions = positionFile.map().map { it.asIntBuffer() }
    }

    private fun id(i: Int) = ids[i ushr PER_MAP_BITS].get(i and PER_MAP - 1)

    /** Positions of all nodes that are known, as lat, lon, lat, lon, ... in 1e-7 degrees. */
    fun lookup(refs: LongArray): IntArray {
        val out = IntArray(refs.size * 2)
        var filled = 0
        var guess = 0
        for (ref in refs) {
            // Neighbours in a way were often created together.
            val i = if (guess < count && id(guess) == ref) guess else find(ref)
            if (i < 0) continue
            val map = positions[i ushr PER_MAP_BITS]
            val place = (i and PER_MAP - 1) * 2
            out[filled++] = map.get(place)
            out[filled++] = map.get(place + 1)
            guess = i + 1
        }
        return if (filled == out.size) out else out.copyOf(filled)
    }

    private fun find(ref: Long): Int {
        val sample = samples.items.binarySearch(ref, 0, samples.size)
        if (sample >= 0) return sample * SAMPLE
        var low = (-sample - 2) * SAMPLE
        if (low < 0) return -1
        var high = minOf(low + SAMPLE, count) - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            val id = id(middle)
            if (id == ref) return middle
            if (id < ref) low = middle + 1 else high = middle - 1
        }
        return -1
    }

    override fun close() {
        ids = emptyList()
        positions = emptyList()
        idFile.close()
        positionFile.close()
    }

    companion object {
        private const val SAMPLE = 256
        private const val PER_MAP_BITS = TempFile.MAP_BITS - 3 // 8 bytes for each node
        private const val PER_MAP = 1 shl PER_MAP_BITS

        /** Packs a position into the bytes that [lookup] reads as two numbers. */
        fun pack(lat: Int, lon: Int): Long =
            if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN) (lon.toLong() shl 32) or (lat.toLong() and 0xffffffffL)
            else (lat.toLong() shl 32) or (lon.toLong() and 0xffffffffL)
    }
}

/** A file that is written once from start to end, then read at any place, then deleted. */
internal class TempFile(private val file: File) : Closeable {
    private val access = RandomAccessFile(file, "rw").apply { setLength(0) }
    private val buffer = ByteBuffer.allocateDirect(1 shl 18).order(ByteOrder.nativeOrder())
    var size = 0L
        private set

    fun putLong(value: Long) {
        if (buffer.remaining() < 8) flush()
        buffer.putLong(value)
        size += 8
    }

    fun put(data: ByteArray, length: Int) {
        var done = 0
        while (done < length) {
            if (!buffer.hasRemaining()) flush()
            val n = minOf(buffer.remaining(), length - done)
            buffer.put(data, done, n)
            done += n
        }
        size += length
    }

    private fun flush() {
        buffer.flip()
        while (buffer.hasRemaining()) access.channel.write(buffer)
        buffer.clear()
    }

    /** The content in pieces of 2^[MAP_BITS] bytes, the last one shorter. */
    fun map(): List<ByteBuffer> {
        flush()
        return (0 until size step (1L shl MAP_BITS)).map {
            access.channel.map(FileChannel.MapMode.READ_ONLY, it, minOf(size - it, 1L shl MAP_BITS))
                .order(ByteOrder.nativeOrder())
        }
    }

    fun read(position: Long, target: ByteBuffer) {
        while (target.hasRemaining()) {
            if (access.channel.read(target, position + target.position()) < 0) throw UnusableFile("Temporary file is cut off")
        }
    }

    fun finish() = flush()

    override fun close() {
        access.close()
        file.delete()
    }

    companion object {
        const val MAP_BITS = 28
    }
}
