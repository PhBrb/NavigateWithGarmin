package com.garmin.android.apps.connectiq.sample.comm

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.SystemClock
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.garmin.android.apps.connectiq.sample.comm.map.Library
import com.garmin.android.apps.connectiq.sample.comm.view.Legend
import com.garmin.android.apps.connectiq.sample.comm.view.MapView

/** The map with the route and the phone's own position. Works without a watch. */
class MapActivity : AppCompatActivity() {
    private val app get() = application as NavigateApp
    private val refresh: () -> Unit = { showData() }
    private lateinit var map: MapView
    private lateinit var locations: LocationManager
    private var location: Location? = null
    private var dataId = 0

    private val closeLegend = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = showLegend(false)
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) = onLocation(location)

        // Android before version 11 needs all of these.
        override fun onProviderEnabled(provider: String) = showStatus()
        override fun onProviderDisabled(provider: String) = showStatus()

        @Deprecated("Never called by newer versions of Android")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    private val askForLocation =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { startLocation() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_map)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        locations = getSystemService(LOCATION_SERVICE) as LocationManager
        map = findViewById(R.id.map)
        map.tiles = app.library::tile
        map.onFollowChanged = { showStatus() }
        findViewById<View>(R.id.zoom_in).setOnClickListener { map.zoomBy(0.5) }
        findViewById<View>(R.id.zoom_out).setOnClickListener { map.zoomBy(2.0) }
        findViewById<View>(R.id.my_position).setOnClickListener {
            if (hasPermission()) map.follow() else requestPermission()
            showStatus()
        }
        findViewById<View>(R.id.show_route).setOnClickListener {
            app.library.state.route?.lines?.first()?.first()?.let { map.show(it.lat, it.lon) }
            showStatus()
        }
        val legend = Legend(findViewById(R.id.legend_list)) {
            map.hidden = it
            // The watch loads its map again after a change, so it gets several of them together.
            map.removeCallbacks(tellWatch)
            map.postDelayed(tellWatch, TELL_WATCH_MS)
        }
        map.hidden = legend.hidden
        findViewById<View>(R.id.legend_all).setOnClickListener { legend.setAll(true) }
        findViewById<View>(R.id.legend_none).setOnClickListener { legend.setAll(false) }
        findViewById<View>(R.id.legend_close).setOnClickListener { showLegend(false) }
        onBackPressedDispatcher.addCallback(this, closeLegend)
        if (savedInstanceState == null && !hasPermission()) requestPermission()
    }

    override fun onStart() {
        super.onStart()
        app.addListener(refresh)
        showData()
        startLocation()
    }

    override fun onStop() {
        map.removeCallbacks(tellWatch)
        tellWatch.run()
        app.removeListener(refresh)
        locations.removeUpdates(listener)
        super.onStop()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, R.id.legend, 0, R.string.legend).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId != R.id.legend) return super.onOptionsItemSelected(item)
        showLegend(!closeLegend.isEnabled)
        return true
    }

    private val tellWatch = Runnable {
        if (app.options.hidden != map.hidden) app.options = app.options.copy(hidden = map.hidden)
    }

    /** The legend takes the lower half, so that the effect on the map can be seen. */
    private fun showLegend(visible: Boolean) {
        findViewById<View>(R.id.legend).visibility = if (visible) View.VISIBLE else View.GONE
        closeLegend.isEnabled = visible
    }

    private fun isGranted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun hasPermission() = isGranted(Manifest.permission.ACCESS_COARSE_LOCATION) ||
        isGranted(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun requestPermission() = askForLocation.launch(
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    )

    @SuppressLint("MissingPermission") // checked by usableProviders
    private fun startLocation() {
        locations.removeUpdates(listener)
        for (provider in usableProviders()) {
            // The last known place lets the map start before GPS has found the position.
            locations.getLastKnownLocation(provider)?.let(::onLocation)
            locations.requestLocationUpdates(provider, 1000L, 1f, listener)
        }
        showStatus()
    }

    /** GPS, and the coarser network position that is known sooner. */
    private fun usableProviders() = locations.allProviders.filter {
        when (it) {
            LocationManager.GPS_PROVIDER -> isGranted(Manifest.permission.ACCESS_FINE_LOCATION)
            LocationManager.NETWORK_PROVIDER -> hasPermission()
            else -> false
        }
    }

    private fun onLocation(new: Location) {
        val old = location
        if (old != null) {
            val newer = new.elapsedRealtimeNanos - old.elapsedRealtimeNanos
            // A network position must not replace a GPS position unless that has become old.
            val worse = new.provider != LocationManager.GPS_PROVIDER && old.provider == LocationManager.GPS_PROVIDER
            if (newer < if (worse) GPS_LOST_NANOS else 0L) return
        }
        location = new
        map.setLocation(new)
        showStatus()
    }

    private fun showData() {
        val state = app.library.state
        if (state.dataId != dataId) {
            dataId = state.dataId
            map.reload()
        }
        map.turns = app.turnGuide.result?.turns.orEmpty()
        if (map.centre == null) {
            val start = state.route?.lines?.first()?.first()
            val box = state.maps.firstOrNull()?.box
            if (start != null) {
                map.lookAt(start.lat, start.lon)
            } else if (box != null) {
                map.lookAt((box.south + box.north) / 2, (box.west + box.east) / 2)
            }
        }
        findViewById<View>(R.id.show_route).isEnabled = state.route != null
        findViewById<View>(R.id.legend_unrated).visibility = if (state.maps.all { it.file.isRated }) View.GONE else View.VISIBLE
        findViewById<View>(R.id.legend_no_fields).visibility = if (state.maps.all { it.file.hasFields }) View.GONE else View.VISIBLE
        showStatus()
    }

    private fun showStatus() {
        val state = app.library.state
        val here = location
        val age = if (here == null) 0 else SystemClock.elapsedRealtimeNanos() - here.elapsedRealtimeNanos
        val text = when {
            state.folder == Library.Folder.LOADING -> R.string.maps_loading
            state.maps.isEmpty() -> R.string.map_none
            !hasPermission() -> R.string.map_no_permission
            usableProviders().none(locations::isProviderEnabled) -> R.string.map_location_off
            here == null || age > GPS_LOST_NANOS -> R.string.map_waiting
            state.maps.none { it.box?.contains(here.latitude, here.longitude) == true } -> R.string.map_not_here
            else -> null
        }
        val view = findViewById<TextView>(R.id.map_message)
        view.visibility = if (text == null) View.GONE else View.VISIBLE
        if (text != null) view.setText(text)
        findViewById<View>(R.id.my_position).isEnabled = !map.following || !hasPermission()
    }

    private companion object {
        const val GPS_LOST_NANOS = 20_000_000_000L
        const val TELL_WATCH_MS = 2000L
    }
}
