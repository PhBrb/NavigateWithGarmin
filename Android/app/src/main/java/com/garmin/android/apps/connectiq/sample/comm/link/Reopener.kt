package com.garmin.android.apps.connectiq.sample.comm.link

/**
 * The watch sometimes closes apps by itself, for example when it believes to have left the wrist. This decides when
 * to offer on the watch to open the app again: when it has gone quiet without a goodbye, which it says when the
 * person closes it.
 *
 * [clock] is in milliseconds. Use it on one thread.
 */
class Reopener(private val clock: () -> Long) {
    private var lastContact = 0L

    /** How often it was offered since the last contact. */
    var offers = 0
        private set

    /** When to call [check], or null if there is nothing to wait for. */
    var due: Long? = null
        private set

    /** The watch app has asked for something. */
    fun onContact() {
        lastContact = clock()
        offers = 0
        due = lastContact + SILENCE_MS
    }

    fun onGoodbye() {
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

    companion object {
        /** An open app asks at least every 30 seconds, and once more after a request that got lost. */
        const val SILENCE_MS = 70_000L
        const val PAUSE_MS = 120_000L
        const val MAX_OFFERS = 3
        const val GIVE_UP_MS = 1_200_000L
        private const val RETRY_MS = 60_000L
    }
}
