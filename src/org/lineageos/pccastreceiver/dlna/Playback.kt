// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.dlna

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.PowerManager
import android.view.SurfaceHolder
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.lineageos.pccastreceiver.CastReceiver
import org.lineageos.pccastreceiver.R
import org.lineageos.pccastreceiver.core.Notifier
import org.lineageos.pccastreceiver.ui.PlayerActivity

/** The AVTransport states this renderer goes through. */
internal object TransportState {
    const val NO_MEDIA = "NO_MEDIA_PRESENT"
    const val STOPPED = "STOPPED"
    const val PLAYING = "PLAYING"
    const val PAUSED = "PAUSED_PLAYBACK"
    const val TRANSITIONING = "TRANSITIONING"
}

/**
 * What plays here, process wide and on the main thread only: the loaded media, the next one, the
 * MediaPlayer for video and music, the photo, volume and mute. The renderer's actions drive it; the
 * player window only lends its surface and shows the photo or the title. Every change calls the
 * listeners (eventing and the window).
 */
internal object Playback {
    private const val MAX_IMAGE_BYTES = 64 * 1024 * 1024
    private const val MAX_IMAGE_SIDE = 4096
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000

    private val listeners = LinkedHashSet<() -> Unit>()

    var state: String = TransportState.NO_MEDIA
        private set
    var status: String = "OK"
        private set
    var current: Media? = null
        private set
    var next: Media? = null
        private set
    var volume: Int = 100
        private set
    var isMuted: Boolean = false
        private set
    var bitmap: Bitmap? = null
        private set
    var videoWidth: Int = 0
        private set
    var videoHeight: Int = 0
        private set

    private var player: MediaPlayer? = null
    private var isPrepared = false
    private var isPauseWhenPrepared = false
    private var pendingSeekMs = -1L
    private var surface: SurfaceHolder? = null
    private var imageJob: Job? = null
    private var generation = 0

    private val starters: Map<MediaKind, (Media) -> Unit> =
        mapOf(MediaKind.VIDEO to ::startPlayer, MediaKind.AUDIO to ::startPlayer, MediaKind.IMAGE to ::startImage)

    /** What Play does in each state. */
    private val playActions: Map<String, (Media) -> Unit> =
        mapOf(
            TransportState.STOPPED to ::startMedia,
            TransportState.PAUSED to ::resume,
            TransportState.TRANSITIONING to { _: Media -> isPauseWhenPrepared = false },
        )

    val isBusy: Boolean
        get() = state == TransportState.PLAYING || state == TransportState.PAUSED || state == TransportState.TRANSITIONING

    val positionMs: Long
        get() = player?.takeIf { isPrepared }?.let { runCatching { it.currentPosition.toLong() }.getOrDefault(0L) } ?: 0L

    val durationMs: Long
        get() = player?.takeIf { isPrepared }?.let { runCatching { it.duration.toLong() }.getOrDefault(0L) }?.coerceAtLeast(0L) ?: 0L

    fun addListener(listener: () -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: () -> Unit) {
        listeners -= listener
    }

    /** SetAVTransportURI: the new media replaces the old one, stopped until Play. */
    fun load(media: Media) {
        release()
        current = media
        status = "OK"
        setState(TransportState.STOPPED)
    }

    fun setNext(media: Media?) {
        next = media
        notifyChanged()
    }

    fun play() {
        val media = current ?: return
        playActions[state]?.invoke(media)
    }

    fun pause() {
        if (state == TransportState.TRANSITIONING) {
            isPauseWhenPrepared = true
            return
        }
        if (state != TransportState.PLAYING) return
        player?.takeIf { isPrepared }?.pause()
        setState(TransportState.PAUSED)
    }

    fun togglePause() {
        if (state == TransportState.PLAYING) {
            pause()
            return
        }
        play()
    }

    /** Stop keeps the media, so Play starts it again from the beginning. */
    fun stop() {
        if (current == null) return
        release()
        bitmap = null
        setState(TransportState.STOPPED)
    }

    /** Nothing loaded any more: the player window closes. */
    fun clear() {
        release()
        current = null
        next = null
        bitmap = null
        status = "OK"
        setState(TransportState.NO_MEDIA)
    }

    fun seekTo(ms: Long) {
        val target = ms.coerceAtLeast(0L)
        val prepared = player?.takeIf { isPrepared }
        if (prepared == null) {
            pendingSeekMs = target
            return
        }
        prepared.seekTo(target, MediaPlayer.SEEK_CLOSEST_SYNC)
        notifyChanged()
    }

    fun skipToNext(): Boolean {
        val upcoming = next ?: return false
        next = null
        load(upcoming)
        play()
        return true
    }

    fun setVolume(value: Int) {
        volume = value.coerceIn(0, 100)
        applyVolume()
        notifyChanged()
    }

