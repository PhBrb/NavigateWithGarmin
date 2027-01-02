package com.garmin.android.apps.connectiq.sample.comm.link

import android.content.SharedPreferences
import com.garmin.android.apps.connectiq.sample.comm.map.Tiles
import com.garmin.android.apps.connectiq.sample.comm.route.Route
import com.garmin.android.apps.connectiq.sample.comm.route.RouteProgress
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The lines that the phone adds to the page with time and battery on the watch, each a name and a value.
 * The watch shows whatever comes, up to five lines, so new ones need no new watch app.
 */
class InfoPage(
    private val settings: SharedPreferences,
    private val timeText: (Long) -> String,
    private val wayGuide: WayGuide? = null,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private var route: Route? = null
    private var progress: RouteProgress? = null
    private var saved = 0.0
    private var position: Pair<Double, Double>? = null

    /** Call with every position of the watch, so that the place on the route is known when it is needed. */
    @Synchronized
    fun onPosition(current: Route?, position: Tiles.Point?) {
        if (current !== route) {
            route = current
            progress = current?.let { RouteProgress(it, restore(it)) }
        }
        if (position == null) return
        val lat = 90 - position.y / Tiles.PER_DEGREE
        val lon = position.x / Tiles.PER_DEGREE - 180
        this.position = lat to lon
        val progress = progress
        progress?.onPosition(lat, lon)
        wayGuide?.onPosition(route, lat, lon, progress?.distance ?: 0.0, progress?.along)
        progress?.along?.let { if (abs(it - saved) > SAVE_METRES) save(it) }
    }

    /** The next walk on this route begins at its start. */
    @Synchronized
    fun forget() {
        settings.edit().remove(ROUTE).apply()
        progress = null
    }

    /** [speed] in metres per second is the average while walking, or null if the watch does not know it yet. */
    @Synchronized
    fun lines(speed: Double?): List<String> {
        val sunset = position?.let { (lat, lon) -> Sunset.of(clock(), lat, lon) }
        return routeLines(speed) + if (sunset == null) emptyList() else listOf("Sunset", timeText(sunset))
    }

    private fun routeLines(speed: Double?): List<String> {
        val progress = progress ?: return listOf("Route", "none")
        val left = progress.left ?: return listOf("To finish", UNKNOWN)
        val seconds = if (speed == null) null else left / speed
        val arrival = if (seconds == null || seconds > DAY_SECONDS) UNKNOWN else timeText(clock() + (seconds * 1000).toLong())
        val travelled = progress.along!!
        val off = progress.distance?.takeIf { it > WayGuide.FAR }
        return (if (off == null) emptyList() else listOf("Off route", metres(off))) +
            listOf("To finish", metres(left), "Travelled", ofTotal(travelled, travelled + left), "Arrival", arrival)
    }

    /** Android may end the app during a walk. Only a recent place helps, the next walk begins at the start. */
    private fun restore(route: Route) =
        if (settings.getLong(ROUTE, 0) == key(route) && clock() - settings.getLong(TIME, 0) in 0..KEEP_MS) {
            settings.getFloat(ALONG, 0f).toDouble().also { saved = it }
        } else {
            null
        }

    private fun save(along: Double) {
        saved = along
        settings.edit().putLong(ROUTE, key(route!!)).putLong(TIME, clock()).putFloat(ALONG, along.toFloat()).apply()
    }

    private fun key(route: Route) = route.lines.hashCode().toLong()

    companion object {
        private const val ROUTE = "progress_route"
        private const val TIME = "progress_time"
        private const val ALONG = "progress_along"
        private const val SAVE_METRES = 50
        private const val UNKNOWN = "-"
        private const val DAY_SECONDS = 86_400
        private const val KEEP_MS = 3 * 3600_000L

        /** Such as "4.2 of 11.3 km", with the unit only once where it is the same. */
        fun ofTotal(part: Double, total: Double): String {
            val (short, long) = metres(part) to metres(total)
            val unit = long.substringAfter(' ')
            return (if (short.endsWith(" $unit")) short.removeSuffix(" $unit") else short) + " of " + long
        }

        fun metres(metres: Double): String =
            if (metres < 995) "${(metres / 10).roundToInt() * 10} m"
            else String.format(Locale.getDefault(), if (metres < 99_950) "%.1f km" else "%.0f km", metres / 1000)
    }
}
