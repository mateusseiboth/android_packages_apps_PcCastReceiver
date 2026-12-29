// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.dlna

import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** The renderer's state lives on the main thread; the network threads reach it through here. */
internal object MainThread {
    private const val CALL_TIMEOUT_S = 5L
    private val handler = Handler(Looper.getMainLooper())

    fun isCurrent(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    /** Runs [block] on the main thread and returns its result; its exceptions come back as they are. */
    fun <T> call(block: () -> T): T {
        if (isCurrent()) return block()
        val task = FutureTask<T> { block() }
        handler.post(task)
        try {
            return task.get(CALL_TIMEOUT_S, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: TimeoutException) {
            throw UpnpFault(UpnpFault.ACTION_FAILED, "Action Failed")
        }
    }

    fun post(block: () -> Unit) {
        handler.post(block)
    }

    fun postDelayed(delayMs: Long, block: () -> Unit) {
        handler.postDelayed(block, delayMs)
    }
}

/** The IPv4 interfaces this computer is on (Wi-Fi, Ethernet), and which of its addresses faces a peer. */
internal object LocalNetwork {
    fun findMulticastInterfaces(): List<NetworkInterface> = findUpInterfaces().filter { runCatching { it.supportsMulticast() }.getOrDefault(false) }

    fun findIpv4(networkInterface: NetworkInterface): Inet4Address? =
        networkInterface.interfaceAddresses.firstNotNullOfOrNull { it.address as? Inet4Address }

    /** Our address on the subnet [remote] is on, or null when it is on none of ours. */
    fun findLocalAddressFor(remote: InetAddress): Inet4Address? {
        val peer = remote as? Inet4Address ?: return null
        return findUpInterfaces()
            .flatMap { it.interfaceAddresses }
            .firstOrNull { ia -> (ia.address as? Inet4Address)?.let { isSameSubnet(it, peer, ia.networkPrefixLength.toInt()) } == true }
            ?.address as? Inet4Address
    }

    /** Requests from outside the local networks are not answered. */
    fun isLocal(remote: InetAddress): Boolean =
        remote.isLoopbackAddress || remote.isSiteLocalAddress || remote.isLinkLocalAddress || findLocalAddressFor(remote) != null

    private fun findUpInterfaces(): List<NetworkInterface> =
        runCatching { NetworkInterface.getNetworkInterfaces()?.toList().orEmpty() }
            .getOrDefault(emptyList())
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .filter { findIpv4(it) != null }

    private fun isSameSubnet(a: Inet4Address, b: Inet4Address, prefix: Int): Boolean {
        if (prefix <= 0 || prefix > 32) return false
        val mask = -1 shl (32 - prefix)
        return (toInt(a) and mask) == (toInt(b) and mask)
    }

    private fun toInt(address: Inet4Address): Int = ByteBuffer.wrap(address.address).int
}

/** UPnP times: H+:MM:SS with optional fractions (.fff or .F0/F1). */
internal object MediaTime {
    fun format(ms: Long): String {
        val total = ms.coerceAtLeast(0L) / 1000L
        return String.format(Locale.US, "%02d:%02d:%02d", total / 3600L, (total % 3600L) / 60L, total % 60L)
    }

    fun parse(text: String): Long? {
        val parts = text.trim().split(":")
        if (parts.size != 3) return null
        val hours = parts[0].toLongOrNull() ?: return null
        val minutes = parts[1].toLongOrNull() ?: return null
        val seconds = parts[2].substringBefore('.').toLongOrNull() ?: return null
        val fractionMs = parseFractionMs(parts[2].substringAfter('.', ""))
        return ((hours * 3600L + minutes * 60L + seconds) * 1000L) + fractionMs
    }

    private fun parseFractionMs(fraction: String): Long {
        if (fraction.isEmpty()) return 0L
        if (!fraction.contains('/')) return ((("0.$fraction").toDoubleOrNull() ?: 0.0) * 1000.0).toLong()
        val numerator = fraction.substringBefore('/').toDoubleOrNull() ?: return 0L
        val denominator = fraction.substringAfter('/').toDoubleOrNull()?.takeIf { it > 0.0 } ?: return 0L
        return (numerator / denominator * 1000.0).toLong()
    }
}

/** XML text and attribute escaping for everything echoed back. */
internal fun escapeXml(text: String): String {
    val out = StringBuilder(text.length + 16)
    text.forEach { out.append(XML_ESCAPES[it] ?: it.toString()) }
    return out.toString()
}

private val XML_ESCAPES: Map<Char, String> = mapOf('&' to "&amp;", '<' to "&lt;", '>' to "&gt;", '"' to "&quot;", '\'' to "&apos;")
