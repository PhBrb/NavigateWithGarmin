package com.garmin.android.apps.connectiq.sample.comm.link

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Measures how fast the watch gets its map. While tiles are missing, the watch asks again as soon as it has read
 * an answer. So the time from an answer to the next request is what Garmin Connect, Bluetooth and the watch need.
 *
 * It holds no positions, so that it can be shared. Can be used on any thread.
 * [clock] is in milliseconds and never jumps, [time] is the time of day. How the watch app ended is kept with
 * [saveRuns], because it matters after days too.
 */
class LoadLog(
    private val clock: () -> Long,
    private val time: () -> Long = System::currentTimeMillis,
    savedRuns: List<String> = emptyList(),
    private val saveRuns: (List<String>) -> Unit = {}
) {
    class Entry internal constructor(
        internal val time: Long,
        internal val arrived: Long,
        internal val byMessage: Boolean,
        internal val level: Int,
        internal val asked: Int,
        internal val webError: Int?,
        internal val phoneState: String
    ) {
        internal var kind = "?"
        internal var sent = 0
        internal var bytes = 0
        internal var answered: Long? = null
        internal var delivered: Long? = null
        internal var next: Long? = null

        /** Whether the watch surely lacked more tiles after this answer, and so asked again at once. */
        internal val wantsMore get() = kind != STYLES && (asked > sent || asked >= WATCH_MAX || kind == ROADS)
        internal val prepareMs get() = answered?.let { it - arrived }
        internal val nextMs get() = next?.let { next -> answered?.let { next - it } }
        internal val counts get() = wantsMore && (nextMs ?: Long.MAX_VALUE) <= PAUSE_MS
    }

    class Summary(val answers: Int, val bytes: Int, val prepareMs: Long, val nextMs: Long, val slowestMs: Long, val bytesPerSecond: Int)

    private val entries = ArrayDeque<Entry>()
    private val runs = savedRuns.toMutableList()

    /** Call when a request arrives. Returns null for one that only asks for news. */
    @Synchronized
    fun onRequest(request: Protocol.Request, byMessage: Boolean, phoneState: String): Entry? {
        val now = clock()
        request.lastRun?.let { onLastRun(it, request.runDetails, request.lastSteps) }
        if (request.tiles.isEmpty() && request.dataId != 0) return null
        entries.lastOrNull()?.let { if (it.answered != null && it.next == null) it.next = now }
        if (entries.size >= MAX_ENTRIES) entries.removeFirst()
        return Entry(time(), now, byMessage, request.level, request.tiles.size, request.webError, phoneState).also { entries += it }
    }

    private fun onLastRun(run: List<Int>, details: List<Int>?, steps: List<String>?) {
        val (how, ranUntilStop, ago, flags, swipes) = run
        // This tells what was noted, not why. The watch often tells a hidden app to stop only much later, so what counts is
        // when the map was hidden.
        val hidden = details?.getOrNull(5) ?: 0
        val ran = (ranUntilStop - hidden).coerceAtLeast(0)
        val end = SimpleDateFormat("d MMM HH:mm", Locale.ENGLISH).format(Date(time() - (ago + hidden) * 1000L))
        val conditions = listOfNotNull(
            (if (hidden > 0) "screen off when checked at the stop" else "screen off").takeIf { flags and 1 != 0 }, "compass on".takeIf { flags and 2 != 0 },
            "opened from a glance".takeIf { flags and 4 != 0 }, "swipes to the right: $swipes".takeIf { swipes > 0 },
            SWITCHES.filterIndexed { i, _ -> flags shr (3 + i) and 1 != 0 }.takeIf { it.isNotEmpty() }?.joinToString(" + ", "switched off: "),
            ACTIVITIES.getOrNull((flags shr 24 and 7) - 1)?.let { "recorded as $it" }
        ).plus(details?.let(::describe).orEmpty()).joinToString("") { ", $it" }
        val text = when (how) {
            0 -> if (hidden > 0) "Watch app: map hidden on $end after ${ran / 60} min, no end noted$conditions"
                else if (ran == 0) "Watch app: opened on $end, nothing noted after that$conditions"
                else "Watch app: last noted running on $end after ${ran / 60} min, no end noted$conditions"
            1 -> "Watch app: back button pressed on $end after ${ran / 60} min$conditions"
            else -> if (hidden > 0) "Watch app: map hidden on $end after ${ran / 60} min, told to stop $hidden s later$conditions"
                else "Watch app: told to stop on $end after ${ran / 60} min$conditions"
        }
        note(text + steps?.joinToString("; ", ". Last steps, the newest first, with the time before the last note: ").orEmpty())
    }

    /** Adds a line to what happened with the watch app. */
    @Synchronized
    fun note(text: String) {
        if (text == runs.lastOrNull()) return
        if (runs.size >= MAX_RUNS) runs.removeAt(0)
        runs += text
        saveRuns(runs.toList())
    }

    /** The watch may close apps when it leaves the wrist, and then it has no pulse. */
    private fun describe(details: List<Int>): List<String> {
        val (pulse, screen, quality, battery, memory) = details
        val hidden = details.getOrNull(5) ?: 0      // the app noticed nothing in that time
        return listOfNotNull(
            if (pulse < 0) "pulse never measured" else "last pulse ${(pulse - hidden).coerceAtLeast(0)} s before",
            "screen changed ${(screen - hidden).coerceAtLeast(0)} s before",
            "GPS quality $quality of 4", "battery $battery %", "memory $memory kB",
            details.getOrNull(6)?.let { "watch app ${it / 100}.${"%02d".format(it % 100)}" }
        )
    }

    /** How the watch app ended the last time, if known. */
    @Synchronized
    fun lastRun(): String? = runs.lastOrNull()

    /** Call when the answer is ready to be sent. */
    @Synchronized
    fun onAnswer(entry: Entry?, message: List<Any>) {
        entry ?: return
        entry.answered = clock()
        entry.bytes = message.sumOf { it.toString().length + 1 }
        val isTiles = message[0] == "t"
        entry.kind = if (message[0] == "w") WAY else if (!isTiles) STYLES else if (message[2] == RoadsFirst.LEVEL) ROADS else TILES
        entry.sent = if (isTiles) (message.size - 3) / 3 else 0
    }

    /** Call when a request gets no answer on purpose. */
    @Synchronized
    fun onIgnored(entry: Entry?) {
        entry?.kind = IGNORED
    }

    /** Call when Garmin Connect says that a message has reached the watch. It says nothing about web requests. */
    @Synchronized
    fun onDelivered(entry: Entry?) {
        entry?.delivered = clock()
    }

    @Synchronized
    fun clear() {
        entries.clear()
        runs.clear()
        saveRuns(emptyList())
    }

    /** The middle values of all answers after which the watch asked again at once, or null if there are none. */
    @Synchronized
    fun summary(): Summary? {
        val loads = entries.filter { it.counts }
        if (loads.isEmpty()) return null
        val times = loads.map { it.nextMs!! }
        return Summary(
            loads.size, loads.sumOf { it.bytes }, middle(loads.map { it.prepareMs!! }), middle(times), times.maxOrNull()!!,
            (loads.sumOf { it.bytes } * 1000L / times.sum().coerceAtLeast(1)).toInt()
        )
    }

    /** One line for each answer, for a spreadsheet. */
    @Synchronized
    fun text(): String {
        val clockFormat = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
        val lines = entries.map {
            listOf(
                clockFormat.format(Date(it.time)), if (it.byMessage) "message" else "web", it.kind, it.level, it.asked, it.sent, it.bytes,
                it.prepareMs ?: "", it.delivered?.let { at -> at - (it.answered ?: at) } ?: "", it.nextMs ?: "",
                if (it.wantsMore) "yes" else "no", it.webError ?: "", it.phoneState
            ).joinToString(",")
        }
        return (runs + HEADER + lines).joinToString("\n")
    }

    private fun middle(values: List<Long>) = values.sorted()[values.size / 2]

    companion object {
        private const val HEADER =
            "time,way,answer,level,tiles_asked,tiles_sent,bytes,phone_ms,delivered_ms,next_request_ms,more_missing,web_error,phone"
        private const val TILES = "tiles"
        private const val ROADS = "roads"
        private const val STYLES = "styles"
        private const val WAY = "way back"
        private const val IGNORED = "ignored"
        private const val MAX_ENTRIES = 1500
        private const val MAX_RUNS = 20

        /** The parts that can be switched off on the watch, see Switches.mc. */
        private val SWITCHES = listOf(
            "GPS of the watch", "web requests", "phone messages", "map picture", "turning", "compass", "pulse", "fast timer",
            "saving", "black screen", "recording", "screen reading", "timer"
        )

        /** The types of the recorded activity, see Recording.mc. */
        private val ACTIVITIES = listOf("hiking", "generic", "indoor walking", "meditation")

        /** So many tiles the watch asks for at most. */
        private const val WATCH_MAX = 12

        /** After this long the watch app was closed or lost the phone, which says nothing about the speed. */
        private const val PAUSE_MS = 60_000L
    }
}
