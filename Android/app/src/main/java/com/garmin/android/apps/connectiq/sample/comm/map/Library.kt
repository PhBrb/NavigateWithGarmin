package com.garmin.android.apps.connectiq.sample.comm.map

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.util.Log
import com.garmin.android.apps.connectiq.sample.comm.route.Route
import com.garmin.android.apps.connectiq.sample.comm.route.RouteFiles
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.Executors

/**
 * The maps made by this app, those in the chosen folder, and the routes. Files are read on a background thread,
 * [onChange] is called from there.
 */
class Library(private val context: Context, private val onChange: () -> Unit) {
    enum class Folder { NONE, LOADING, READY, UNREACHABLE }

    /** [folder] is null for maps that this app has made. */
    private data class Source(val folder: Uri?, val id: String, val name: String, val size: Long, val modified: Long)
    class LoadedMap(val fileName: String, val size: Long, val created: Long, val isOwn: Boolean, val file: MapFile) {
        /** The area of the map in degrees. */
        val box: Box? = file.info.optJSONArray("bbox")?.takeIf { it.length() == 4 }
            ?.let { Box(it.optDouble(0), it.optDouble(1), it.optDouble(2), it.optDouble(3)) }
    }

    class Box(val west: Double, val south: Double, val east: Double, val north: Double) {
        fun contains(lat: Double, lon: Double) = lat in south..north && lon in west..east
    }

    /** Everything that belongs together, replaced as a whole. */
    class State(
        val folder: Folder = Folder.LOADING,
        val maps: List<LoadedMap> = emptyList(),
        val failed: List<String> = emptyList(),
        val routes: List<RouteFiles.Entry> = emptyList(),
        val selectedRoute: String? = null, // its file name
        val route: Route? = null,
        val dataId: Int = 0
    )

    @Volatile
    var state = State()
        private set

    private val worker = Executors.newSingleThreadExecutor()
    private val settings = context.getSharedPreferences("library", Context.MODE_PRIVATE)
    private val routes = RouteFiles(File(context.filesDir, "routes"), File(context.filesDir, "route.gpx"),
        { settings.getString(ROUTE, null) }, { settings.edit().putString(ROUTE, it).apply() })
    private val ownFolder = File(context.noBackupFilesDir, "maps") // too big for the backup of Android
    private var sources: List<Source>? = null

    /** Looks for new, changed and removed files. */
    fun reload() = worker.execute { load() }

    fun chooseFolder(uri: Uri) {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        settings.edit().putString(FOLDER, uri.toString()).apply()
        reload()
    }

    /** Where a map made by this app belongs. Call [reload] after writing it. */
    fun ownMap(name: String): File = File(ownFolder.apply { mkdirs() }, name + EXTENSION)

    fun deleteOwnMap(fileName: String) = worker.execute {
        File(ownFolder, fileName).delete()
        load()
    }

    /** Keeps a copy of the route and selects it. [onFailure] runs on the worker thread. */
    fun addRoute(uri: Uri, onFailure: () -> Unit) = worker.execute {
        try {
            routes.add(displayName(uri) ?: "") {
                context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open file")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Route not readable", e)
            onFailure()
        }
        load()
    }

    /** Null selects no route. */
    fun selectRoute(fileName: String?) = worker.execute {
        routes.select(fileName)
        load()
    }

    /** Selects no route, unless another one than [route] was selected meanwhile. */
    fun finishRoute(route: Route) = worker.execute {
        if (state.route === route) {
            routes.select(null)
            load()
        }
    }

    fun removeRoute(fileName: String) = worker.execute {
        routes.remove(fileName)
        load()
    }

    private fun displayName(uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: RuntimeException) { // only the name is missing then
        null
    }

    /** All shapes of a tile, the route first. */
    fun tile(x: Int, y: Int): ByteArray {
        val current = state
        val route = current.route?.tile(x, y) ?: ByteArray(0)
        val map = mapTile(current, x, y)?.second
        return if (map == null) route else route + map
    }

    /** Whether the map of this tile knows difficult paths. Also true where there is no map. */
    fun isRated(x: Int, y: Int) = mapTile(state, x, y)?.first?.file?.isRated ?: true

    /** The best map of a tile, with its shapes. */
    private fun mapTile(current: State, x: Int, y: Int): Pair<LoadedMap, ByteArray>? {
        val found = current.maps.mapNotNull {
            try {
                it.file.tile(x, y)?.let { shapes -> it to shapes }
            } catch (e: IOException) {
                Log.w(TAG, "Cannot read ${it.fileName}", e)
                null
            }
        }
        // An older map of the same place must not hide the difficult paths. Where maps overlap at a border, one of
        // them may only have part of the tile.
        return found.maxWithOrNull(compareBy({ it.first.file.isRated }, { it.first.file.hasFields }, { it.second.size }))
    }

    private fun load() {
        val entries = routes.list()
        val route = routes.route
        val folder = settings.getString(FOLDER, null)?.let(Uri::parse)
        val found = try {
            if (folder == null) emptyList() else listMaps(folder)
        } catch (e: Exception) { // providers throw all sorts of things for a missing folder
            Log.w(TAG, "Map folder not readable", e)
            null
        }
        val status = when {
            folder == null -> Folder.NONE
            found == null -> Folder.UNREACHABLE
            else -> Folder.READY
        }
        val all = listOwnMaps() + found.orEmpty()
        val old = state
        var maps = old.maps
        var failed = old.failed
        if (all != sources) {
            val opened = mutableListOf<LoadedMap>()
            failed = all.filter { source ->
                try {
                    opened += open(source)
                    false
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot open ${source.name}", e)
                    true
                }
            }.map { it.name }
            maps = opened
            sources = all
        }
        val dataId = (listOf(routes.stamp) + sources.orEmpty()).hashCode() and 0x3fffffff
        state = State(status, maps, failed, entries, settings.getString(ROUTE, null).takeIf { route != null }, route, dataId)
        if (maps !== old.maps) old.maps.forEach { it.file.close() }
        onChange()
    }

    private fun listOwnMaps(): List<Source> = ownFolder.listFiles().orEmpty().filter { it.name.endsWith(EXTENSION) }
        .map { Source(null, it.path, it.name, it.length(), it.lastModified()) }.sortedBy { it.name }

    private fun listMaps(folder: Uri): List<Source> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
        val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED
        )
        val cursor = context.contentResolver.query(children, columns, null, null, null)
            ?: throw IOException("Folder not available")
        return cursor.use {
            val found = mutableListOf<Source>()
            while (it.moveToNext()) {
                val name = it.getString(1) ?: continue
                if (name.endsWith(EXTENSION, ignoreCase = true)) {
                    found += Source(folder, it.getString(0), name, it.getLong(2), it.getLong(3))
                }
            }
            found.sortedBy { map -> map.name }
        }
    }

    private fun open(source: Source): LoadedMap {
        val uri = source.folder?.let { DocumentsContract.buildDocumentUriUsingTree(it, source.id) } ?: Uri.fromFile(File(source.id))
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("Cannot open file")
        try {
            val stream = FileInputStream(descriptor.fileDescriptor)
            val file = MapFile(stream.channel, Closeable {
                stream.close()
                descriptor.close()
            })
            return LoadedMap(source.name, source.size, file.info.optLong("created") * 1000, source.folder == null, file)
        } catch (e: Exception) {
            descriptor.close()
            throw e
        }
    }

    private companion object {
        const val TAG = "Library"
        const val FOLDER = "folder"
        const val ROUTE = "route"
        const val EXTENSION = ".nwgmap"
    }
}
