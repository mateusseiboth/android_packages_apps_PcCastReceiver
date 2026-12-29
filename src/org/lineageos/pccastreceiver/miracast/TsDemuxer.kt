// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.miracast

/** The audio formats a Wi-Fi Display source sends in its MPEG transport stream. */
enum class AudioKind { LPCM, AAC }

/** Receives the elementary streams of the transport stream, on the network thread. */
interface StreamSink {
    /** One H.264 access unit in Annex B form, with its presentation time in microseconds. */
    fun onVideo(accessUnit: ByteArray, ptsUs: Long)

    /** One PES payload of audio: LPCM samples (big endian, with the 4-byte LPCM header) or ADTS frames. */
    fun onAudio(kind: AudioKind, payload: ByteArray, ptsUs: Long)
}

/**
 * A small MPEG-2 transport stream demuxer for what Wi-Fi Display carries (ISO/IEC 13818-1): the PAT gives
 * the PMT, the PMT gives the video (stream type 0x1B, H.264) and audio streams (0x0F AAC ADTS, 0x83 or
 * 0x80 LPCM), and each stream's PES packets are put back together. A PES ends where the next one starts,
 * or as soon as its announced length is complete.
 */
class TsDemuxer(private val sink: StreamSink) {
    private var pmtPid = -1
    private val streams = HashMap<Int, PesStream>()

    private enum class Track { VIDEO, AUDIO_LPCM, AUDIO_AAC }

    private val TRACKS_BY_STREAM_TYPE: Map<Int, Track> =
        mapOf(0x1B to Track.VIDEO, 0x0F to Track.AUDIO_AAC, 0x83 to Track.AUDIO_LPCM, 0x80 to Track.AUDIO_LPCM)

    /** Feeds the payload of one RTP packet: whole 188-byte TS packets. */
    fun feed(data: ByteArray, offset: Int, length: Int) {
        var position = offset
        val end = offset + length
        while (position + PACKET_SIZE <= end) {
            if (data[position] != SYNC_BYTE) {
                position++
                continue
            }
            readPacket(data, position)
            position += PACKET_SIZE
        }
    }

    /** Forgets the stream layout, after a new session or a discontinuity the source announces. */
    fun reset() {
        pmtPid = -1
        streams.clear()
    }

    private fun readPacket(data: ByteArray, start: Int) {
        val isUnitStart = data[start + 1].toInt() and 0x40 != 0
        val pid = ((data[start + 1].toInt() and 0x1F) shl 8) or (data[start + 2].toInt() and 0xFF)
        val adaptation = (data[start + 3].toInt() shr 4) and 0x3
        if (adaptation == 0 || adaptation == 2) return
        var payload = start + 4
        if (adaptation == 3) payload += 1 + (data[start + 4].toInt() and 0xFF)
        val payloadEnd = start + PACKET_SIZE
        if (payload >= payloadEnd) return
        when {
            pid == PAT_PID -> if (isUnitStart) readPat(data, payload, payloadEnd)
            pid == pmtPid -> if (isUnitStart) readPmt(data, payload, payloadEnd)
            else -> streams[pid]?.append(isUnitStart, data, payload, payloadEnd - payload)
        }
    }

    /** The first program's PMT PID. */
    private fun readPat(data: ByteArray, payload: Int, end: Int) {
        val section = payload + 1 + (data[payload].toInt() and 0xFF)
        if (section + 8 > end || data[section].toInt() != 0x00) return
        val sectionEnd = minOf(end, section + 3 + sectionLength(data, section)) - CRC_SIZE
        var entry = section + 8
        while (entry + 4 <= sectionEnd) {
            val program = ((data[entry].toInt() and 0xFF) shl 8) or (data[entry + 1].toInt() and 0xFF)
            val pid = ((data[entry + 2].toInt() and 0x1F) shl 8) or (data[entry + 3].toInt() and 0xFF)
            if (program != 0) {
                pmtPid = pid
                return
            }
            entry += 4
        }
    }

