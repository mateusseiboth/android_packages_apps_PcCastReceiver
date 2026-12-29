// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.miracast

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.TreeMap

/**
 * One RTSP message of the Wi-Fi Display control channel: a request ("SET_PARAMETER rtsp://... RTSP/1.0")
 * or a response ("RTSP/1.0 200 OK"), its headers (case insensitive) and its text body.
 */
class RtspMessage(val startLine: String, val headers: Map<String, String>, val body: String) {
    val isResponse: Boolean
        get() = startLine.startsWith(RTSP_VERSION)

    /** The method of a request ("OPTIONS", "GET_PARAMETER"...), empty for a response. */
    val method: String
        get() = if (isResponse) "" else startLine.substringBefore(' ')

    /** The status code of a response, 0 for a request. */
    val status: Int
        get() = if (isResponse) startLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0 else 0

    val cseq: Int
        get() = header("CSeq")?.trim()?.toIntOrNull() ?: -1

    fun header(name: String): String? = headers[name]

    /** The "name: value" lines of a text/parameters body. */
    fun parameters(): Map<String, String> =
        body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .associate { it.substringBefore(':').trim() to it.substringAfter(':', "").trim() }

    /** The parameter names a GET_PARAMETER body asks for, one per line. */
    fun parameterNames(): List<String> = body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

    companion object {
        const val RTSP_VERSION = "RTSP/1.0"
        private const val MAX_LINE = 4096
        private const val MAX_HEADERS = 64
        private const val MAX_BODY = 64 * 1024

        fun request(method: String, url: String, cseq: Int, headers: Map<String, String> = emptyMap(), body: String = ""): ByteArray =
            serialize("$method $url $RTSP_VERSION", mapOf("CSeq" to cseq.toString()) + headers, body)

        fun response(cseq: Int, headers: Map<String, String> = emptyMap(), body: String = "", status: String = "200 OK"): ByteArray =
            serialize("$RTSP_VERSION $status", mapOf("CSeq" to cseq.toString()) + headers, body)

        private fun serialize(startLine: String, headers: Map<String, String>, body: String): ByteArray {
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val text = StringBuilder().append(startLine).append("\r\n")
            headers.forEach { (name, value) -> text.append(name).append(": ").append(value).append("\r\n") }
            if (bodyBytes.isNotEmpty()) {
                text.append("Content-Type: text/parameters\r\n")
                text.append("Content-Length: ").append(bodyBytes.size).append("\r\n")
            }
            text.append("\r\n")
            return text.toString().toByteArray(Charsets.UTF_8) + bodyBytes
        }

        /** Reads the next message, or null when the other side closed the connection. */
        fun read(input: InputStream): RtspMessage? {
            var startLine = readLine(input) ?: return null
            while (startLine.isEmpty()) startLine = readLine(input) ?: return null
            val headers = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)
            while (true) {
                val line = readLine(input) ?: throw IOException("connection closed in the headers")
                if (line.isEmpty()) break
                if (headers.size >= MAX_HEADERS) throw IOException("too many headers")
                headers[line.substringBefore(':').trim()] = line.substringAfter(':', "").trim()
            }
            val length = headers["Content-Length"]?.trim()?.toIntOrNull() ?: 0
            if (length < 0 || length > MAX_BODY) throw IOException("bad Content-Length $length")
            return RtspMessage(startLine, headers, String(readExactly(input, length), Charsets.UTF_8))
        }

        private fun readLine(input: InputStream): String? {
            val line = ByteArrayOutputStream()
            while (true) {
                val byte = input.read()
                if (byte < 0) return if (line.size() == 0) null else line.toString(Charsets.UTF_8.name())
                if (byte == '\n'.code) return line.toString(Charsets.UTF_8.name()).trimEnd('\r')
                if (line.size() >= MAX_LINE) throw IOException("line too long")
                line.write(byte)
            }
        }

        private fun readExactly(input: InputStream, length: Int): ByteArray {
            val bytes = ByteArray(length)
            var done = 0
            while (done < length) {
                val count = input.read(bytes, done, length - done)
                if (count < 0) throw IOException("connection closed in the body")
                done += count
            }
            return bytes
        }
    }
}
