package com.garmin.android.apps.connectiq.sample.comm.link

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.tan

/** When the sun sets behind a flat horizon, to about two minutes. Mountains hide it earlier. */
object Sunset {
    private const val DAY_MS = 86_400_000.0
    private const val J2000_MS = 946_728_000_000.0      // noon on 1 January 2000
    private const val ZENITH = 90.833                   // with refraction, for the upper edge of the sun

    /**
     * The sunset of the day around the noon of the place that is closest to [now], both in milliseconds.
     * Null where the sun does not set that day.
     */
    fun of(now: Long, lat: Double, lon: Double): Long? {
        val noon = floor((now - J2000_MS) / DAY_MS + lon / 360 + 0.5) - lon / 360
        val anomaly = radians(357.529 + 0.98560028 * noon)
        val mean = 280.459 + 0.98564736 * noon
        val longitude = radians(mean + 1.915 * sin(anomaly) + 0.020 * sin(2 * anomaly))
        val declination = asin(sin(radians(23.439)) * sin(longitude))
        // How far the sundial is from the clock.
        val y = tan(radians(23.439) / 2).let { it * it }
        val l = radians(mean)
        val e = 0.016709
        val equation = y * sin(2 * l) - 2 * e * sin(anomaly) + 4 * e * y * sin(anomaly) * cos(2 * l)
        val half = (cos(radians(ZENITH)) - sin(radians(lat)) * sin(declination)) / (cos(radians(lat)) * cos(declination))
        if (half !in -1.0..1.0) return null
        val days = noon + (acos(half) - equation) / (2 * PI)
        return (J2000_MS + days * DAY_MS).roundToLong()
    }

    private fun radians(degrees: Double) = degrees * PI / 180
}
