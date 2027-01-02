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
import androidx.core.location.LocationManagerCompat
import kotlin.math.roundToInt

/**
 * The phone's GPS for the watch. It only runs while the watch keeps asking. Use it on the main thread.
 * Without GPS, such as indoors, it takes the rougher position from Wi-Fi and mobile networks.
 * [onChange] is called when [state] may have changed.
 */
class PhonePosition(private val context: Context, private val onChange: () -> Unit = {}) {
    enum class State { NO_PERMISSION, SWITCHED_OFF, NO_GPS, NOT_ASKED, SEARCHING, ROUGH, WORKING }

    private val locations = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val main = Handler(Looper.getMainLooper())
    private val stopLater = Runnable { stop() }
    private var running = false

    @Volatile
    private var location: Location? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val old = this@PhonePosition.location
            if (!isGps(location) && old != null && isGps(old) && isCurrent(old, SystemClock.elapsedRealtimeNanos())) return
            this@PhonePosition.location = location
            onChange()
        }

        // Android before version 11 needs all of these.
        override fun onProviderEnabled(provider: String) = onChange()
        override fun onProviderDisabled(provider: String) = onChange()

        @Deprecated("Never called by newer versions of Android")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    fun onWatchAsked() {
        main.removeCallbacks(stopLater)
        main.postDelayed(stopLater, KEEP_RUNNING_MS)
        if (!running && isAllowed(context)) start()
        onChange()
    }

    private fun start() {
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                locations.requestLocationUpdates(provider, INTERVAL_MS, 0f, listener, Looper.getMainLooper())
                running = true
            } catch (e: SecurityException) {
                Log.w(TAG, "No permission for the location", e)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "This phone has no $provider", e)
            }
        }
    }

    fun stop() {
        main.removeCallbacks(stopLater)
        locations.removeUpdates(listener)
        running = false
        location = null
        onChange()
    }

    /** Whether it can find a position, now or in a while. */
    fun canWork() = state() !in setOf(State.NO_PERMISSION, State.SWITCHED_OFF, State.NO_GPS)

    fun state(): State = when {
        !isAllowed(context) -> State.NO_PERMISSION
        !LocationManagerCompat.isLocationEnabled(locations) -> State.SWITCHED_OFF
        LocationManager.GPS_PROVIDER !in locations.allProviders -> State.NO_GPS
        !running -> State.NOT_ASKED
        fields() == null -> State.SEARCHING
        location?.let(::isGps) == false -> State.ROUGH
        else -> State.WORKING
    }

    /** How far off the current position may be, in metres. */
    fun accuracy(): Int? = fields()?.get(2)

    /** The current position as the watch reads it, or null. Can be called on any thread. */
    fun fields(): List<Int>? = location?.let { fieldsOf(it, SystemClock.elapsedRealtimeNanos()) }

    companion object {
        private const val TAG = "PhonePosition"
        private const val INTERVAL_MS = 1000L
        private const val MAX_AGE_NANOS = 10_000_000_000L

        /** Networks are only checked now and then. */
        private const val MAX_ROUGH_AGE_NANOS = 40_000_000_000L

        /** The watch asks at least every 30 seconds, even with its screen off. */
        private const val KEEP_RUNNING_MS = 90_000L

        fun isAllowed(context: Context) = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        private fun isGps(location: Location) = location.provider == LocationManager.GPS_PROVIDER

        private fun isCurrent(location: Location, nowNanos: Long) =
            nowNanos - location.elapsedRealtimeNanos <= if (isGps(location)) MAX_AGE_NANOS else MAX_ROUGH_AGE_NANOS

        fun fieldsOf(location: Location, nowNanos: Long): List<Int>? {
            val age = (nowNanos - location.elapsedRealtimeNanos).coerceAtLeast(0)
            if (!isCurrent(location, nowNanos) || !location.hasAccuracy()) return null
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
