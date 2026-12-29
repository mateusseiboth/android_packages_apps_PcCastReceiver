// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.miracast

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * The RTP stream of a mirroring session: MPEG-2 TS in RTP over UDP (payload type 33, RFC 2250). The socket
 * is bound before the capability exchange so its port can be announced; [run] reads until [close].
 * A gap in the sequence numbers calls [onLoss] (the session then asks the source for a new key frame).
 */
class RtpReceiver(private val demuxer: TsDemuxer, private val onLoss: () -> Unit) {
    private val socket: DatagramSocket = bindEvenPort()
    private var expectedSequence = -1

    @Volatile var lastPacketAt = 0L
        private set

    val port: Int
        get() = socket.localPort

    /** Reads packets until the socket closes. */
    fun run() {
        val buffer = ByteArray(MAX_DATAGRAM)
        val packet = DatagramPacket(buffer, buffer.size)
        socket.soTimeout = READ_TIMEOUT_MS
        while (!socket.isClosed) {
            try {
                packet.setLength(buffer.size)
                socket.receive(packet)
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: SocketException) {
                return
            }
            lastPacketAt = System.currentTimeMillis()
            readPacket(buffer, packet.length)
        }
    }

    fun close() {
        socket.close()
    }

    private fun readPacket(data: ByteArray, length: Int) {
        if (length < RTP_HEADER || (data[0].toInt() and 0xC0) != RTP_VERSION_2) return
        val sequence = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        checkSequence(sequence)
        val payload = payloadOffset(data, length)
        val end = length - paddingOf(data, length)
        if (payload < 0 || payload >= end) return
        demuxer.feed(data, payload, end - payload)
    }

    private fun checkSequence(sequence: Int) {
        val expected = expectedSequence
        expectedSequence = (sequence + 1) and 0xFFFF
        if (expected >= 0 && sequence != expected) onLoss()
    }

    /** After the fixed header, the CSRC list and the header extension, when present. */
    private fun payloadOffset(data: ByteArray, length: Int): Int {
        var offset = RTP_HEADER + 4 * (data[0].toInt() and 0x0F)
        if (data[0].toInt() and 0x10 == 0) return offset
        if (offset + 4 > length) return -1
        val words = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
        offset += 4 + 4 * words
        return offset
    }

    private fun paddingOf(data: ByteArray, length: Int): Int {
        if (data[0].toInt() and 0x20 == 0) return 0
        return data[length - 1].toInt() and 0xFF
    }

    private companion object {
        const val RTP_HEADER = 12
        const val RTP_VERSION_2 = 0x80
        const val MAX_DATAGRAM = 65536
        const val READ_TIMEOUT_MS = 1000
        const val FIRST_PORT = 19000
        const val LAST_PORT = 19998

        /** RTP likes an even port with the next one free for RTCP; 19000 is the usual Wi-Fi Display choice. */
        fun bindEvenPort(): DatagramSocket {
            val socket = (FIRST_PORT..LAST_PORT step 2).firstNotNullOfOrNull { tryBind(it) } ?: DatagramSocket()
            socket.receiveBufferSize = RECEIVE_BUFFER
            return socket
        }

        private fun tryBind(port: Int): DatagramSocket? = runCatching { DatagramSocket(port) }.getOrNull()

        const val RECEIVE_BUFFER = 4 * 1024 * 1024
    }
}
