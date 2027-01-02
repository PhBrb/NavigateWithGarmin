package com.garmin.android.apps.connectiq.sample.comm

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.garmin.android.apps.connectiq.sample.comm.link.PhonePosition
import com.garmin.android.apps.connectiq.sample.comm.make.Areas
import com.garmin.android.apps.connectiq.sample.comm.make.Extract
import com.garmin.android.apps.connectiq.sample.comm.make.MakeMapService
import com.garmin.android.apps.connectiq.sample.comm.make.MapJob
import com.garmin.android.apps.connectiq.sample.comm.make.MapMaker
import com.garmin.android.apps.connectiq.sample.comm.make.OsmFile
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Chooses an area and where its data comes from. The [MakeMapService] does the work. */
class MakeMapActivity : AppCompatActivity() {
    /** A place the map is made around, or a whole route. */
    private class Place(val name: String, val area: (Double) -> MapMaker.Area, val hasSize: Boolean)
    private class Offer(val name: String, val label: String, val source: Uri, val coverage: Double?, val isHere: Boolean) {
        val complete get() = coverage == null || coverage > 0.999
    }

    private val app get() = application as NavigateApp
    private val refresh: () -> Unit = { show() }
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var locations: LocationManager
    private var place: Place? = null
    private var area: MapMaker.Area? = null
    private var offers = emptyList<Offer>()
    private var search = 0

    /** What the user has chosen, as long as it is offered. */
    private var picked: Uri? = null

    /** The name that the app has put into the field. The user may have changed it. */
    private var suggestedName = ""
    private var wasRunning = false

