// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.miracast

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The platform H.264 decoder drawing straight into the window's surface. Each frame is shown as soon as
 * it is decoded: mirroring wants the lowest delay, not smooth timing. [onSize] gets the picture size
 * (without the decoder's padding) when the decoder knows it; [onFailed] runs once if the decoder breaks.
 */
class VideoDecoder(surface: Surface, width: Int, height: Int, private val onSize: (Int, Int) -> Unit, private val onFailed: () -> Unit) {
    private val thread = HandlerThread("mirror-video").apply { start() }
    private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val freeInputs = LinkedBlockingQueue<Int>()

    @Volatile private var hasFailed = false

    init {
        codec.setCallback(
            object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                    freeInputs.offer(index)
                }

                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    codec.releaseOutputBuffer(index, info.size > 0)
                }

                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                    onSize(visibleWidth(format), visibleHeight(format))
                }

                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                    Log.w(TAG, "video decoder error", e)
                    if (hasFailed) return
                    hasFailed = true
                    onFailed()
                }
            },
            Handler(thread.looper),
        )
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
        format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        format.setInteger(MediaFormat.KEY_PRIORITY, 0)
        codec.configure(format, surface, null, 0)
        codec.start()
    }

    /** Queues one access unit; false when it had to be dropped (no free buffer in time, too big, broken). */
    fun queue(accessUnit: ByteArray, ptsUs: Long): Boolean {
        if (hasFailed) return false
        val index = freeInputs.poll(INPUT_WAIT_MS, TimeUnit.MILLISECONDS) ?: return false
        val buffer = runCatching { codec.getInputBuffer(index) }.getOrNull() ?: return false
        if (accessUnit.size > buffer.capacity()) {
            codec.queueInputBuffer(index, 0, 0, ptsUs, 0)
            return false
        }
        buffer.clear()
        buffer.put(accessUnit)
        return runCatching { codec.queueInputBuffer(index, 0, accessUnit.size, ptsUs, 0) }.isSuccess
    }

    fun release() {
        hasFailed = true
        runCatching { codec.stop() }
        codec.release()
        thread.quitSafely()
    }

    private companion object {
        const val TAG = "PcCastReceiver"
        const val MAX_INPUT_SIZE = 4 * 1024 * 1024
        const val INPUT_WAIT_MS = 30L

        fun visibleWidth(format: MediaFormat): Int {
            if (!format.containsKey(MediaFormat.KEY_CROP_RIGHT)) return format.getInteger(MediaFormat.KEY_WIDTH)
            return format.getInteger(MediaFormat.KEY_CROP_RIGHT) - format.getInteger(MediaFormat.KEY_CROP_LEFT) + 1
        }

        fun visibleHeight(format: MediaFormat): Int {
            if (!format.containsKey(MediaFormat.KEY_CROP_BOTTOM)) return format.getInteger(MediaFormat.KEY_HEIGHT)
            return format.getInteger(MediaFormat.KEY_CROP_BOTTOM) - format.getInteger(MediaFormat.KEY_CROP_TOP) + 1
        }
    }
}
