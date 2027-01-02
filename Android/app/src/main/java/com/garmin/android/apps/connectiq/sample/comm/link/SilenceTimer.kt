package com.garmin.android.apps.connectiq.sample.comm.link

/**
 * The watch sometimes closes apps by itself, for example when it believes to have left the wrist. This decides when
 * to tell the person: once, when the app has gone quiet without a goodbye, which it says when the person closes it.
 *
 * [clock] is in milliseconds. Use it on one thread.
 */
class SilenceTimer(private val clock: () -> Long) {
    private var lastContact = 0L
    private var wasAway = false

    /** When to call [check], or null if there is nothing to wait for. */
    var due: Long? = null
        private set

    /** The watch app has asked for something. */
    fun onContact() {
        lastContact = clock()
        wasAway = false
        due = lastContact + SILENCE_MS
    }

    fun onGoodbye() {
        due = null
    }

    /** Whether to tell the person now. Look at [due] again afterwards. */
    fun check(isConnected: Boolean): Boolean {
        val now = clock()
        val time = due ?: return false
        if (now < time) return false
        if (now - lastContact > GIVE_UP_MS) {
            due = null
            return false
        }
        if (!isConnected) { // silence says nothing about the app then
            wasAway = true
            due = now + RETRY_MS
            return false
        }
        if (wasAway) { // an open app needs some time to ask again
            wasAway = false
            due = now + SILENCE_MS
            return false
        }
        due = null
        return true
    }

    companion object {
        /** An open app asks at least every 30 seconds, and again after requests that got lost. */
        const val SILENCE_MS = 90_000L
        const val GIVE_UP_MS = 1_200_000L
        private const val RETRY_MS = 60_000L
    }
}
