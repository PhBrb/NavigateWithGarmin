package com.garmin.android.apps.connectiq.sample.comm.make

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.channels.FileChannel

/** An .osm.pbf file that is on the phone already. [date] is when its data was taken from OpenStreetMap, in seconds. */
class OsmFile(val extract: Extract, val size: Long, val date: Long?, private val hasArea: Boolean) {
    /** Which part of an area it covers, from 0 to 1, or null if the file does not tell. */
    fun coverage(area: MapMaker.Area): Double? = if (hasArea) extract.coverage(area) else null

    companion object {
        private const val ENDING = ".osm.pbf"

        /**
         * Reads the beginning of a file. [known] are the extracts of the lists, which have exact borders and nice names.
         * Files of other origin have at most a rectangle. Throws an IOException if it is something else.
         */
        fun read(channel: FileChannel, fileName: String, address: String, known: List<Extract>): OsmFile {
            val header = PbfFile(channel).header()
            val from = known.firstOrNull { Downloads.fileName(it.url) == fileName || it.url.endsWith("/$fileName") }
            val box = header.box
            val rings = if (box == null) emptyList() else {
                listOf(doubleArrayOf(box.west, box.south, box.east, box.south, box.east, box.north, box.west, box.north))
            }
            return OsmFile(from ?: Extract(nameOf(fileName), "", address, rings), channel.size(), header.timestamp, from != null || box != null)
        }

        /** The downloads whose region is on the phone. Damaged ones are left out. */
        fun downloaded(downloads: Downloads, known: List<Extract>): List<OsmFile> = downloads.extracts().mapNotNull { file ->
            try {
                FileInputStream(file).use { read(it.channel, file.name, file.toURI().toString(), known) }
            } catch (e: IOException) {
                null
            }
        }

        /** "Basel" for "download.bbbike.org_osm_bbbike_Basel_Basel.osm.pbf", or for a file with its original name. */
        internal fun nameOf(fileName: String): String {
            val name = fileName.removeSuffix(ENDING).removeSuffix("-latest")
            return if (name.startsWith("download.")) name.substringAfterLast('_') else name
        }

        fun isOne(file: File) = file.name.endsWith(ENDING)
    }
}
