package com.garmin.android.apps.connectiq.sample.comm

import com.garmin.android.apps.connectiq.sample.comm.link.Reopener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReopenerTest {
    private var now = 1_000_000L
    private val reopener = Reopener { now }

    private fun check(isConnected: Boolean = true): Boolean {
        now = reopener.due!!
        return reopener.check(isConnected)
    }

    @Test
    fun `offers three times after the last contact`() {
        reopener.onContact()
        val end = now
        repeat(Reopener.MAX_OFFERS) { assertTrue(check()) }
        assertNull(reopener.due)
        assertTrue(now - end < Reopener.GIVE_UP_MS)
    }

    @Test
    fun `does not offer too early`() {
        reopener.onContact()
        now += 60_000
        assertFalse(reopener.check(true))
        assertNotNull(reopener.due)
    }

    @Test
    fun `every contact starts the wait again`() {
        reopener.onContact()
        assertTrue(check())
        reopener.onContact()
        assertEquals(now + Reopener.SILENCE_MS, reopener.due)
        assertEquals(0, reopener.offers)
    }

    @Test
    fun `respects a goodbye`() {
        reopener.onContact()
        reopener.onGoodbye()
        assertNull(reopener.due)
    }

    @Test
    fun `waits for the connection but not forever`() {
        reopener.onContact()
        val end = now
        while (reopener.due != null) assertFalse(check(isConnected = false))
        assertTrue(now - end <= Reopener.GIVE_UP_MS + 60_000)
        reopener.onContact()
        assertFalse(check(isConnected = false))
        assertTrue(check())
    }

    @Test
    fun `an open app starts the wait again`() {
        reopener.onContact()
        assertTrue(check())
        reopener.onStillOpen()
        assertEquals(now + Reopener.SILENCE_MS, reopener.due)
    }
}
