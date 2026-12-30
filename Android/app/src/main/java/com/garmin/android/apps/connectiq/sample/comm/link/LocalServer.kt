package com.garmin.android.apps.connectiq.sample.comm.link

import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import kotlin.concurrent.thread

/**
 * Answers web requests of the watch. Garmin Connect makes them on this phone, so a server that only
 * this phone can reach is enough. This exists because messages from the watch do not arrive with
 * some versions of Garmin Connect.
 */
class LocalServer(
    port: Int = PORT,
    private val position: (Protocol.Request) -> List<Int>? = { null },
    private val way: (Protocol.Request) -> List<Any>? = { null },
    private val answer: (Protocol.Request) -> List<Any>
) : Closeable {
    private val socket = ServerSocket(port, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    val port: Int get() = socket.localPort

    init {
        thread(name = "LocalServer", isDaemon = true) {
            while (!socket.isClosed) {
                try {
                    socket.accept().use(::serve)
                } catch (e: SocketException) {
                    // closed by us, or the other side hung up
                } catch (e: IOException) {
                    // one broken request must not end the server
                } catch (e: RuntimeException) {
                    // nor must a malformed one
                }
            }
        }
    }

    private fun serve(client: Socket) {
        client.soTimeout = READ_TIMEOUT_MS
        val input = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val target = readLine(input)?.split(' ')?.takeIf { it.size == 3 && it[0] == "GET" }?.get(1)
        var host = ""
        var headers = 0
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty() || ++headers > MAX_HEADERS) break
            if (line.startsWith("host:", ignoreCase = true)) host = line.substring(5).trim().substringBefore(':')
        }
        // Web pages in a browser on this phone must not get at the route under another name.
        val request = if (host == "127.0.0.1" || host == "localhost") target?.let(::parse) else null
        val status = if (request == null) "400 Bad Request" else "200 OK"
        val body = (if (request == null) "{}" else json(request)).toByteArray()
        // Garmin Connect needs the length, it cannot read chunked answers.
        val head = "HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        client.getOutputStream().apply {
            write(head.toByteArray())
            write(body)
            flush()
        }
    }

    private fun json(request: Protocol.Request) = JSONObject().apply {
        put("m", JSONArray(answer(request)))
        position(request)?.let { put("p", JSONArray(it)) }
        way(request)?.let { put("w", JSONArray(it)) } // after the answer, which has looked at the position
    }.toString()

    private fun readLine(input: java.io.Reader): String? {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (line.isEmpty()) null else line.toString()
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            if (line.length >= MAX_LINE) throw IOException("Line too long")
            line.append(c.toChar())
        }
    }

    /** /tiles?q=1,dataId,details,x,y,x,y,... with the same fields as a message from the watch. */
    private fun parse(target: String): Protocol.Request? {
        if (target.substringBefore('?') != "/tiles") return null
        val parameters = target.substringAfter('?', "").split('&')
        val fields = numbers(parameters, "q=") ?: return null
        val lastRun = numbers(parameters, "e=")?.filterNotNull()?.takeIf { it.size == 5 }
        val details = numbers(parameters, "d=")?.filterNotNull()?.takeIf { it.size >= 5 }
        return Protocol.parseRequest(listOf("q") + fields)?.copy(
            lastRun = lastRun, runDetails = details, lastSteps = steps(parameters), goodbye = "b=1" in parameters
        )
    }

    private fun steps(parameters: List<String>) = parameters.firstOrNull { it.startsWith("s=") }
        ?.let { URLDecoder.decode(it.substring(2), "UTF-8").split('|').map { step -> step.filter { c -> c >= ' ' } } }

    private fun numbers(parameters: List<String>, name: String) = parameters.firstOrNull { it.startsWith(name) }
        ?.let { URLDecoder.decode(it.substring(name.length), "UTF-8").split(',').map { number -> number.toIntOrNull() } }

    override fun close() = socket.close()

    companion object {
        const val PORT = 28517
        private const val READ_TIMEOUT_MS = 5000
        private const val MAX_LINE = 4000
        private const val MAX_HEADERS = 50
    }
}