    private val askForLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (PhonePosition.isAllowed(this)) usePosition() else say(getString(R.string.make_no_permission))
    }
    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let(::addFile)
    }
    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            locations.removeUpdates(this)
            use(location)
        }

        // Android before version 11 needs all of these.
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit

        @Deprecated("Never called by newer versions of Android")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_make_map)
        locations = getSystemService(LOCATION_SERVICE) as LocationManager
        onClick(R.id.make_here) {
            if (PhonePosition.isAllowed(this)) {
                usePosition()
            } else {
                askForLocation.launch(
                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                )
            }
        }
        onClick(R.id.make_route) { useRoute() }
        onClick(R.id.make_search) { searchPlace() }
        findViewById<EditText>(R.id.make_place).setOnEditorActionListener { _, action, _ ->
            (action == EditorInfo.IME_ACTION_SEARCH).also { if (it) searchPlace() }
        }
        findViewById<RadioGroup>(R.id.make_size).setOnCheckedChangeListener { _, _ -> showArea() }
        // PBF files have no reliable type, so all files are offered.
        onClick(R.id.make_file) { pickFile.launch(arrayOf("*/*")) }
        findViewById<CompoundButton>(R.id.make_keep).apply {
            isChecked = app.keepDownloads
            setOnCheckedChangeListener { _, checked -> app.keepDownloads = checked }
        }
        onClick(R.id.make_page) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Extract.GEOFABRIK_PAGE)))
            } catch (e: ActivityNotFoundException) {
                say(Extract.GEOFABRIK_PAGE)
            }
        }
        onClick(R.id.make_start) {
            chosenOffer()?.let { start(it.source) }
        }
        onClick(R.id.make_cancel) { MakeMapService.cancel(this) }
        onClick(R.id.make_clear) {
            app.downloads.clear()
            showArea()
            show()
        }
    }

    override fun onStart() {
        super.onStart()
        app.addListener(refresh)
        show()
    }

    override fun onStop() {
        app.removeListener(refresh)
        locations.removeUpdates(listener)
        super.onStop()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun onClick(id: Int, action: () -> Unit) = findViewById<View>(id).setOnClickListener { action() }
    private fun say(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    // ---------------------------------------------------------------- where

    private fun usePosition() {
        try {
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .filter { it in locations.allProviders && locations.isProviderEnabled(it) }
            val known = providers.mapNotNull(locations::getLastKnownLocation).maxByOrNull { it.elapsedRealtimeNanos }
            if (known != null) {
                use(known)
            } else if (providers.isEmpty()) {
                say(getString(R.string.map_location_off))
            } else {
                findViewById<TextView>(R.id.make_area).setText(R.string.map_waiting)
                providers.forEach { locations.requestLocationUpdates(it, 1000L, 0f, listener) }
            }
        } catch (e: SecurityException) {
            say(getString(R.string.make_no_permission))
        }
    }

    private fun use(location: Location) = usePoint(getString(R.string.make_name_here), location.latitude, location.longitude)

    private fun usePoint(name: String, lat: Double, lon: Double) {
        choose(Place(name, { Areas.around(lat, lon, it) }, true))
    }

    private fun useRoute() {
        val route = app.library.state.route ?: return
        val points = route.lines.flatten().map { it.lat to it.lon }
        choose(Place(route.name ?: getString(R.string.route_unnamed), { Areas.around(points, ROUTE_MARGIN_KM) }, false))
    }

    private fun choose(new: Place) {
        place = new
        picked = null
        suggestName(new.name, always = true) // until there is something to get it from
        showArea()
    }

    private fun searchPlace() {
        val field = findViewById<EditText>(R.id.make_place)
        val text = field.text.toString().trim()
        if (text.isEmpty()) return
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(field.windowToken, 0)
        Areas.parseCoordinates(text)?.let { (lat, lon) ->
            usePoint(text, lat, lon)
            return
        }
        if (!Geocoder.isPresent()) {
            say(getString(R.string.make_no_search))
            return
        }
        inBackground({
            @Suppress("DEPRECATION") // the replacement needs Android 13
            Geocoder(this).getFromLocationName(text, 5).orEmpty()
        }) { found ->
            val places = found?.filter { it.hasLatitude() && it.hasLongitude() }
            when {
                places == null -> say(getString(R.string.make_search_failed))
                places.isEmpty() -> say(getString(R.string.make_not_found, text))
                places.size == 1 -> places[0].let { usePoint(it.featureName ?: text, it.latitude, it.longitude) }
                else -> AlertDialog.Builder(this)
                    .setItems(places.map { it.getAddressLine(0) ?: it.featureName ?: text }.toTypedArray()) { _, i ->
                        places[i].let { usePoint(it.featureName ?: text, it.latitude, it.longitude) }
                    }
                    .show()
            }
        }
    }

    /** Runs [work] on another thread, and [then] with its result, or with null if there was no connection. */
    private fun <T> inBackground(work: () -> T, then: (T?) -> Unit) = worker.execute {
        val result = try {
            work()
        } catch (e: IOException) {
            null
        }
        runOnUiThread { if (!isDestroyed) then(result) }
    }

    // ------------------------------------------------------- how big, and what from

    private fun showArea() {
        val place = place ?: return
        val size = SIZES[findViewById<RadioGroup>(R.id.make_size).checkedRadioButtonId] ?: 20.0
        val area = place.area(size)
        this.area = area
        findViewById<TextView>(R.id.make_area).text = getString(
            R.string.make_area, place.name, Areas.widthKm(area).roundToInt(), Areas.heightKm(area).roundToInt()
        )
        offers = emptyList()
        showOffers(getString(R.string.make_looking))
        val number = ++search
        // What is on the phone needs no connection, so it comes first.
        inBackground({ findFiles(area) }) { here ->
            if (number != search) return@inBackground
            offers = here.orEmpty()
            showOffers(getString(R.string.make_looking))
            inBackground({ findDownloads(area) }) { found ->
                if (number != search) return@inBackground
                offers = offers + found.orEmpty()
                showOffers(if (found.isNullOrEmpty() && offers.none { it.complete }) getString(R.string.make_no_offers) else null)
            }
        }
    }

    /** The .osm.pbf files on this phone that have at least a part of the area: downloads, and files the user has chosen. */
    private fun findFiles(area: MapMaker.Area): List<Offer> {
        val known = LISTS.flatMap { (url, parse) ->
            try {
                app.downloads.savedText(url)?.let(parse).orEmpty()
            } catch (e: Exception) {
                emptyList()
            }
        }
        val files = OsmFile.downloaded(app.downloads, known).map { it to Uri.parse(it.extract.url) } +
            app.osmFiles.mapNotNull { address ->
                val uri = Uri.parse(address)
                try {
                    openFile(uri, known) to uri
                } catch (e: Exception) { // deleted, or not allowed any more
                    null
                }
            }
        return files.mapNotNull { (file, uri) ->
            val coverage = file.coverage(area)
            if (coverage == 0.0) return@mapNotNull null
            val date = file.date?.let { DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it * 1000)) }
            val label = getString(R.string.make_file_offer, file.extract.name, file.size / 1e6) +
                (if (date == null) "" else getString(R.string.make_file_date, date)) + partOf(coverage)
            Offer(file.extract.name, label, uri, coverage, true)
        }.sortedWith(compareBy({ !it.complete }, { -(it.coverage ?: 0.0) }))
    }

    private fun openFile(uri: Uri, known: List<Extract>): OsmFile {
        val descriptor = contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("Cannot open file")
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor).use {
            val name = app.library.displayName(uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: getString(R.string.map_title)
            OsmFile.read(it.channel, name, uri.toString(), known)
        }
    }

    private fun partOf(coverage: Double?) =
        if (coverage == null || coverage > 0.999) "" else getString(R.string.make_offer_part, maxOf(1, (coverage * 100).toInt()))

    /** Remembers a file of the user and selects it. */
    private fun addFile(uri: Uri) {
        val area = area ?: return
        inBackground({
            try {
                val coverage = openFile(uri, emptyList()).coverage(area)
                if (coverage == 0.0) getString(R.string.make_file_elsewhere) else ""
            } catch (e: Exception) {
                getString(R.string.make_file_unusable)
            }
        }) { problem ->
            if (problem != "") {
                say(problem ?: getString(R.string.make_file_unusable))
                return@inBackground
            }
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) { // it can only be used until the app is closed
                Log.w(TAG, "Cannot keep the access to a file", e)
            }
            app.osmFiles = app.osmFiles + uri.toString()
            picked = uri
            showArea()
        }
    }

    private fun findDownloads(area: MapMaker.Area): List<Offer> {
        val downloads = app.downloads
        val extracts = LISTS.flatMap { (url, parse) ->
            try {
                parse(downloads.text(url))
            } catch (e: Exception) { // the other list may still work
                Log.w(TAG, "No list of extracts", e)
                emptyList()
            }
        }
        return Extract.candidates(extracts, area).mapNotNull { extract ->
            if (downloads.existing(extract.url) != null) return@mapNotNull null // it is in the other list
            val size = downloads.remoteSize(extract.url) ?: return@mapNotNull null
            val coverage = extract.coverage(area)
            val label = getString(R.string.make_offer, extract.name, extract.source, size / 1e6) + partOf(coverage)
            Offer(extract.name, label, Uri.parse(extract.url), coverage, false) to size
        }.sortedWith(compareBy({ !it.first.complete }, { it.second })).map { it.first }
    }

    private fun showOffers(message: String?) {
        val group = findViewById<RadioGroup>(R.id.make_offers)
        group.clearCheck()
        group.removeAllViews()
        for ((i, offer) in offers.withIndex()) {
            if (i == 0 || offer.isHere != offers[i - 1].isHere) {
                group.addView(TextView(this).apply {
                    setText(if (offer.isHere) R.string.make_on_phone else R.string.make_to_download)
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, 0)
                })
            }
            group.addView(RadioButton(this).apply {
                id = FIRST_OFFER + i
                text = offer.label
                setOnClickListener {
                    picked = offer.source
                    suggestName(offer.name)
                }
            })
        }
        val best = offers.firstOrNull { it.source == picked } ?: offers.firstOrNull { it.complete } ?: offers.firstOrNull()
        if (best != null) {
            group.check(FIRST_OFFER + offers.indexOf(best))
            suggestName(best.name)
        }
        val metered = (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered
        val view = findViewById<TextView>(R.id.make_message)
        view.text = message ?: if (metered) getString(R.string.make_metered) else ""
        view.visibility = if (view.text.isEmpty()) View.GONE else View.VISIBLE
        show()
    }

    private fun chosenOffer() =
        offers.getOrNull(findViewById<RadioGroup>(R.id.make_offers).checkedRadioButtonId - FIRST_OFFER)

    /** Does not replace what the user has typed, unless [always]. */
    private fun suggestName(name: String, always: Boolean = false) {
        val field = findViewById<EditText>(R.id.make_name)
        if (!always && field.text.toString() != suggestedName) return
        suggestedName = Areas.fileName(name)
        field.setText(suggestedName)
    }

    private fun start(source: Uri) {
        val area = area ?: return
        val typed = Areas.fileName(findViewById<EditText>(R.id.make_name).text.toString())
        val name = typed.ifEmpty { getString(R.string.map_title) }
        if (!app.library.ownMap(name).exists()) {
            MakeMapService.start(this, source, name, area)
            return
        }
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.make_replace_question, name))
            .setPositiveButton(R.string.make_replace) { _, _ -> MakeMapService.start(this, source, name, area) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------------- progress

    private fun show() {
        val job = app.mapJob
        val running = job is MapJob.Running
        if (wasRunning && !running) {
            wasRunning = false
            showArea() // the download is on the phone now
        }
        wasRunning = running
        findViewById<View>(R.id.make_form).visibility = if (running) View.GONE else View.VISIBLE
        findViewById<View>(R.id.make_running).visibility = if (running) View.VISIBLE else View.GONE
        findViewById<View>(R.id.make_route).isEnabled = app.library.state.route != null
        val hasPlace = place != null
        findViewById<View>(R.id.make_details).visibility = if (hasPlace) View.VISIBLE else View.GONE
        findViewById<View>(R.id.make_size).visibility = if (place?.hasSize == true) View.VISIBLE else View.GONE
        findViewById<View>(R.id.make_start).isEnabled = offers.isNotEmpty()
        val result = findViewById<TextView>(R.id.make_result)
        when (job) {
            is MapJob.Running -> {
                findViewById<TextView>(R.id.make_step).text = job.text
                findViewById<ProgressBar>(R.id.make_progress).apply {
                    isIndeterminate = job.percent < 0
                    progress = job.percent.coerceAtLeast(0)
                }
            }
            is MapJob.Done -> result.text = getString(R.string.make_done, job.name)
            is MapJob.Failed -> result.text = job.message
            MapJob.Idle -> result.text = ""
        }
        result.visibility = if (running || result.text.isEmpty()) View.GONE else View.VISIBLE
        showMaps(running)
        val used = app.downloads.usedBytes()
        findViewById<Button>(R.id.make_clear).apply {
            text = getString(R.string.make_clear, used / 1e6)
            visibility = if (used < 1_000_000 || running) View.GONE else View.VISIBLE
        }
    }

    private fun showMaps(running: Boolean) {
        val list = findViewById<LinearLayout>(R.id.make_maps)
        list.removeAllViews()
        val own = app.library.state.maps.filter { it.isOwn }
        for (map in own) {
            val row = layoutInflater.inflate(R.layout.row_map, list, false)
            row.findViewById<TextView>(R.id.row_name).text =
                getString(R.string.make_map, map.fileName.removeSuffix(".nwgmap"), map.size / 1e6) +
                    if (map.file.isRated) "" else getString(R.string.map_unrated)
            row.findViewById<View>(R.id.row_delete).apply {
                isEnabled = !running
                setOnClickListener {
                    AlertDialog.Builder(this@MakeMapActivity)
                        .setMessage(getString(R.string.make_delete_question, map.fileName.removeSuffix(".nwgmap")))
                        .setPositiveButton(R.string.make_delete) { _, _ -> app.library.deleteOwnMap(map.fileName) }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }
            list.addView(row)
        }
        findViewById<View>(R.id.make_maps_title).visibility = if (own.isEmpty()) View.GONE else View.VISIBLE
    }

    private companion object {
        const val TAG = "MakeMapActivity"
        val LISTS = listOf<Pair<String, (String) -> List<Extract>>>(
            Extract.BBBIKE_LIST to Extract::parseBbbike, Extract.GEOFABRIK_LIST to Extract::parseGeofabrik
        )
        const val ROUTE_MARGIN_KM = 3.0
        const val FIRST_OFFER = 1000
        val SIZES = mapOf(R.id.size_10 to 10.0, R.id.size_20 to 20.0, R.id.size_30 to 30.0, R.id.size_50 to 50.0)
    }
}
