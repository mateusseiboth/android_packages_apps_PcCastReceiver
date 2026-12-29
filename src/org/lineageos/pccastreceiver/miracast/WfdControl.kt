// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.miracast

import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * The sink side of the Wi-Fi Display RTSP exchange, on the TCP connection to the source's control port:
 *
 * - M1 (source OPTIONS): answer, then M2 (our OPTIONS).
 * - M3 (GET_PARAMETER with names): our capabilities from [answers]; an empty one (M16) is the keep-alive.
 * - M4 (SET_PARAMETER): the source's choices (presentation URL, video mode).
 * - M5 (SET_PARAMETER wfd_trigger_method): SETUP, PLAY, PAUSE or TEARDOWN, which we then send (M6 SETUP
 *   with our RTP port, M7 PLAY, ...).
 *
 * [run] reads until the connection ends (or throws on a broken one); requests we send are matched to their
 * answers by CSeq.
 */
class WfdControl(private val socket: Socket, private val rtpPort: Int, private val answers: Map<String, String>, private val listener: Listener) {
    interface Listener {
        fun onFormatChosen(width: Int, height: Int)

        fun onPlaying()

        fun onTeardown()
    }

    private val input = BufferedInputStream(socket.getInputStream())
    private val output: OutputStream = socket.getOutputStream()
    private val pending = ConcurrentHashMap<Int, (RtspMessage) -> Unit>()
    private var nextCSeq = 1

    @Volatile private var presentationUrl = DEFAULT_URL

    @Volatile private var sessionId: String? = null

    private val requestHandlers: Map<String, (RtspMessage) -> Unit> =
        mapOf("OPTIONS" to ::onOptions, "GET_PARAMETER" to ::onGetParameter, "SET_PARAMETER" to ::onSetParameter)

    private val triggers: Map<String, () -> Unit> =
        mapOf("SETUP" to ::sendSetup, "PLAY" to ::sendPlay, "PAUSE" to ::sendPause, "TEARDOWN" to ::onTeardownTrigger)

    fun run() {
        socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        while (true) {
            val message = RtspMessage.read(input) ?: return
            dispatch(message)
        }
    }

    /** Asks the source for a key frame (after a loss, or for a new window surface). */
    fun requestIdr() {
        if (sessionId == null) return
        send("SET_PARAMETER", CONTROL_URL, sessionHeaders(), "wfd_idr_request\r\n")
    }

    /** The person closed the window: tell the source we are leaving. */
    fun teardown() {
        send("TEARDOWN", presentationUrl, sessionHeaders())
    }

    private fun dispatch(message: RtspMessage) {
        if (message.isResponse) {
            pending.remove(message.cseq)?.invoke(message)
            return
        }
        val handler = requestHandlers[message.method]
        if (handler == null) {
            reply(message, status = "501 Not Implemented")
            return
        }
        handler(message)
    }

    private fun onOptions(message: RtspMessage) {
        reply(message, mapOf("Public" to "org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER"))
        send("OPTIONS", "*", mapOf("Require" to "org.wfa.wfd1.0"))
    }

    private fun onGetParameter(message: RtspMessage) {
        val lines = message.parameterNames().mapNotNull { name -> answers[name]?.let { "$name: $it\r\n" } }
        reply(message, body = lines.joinToString(""))
    }

    private fun onSetParameter(message: RtspMessage) {
        val parameters = message.parameters()
        reply(message)
        val trigger = parameters["wfd_trigger_method"]
        if (trigger != null) {
            triggers[trigger.trim().uppercase()]?.invoke()
            return
        }
        parameters["wfd_presentation_URL"]?.substringBefore(' ')?.takeIf { it.startsWith("rtsp://") }?.let { presentationUrl = it }
        WfdCapabilities.parseChosenSize(parameters["wfd_video_formats"])?.let { (width, height) -> listener.onFormatChosen(width, height) }
    }

    private fun sendSetup() {
        send("SETUP", presentationUrl, mapOf("Transport" to "RTP/AVP/UDP;unicast;client_port=$rtpPort")) { response ->
            if (response.status != 200) {
                listener.onTeardown()
                return@send
            }
            val session = response.header("Session").orEmpty()
            sessionId = session.substringBefore(';').trim().takeIf { it.isNotEmpty() }
            socket.soTimeout = keepAliveTimeoutOf(session)
            sendPlay()
        }
    }

    private fun sendPlay() {
        send("PLAY", presentationUrl, sessionHeaders()) { response ->
            if (response.status == 200) listener.onPlaying()
        }
    }

    private fun sendPause() {
        send("PAUSE", presentationUrl, sessionHeaders())
    }

    private fun onTeardownTrigger() {
        send("TEARDOWN", presentationUrl, sessionHeaders())
        listener.onTeardown()
    }

    private fun sessionHeaders(): Map<String, String> = sessionId?.let { mapOf("Session" to it) } ?: emptyMap()

    @Synchronized
    private fun send(method: String, url: String, headers: Map<String, String>, body: String = "", onResponse: ((RtspMessage) -> Unit)? = null) {
        val cseq = nextCSeq++
        onResponse?.let { pending[cseq] = it }
        output.write(RtspMessage.request(method, url, cseq, headers, body))
        output.flush()
    }

    @Synchronized
    private fun reply(message: RtspMessage, headers: Map<String, String> = emptyMap(), body: String = "", status: String = "200 OK") {
        output.write(RtspMessage.response(message.cseq, headers, body, status))
        output.flush()
    }

    private companion object {
        const val DEFAULT_URL = "rtsp://localhost/wfd1.0/streamid=0"
        const val CONTROL_URL = "rtsp://localhost/wfd1.0"
        const val HANDSHAKE_TIMEOUT_MS = 30_000
        const val DEFAULT_KEEP_ALIVE_S = 60
        const val KEEP_ALIVE_MARGIN_S = 15

        /** "Session: 12345678;timeout=30": the source sends a keep-alive within that time; wait a little longer. */
        fun keepAliveTimeoutOf(session: String): Int {
            val seconds = session.substringAfter("timeout=", "").trim().toIntOrNull()?.takeIf { it > 0 } ?: DEFAULT_KEEP_ALIVE_S
            return (seconds + KEEP_ALIVE_MARGIN_S) * 1000
        }
    }
}
