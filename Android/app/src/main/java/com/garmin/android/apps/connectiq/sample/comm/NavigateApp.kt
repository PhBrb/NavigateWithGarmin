package com.garmin.android.apps.connectiq.sample.comm

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.format.DateFormat
import com.garmin.android.apps.connectiq.sample.comm.link.InfoPage
import com.garmin.android.apps.connectiq.sample.comm.link.LoadLog
import com.garmin.android.apps.connectiq.sample.comm.link.PositionSource
import com.garmin.android.apps.connectiq.sample.comm.link.TurnGuide
import com.garmin.android.apps.connectiq.sample.comm.link.WatchOptions
import com.garmin.android.apps.connectiq.sample.comm.link.WayGuide
import com.garmin.android.apps.connectiq.sample.comm.make.Downloads
import com.garmin.android.apps.connectiq.sample.comm.make.MapJob
import com.garmin.android.apps.connectiq.sample.comm.map.Library
import com.garmin.android.apps.connectiq.sample.comm.view.Legend
import java.io.File
import java.util.Date
import java.util.concurrent.Executors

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

    /** What the user should know about the phone's GPS for the watch, or null. Change it on the main thread. */
    var phonePosition: String? = null
        set(value) {
            if (field != value) {
                field = value
                notifyChanged()
            }
        }
    var serviceRunning = false

    /** The service ended because the watch app was closed, and starts again when this app is opened. */
    var stoppedByItself = false

    /** What came out of trying web requests, or null. Change it on the main thread. */
    var webTest: String? = null
        set(value) {
            field = value
            notifyChanged()
        }
    val loadLog by lazy {
        LoadLog(
            SystemClock::elapsedRealtime, savedRuns = settings.getString(RUNS, null)?.lines().orEmpty().filter { it.isNotEmpty() },
            saveRuns = { settings.edit().putString(RUNS, it.joinToString("\n")).apply() }
        )
    }

    /** Change it on the main thread. */
    var mapJob: MapJob = MapJob.Idle
        set(value) {
            field = value
            notifyChanged()
        }
    val downloads by lazy {
        // Not in the cache, where they were before version 2.38, because Android empties that when space gets low.
        val folder = File(noBackupFilesDir, "extracts")
        val old = File(cacheDir, "extracts")
        if (old.exists() && !folder.exists()) old.renameTo(folder)
        Downloads(folder, "NavigatePlusPlus (Android app)")
    }

    /** Addresses of .osm.pbf files that the user has chosen for a map, to offer them again. */
    var osmFiles: Set<String>
        get() = settings.getStringSet(OSM_FILES, null).orEmpty().toSet()
        set(value) = settings.edit().putStringSet(OSM_FILES, value).apply()

    /** Change it on the main thread. The legend itself remembers what is hidden. */
    @Volatile
    var options = WatchOptions()
        set(value) {
            field = value
            settings.edit().putString(SOURCE, value.source.name).putBoolean(COMPASS_NORTH, value.compassNorth)
                .putBoolean(ROADS_FIRST, value.roadsFirst).putBoolean(NOTIFY_CLOSED, value.notifyClosed)
                .putBoolean(TURNS, value.turns).putBoolean(IGNORE_COMPASS, value.ignoreCompass).apply()
            notifyChanged()
        }

    /** Whether an extract stays on the phone after a map was made from it. */
    var keepDownloads: Boolean
        get() = settings.getBoolean(KEEP_DOWNLOADS, true)
        set(value) = settings.edit().putBoolean(KEEP_DOWNLOADS, value).apply()

    /** Whether the service ends some time after the watch app was closed. */
    var stopAfterGoodbye: Boolean
        get() = settings.getBoolean(STOP_AFTER_GOODBYE, true)
        set(value) = settings.edit().putBoolean(STOP_AFTER_GOODBYE, value).apply()
    private val settings by lazy { getSharedPreferences("watch", MODE_PRIVATE) }

    val infoPage by lazy { InfoPage(settings, { DateFormat.getTimeFormat(this).format(Date(it)) }, wayGuide) }

    val turnGuide by lazy { TurnGuide(library::tile, { searches.execute(it) }) { main.post { notifyChanged() } } }

    /** Finding a way back or the turns may take seconds, and the map for the watch is more urgent. */
    private val searches = Executors.newSingleThreadExecutor { task ->
        Thread(task, "searches").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    val wayGuide by lazy {
        val texts = WayGuide.Texts(
            { getString(R.string.way_question, InfoPage.metres(it)) }, getString(R.string.way_searching),
            { metres, alpine, isRated ->
                listOfNotNull(
                    getString(R.string.way_found, InfoPage.metres(metres)),
                    if (alpine > 0) getString(R.string.way_alpine, InfoPage.metres(maxOf(alpine, 10.0))) else null,
                    if (isRated) null else getString(R.string.way_unrated)
                ).joinToString("\n")
            },
            getString(R.string.way_none), getString(R.string.way_dangerous), getString(R.string.way_on_route)
        )
        WayGuide(library::tile, texts, { searches.execute(it) }, isRated = library::isRated)
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()

    override fun onCreate() {
        super.onCreate()
        val source = PositionSource.values().firstOrNull { it.name == settings.getString(SOURCE, null) }
        options = WatchOptions(source ?: PositionSource.WATCH, settings.getBoolean(COMPASS_NORTH, false),
            settings.getBoolean(ROADS_FIRST, true), settings.getBoolean(NOTIFY_CLOSED, true),
            settings.getBoolean(TURNS, true), settings.getBoolean(IGNORE_COMPASS, false), Legend.hidden(this))
        watchStatus = getString(R.string.watch_stopped)
        library = Library(this) {
            library.state.let { turnGuide.prepare(it.route, it.dataId) }
            main.post { notifyChanged() }
        }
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
        const val RUNS = "runs"
        const val COMPASS_NORTH = "compass_north"
        const val ROADS_FIRST = "roads_first"
        const val NOTIFY_CLOSED = "reopen" // its name in older versions
        const val TURNS = "turns"
        const val IGNORE_COMPASS = "ignore_compass"
        const val STOP_AFTER_GOODBYE = "stop_after_goodbye"
        const val OSM_FILES = "osm_files"
        const val KEEP_DOWNLOADS = "keep_downloads"
    }
}
