package com.garmin.android.apps.connectiq.sample.comm.make

import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** A file that cannot be turned into a map. */
class UnusableFile(message: String) : IOException(message)

/** Reads protobuf fields from a part of an array. */
internal class Fields(val data: ByteArray, var pos: Int = 0, var end: Int = data.size) {
    var number = 0
        private set
    private var wire = 0

    fun hasMore() = pos < end

    fun varint(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            if (pos >= end || shift > 63) throw UnusableFile("Damaged PBF")
            val b = data[pos++].toInt()
            result = result or ((b and 127).toLong() shl shift)
            if (b >= 0) return result
            shift += 7
        }
    }

    fun signed(): Long {
        val v = varint()
        return (v ushr 1) xor -(v and 1)
    }

    /** Goes to the next field. The caller has to read or [skip] its value. */
    fun next(): Boolean {
        if (pos >= end) return false
        val tag = varint().toInt()
        number = tag ushr 3
        wire = tag and 7
        return true
    }

    /** The content of a field that has a length. */
    fun message(): Fields {
        val size = varint()
        if (wire != 2 || size < 0 || size > end - pos) throw UnusableFile("Damaged PBF")
        val start = pos
        pos += size.toInt()
        return Fields(data, start, pos)
    }

    fun skip() {
        when (wire) {
            0 -> varint()
            1 -> pos += 8
            2 -> message()
            5 -> pos += 4
            else -> throw UnusableFile("Damaged PBF")
        }
        if (pos > end) throw UnusableFile("Damaged PBF")
    }

    fun bytes(): ByteArray = data.copyOfRange(pos, end)
    fun text() = String(data, pos, end - pos, Charsets.UTF_8)

    companion object {
        fun empty() = Fields(ByteArray(0))
    }
}

/** Where a compressed piece of the file is. */
internal class Blob(val isHeader: Boolean, val offset: Long, val size: Int) {
    val end get() = offset + size
}

internal class PbfFile(private val channel: FileChannel) {
    val size: Long = channel.size()

    /** All pieces in the order of the file, read as they are needed. */
    fun blobs() = sequence {
        var pos = 0L
        while (pos < size) {
            val headSize = ByteBuffer.wrap(read(pos, 4)).int
            if (headSize !in 1..MAX_HEAD) throw UnusableFile("Not an .osm.pbf file")
            val head = Fields(read(pos + 4, headSize))
            var type = ""
            var bodySize = 0L
            while (head.next()) {
                when (head.number) {
                    1 -> type = head.message().text()
                    3 -> bodySize = head.varint()
                    else -> head.skip()
                }
            }
            pos += 4 + headSize
            if (bodySize !in 1..MAX_BODY || pos + bodySize > size) throw UnusableFile("The PBF file is not complete")
            if (type == "OSMHeader" || type == "OSMData") yield(Blob(type == "OSMHeader", pos, bodySize.toInt()))
            pos += bodySize
        }
    }

    fun content(blob: Blob): ByteArray {
        val fields = Fields(read(blob.offset, blob.size))
        var rawSize = 0
        var packed: Fields? = null
        while (fields.next()) {
            when (fields.number) {
                1 -> return fields.message().bytes()
                2 -> rawSize = fields.varint().toInt()
                3 -> packed = fields.message()
                else -> fields.skip()
            }
        }
        val from = packed ?: throw UnusableFile("This PBF uses a compression other than zlib")
        if (rawSize !in 0..MAX_BODY.toInt()) throw UnusableFile("Damaged PBF")
        val out = ByteArray(rawSize)
        val inflater = Inflater()
        try {
            inflater.setInput(from.data, from.pos, from.end - from.pos)
            var filled = 0
            while (filled < rawSize) {
                val n = inflater.inflate(out, filled, rawSize - filled)
                if (n == 0) throw UnusableFile("Damaged PBF")
                filled += n
            }
        } catch (e: DataFormatException) {
            throw UnusableFile("Damaged PBF")
        } finally {
            inflater.end()
        }
        return out
    }

    /** [timestamp] is when the data was taken from OpenStreetMap, in seconds. The box is a rectangle around the data. */
    class Header(val timestamp: Long?, val box: MapMaker.Area?)

    /** The header of a file, which comes first. */
    fun header(): Header = header(blobs().firstOrNull { it.isHeader } ?: throw UnusableFile("Not an .osm.pbf file"))

    fun header(blob: Blob): Header {
        val fields = Fields(content(blob))
        var timestamp: Long? = null
        var box: MapMaker.Area? = null
        while (fields.next()) when (fields.number) {
            1 -> box = box(fields.message())
            32 -> timestamp = fields.varint()
            else -> fields.skip()
        }
        return Header(timestamp, box)
    }

    /** Left, right, top and bottom in 1e-9 degrees. */
    private fun box(fields: Fields): MapMaker.Area? {
        val sides = arrayOfNulls<Double>(5)
        while (fields.next()) if (fields.number in 1..4) sides[fields.number] = fields.signed() / 1e9 else fields.skip()
        return MapMaker.Area(sides[1] ?: return null, sides[4] ?: return null, sides[2] ?: return null, sides[3] ?: return null)
    }

    private fun read(position: Long, size: Int): ByteArray {
        val buffer = ByteBuffer.allocate(size)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) throw EOFException("The PBF file is not complete")
        }
        return buffer.array()
    }

    private companion object {
        const val MAX_HEAD = 64 shl 10
        const val MAX_BODY = 32L shl 20
    }
}

/** One decoded data block of the PBF. */
internal class Block(content: ByteArray) {
    private val groups = mutableListOf<Fields>()
    private val strings: Array<String?>
    private val places: List<Fields>
    private var granularity = 100L
    private var latOffset = 0L
    private var lonOffset = 0L

