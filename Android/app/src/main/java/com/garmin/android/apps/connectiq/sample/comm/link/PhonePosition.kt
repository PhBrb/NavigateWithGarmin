package com.garmin.android.apps.connectiq.sample.comm.link

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

/** The phone's GPS for the watch. It only runs while the watch keeps asking. Use it on the main thread. */
class PhonePosition(private val context: Context) {
    private val locations = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val main = Handler(Looper.getMainLooper())
    private val stopLater = Runnable { stop() }
    private var running = false

    @Volatile
    private var location: Location? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            this@PhonePosition.location = location
        }

        // Android before version 11 needs all of these.
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit

        @Deprecated("Never called by newer versions of Android")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    fun onWatchAsked() {
        main.removeCallbacks(stopLater)
        main.postDelayed(stopLater, KEEP_RUNNING_MS)
        if (running || !isAllowed(context)) return
        try {
            locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, INTERVAL_MS, 0f, listener, Looper.getMainLooper())
            running = true
        } catch (e: SecurityException) {
            Log.w(TAG, "No permission for the location", e)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "This phone has no GPS", e)
        }
    }

    fun stop() {
        main.removeCallbacks(stopLater)
        locations.removeUpdates(listener)
        running = false
        location = null
    }

    /** The current position as the watch reads it, or null. Can be called on any thread. */
    fun fields(): List<Int>? = location?.let { fieldsOf(it, SystemClock.elapsedRealtimeNanos()) }

    companion object {
        private const val TAG = "PhonePosition"
        private const val INTERVAL_MS = 1000L
        private const val MAX_AGE_NANOS = 10_000_000_000L

        /** The watch asks at least every 30 seconds, even with its screen off. */
        private const val KEEP_RUNNING_MS = 90_000L

        fun isAllowed(context: Context) = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        fun fieldsOf(location: Location, nowNanos: Long): List<Int>? {
            val age = (nowNanos - location.elapsedRealtimeNanos).coerceAtLeast(0)
            if (age > MAX_AGE_NANOS || !location.hasAccuracy()) return null
            return listOf(
                (location.latitude * 1e7).roundToInt(),
                (location.longitude * 1e7).roundToInt(),
                location.accuracy.roundToInt().coerceAtLeast(1),
                (location.speed * 10).roundToInt(),
                if (location.hasBearing()) location.bearing.roundToInt() else -1,
                (age / 100_000_000).toInt()
            )
        }
    }
}
