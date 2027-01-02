package com.garmin.android.apps.connectiq.sample.comm

import com.garmin.android.apps.connectiq.sample.comm.link.SilenceTimer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SilenceTimerTest {
    private var now = 1_000_000L
    private val timer = SilenceTimer { now }

    private fun check(isConnected: Boolean = true): Boolean {
        now = timer.due!!
        return timer.check(isConnected)
    }

    @Test
    fun `tells once after the last contact`() {
        timer.onContact()
        assertTrue(check())
        assertNull(timer.due)
        timer.onContact()
        assertTrue(check())
    }

    @Test
    fun `does not tell too early`() {
        timer.onContact()
        now += SilenceTimer.SILENCE_MS - 1
        assertFalse(timer.check(true))
        assertNotNull(timer.due)
    }

    @Test
    fun `every contact starts the wait again`() {
        timer.onContact()
        now += 60_000
        timer.onContact()
        assertEquals(now + SilenceTimer.SILENCE_MS, timer.due)
    }

    @Test
    fun `respects a goodbye`() {
        timer.onContact()
        timer.onGoodbye()
        assertNull(timer.due)
    }

    @Test
    fun `waits for the connection but not forever`() {
        timer.onContact()
        val end = now
        while (timer.due != null) assertFalse(check(isConnected = false))
        assertTrue(now - end <= SilenceTimer.GIVE_UP_MS + 60_000)
    }

    @Test
    fun `gives the app time to ask again after the connection is back`() {
        timer.onContact()
        assertFalse(check(isConnected = false))
        assertFalse(check())
        assertEquals(now + SilenceTimer.SILENCE_MS, timer.due)
        assertTrue(check())
    }
}
