// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.dlna

import android.graphics.Bitmap
import android.view.SurfaceHolder

/** What the player window shows, read on the main thread. */
internal class PlayerFrame(
    val isEmpty: Boolean,
    val title: String?,
    val kind: MediaKind?,
    val state: String,
    val bitmap: Bitmap?,
    val videoWidth: Int,
    val videoHeight: Int,
) {
    val isVideo: Boolean
        get() = kind == MediaKind.VIDEO

    val isAudio: Boolean
        get() = kind == MediaKind.AUDIO

    val isLoading: Boolean
        get() = state == TransportState.TRANSITIONING

    val isPlaying: Boolean
        get() = state == TransportState.PLAYING
}

/** The player window's side of [Playback]: it lends the surface, reads the frame and has its keys. */
internal object PlayerView {
    fun read(): PlayerFrame {
        val media = Playback.current
        return PlayerFrame(
            isEmpty = media == null,
            title = media?.title,
            kind = media?.kind,
            state = Playback.state,
            bitmap = Playback.bitmap,
            videoWidth = Playback.videoWidth,
            videoHeight = Playback.videoHeight,
        )
    }

    fun addListener(listener: () -> Unit) = Playback.addListener(listener)

    fun removeListener(listener: () -> Unit) = Playback.removeListener(listener)

    fun attachSurface(holder: SurfaceHolder?) = Playback.attachSurface(holder)

    fun togglePause() = Playback.togglePause()

    /** The person closed the window: playback stops, the media stays loaded for the next Play. */
    fun stop() = Playback.stop()
}
