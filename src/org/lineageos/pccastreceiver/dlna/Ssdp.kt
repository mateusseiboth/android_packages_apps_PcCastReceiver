// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.dlna

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.lineageos.pccastreceiver.CastReceiver

/**
 * SSDP: answers M-SEARCH on 239.255.255.250:1900 on every IPv4 interface with multicast (Wi-Fi and
 * Ethernet), announces the device every 10 minutes and on interfaces that come up, and says goodbye at
 * stop. Each answer names the HTTP server on the address that faces the asker.
 */
internal class Ssdp(private val udn: String, private val httpPort: Int) {
    @Volatile private var isRunning = false
    @Volatile private var socket: MulticastSocket? = null
    @Volatile private var announcer: Thread? = null
    private val joined = HashSet<String>()

    /** NT/ST values and their USN: the root device, the device itself, its type and its three services. */
    private val targets: List<Pair<String, String>> =
        listOf("upnp:rootdevice" to "$udn::upnp:rootdevice", udn to udn, ServiceSpecs.DEVICE_TYPE to "$udn::${ServiceSpecs.DEVICE_TYPE}") +
            listOf(ServiceSpecs.AV_TRANSPORT, ServiceSpecs.RENDERING_CONTROL, ServiceSpecs.CONNECTION_MANAGER).map { it to "$udn::$it" }

    fun start() {
        isRunning = true
        thread(name = "dlna-ssdp", isDaemon = true) { listen() }
    }

    fun stop() {
        isRunning = false
        announcer?.interrupt()
        val closing = socket
        socket = null
        thread(name = "dlna-ssdp-bye", isDaemon = true) {
            runCatching { sendToAll(LocalNetwork.findMulticastInterfaces(), "ssdp:byebye") }
            runCatching { closing?.close() }
        }
    }

    private fun listen() {
        val multicast = runCatching { openSocket() }.getOrNull() ?: return
        socket = multicast
        if (!isRunning) {
            multicast.close()
            return
        }
        announcer = thread(name = "dlna-ssdp-announce", isDaemon = true) { announce(multicast) }
        val buffer = ByteArray(PACKET_SIZE)
        while (isRunning) {
            val packet = DatagramPacket(buffer, buffer.size)
            runCatching { multicast.receive(packet) }.onFailure { if (multicast.isClosed) return }.getOrNull() ?: continue
            onPacket(String(packet.data, 0, packet.length, Charsets.UTF_8), packet.address, packet.port)
        }
    }

    private fun openSocket(): MulticastSocket {
        val multicast = MulticastSocket(null as SocketAddress?)
        multicast.reuseAddress = true
        multicast.bind(InetSocketAddress(SSDP_PORT))
        return multicast
    }

