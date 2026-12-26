package com.garmin.android.apps.connectiq.sample.comm

import com.garmin.android.apps.connectiq.sample.comm.link.Reopener
import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReopenerTest {
    private var now = 1_000_000L
    private val reopener = Reopener { now }

    /** Contact every minute at places so many metres to the south of each other. */
    private fun move(minutes: Int, metres: Double, from: Double = 7600.0) {
        for (i in 0..minutes) {
            if (i > 0) now += 60_000
            reopener.onContact(Tiles.Point(38000.0, from + i * metres / 556.6))
        }
    }

    private fun check(isConnected: Boolean = true): Boolean {
        now = reopener.due!!
        return reopener.check(isConnected)
    }

    @Test
    fun `offers three times after a walk`() {
        move(5, 60.0)
        val end = now
        repeat(Reopener.MAX_OFFERS) { assertTrue(check()) }
        assertNull(reopener.due)
        assertTrue(now - end < Reopener.GIVE_UP_MS)
    }

    @Test
    fun `does not offer too early`() {
        move(5, 60.0)
        now += 60_000
        assertFalse(reopener.check(true))
        assertNotNull(reopener.due)
    }

    @Test
    fun `leaves a watch on a table alone`() {
        for (i in 0..20) {
            now += 60_000
            reopener.onContact(Tiles.Point(38000.0, 7600.0 + (i % 3) * 20 / 556.6))
        }
        assertNull(reopener.due)
    }

    @Test
    fun `a rest ends the walk`() {
        move(5, 60.0)
        move(6, 0.0, 7600.0 + 300 / 556.6)
        assertNull(reopener.due)
    }

    @Test
    fun `the old position at the start is no walk`() {
        reopener.onContact(Tiles.Point(38000.0, 7600.0))
        now += 3_000
        reopener.onContact(Tiles.Point(38000.0, 7601.0))
        assertNull(reopener.due)
    }

    @Test
    fun `respects a goodbye`() {
        move(5, 60.0)
        reopener.onGoodbye()
        assertNull(reopener.due)
    }

    @Test
    fun `waits for the connection but not forever`() {
        move(5, 60.0)
        val end = now
        while (reopener.due != null) assertFalse(check(isConnected = false))
        assertTrue(now - end <= Reopener.GIVE_UP_MS + 60_000)
        move(5, 60.0)
        assertFalse(check(isConnected = false))
        assertTrue(check())
    }

    @Test
    fun `an open app starts the wait again`() {
        move(5, 60.0)
        assertTrue(check())
        reopener.onStillOpen()
        assertEquals(now + Reopener.SILENCE_MS, reopener.due)
    }
}