    fun setMuted(isMuted: Boolean) {
        this.isMuted = isMuted
        applyVolume()
        notifyChanged()
    }

    /** The player window's surface, or null when it goes away; playback goes on without it. */
    fun attachSurface(holder: SurfaceHolder?) {
        surface = holder
        runCatching { player?.setDisplay(holder) }
    }

    private fun startMedia(media: Media) {
        openWindow()
        starters.getValue(media.kind).invoke(media)
    }

    private fun resume(media: Media) {
        player?.takeIf { isPrepared }?.start()
        setState(TransportState.PLAYING)
    }

    private fun startPlayer(media: Media) {
        val seekMs = pendingSeekMs
        release()
        pendingSeekMs = seekMs
        val mp = MediaPlayer()
        player = mp
        mp.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        mp.setWakeMode(CastReceiver.app, PowerManager.PARTIAL_WAKE_LOCK)
        mp.setOnPreparedListener { onPrepared(it) }
        mp.setOnCompletionListener { onCompletion(it) }
        mp.setOnErrorListener { failed, _, _ ->
            onError(failed)
            true
        }
        mp.setOnVideoSizeChangedListener { sized, width, height -> onVideoSize(sized, width, height) }
        surface?.let { runCatching { mp.setDisplay(it) } }
        applyVolume()
        setState(TransportState.TRANSITIONING)
        runCatching {
            mp.setDataSource(CastReceiver.app, Uri.parse(media.uri))
            mp.prepareAsync()
        }.onFailure { onError(mp) }
    }

    private fun onPrepared(prepared: MediaPlayer) {
        if (prepared !== player) return
        isPrepared = true
        if (pendingSeekMs > 0L) prepared.seekTo(pendingSeekMs, MediaPlayer.SEEK_CLOSEST_SYNC)
        pendingSeekMs = -1L
        if (isPauseWhenPrepared) {
            setState(TransportState.PAUSED)
            return
        }
        prepared.start()
        setState(TransportState.PLAYING)
    }

    private fun onCompletion(finished: MediaPlayer) {
        if (finished !== player) return
        if (skipToNext()) return
        release()
        setState(TransportState.STOPPED)
    }

    private fun onError(failed: MediaPlayer) {
        if (failed !== player) return
        onFailure()
    }

    private fun onVideoSize(sized: MediaPlayer, width: Int, height: Int) {
        if (sized !== player) return
        videoWidth = width
        videoHeight = height
        notifyChanged()
    }

    private fun startImage(media: Media) {
        release()
        bitmap = null
        val loading = generation
        setState(TransportState.TRANSITIONING)
        imageJob =
            CastReceiver.scope.launch {
                val image = runCatching { downloadBitmap(media.uri) }.getOrNull()
                MainThread.post { onImage(loading, image) }
            }
    }

    private fun onImage(loading: Int, image: Bitmap?) {
        if (loading != generation) return
        if (image == null) {
            onFailure()
            return
        }
        bitmap = image
        setState(TransportState.PLAYING)
    }

    private fun onFailure() {
        val title = current?.title
        release()
        bitmap = null
        status = "ERROR_OCCURRED"
        setState(TransportState.STOPPED)
        val context = CastReceiver.app
        val text = title?.let { context.getString(R.string.dlna_play_failed, it) } ?: context.getString(R.string.dlna_play_failed_untitled)
        Notifier.showMessage(context, text)
    }

    /** Ends what plays now; callbacks of the old player or photo download are ignored after this. */
    private fun release() {
        generation++
        imageJob?.cancel()
        imageJob = null
        player?.let { runCatching { it.release() } }
        player = null
        isPrepared = false
        isPauseWhenPrepared = false
        pendingSeekMs = -1L
        videoWidth = 0
        videoHeight = 0
    }

    private fun applyVolume() {
        val level = if (isMuted) 0f else volume / 100f
        runCatching { player?.setVolume(level, level) }
    }

    private fun openWindow() {
        val context = CastReceiver.app
        runCatching { context.startActivity(Intent(context, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private fun setState(newState: String) {
        state = newState
        notifyChanged()
    }

    fun notifyChanged() {
        listeners.toList().forEach { it() }
    }

    /** Fetches a photo over HTTP, at most 64 MiB, scaled down to 4096 pixels on its longer side. */
    private fun downloadBitmap(uri: String): Bitmap? {
        val connection = URL(uri).openConnection() as? HttpURLConnection ?: return null
        try {
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            if (connection.responseCode !in 200..299) return null
            val bytes = connection.inputStream.use { readLimited(it) } ?: return null
            return decode(bytes)
        } finally {
            connection.disconnect()
        }
    }

    private fun readLimited(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return out.toByteArray()
            if (out.size() + read > MAX_IMAGE_BYTES) return null
            out.write(buffer, 0, read)
        }
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_IMAGE_SIDE) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