    init {
        var table = Fields.empty()
        val fields = Fields(content)
        while (fields.next()) {
            when (fields.number) {
                1 -> table = fields.message()
                2 -> groups += fields.message()
                17 -> granularity = fields.varint()
                19 -> latOffset = fields.varint()
                20 -> lonOffset = fields.varint()
                else -> fields.skip()
            }
        }
        places = mutableListOf<Fields>().apply {
            while (table.next()) if (table.number == 1) add(table.message()) else table.skip()
        }
        strings = arrayOfNulls(places.size)
    }

    private fun string(i: Int): String {
        if (i !in strings.indices) throw UnusableFile("Damaged PBF")
        return strings[i] ?: places[i].text().also { strings[i] = it }
    }

    private fun lat(raw: Long) = Math.floorDiv(latOffset + granularity * raw, 100L).toInt() // 1e-7 degrees
    private fun lon(raw: Long) = Math.floorDiv(lonOffset + granularity * raw, 100L).toInt()

    private fun tags(keys: Fields, values: Fields): Map<String, String> {
        if (!keys.hasMore()) return emptyMap()
        val tags = HashMap<String, String>()
        while (keys.hasMore() && values.hasMore()) tags[string(keys.varint().toInt())] = string(values.varint().toInt())
        return tags
    }

    private inline fun forEach(kind: Int, action: (Fields) -> Unit) {
        for (group in groups) {
            val fields = Fields(group.data, group.pos, group.end)
            while (fields.next()) if (fields.number == kind) action(fields.message()) else fields.skip()
        }
    }

    /** Calls [action] with id, latitude, longitude and tags. */
    fun nodes(action: (Long, Int, Int, Map<String, String>) -> Unit) {
        for (group in groups) {
            val fields = Fields(group.data, group.pos, group.end)
            while (fields.next()) {
                when (fields.number) {
                    1 -> plainNode(fields.message(), action)
                    2 -> denseNodes(fields.message(), action)
                    else -> fields.skip()
                }
            }
        }
    }

    private fun plainNode(f: Fields, action: (Long, Int, Int, Map<String, String>) -> Unit) {
        var id = 0L
        var lat = 0
        var lon = 0
        var keys = Fields.empty()
        var values = Fields.empty()
        while (f.next()) {
            when (f.number) {
                1 -> id = f.signed()
                2 -> keys = f.message()
                3 -> values = f.message()
                8 -> lat = lat(f.signed())
                9 -> lon = lon(f.signed())
                else -> f.skip()
            }
        }
        action(id, lat, lon, tags(keys, values))
    }

    private fun denseNodes(f: Fields, action: (Long, Int, Int, Map<String, String>) -> Unit) {
        var ids = Fields.empty()
        var lats = Fields.empty()
        var lons = Fields.empty()
        var tags = Fields.empty()
        while (f.next()) {
            when (f.number) {
                1 -> ids = f.message()
                8 -> lats = f.message()
                9 -> lons = f.message()
                10 -> tags = f.message()
                else -> f.skip()
            }
        }
        var id = 0L
        var lat = 0L
        var lon = 0L
        while (ids.hasMore()) {
            id += ids.signed()
            lat += lats.signed()
            lon += lons.signed()
            var own: HashMap<String, String>? = null
            while (tags.hasMore()) {
                val key = tags.varint().toInt()
                if (key == 0) break
                val map = own ?: HashMap<String, String>().also { own = it }
                map[string(key)] = string(tags.varint().toInt())
            }
            action(id, lat(lat), lon(lon), own ?: emptyMap())
        }
    }

    fun hasWays(): Boolean {
        forEach(3) { return true }
        return false
    }

    /** Calls [action] with id, tags and node ids. */
    fun ways(action: (Long, Map<String, String>, LongArray) -> Unit) = forEach(3) { f ->
        var id = 0L
        var keys = Fields.empty()
        var values = Fields.empty()
        var refs = LongArray(0)
        while (f.next()) {
            when (f.number) {
                1 -> id = f.varint()
                2 -> keys = f.message()
                3 -> values = f.message()
                8 -> refs = deltas(f.message())
                else -> f.skip()
            }
        }
        action(id, tags(keys, values), refs)
    }

    /** Calls [action] with the tags, the ids of the member ways and whether each of them is a hole. */
    fun relations(action: (Map<String, String>, LongArray, BooleanArray) -> Unit) = forEach(4) { f ->
        var keys = Fields.empty()
        var values = Fields.empty()
        var roles = Fields.empty()
        var members = LongArray(0)
        var kinds = Fields.empty()
        while (f.next()) {
            when (f.number) {
                2 -> keys = f.message()
                3 -> values = f.message()
                8 -> roles = f.message()
                9 -> members = deltas(f.message())
                10 -> kinds = f.message()
                else -> f.skip()
            }
        }
        val ways = LongList()
        val holes = LongList()
        for (member in members) {
            if (!kinds.hasMore() || !roles.hasMore()) break
            val role = roles.varint().toInt()
            if (kinds.varint() == 1L) {
                ways.add(member)
                holes.add(if (string(role) == "inner") 1 else 0)
            }
        }
        action(tags(keys, values), ways.toArray(), BooleanArray(holes.size) { holes[it] == 1L })
    }

    private fun deltas(f: Fields): LongArray {
        var count = 0
        for (i in f.pos until f.end) if (f.data[i] >= 0) count++
        var last = 0L
        return LongArray(count) {
            last += f.signed()
            last
        }
    }
}
