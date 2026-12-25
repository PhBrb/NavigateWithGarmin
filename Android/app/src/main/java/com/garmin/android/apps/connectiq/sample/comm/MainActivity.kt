package com.garmin.android.apps.connectiq.sample.comm

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.CompoundButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.garmin.android.apps.connectiq.sample.comm.link.PhonePosition
import com.garmin.android.apps.connectiq.sample.comm.link.PositionSource
import com.garmin.android.apps.connectiq.sample.comm.link.WatchService
import com.garmin.android.apps.connectiq.sample.comm.map.Library
import java.text.DateFormat
import java.util.Date

class MainActivity : AppCompatActivity() {
    private val app get() = application as NavigateApp
    private val refresh: () -> Unit = { show() }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        uri?.let { app.library.chooseFolder(it) }
    }
    private val pickRoute = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let {
            app.library.chooseRoute(it) {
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
        onClick(R.id.open_on_watch) { WatchService.start(this, openOnWatch = true) }
        onClick(R.id.start_stop) {
            if (app.serviceRunning) WatchService.stop(this) else WatchService.start(this)
        }
        // GPX files have no reliable type, so all files are offered.
        onClick(R.id.choose_route) { pickRoute.launch(arrayOf("*/*")) }
        onClick(R.id.remove_route) { app.library.removeRoute() }
        onClick(R.id.choose_folder) { pickFolder.launch(null) }

        onClick(R.id.watch_help) { startActivity(Intent(this, HelpActivity::class.java)) }
        onClick(R.id.make_map) { startActivity(Intent(this, MakeMapActivity::class.java)) }
        onClick(R.id.open_map) { startActivity(Intent(this, MapActivity::class.java)) }

        findViewById<CompoundButton>(R.id.compass_north).apply {
            isChecked = app.options.compassNorth
            setOnCheckedChangeListener { _, checked -> app.options = app.options.copy(compassNorth = checked) }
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
        if (app.serviceRunning && app.options.source != PositionSource.WATCH) WatchService.start(this)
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

    private fun show() {
        val state = app.library.state
        findViewById<TextView>(R.id.watch_status).text = app.watchStatus
        findViewById<Button>(R.id.start_stop).setText(if (app.serviceRunning) R.string.stop else R.string.start)
        findViewById<View>(R.id.open_on_watch).isEnabled = app.serviceRunning

        findViewById<TextView>(R.id.position_status).apply {
            text = app.phonePosition
            visibility = if (app.phonePosition == null) View.GONE else View.VISIBLE
        }

        val route = state.route
        findViewById<TextView>(R.id.route_status).text = if (route == null) {
            getString(R.string.route_none)
        } else {
            getString(R.string.route_info, route.name ?: getString(R.string.route_unnamed), route.lengthMetres / 1000)
        }
        findViewById<View>(R.id.remove_route).isEnabled = route != null

        val date = DateFormat.getDateInstance(DateFormat.MEDIUM)
        val lines = state.maps.map {
            getString(R.string.map_info, it.fileName.removeSuffix(".nwgmap"), it.size / 1e6, date.format(Date(it.created)))
        } + state.failed.map { getString(R.string.map_failed, it) }
        val folder = when (state.folder) {
            Library.Folder.LOADING -> R.string.maps_loading
            Library.Folder.NONE -> if (lines.isEmpty()) R.string.maps_no_folder else null
            Library.Folder.UNREACHABLE -> R.string.maps_unreachable
            Library.Folder.READY -> if (lines.isEmpty()) R.string.maps_empty else null
        }
        findViewById<TextView>(R.id.map_status).text = (lines + listOfNotNull(folder?.let(::getString))).joinToString("\n")
    }

    private companion object {
        val SOURCES = mapOf(
            PositionSource.WATCH to R.id.source_watch,
            PositionSource.PHONE to R.id.source_phone,
            PositionSource.BOTH to R.id.source_both
        )
        val LOCATION_PERMISSIONS =
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    }
}
