// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.miracast

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The mirrored sound: LPCM straight to an AudioTrack (big endian samples turned little endian), AAC through
 * the platform's AAC decoder. Writes never block the network thread; what does not fit is dropped, which
 * keeps the sound close to the picture.
 */
class AudioOutput {
    private var track: AudioTrack? = null
    private var trackRate = 0
    private var trackChannels = 0
    private var aac: AacDecoder? = null

    @Volatile private var isReleased = false

    private val handlers: Map<AudioKind, (ByteArray) -> Unit> =
        mapOf(AudioKind.LPCM to ::playLpcm, AudioKind.AAC to ::playAac)

    fun play(kind: AudioKind, payload: ByteArray) {
        if (isReleased) return
        runCatching { handlers.getValue(kind).invoke(payload) }.onFailure { Log.w(TAG, "audio dropped", it) }
    }

    /** Stops the sound; the decoder and the track are let go outside the lock their callbacks take. */
    fun release() {
        val (decoder, output) =
            synchronized(this) {
                isReleased = true
                val taken = aac to track
                aac = null
                track = null
                taken
            }
        decoder?.release()
        output?.let {
            runCatching { it.stop() }
            it.release()
        }
    }

    /** Wi-Fi Display LPCM: a 4-byte header, then 16-bit big endian stereo at 48 kHz. */
    private fun playLpcm(payload: ByteArray) {
        if (payload.size <= LPCM_HEADER) return
        val samples = payload.copyOfRange(LPCM_HEADER, payload.size - (payload.size - LPCM_HEADER) % 2)
        for (i in samples.indices step 2) {
            val high = samples[i]
            samples[i] = samples[i + 1]
            samples[i + 1] = high
        }
        write(samples, LPCM_RATE, 2)
    }

    /** ADTS frames: each one, without its header, goes to the AAC decoder set up from the first header. */
    private fun playAac(payload: ByteArray) {
        var offset = 0
        while (offset + ADTS_MIN_HEADER <= payload.size) {
            val header = AdtsHeader.parse(payload, offset) ?: return
            if (offset + header.frameLength > payload.size) return
            val decoder = aac?.takeIf { it.isFor(header) } ?: replaceAacDecoder(header) ?: return
            decoder.queue(payload, offset + header.headerLength, header.frameLength - header.headerLength)
            offset += header.frameLength
        }
    }

    /** A decoder for a new AAC configuration (the first one, or after the source changed it). */
    private fun replaceAacDecoder(header: AdtsHeader): AacDecoder? {
        val created = AacDecoder(header) { pcm, rate, channels -> write(pcm, rate, channels) }
        val previous =
            synchronized(this) {
                if (isReleased) null else aac.also { aac = created }
            }
        previous?.release()
        if (aac === created) return created
        created.release()
        return null
    }

    @Synchronized
    private fun write(pcm: ByteArray, rate: Int, channels: Int) {
        if (isReleased) return
        val output = track?.takeIf { trackRate == rate && trackChannels == channels } ?: createTrack(rate, channels)
        output.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    private fun createTrack(rate: Int, channels: Int): AudioTrack {
        track?.release()
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minimum = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val created =
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(mask)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minimum * 2, rate * channels * 2 / 5))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        created.play()
        track = created
        trackRate = rate
        trackChannels = channels
        return created
    }

    /** The fields of an ADTS header this player needs. */
    private class AdtsHeader(val objectType: Int, val rateIndex: Int, val channels: Int, val headerLength: Int, val frameLength: Int) {
        companion object {
            private val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

            fun parse(data: ByteArray, at: Int): AdtsHeader? {
                val b1 = data[at + 1].toInt() and 0xFF
                if (data[at].toInt() and 0xFF != 0xFF || b1 and 0xF0 != 0xF0) return null
                val b2 = data[at + 2].toInt() and 0xFF
                val b3 = data[at + 3].toInt() and 0xFF
                val b4 = data[at + 4].toInt() and 0xFF
                val b5 = data[at + 5].toInt() and 0xFF
                val rateIndex = (b2 shr 2) and 0x0F
                if (rateIndex >= RATES.size) return null
                val headerLength = if (b1 and 0x01 != 0) 7 else 9
                val frameLength = ((b3 and 0x03) shl 11) or (b4 shl 3) or (b5 shr 5)
                if (frameLength <= headerLength) return null
                return AdtsHeader(((b2 shr 6) and 0x03) + 1, rateIndex, ((b2 and 0x01) shl 2) or (b3 shr 6), headerLength, frameLength)
            }
        }

        val sampleRate: Int
            get() = RATES[rateIndex]

        /** AudioSpecificConfig: object type (5 bits), rate index (4), channel configuration (4), 3 zero bits. */
        fun buildConfig(): ByteArray =
            byteArrayOf(((objectType shl 3) or (rateIndex shr 1)).toByte(), (((rateIndex and 1) shl 7) or (channels shl 3)).toByte())
    }

    /** The platform AAC decoder on its own thread; decoded PCM goes to [onPcm]. */
    private class AacDecoder(private val header: AdtsHeader, private val onPcm: (ByteArray, Int, Int) -> Unit) {
        private val thread = HandlerThread("mirror-aac").apply { start() }
        private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        private val freeInputs = LinkedBlockingQueue<Int>()
        private var outputRate = header.sampleRate
        private var outputChannels = header.channels.coerceIn(1, 2)

        init {
            codec.setCallback(
                object : MediaCodec.Callback() {
                    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
                        freeInputs.offer(index)
                    }

                    override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                        val buffer: ByteBuffer? = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0) {
                            val pcm = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.get(pcm, 0, info.size)
                            onPcm(pcm, outputRate, outputChannels)
                        }
                        codec.releaseOutputBuffer(index, false)
                    }

                    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                        outputRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        outputChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }

                    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                        Log.w(TAG, "AAC decoder error", e)
                    }
                },
                Handler(thread.looper),
            )
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, header.sampleRate, outputChannels)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(header.buildConfig()))
            codec.configure(format, null, null, 0)
            codec.start()
        }

        fun isFor(other: AdtsHeader): Boolean =
            other.objectType == header.objectType && other.rateIndex == header.rateIndex && other.channels == header.channels

        fun queue(data: ByteArray, offset: Int, length: Int) {
            val index = freeInputs.poll(INPUT_WAIT_MS, TimeUnit.MILLISECONDS) ?: return
            val buffer = codec.getInputBuffer(index) ?: return
            if (length > buffer.capacity()) {
                codec.queueInputBuffer(index, 0, 0, 0, 0)
                return
            }
            buffer.clear()
            buffer.put(data, offset, length)
            codec.queueInputBuffer(index, 0, length, 0, 0)
        }

        fun release() {
            runCatching { codec.stop() }
            codec.release()
            thread.quitSafely()
        }
    }

    private companion object {
        const val TAG = "PcCastReceiver"
        const val LPCM_HEADER = 4
        const val LPCM_RATE = 48000
        const val ADTS_MIN_HEADER = 7
        const val INPUT_WAIT_MS = 20L
    }
}
