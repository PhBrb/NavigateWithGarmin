package com.garmin.android.apps.connectiq.sample.comm

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import com.garmin.android.apps.connectiq.sample.comm.link.PhonePosition
import com.garmin.android.apps.connectiq.sample.comm.link.PositionSource
import com.garmin.android.apps.connectiq.sample.comm.link.WatchService
import com.garmin.android.apps.connectiq.sample.comm.map.Library
import com.garmin.android.apps.connectiq.sample.comm.route.RouteFiles
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private val app get() = application as NavigateApp
    private val refresh: () -> Unit = { show() }
    private lateinit var buttonTextColors: ColorStateList
    private var buttonColor = 0

    /** What the list of routes shows, and the route that is marked there. */
    private var shownRoutes: Pair<List<RouteFiles.Entry>, String?>? = null
    private var markedRoute: String? = null

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        uri?.let { app.library.chooseFolder(it) }
    }
    private val pickRoute = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let {
            app.library.addRoute(it) {
                runOnUiThread { Toast.makeText(app, R.string.route_failed, Toast.LENGTH_LONG).show() }
            }
        }
    }
    // Android only handles one question at a time.
    private val askForNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        askForLostPermission()
    }

    private val askForLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val sources = findViewById<RadioGroup>(R.id.position_source)
        if (it.isEmpty()) { // interrupted without an answer
            sources.check(SOURCES.getValue(app.options.source))
        } else if (PhonePosition.isAllowed(this)) {
            useSource(SOURCES.entries.first { it.value == sources.checkedRadioButtonId }.key)
        } else {
            Toast.makeText(this, R.string.source_no_permission, Toast.LENGTH_LONG).show()
            sources.check(SOURCES.getValue(PositionSource.WATCH))
        }
    }

    /** Android takes the permission back when it was only given once. */
    private fun askForLostPermission() {
        if (app.options.source != PositionSource.WATCH && !PhonePosition.isAllowed(this)) {
            askForLocation.launch(LOCATION_PERMISSIONS)
        }
    }

    private fun useSource(source: PositionSource) {
        app.options = app.options.copy(source = source)
        // The service has to tell Android whether it uses the location.
        if (app.serviceRunning) WatchService.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        buttonTextColors = findViewById<Button>(R.id.start_stop).textColors
        buttonColor = TypedValue().also { theme.resolveAttribute(androidx.appcompat.R.attr.colorButtonNormal, it, true) }
            .let { if (it.resourceId != 0) ContextCompat.getColor(this, it.resourceId) else it.data }
        onClick(R.id.open_on_watch) { WatchService.start(this, openOnWatch = true) }
        onClick(R.id.start_stop) {
            if (app.serviceRunning) WatchService.stop(this) else WatchService.start(this)
        }
        // GPX files have no reliable type, so all files are offered.
        onClick(R.id.choose_route) { pickRoute.launch(arrayOf("*/*")) }
        onClick(R.id.choose_folder) { pickFolder.launch(null) }

        onClick(R.id.watch_help) { startActivity(Intent(this, HelpActivity::class.java)) }
        onClick(R.id.make_map) { startActivity(Intent(this, MakeMapActivity::class.java)) }
        onClick(R.id.open_map) { startActivity(Intent(this, MapActivity::class.java)) }

        findViewById<TextView>(R.id.version).text = getString(R.string.version, versionOf(packageName))
        onClick(R.id.share_loads) { shareLoads() }
        onClick(R.id.try_reopen) { WatchService.tryNotification(this) }
        onClick(R.id.web_test) { WatchService.testWeb(this) }
        onClick(R.id.clear_loads) {
            app.loadLog.clear()
            show()
        }

        findViewById<CompoundButton>(R.id.ignore_compass).apply {
            isChecked = app.options.ignoreCompass
            setOnCheckedChangeListener { _, checked -> app.options = app.options.copy(ignoreCompass = checked) }
        }
        findViewById<CompoundButton>(R.id.compass_north).apply {
            isChecked = app.options.compassNorth
            setOnCheckedChangeListener { _, checked -> app.options = app.options.copy(compassNorth = checked) }
        }
        findViewById<CompoundButton>(R.id.roads_first).apply {
            isChecked = app.options.roadsFirst
            setOnCheckedChangeListener { _, checked -> app.options = app.options.copy(roadsFirst = checked) }
        }
        findViewById<CompoundButton>(R.id.turns).apply {
            isChecked = app.options.turns
            setOnCheckedChangeListener { _, checked -> app.options = app.options.copy(turns = checked) }
        }
        findViewById<CompoundButton>(R.id.reopen).apply {
            isChecked = app.options.reopen
            setOnCheckedChangeListener { _, checked -> app.options = app.options.copy(reopen = checked) }
        }
        findViewById<CompoundButton>(R.id.stop_after_goodbye).apply {
            isChecked = app.stopAfterGoodbye
            setOnCheckedChangeListener { _, checked -> app.stopAfterGoodbye = checked }
        }
        val sources = findViewById<RadioGroup>(R.id.position_source)
        sources.check(SOURCES.getValue(app.options.source))
        sources.setOnCheckedChangeListener { _, id ->
            val source = SOURCES.entries.first { it.value == id }.key
            if (source == PositionSource.WATCH || PhonePosition.isAllowed(this)) {
                useSource(source)
            } else {
                askForLocation.launch(LOCATION_PERMISSIONS)
            }
        }

        if (savedInstanceState == null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                askForNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                askForLostPermission()
            }
            WatchService.start(this)
        } else {
            askForLostPermission()
        }
    }

    override fun onStart() {
        super.onStart()
        app.addListener(refresh)
        app.library.reload()
        // After a restart in the background Android keeps the location from the service until the app is seen.
        if (app.stoppedByItself || app.serviceRunning && app.options.source != PositionSource.WATCH) WatchService.start(this)
        show()
    }

    override fun onStop() {
        app.removeListener(refresh)
        super.onStop()
    }

    private fun onClick(id: Int, action: () -> Unit) = findViewById<View>(id).setOnClickListener {
        try {
            action()
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, e.localizedMessage, Toast.LENGTH_LONG).show()
        }
    }

    private fun versionOf(name: String) = try {
        packageManager.getPackageInfo(name, 0).versionName
    } catch (e: PackageManager.NameNotFoundException) {
        "?"
    }

    private fun shareLoads() {
        val about = "Navigate++ ${versionOf(packageName)}, Garmin Connect ${versionOf(GARMIN_CONNECT)}, " +
            "Android ${Build.VERSION.RELEASE}, roads first ${if (app.options.roadsFirst) "on" else "off"}"
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.loads_subject))
            .putExtra(Intent.EXTRA_TEXT, about + "\n" + app.loadLog.text())
        startActivity(Intent.createChooser(send, null))
    }

    private fun showLoads() {
        findViewById<TextView>(R.id.web_test_result).text = app.webTest ?: getString(R.string.web_test_info)
        val loads = app.loadLog.summary()
        findViewById<TextView>(R.id.loads).text = if (loads == null) {
            getString(R.string.loads_none)
        } else {
            getString(
                R.string.loads_summary, loads.answers, loads.bytes / 1000.0, loads.prepareMs / 1000.0,
                loads.nextMs / 1000.0, loads.slowestMs / 1000.0, loads.bytesPerSecond / 1000.0
            )
        } + app.loadLog.lastRun()?.let { "\n\n$it." }.orEmpty()
    }

    /** The rows are only made again after a change, because this is called often and would interrupt a tap. */
    private fun showRoutes(state: Library.State) {
        val routes = state.routes to state.selectedRoute
        if (routes == shownRoutes || state.folder == Library.Folder.LOADING) return
        shownRoutes = routes
        val list = findViewById<LinearLayout>(R.id.routes)
        list.removeAllViews()
        for (entry in state.routes) {
            val row = layoutInflater.inflate(R.layout.row_route, list, false)
            row.findViewById<CheckBox>(R.id.row_route).apply {
                text = getString(R.string.route_info, entry.name, entry.lengthMetres / 1000)
                tag = entry.fileName
                // At most one is marked. Tapping that one leaves no route.
                setOnClickListener {
                    markRoute(if (markedRoute == entry.fileName) null else entry.fileName)
                    app.library.selectRoute(markedRoute)
                }
            }
            row.findViewById<View>(R.id.row_remove).apply {
                contentDescription = getString(R.string.remove_route_name, entry.name)
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setMessage(getString(R.string.remove_route_question, entry.name))
                        .setPositiveButton(R.string.remove_route) { _, _ -> app.library.removeRoute(entry.fileName) }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            list.addView(row)
        }
        markRoute(state.selectedRoute)
    }

    private fun markRoute(fileName: String?) {
        markedRoute = fileName
        val list = findViewById<LinearLayout>(R.id.routes)
        for (i in 0 until list.childCount) {
            list.getChildAt(i).findViewById<CheckBox>(R.id.row_route).apply { isChecked = tag == fileName }
        }
        findViewById<TextView>(R.id.route_status).setText(when {
            list.childCount == 0 -> R.string.route_empty
            fileName == null -> R.string.route_none
            else -> R.string.route_selected
        })
    }

    private fun show() {
        showLoads()
        val state = app.library.state
        findViewById<TextView>(R.id.watch_status).text = app.watchStatus
        findViewById<Button>(R.id.start_stop).apply {
            setText(if (app.serviceRunning) R.string.stop else R.string.start)
            // Without the connection the watch gets nothing, so this should be hard to miss.
            ViewCompat.setBackgroundTintList(this, ColorStateList.valueOf(if (app.serviceRunning) buttonColor else STOPPED_COLOR))
            setTextColor(if (app.serviceRunning) buttonTextColors else ColorStateList.valueOf(Color.WHITE))
        }
        findViewById<View>(R.id.open_on_watch).isEnabled = app.serviceRunning

        findViewById<TextView>(R.id.position_status).text = when {
            app.options.source == PositionSource.WATCH -> getString(R.string.phone_gps_not_used)
            else -> app.phonePosition ?: getString(R.string.phone_gps_stopped)
        }

        showRoutes(state)
        findViewById<TextView>(R.id.turns_status).text = turnsStatus(state)

        val date = DateFormat.getDateInstance(DateFormat.MEDIUM)
        val lines = state.maps.map {
            getString(R.string.map_info, it.fileName.removeSuffix(".nwgmap"), it.size / 1e6, date.format(Date(it.created))) +
                if (it.file.isRated) "" else getString(R.string.map_unrated)
        } + state.failed.map { getString(R.string.map_failed, it) } +
            (if (state.maps.all { it.file.isRated }) emptyList() else listOf("", getString(R.string.maps_unrated))) +
            if (state.maps.all { it.file.hasFields }) emptyList() else listOf("", getString(R.string.maps_no_fields))
        val folder = when (state.folder) {
            Library.Folder.LOADING -> R.string.maps_loading
            Library.Folder.NONE -> if (lines.isEmpty()) R.string.maps_no_folder else null
            Library.Folder.UNREACHABLE -> R.string.maps_unreachable
            Library.Folder.READY -> if (lines.isEmpty()) R.string.maps_empty else null
        }
        findViewById<TextView>(R.id.map_status).text = (lines + listOfNotNull(folder?.let(::getString))).joinToString("\n")
    }

    private fun turnsStatus(state: Library.State): String {
        if (state.route == null) return getString(R.string.turns_no_route)
        if (state.maps.isEmpty()) return getString(R.string.turns_no_map)
        val found = app.turnGuide.result ?: return getString(R.string.turns_searching)
        val percent = (found.followed * 100).roundToInt()
        return getString(R.string.turns_found, found.turns.size) +
            if (percent < 98) " " + getString(R.string.turns_partly, 100 - percent) else ""
    }

    private companion object {
        const val GARMIN_CONNECT = "com.garmin.android.apps.connectmobile"
        const val STOPPED_COLOR = 0xFFC62828.toInt()
        val SOURCES = mapOf(
            PositionSource.WATCH to R.id.source_watch,
            PositionSource.PHONE to R.id.source_phone,
            PositionSource.BOTH to R.id.source_both
        )
        val LOCATION_PERMISSIONS =
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    }
}
