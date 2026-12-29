// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.dlna

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class HttpRequest(
    val method: String,
    val path: String,
    private val headers: Map<String, String>,
    val body: ByteArray,
    val remote: InetAddress,
) {
    val bodyText: String
        get() = String(body, Charsets.UTF_8)

    fun header(name: String): String? = headers[name.lowercase(Locale.US)]
}

internal class HttpResponse(
    val status: Int,
    val reason: String,
    val headers: List<Pair<String, String>> = emptyList(),
    val body: ByteArray = ByteArray(0),
    /** Runs after the response went out (GENA's first event must follow the SUBSCRIBE answer). */
    val afterSent: (() -> Unit)? = null,
) {
    companion object {
        private const val XML_TYPE = "text/xml; charset=\"utf-8\""

        fun xml(status: Int, reason: String, text: String, headers: List<Pair<String, String>> = emptyList()) =
            HttpResponse(status, reason, listOf("Content-Type" to XML_TYPE) + headers, text.toByteArray(Charsets.UTF_8))

        fun empty(status: Int, reason: String) = HttpResponse(status, reason)
    }
}

/**
 * A small HTTP/1.1 server for the device and service descriptions, control (SOAP) and eventing
 * (GENA): one request per connection, bodies by Content-Length or chunked up to 64 KiB, at most 16
 * connections at a time, answered only on the local networks.
 */
internal class HttpServer(private val handle: (HttpRequest) -> HttpResponse) {
    var port = 0
        private set

    @Volatile private var server: ServerSocket? = null
    private val pool = ThreadPoolExecutor(0, MAX_CONNECTIONS, 30L, TimeUnit.SECONDS, SynchronousQueue())

    fun start() {
        val socket = bind(PREFERRED_PORT) ?: bind(0) ?: return
        server = socket
        port = socket.localPort
        thread(name = "dlna-http", isDaemon = true) { acceptAll(socket) }
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        pool.shutdownNow()
    }

    private fun bind(port: Int): ServerSocket? {
        val socket = ServerSocket()
        return runCatching {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port))
            socket
        }.onFailure { runCatching { socket.close() } }.getOrNull()
    }

    private fun acceptAll(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: return
            try {
                pool.execute { serve(client) }
            } catch (e: RejectedExecutionException) {
                runCatching { client.close() }
            }
        }
    }

    private fun serve(client: Socket) {
        runCatching {
            client.use {
                it.soTimeout = READ_TIMEOUT_MS
                if (!LocalNetwork.isLocal(it.inetAddress)) return@use
                val response = readRequest(it)?.let { request -> runCatching { handle(request) }.getOrElse { HttpResponse.empty(500, "Internal Server Error") } }
                    ?: HttpResponse.empty(400, "Bad Request")
                write(it, response)
                response.afterSent?.invoke()
            }
        }
    }

    private fun readRequest(client: Socket): HttpRequest? {
        val input = client.getInputStream().buffered()
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size < 3) return null
        val headers = readHeaders(input) ?: return null
        val body = readBody(input, headers) ?: return null
        return HttpRequest(parts[0].uppercase(Locale.US), pathOf(parts[1]), headers, body, client.inetAddress)
    }

    private fun readHeaders(input: InputStream): Map<String, String>? {
        val headers = HashMap<String, String>()
        repeat(MAX_HEADERS) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) return headers
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase(Locale.US)] = line.substring(colon + 1).trim()
        }
        return null
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): ByteArray? {
        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) return readChunked(input)
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length < 0 || length > MAX_BODY) return null
        return readExactly(input, length)
    }

    private fun readChunked(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = readLine(input)?.substringBefore(';')?.trim()?.toIntOrNull(16) ?: return null
            if (size == 0) {
                readHeaders(input)
                return out.toByteArray()
            }
            if (size < 0 || out.size() + size > MAX_BODY) return null
            out.write(readExactly(input, size) ?: return null)
            readLine(input)
        }
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray? {
        val data = ByteArray(length)
        var done = 0
        while (done < length) {
            val read = input.read(data, done, length - done)
            if (read < 0) return null
            done += read
        }
        return data
    }

    /** One CRLF (or LF) terminated line, at most 8 KiB. */
    private fun readLine(input: InputStream): String? {
        val line = ByteArrayOutputStream()
        while (line.size() < MAX_LINE) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) return line.toString(Charsets.UTF_8.name()).trimEnd('\r')
            line.write(b)
        }
        return null
    }

    /** "http://host:port/a?b" and "/a?b" both become "/a". */
    private fun pathOf(target: String): String {
        val withoutHost = if (target.startsWith("http://", ignoreCase = true)) "/" + target.substringAfter("://").substringAfter('/', "") else target
        return withoutHost.substringBefore('?')
    }

    private fun write(client: Socket, response: HttpResponse) {
        val head =
            buildString {
                append("HTTP/1.1 ").append(response.status).append(' ').append(response.reason).append("\r\n")
                response.headers.forEach { (name, value) -> append(name).append(": ").append(value).append("\r\n") }
                append("Server: ").append(SERVER).append("\r\n")
                append("Date: ").append(formatDate()).append("\r\n")
                append("Content-Length: ").append(response.body.size).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
        val output = client.getOutputStream()
        output.write(head.toByteArray(Charsets.UTF_8))
        output.write(response.body)
        output.flush()
    }

    companion object {
        const val SERVER = "Android/17 UPnP/1.0 PcCastReceiver/1.0"
        private const val PREFERRED_PORT = 49494
        private const val MAX_CONNECTIONS = 16
        private const val MAX_HEADERS = 64
        private const val MAX_LINE = 8192
        private const val MAX_BODY = 64 * 1024
        private const val READ_TIMEOUT_MS = 10_000

        fun formatDate(): String =
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }.format(Date())
    }
}
