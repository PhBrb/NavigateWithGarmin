package com.garmin.android.apps.connectiq.sample.comm.route

import java.io.File
import java.io.InputStream

/**
 * Copies of all GPX files that were added, in [folder]. At most one of them is selected, its name is kept with
 * [saveSelected]. [old] is where earlier versions of the app kept their only route. Not for several threads.
 */
class RouteFiles(
    private val folder: File,
    private val old: File,
    private val readSelected: () -> String?,
    private val saveSelected: (String?) -> Unit
) {
    /** [name] is for people, [fileName] tells the routes apart. */
    data class Entry(val fileName: String, val name: String, val lengthMetres: Double)

    private class Known(val stamp: Long, val entry: Entry?)

    private val known = HashMap<String, Known>()
    private var parsed: Pair<Long, Route>? = null

    /** The selected route and a number that is different for every route. */
    var route: Route? = null
        private set
    var stamp = 0L
        private set

    /** All routes that can be read, the newest first. */
    fun list(): List<Entry> {
        if (old.exists()) {
            val moved = freeFile(old.name)
            if (old.renameTo(moved)) saveSelected(moved.name)
        }
        val files = folder.listFiles().orEmpty().filter { it.name.endsWith(EXTENSION) }
        known.keys.retainAll(files.map { it.name }.toSet())
        val selected = readSelected()
        route = null
        stamp = 0L
        val entries = files.sortedWith(compareBy({ -it.lastModified() }, { it.name })).mapNotNull { file ->
            val fileStamp = stampOf(file)
            val isSelected = file.name == selected
            if (known[file.name]?.stamp != fileStamp || isSelected && parsed?.first != fileStamp) {
                val read = try {
                    file.inputStream().use { Route.parse(it) }
                } catch (e: Exception) {
                    null
                }
                val entry = read?.let { Entry(file.name, it.name ?: file.name.removeSuffix(EXTENSION), it.lengthMetres) }
                known[file.name] = Known(fileStamp, entry)
                if (isSelected) parsed = read?.let { fileStamp to it }
            }
            if (isSelected) {
                route = parsed?.second
                if (route != null) stamp = fileStamp
            }
            known.getValue(file.name).entry
        }
        if (route == null) parsed = null
        return entries
    }

    /** Copies and selects a route. The same file again is only selected. Throws an exception if it is no GPX route. */
    fun add(name: String, open: () -> InputStream) {
        val copy = freeFile(name)
        val content = open().use { it.readBytes() }
        Route.parse(content.inputStream())
        val same = folder.listFiles().orEmpty().firstOrNull {
            it.name.endsWith(EXTENSION) && it.length() == content.size.toLong() && it.readBytes().contentEquals(content)
        }
        if (same == null) {
            val unfinished = File(folder, copy.name + ".part")
            try {
                unfinished.writeBytes(content)
                check(unfinished.renameTo(copy)) { "Cannot store the route" }
            } finally {
                unfinished.delete()
            }
        }
        saveSelected((same ?: copy).name)
    }

    /** Null selects no route. */
    fun select(fileName: String?) = saveSelected(fileName)

    fun remove(fileName: String) {
        File(folder, fileName).delete()
        if (readSelected() == fileName) saveSelected(null)
    }

    /** A file for this name that does not exist yet. */
    private fun freeFile(name: String): File {
        folder.mkdirs()
        val base = name.replace(Regex("(?i)\\.gpx$"), "").replace(Regex("[^\\p{L}\\p{N} ._()-]"), "_")
            .trim(' ', '.').take(MAX_NAME).ifEmpty { "Route" }
        return generateSequence(1) { it + 1 }
            .map { File(folder, (if (it == 1) base else "$base ($it)") + EXTENSION) }.first { !it.exists() }
    }

    private fun stampOf(file: File) = file.name.hashCode() * 31L + (file.lastModified() xor file.length())

    private companion object {
        const val EXTENSION = ".gpx"
        const val MAX_NAME = 60
    }
}
