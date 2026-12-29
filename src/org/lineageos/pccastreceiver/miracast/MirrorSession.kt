// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.miracast

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread
import kotlinx.coroutines.launch
import org.lineageos.pccastreceiver.CastReceiver
import org.lineageos.pccastreceiver.core.DeviceName

/** The session the mirror window shows; one at a time. */
object MirrorSessions {
    @Volatile var current: MirrorSession? = null
}

/**
 * One mirroring session with a source that is already on our Wi-Fi Direct group: the RTSP control channel
 * ([WfdControl]) to its control port, the RTP stream ([RtpReceiver] into [TsDemuxer]), the H.264 decoder
 * drawing into the window's surface while there is one, and the sound. [onEnded] runs once, with whether
 * the session failed before it ever played.
 */
class MirrorSession(
    private val context: Context,
    val peerName: String,
    private val source: InetAddress,
    private val controlPort: Int,
    private val onEnded: (MirrorSession, Boolean) -> Unit,
) : StreamSink, WfdControl.Listener {
    /** The window showing this session. */
    interface View {
        fun onVideoSize(width: Int, height: Int)

        fun onEnded()
    }

    @Volatile var view: View? = null

    @Volatile var videoSize: Pair<Int, Int>? = null
        private set

    @Volatile var isEnded = false
        private set

    @Volatile private var hasPlayed = false

    @Volatile private var lastIdrRequest = 0L

    private val audio = AudioOutput()
    private val demuxer = TsDemuxer(this)
    private val rtp = RtpReceiver(demuxer, ::requestIdr)
    private val decoderLock = Any()
    private var decoder: VideoDecoder? = null
    private var hasSps = false
    private var chosenWidth = WfdCapabilities.DEFAULT_WIDTH
    private var chosenHeight = WfdCapabilities.DEFAULT_HEIGHT

    @Volatile private var socket: Socket? = null

    @Volatile private var control: WfdControl? = null

    fun start() {
        thread(name = "mirror-rtp", isDaemon = true) { rtp.run() }
        CastReceiver.scope.launch { runControl() }
    }

    /** The person closed the window or turned receiving off: tell the source, then end. */
    fun stop() {
        if (isEnded) return
        CastReceiver.scope.launch {
            runCatching { control?.teardown() }
            end(isFailure = false)
        }
    }

    /** The window's surface appeared: a new decoder, which waits for the next key frame. */
    fun attachSurface(surface: Surface) {
        synchronized(decoderLock) {
            decoder?.release()
            decoder = runCatching { VideoDecoder(surface, chosenWidth, chosenHeight, ::onVideoSize, ::onDecoderFailed) }
                .onFailure { Log.w(TAG, "no H.264 decoder", it) }
                .getOrNull()
            hasSps = false
        }
        requestIdr()
    }

    fun detachSurface() {
        synchronized(decoderLock) {
            decoder?.release()
            decoder = null
        }
    }

    override fun onVideo(accessUnit: ByteArray, ptsUs: Long) {
        synchronized(decoderLock) {
            val active = decoder ?: return
            if (!hasSps && !containsSps(accessUnit)) {
                requestIdr()
                return
            }
            hasSps = true
            if (!active.queue(accessUnit, ptsUs)) requestIdr()
        }
    }

    override fun onAudio(kind: AudioKind, payload: ByteArray, ptsUs: Long) = audio.play(kind, payload)

    override fun onFormatChosen(width: Int, height: Int) {
        synchronized(decoderLock) {
            chosenWidth = width
            chosenHeight = height
        }
    }

    override fun onPlaying() {
        hasPlayed = true
    }

    override fun onTeardown() {
        end(isFailure = false)
    }

    private fun runControl() {
        val connected = connect()
        if (connected == null) {
            end(isFailure = true)
            return
        }
        socket = connected
        val wfd = WfdControl(connected, rtp.port, WfdCapabilities.buildAnswers(rtp.port, DeviceName.get(context)), this)
        control = wfd
        val result = runCatching { wfd.run() }
        result.exceptionOrNull()?.let { Log.i(TAG, "control channel ended", it) }
        end(isFailure = !hasPlayed)
    }

    /** The source opens its control port when the group is up; give it a few seconds. */
    private fun connect(): Socket? {
        repeat(CONNECT_ATTEMPTS) {
            val connected = runCatching {
                Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(source, controlPort), CONNECT_TIMEOUT_MS)
                }
            }.getOrNull()
            if (connected != null) return connected
            Thread.sleep(CONNECT_RETRY_MS)
        }
        return null
    }

    private fun onVideoSize(width: Int, height: Int) {
        videoSize = width to height
        view?.onVideoSize(width, height)
    }

    private fun onDecoderFailed() {
        CastReceiver.scope.launch {
            synchronized(decoderLock) {
                decoder?.release()
                decoder = null
            }
            end(isFailure = true)
        }
    }

    /** At most one key frame request a second; each loss or dropped frame would otherwise ask again. */
    private fun requestIdr() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastIdrRequest < IDR_INTERVAL_MS) return
        lastIdrRequest = now
        CastReceiver.scope.launch { runCatching { control?.requestIdr() } }
    }

    private fun end(isFailure: Boolean) {
        synchronized(this) {
            if (isEnded) return
            isEnded = true
        }
        runCatching { socket?.close() }
        rtp.close()
        detachSurface()
        audio.release()
        view?.onEnded()
        onEnded(this, isFailure)
    }

    private companion object {
        const val TAG = "PcCastReceiver"
        const val CONNECT_ATTEMPTS = 15
        const val CONNECT_TIMEOUT_MS = 2000
        const val CONNECT_RETRY_MS = 1000L
        const val IDR_INTERVAL_MS = 1000L
        const val NAL_SPS = 7

        /** Whether the Annex B access unit carries a sequence parameter set, the start of a decodable picture. */
        fun containsSps(data: ByteArray): Boolean {
            var i = 0
            while (i + 3 < data.size) {
                val isStartCode = data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1
                if (isStartCode && (data[i + 3].toInt() and 0x1F) == NAL_SPS) return true
                i++
            }
            return false
        }
    }
}
