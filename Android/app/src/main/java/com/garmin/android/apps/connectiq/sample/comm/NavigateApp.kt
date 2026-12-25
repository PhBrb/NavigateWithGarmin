package com.garmin.android.apps.connectiq.sample.comm

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.garmin.android.apps.connectiq.sample.comm.link.PositionSource
import com.garmin.android.apps.connectiq.sample.comm.link.WatchOptions
import com.garmin.android.apps.connectiq.sample.comm.map.Library

/** Holds what the screen and the background service share. */
class NavigateApp : Application() {
    lateinit var library: Library
        private set

    /** What the user should know about the watch. Change it on the main thread. */
    var watchStatus: String = ""
        set(value) {
            field = value
            notifyChanged()
        }
    var serviceRunning = false

    /** Change it on the main thread. */
    @Volatile
    var options = WatchOptions()
        set(value) {
            field = value
            settings.edit().putString(SOURCE, value.source.name).putBoolean(COMPASS_NORTH, value.compassNorth).apply()
            notifyChanged()
        }
    private val settings by lazy { getSharedPreferences("watch", MODE_PRIVATE) }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()

    override fun onCreate() {
        super.onCreate()
        val source = PositionSource.values().firstOrNull { it.name == settings.getString(SOURCE, null) }
        options = WatchOptions(source ?: PositionSource.WATCH, settings.getBoolean(COMPASS_NORTH, false))
        watchStatus = getString(R.string.watch_stopped)
        library = Library(this) { main.post { notifyChanged() } }
        library.reload()
    }

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    private fun notifyChanged() = listeners.toList().forEach { it() }

    private companion object {
        const val SOURCE = "source"
        const val COMPASS_NORTH = "compass_north"
    }
}