    /** Joins interfaces as they come up and announces on them; a full announcement every 10 minutes. */
    private fun announce(multicast: MulticastSocket) {
        var lastFull = 0L
        while (isRunning) {
            val interfaces = LocalNetwork.findMulticastInterfaces()
            joined.retainAll(interfaces.map { it.name }.toSet())
            val fresh = interfaces.filter { joined.add(it.name) && join(multicast, it) }
            val now = System.currentTimeMillis()
            val isFullDue = now - lastFull >= ANNOUNCE_INTERVAL_MS
            if (isFullDue) lastFull = now
            val announceOn = if (isFullDue) interfaces else fresh
            runCatching { sendToAll(announceOn, "ssdp:alive") }
            try {
                Thread.sleep(INTERFACE_CHECK_MS)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    private fun join(multicast: MulticastSocket, networkInterface: NetworkInterface): Boolean =
        runCatching { multicast.joinGroup(InetSocketAddress(GROUP, SSDP_PORT), networkInterface) }.isSuccess

    private fun onPacket(text: String, sender: InetAddress, port: Int) {
        val lines = text.split("\r\n", "\n")
        if (!lines.first().trim().startsWith("M-SEARCH", ignoreCase = true)) return
        if (!LocalNetwork.isLocal(sender)) return
        val headers = parseHeaders(lines.drop(1))
        if (headers["man"]?.contains("ssdp:discover", ignoreCase = true) != true) return
        val searchTarget = headers["st"]?.trim() ?: return
        val matches = targets.filter { searchTarget.equals("ssdp:all", ignoreCase = true) || it.first.equals(searchTarget, ignoreCase = true) }
        if (matches.isEmpty()) return
        val local = LocalNetwork.findLocalAddressFor(sender) ?: LocalNetwork.findMulticastInterfaces().firstNotNullOfOrNull { LocalNetwork.findIpv4(it) } ?: return
        val maxDelayMs = (headers["mx"]?.trim()?.toIntOrNull() ?: 1).coerceIn(0, 1) * 1000L
        CastReceiver.scope.launch {
            delay(Random.nextLong(maxDelayMs + 1))
            runCatching { reply(matches, local, sender, port) }
        }
    }

    private fun reply(matches: List<Pair<String, String>>, local: Inet4Address, sender: InetAddress, port: Int) {
        DatagramSocket().use { unicast ->
            matches.forEach { (target, usn) ->
                val message =
                    "HTTP/1.1 200 OK\r\n" +
                        "CACHE-CONTROL: max-age=$MAX_AGE_S\r\n" +
                        "DATE: ${HttpServer.formatDate()}\r\n" +
                        "EXT:\r\n" +
                        "LOCATION: ${buildLocation(local)}\r\n" +
                        "SERVER: ${HttpServer.SERVER}\r\n" +
                        "ST: $target\r\n" +
                        "USN: $usn\r\n" +
                        "Content-Length: 0\r\n\r\n"
                val bytes = message.toByteArray(Charsets.UTF_8)
                unicast.send(DatagramPacket(bytes, bytes.size, sender, port))
            }
        }
    }

    /** NOTIFY for every target on each interface, twice, as UDP may drop one. */
    private fun sendToAll(interfaces: List<NetworkInterface>, kind: String) {
        interfaces.forEach { networkInterface ->
            val local = LocalNetwork.findIpv4(networkInterface) ?: return@forEach
            runCatching {
                MulticastSocket().use { sender ->
                    sender.networkInterface = networkInterface
                    sender.timeToLive = MULTICAST_TTL
                    repeat(2) { targets.forEach { (target, usn) -> sendNotify(sender, kind, target, usn, local) } }
                }
            }
        }
    }

    private fun sendNotify(sender: MulticastSocket, kind: String, target: String, usn: String, local: Inet4Address) {
        val alive = "CACHE-CONTROL: max-age=$MAX_AGE_S\r\nLOCATION: ${buildLocation(local)}\r\nSERVER: ${HttpServer.SERVER}\r\n"
        val message =
            "NOTIFY * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:$SSDP_PORT\r\n" +
                (if (kind == "ssdp:alive") alive else "") +
                "NT: $target\r\n" +
                "NTS: $kind\r\n" +
                "USN: $usn\r\n\r\n"
        val bytes = message.toByteArray(Charsets.UTF_8)
        sender.send(DatagramPacket(bytes, bytes.size, InetSocketAddress(GROUP, SSDP_PORT)))
    }

    private fun buildLocation(local: Inet4Address): String = "http://${local.hostAddress}:$httpPort${DlnaRenderer.DESCRIPTION_PATH}"

    private fun parseHeaders(lines: List<String>): Map<String, String> =
        lines.mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) return@mapNotNull null
            line.substring(0, colon).trim().lowercase(Locale.US) to line.substring(colon + 1).trim()
        }.toMap()

    private companion object {
        const val SSDP_PORT = 1900
        const val PACKET_SIZE = 8192
        const val MAX_AGE_S = 1800
        const val MULTICAST_TTL = 4
        const val ANNOUNCE_INTERVAL_MS = 10 * 60 * 1000L
        const val INTERFACE_CHECK_MS = 30_000L
        val GROUP: InetAddress = InetAddress.getByName("239.255.255.250")
    }
}
