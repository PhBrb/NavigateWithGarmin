package com.garmin.android.apps.connectiq.sample.comm.make

/** Growable list of numbers without an object for each of them. */
internal class LongList(capacity: Int = 16) {
    var items = LongArray(capacity)
        private set
    var size = 0
        private set

    fun add(value: Long) {
        if (size == items.size) items = items.copyOf(size * 2)
        items[size++] = value
    }

    operator fun get(i: Int) = items[i]
    fun toArray(): LongArray = items.copyOf(size)
}

/** A line or ring as x, y, x, y, ... */
internal class Points(capacity: Int = 8) {
    var values = DoubleArray(capacity * 2)
        private set
    var size = 0
        private set

    fun add(x: Double, y: Double) {
        if (size * 2 == values.size) values = values.copyOf(maxOf(4, values.size * 2))
        values[size * 2] = x
        values[size * 2 + 1] = y
        size++
    }

    fun addAll(other: Points, from: Int = 0, until: Int = other.size) {
        for (i in from until until) add(other.x(i), other.y(i))
    }

    fun x(i: Int) = values[i * 2]
    fun y(i: Int) = values[i * 2 + 1]
    fun dropLast() {
        size--
    }

    fun part(from: Int, until: Int) = Points(until - from).also { it.addAll(this, from, until) }

    fun reversed(): Points {
        val out = Points(size)
        for (i in size - 1 downTo 0) out.add(x(i), y(i))
        return out
    }
}

/** Maps the ids of OpenStreetMap to small numbers. */
internal class IdMap {
    private var keys = LongArray(1024)
    private var values = IntArray(1024)
    var size = 0
        private set

    /** The number for [id], or -1. */
    operator fun get(id: Long): Int = values[slot(id)] - 1

    operator fun set(id: Long, value: Int) {
        val slot = slot(id)
        if (values[slot] == 0) {
            if ((size + 1) * 2 > keys.size) {
                grow()
                set(id, value)
                return
            }
            size++
            keys[slot] = id
        }
        values[slot] = value + 1 // 0 marks a free slot
    }

    operator fun contains(id: Long) = get(id) >= 0

    private fun slot(id: Long): Int {
        val mask = keys.size - 1
        var i = ((id * -0x61c8864680b583ebL) ushr 32).toInt() and mask
        while (values[i] != 0 && keys[i] != id) i = (i + 1) and mask
        return i
    }

    private fun grow() {
        val oldKeys = keys
        val oldValues = values
        keys = LongArray(oldKeys.size * 2)
        values = IntArray(oldKeys.size * 2)
        for (i in oldKeys.indices) {
            if (oldValues[i] == 0) continue
            val slot = slot(oldKeys[i])
            keys[slot] = oldKeys[i]
            values[slot] = oldValues[i]
        }
    }
}