    /** The elementary streams: a PES assembler for each video and audio PID we can play. */
    private fun readPmt(data: ByteArray, payload: Int, end: Int) {
        val section = payload + 1 + (data[payload].toInt() and 0xFF)
        if (section + 12 > end || data[section].toInt() != 0x02) return
        val sectionEnd = minOf(end, section + 3 + sectionLength(data, section)) - CRC_SIZE
        val programInfoLength = ((data[section + 10].toInt() and 0x0F) shl 8) or (data[section + 11].toInt() and 0xFF)
        var entry = section + 12 + programInfoLength
        while (entry + 5 <= sectionEnd) {
            val streamType = data[entry].toInt() and 0xFF
            val pid = ((data[entry + 1].toInt() and 0x1F) shl 8) or (data[entry + 2].toInt() and 0xFF)
            val infoLength = ((data[entry + 3].toInt() and 0x0F) shl 8) or (data[entry + 4].toInt() and 0xFF)
            TRACKS_BY_STREAM_TYPE[streamType]?.let { track -> streams.getOrPut(pid) { PesStream(track) } }
            entry += 5 + infoLength
        }
    }

    private fun sectionLength(data: ByteArray, section: Int): Int =
        ((data[section + 1].toInt() and 0x0F) shl 8) or (data[section + 2].toInt() and 0xFF)

    /** Collects one stream's PES packets and hands each complete one to the sink. */
    private inner class PesStream(private val track: Track) {
        private var buffer = ByteArray(64 * 1024)
        private var size = 0
        private var isCollecting = false

        fun append(isUnitStart: Boolean, data: ByteArray, offset: Int, length: Int) {
            if (isUnitStart) {
                flush()
                isCollecting = true
            }
            if (!isCollecting) return
            if (size + length > MAX_PES) {
                size = 0
                isCollecting = false
                return
            }
            ensureCapacity(size + length)
            System.arraycopy(data, offset, buffer, size, length)
            size += length
            if (isComplete()) flush()
        }

        private fun ensureCapacity(needed: Int) {
            if (needed <= buffer.size) return
            buffer = buffer.copyOf(maxOf(needed, buffer.size * 2))
        }

        /** A PES with a length (audio) is complete once that many bytes arrived; video PES say 0. */
        private fun isComplete(): Boolean {
            if (size < 6) return false
            val announced = ((buffer[4].toInt() and 0xFF) shl 8) or (buffer[5].toInt() and 0xFF)
            return announced != 0 && size >= announced + 6
        }

        private fun flush() {
            val packet = size
            size = 0
            if (!isCollecting) return
            isCollecting = false
            if (packet < 9 || buffer[0].toInt() != 0 || buffer[1].toInt() != 0 || buffer[2].toInt() != 1) return
            val flags = buffer[7].toInt() and 0xFF
            val headerEnd = 9 + (buffer[8].toInt() and 0xFF)
            if (headerEnd >= packet) return
            val ptsUs = if (flags and 0x80 != 0) readPts(buffer, 9) * 100 / 9 else 0L
            deliver(buffer.copyOfRange(headerEnd, packet), ptsUs)
        }

        private fun deliver(payload: ByteArray, ptsUs: Long) {
            when (track) {
                Track.VIDEO -> sink.onVideo(payload, ptsUs)
                Track.AUDIO_LPCM -> sink.onAudio(AudioKind.LPCM, payload, ptsUs)
                Track.AUDIO_AAC -> sink.onAudio(AudioKind.AAC, payload, ptsUs)
            }
        }
    }

    private companion object {
        const val PACKET_SIZE = 188
        const val SYNC_BYTE: Byte = 0x47
        const val PAT_PID = 0
        const val CRC_SIZE = 4
        const val MAX_PES = 8 * 1024 * 1024

        /** The 33-bit 90 kHz timestamp at [at]. */
        fun readPts(data: ByteArray, at: Int): Long =
            (((data[at].toLong() shr 1) and 0x07) shl 30) or
                ((data[at + 1].toLong() and 0xFF) shl 22) or
                (((data[at + 2].toLong() and 0xFF) shr 1) shl 15) or
                ((data[at + 3].toLong() and 0xFF) shl 7) or
                ((data[at + 4].toLong() and 0xFF) shr 1)
    }
}
