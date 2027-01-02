package com.garmin.android.apps.connectiq.sample.comm.make

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException

/** Downloads extracts and keeps them for a while, so that a second map of the same region needs no new download. */
class Downloads(private val folder: File, private val agent: String, private val pauseMs: Long = 3000) {
    class HttpError(val code: Int) : IOException("The server answered with error $code")

    private fun file(url: String) = File(folder, fileName(url))

    /** The downloaded extract, or null if it is missing or old. */
    fun existing(url: String): File? =
        file(url).takeIf { it.exists() && System.currentTimeMillis() - it.lastModified() < MAX_AGE_MS }

    /** All downloaded extracts. Those that were kept for long enough are deleted. */
    fun extracts(): List<File> {
        val (kept, old) = folder.listFiles().orEmpty().filter { it.name.contains(".osm.pbf") }
            .partition { System.currentTimeMillis() - it.lastModified() < MAX_AGE_MS }
        old.forEach { it.delete() }
        return kept.filter(OsmFile::isOne)
    }

    /** A small file from an earlier [text], however old, or null. Needs no connection. */
    fun savedText(url: String): String? = file(url).takeIf { it.exists() }?.readText()

    fun delete(url: String) {
        file(url).delete()
    }

    fun usedBytes() = folder.listFiles().orEmpty().sumOf { it.length() }
    fun clear() = folder.listFiles().orEmpty().forEach { it.delete() }

    /** Size of a file on the server in bytes, or null if it cannot be downloaded. */
    fun remoteSize(url: String): Long? = try {
        connect(url) { requestMethod = "HEAD" }.let { connection ->
            try {
                if (connection.responseCode == 200) length(connection).takeIf { it > 0 } else null
            } finally {
                connection.disconnect()
            }
        }
    } catch (e: IOException) {
        null
    }

    /** A small file such as a list of extracts. An old copy is better than none. */
    fun text(url: String): String {
        existing(url)?.let { return it.readText() }
        return try {
            fetch(url, { false }) { _, _ -> }.readText()
        } catch (e: IOException) {
            savedText(url) ?: throw e
        }
    }

    /**
     * Downloads a file, or returns the copy from last time. Goes on where it stopped when the connection breaks.
     * [progress] gets the bytes so far and the size, which is -1 if the server does not tell.
     */
    fun fetch(url: String, isCancelled: () -> Boolean, progress: (Long, Long) -> Unit): File {
        existing(url)?.let { return it }
        folder.mkdirs()
        val target = file(url)
        val part = File(target.path + ".part")
        var failures = 0
        while (true) {
            val before = part.length()
            try {
                fetchPart(url, part, isCancelled, progress)
                target.delete()
                if (!part.renameTo(target)) throw IOException("Cannot store the download")
                File(part.path + ".tag").delete()
                return target
            } catch (e: IOException) {
                if (e is HttpError && e.code in 400..499) throw e
                failures = if (part.length() > before) 1 else failures + 1
                if (failures >= MAX_FAILURES) throw e
            }
            var waited = 0L
            while (waited < pauseMs * failures) {
                if (isCancelled()) throw CancellationException()
                Thread.sleep(minOf(200, pauseMs))
                waited += minOf(200, pauseMs).coerceAtLeast(1)
            }
        }
    }

    private fun fetchPart(url: String, part: File, isCancelled: () -> Boolean, progress: (Long, Long) -> Unit) {
        // The tag makes sure that both parts come from the same version of the file.
        val tagFile = File(part.path + ".tag")
        val tag = if (tagFile.exists() && part.length() > 0) tagFile.readText() else null
        val connection = connect(url) {
            setRequestProperty("Accept-Encoding", "identity")
            if (tag != null) {
                setRequestProperty("Range", "bytes=${part.length()}-")
                setRequestProperty("If-Range", tag)
            }
        }
        try {
            val code = connection.responseCode
            if (code == 416) part.delete()
            if (code != 200 && code != 206) throw if (code == 416) IOException("Start again") else HttpError(code)
            val resumed = code == 206
            var done = if (resumed) part.length() else 0L
            val rest = length(connection)
            val size = if (rest < 0) -1 else done + rest
            if (!resumed) {
                tagFile.delete()
                val newTag = connection.getHeaderField("ETag")?.takeIf { !it.startsWith("W/") }
                    ?: connection.getHeaderField("Last-Modified")
                part.delete()
                newTag?.let { tagFile.writeText(it) }
            }
            if (size > 0 && size - done > folder.usableSpace) throw NoSpace(size - done)
            connection.inputStream.use { input ->
                FileOutputStream(part, resumed).use { output ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        if (isCancelled()) throw CancellationException()
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        done += n
                        progress(done, size)
                    }
                }
            }
            if (size >= 0 && done != size) throw IOException("The connection was lost")
        } finally {
            connection.disconnect()
        }
    }

    /** Not an IOException, because trying again does not help. */
    class NoSpace(val bytes: Long) : RuntimeException("Not enough free space")

    // The method for long numbers needs Android 7.
    private fun length(connection: HttpURLConnection) = connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L

    private fun connect(url: String, prepare: HttpURLConnection.() -> Unit) =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", agent)
            prepare()
        }

    companion object {
        internal fun fileName(url: String) = url.substringAfter("://").replace(Regex("[^A-Za-z0-9.-]"), "_")

        private const val MAX_AGE_MS = 30L * 24 * 3600 * 1000
        private const val MAX_FAILURES = 5
    }
}
