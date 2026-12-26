package com.garmin.android.apps.connectiq.sample.comm.link

import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot

/**
 * The watch sometimes closes apps by itself, for example when it believes to have left the wrist. This decides when
 * to offer on the watch to open the app again: when it has gone quiet although the person was walking until then.
 * A watch on a table is left alone, and so is one whose app said goodbye because the person closed it.
 *
 * [clock] is in milliseconds. Use it on one thread.
 */
class Reopener(private val clock: () -> Long) {
    private class Fix(val time: Long, val position: Tiles.Point)

    private val track = ArrayDeque<Fix>()
    private var lastContact = 0L

    /** How often it was offered since the last contact. */
    var offers = 0
        private set

    /** When to call [check], or null if there is nothing to wait for. */
    var due: Long? = null
        private set

    /** The watch app has asked for something. [position] is where it is, in tiles, once it knows. */
    fun onContact(position: Tiles.Point?) {
        val now = clock()
        lastContact = now
        offers = 0
        if (position != null) {
            // The app starts with the position where it was closed, which may be far from the first new one.
            track.lastOrNull()?.let { if (metres(it.position, position) > FAR + (now - it.time) * MAX_SPEED / 1000) track.clear() }
            track += Fix(now, position)
        }
        while (track.isNotEmpty() && now - track.first().time > WALK_MS) track.removeFirst()
        due = if (hasWalked()) now + SILENCE_MS else null
    }

    fun onGoodbye() {
        track.clear()
        due = null
    }

    /** Whether to offer it now. Look at [due] again afterwards. */
    fun check(isConnected: Boolean): Boolean {
        val now = clock()
        val time = due ?: return false
        if (now < time) return false
        if (now - lastContact > GIVE_UP_MS) {
            due = null
            return false
        }
        if (!isConnected) {
            due = now + RETRY_MS
            return false
        }
        offers++
        due = if (offers < MAX_OFFERS) now + PAUSE_MS * offers else null
        return true
    }

    /** The watch answered the offer that the app is already open, so only the link is slow. */
    fun onStillOpen() {
        offers = 0
        due = clock() + SILENCE_MS
    }

    private fun hasWalked(): Boolean {
        val last = track.lastOrNull() ?: return false
        return track.any { metres(it.position, last.position) >= WALK_METRES }
    }

    private fun metres(a: Tiles.Point, b: Tiles.Point): Double {
        val metresPerTile = 111_320.0 / Tiles.PER_DEGREE
        val latitude = 90 - a.y / Tiles.PER_DEGREE
        return hypot((a.x - b.x) * cos(latitude * PI / 180), a.y - b.y) * metresPerTile
    }

    companion object {
        /** An open app asks at least every 30 seconds, and once more after a request that got lost. */
        const val SILENCE_MS = 70_000L
        const val PAUSE_MS = 120_000L
        const val MAX_OFFERS = 3
        const val GIVE_UP_MS = 1_200_000L
        private const val RETRY_MS = 60_000L

        /** Walking is this far within this time. GPS that wanders while the watch lies still rarely gets there. */
        private const val WALK_METRES = 80.0
        private const val WALK_MS = 300_000L
        private const val MAX_SPEED = 8.0
        private const val FAR = 30.0
    }
}
