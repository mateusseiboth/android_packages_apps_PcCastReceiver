// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.dlna

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * What a service sends to its subscribers: AVTransport and RenderingControl wrap their variables in
 * one LastChange (an escaped Event document, InstanceID 0); ConnectionManager sends them as they are.
 */
internal class EventedVariables(val lastChangeNamespace: String?, val read: () -> Map<String, String>)

/**
 * GENA: SUBSCRIBE, renewals and UNSUBSCRIBE on each service's event URL, the full state right after a
 * subscription, then only what changed, at most every 200 ms. NOTIFY goes out on one thread with short
 * timeouts; a subscriber that fails three times or lets its subscription lapse is dropped. Callbacks
 * must point back at the subscriber's own address.
 */
internal class Eventing(private val services: Map<String, EventedVariables>) {
    private class Subscription(val sid: String, val service: String, val callback: URL, @Volatile var expiresAt: Long) {
        var seq = 0L
        var failures = 0

        @Volatile var isReady = false
    }

    private val subscriptions = ConcurrentHashMap<String, Subscription>()
    private val lastSent = HashMap<String, MutableMap<String, String>>()
    private val sender: ExecutorService = Executors.newSingleThreadExecutor()
    private var isFlushScheduled = false
    @Volatile private var isStopped = false

    fun stop() {
        isStopped = true
        subscriptions.clear()
        sender.shutdownNow()
    }

    /** Called on the main thread after any change of the renderer. */
    fun onChanged() {
        if (isFlushScheduled || isStopped) return
        isFlushScheduled = true
        MainThread.postDelayed(MODERATION_MS) { flush() }
    }

    fun onSubscribe(request: HttpRequest, service: String): HttpResponse {
        dropExpired()
        val sid = request.header("SID")
        if (sid != null) return renew(request, sid)
        if (request.header("NT") != "upnp:event") return HttpResponse.empty(412, "Precondition Failed")
        val callback = parseCallback(request) ?: return HttpResponse.empty(412, "Precondition Failed")
        val seconds = parseTimeout(request.header("TIMEOUT"))
        val subscription = Subscription("uuid:" + UUID.randomUUID(), service, callback, System.currentTimeMillis() + seconds * 1000L)
        subscriptions[subscription.sid] = subscription
        return HttpResponse(200, "OK", listOf("SID" to subscription.sid, "TIMEOUT" to "Second-$seconds"), afterSent = { sendInitial(subscription) })
    }

    fun onUnsubscribe(request: HttpRequest): HttpResponse {
        val sid = request.header("SID") ?: return HttpResponse.empty(412, "Precondition Failed")
        subscriptions.remove(sid) ?: return HttpResponse.empty(412, "Precondition Failed")
        return HttpResponse.empty(200, "OK")
    }

    private fun renew(request: HttpRequest, sid: String): HttpResponse {
        if (request.header("CALLBACK") != null || request.header("NT") != null) return HttpResponse.empty(400, "Bad Request")
        val subscription = subscriptions[sid] ?: return HttpResponse.empty(412, "Precondition Failed")
        val seconds = parseTimeout(request.header("TIMEOUT"))
        subscription.expiresAt = System.currentTimeMillis() + seconds * 1000L
        return HttpResponse(200, "OK", listOf("SID" to sid, "TIMEOUT" to "Second-$seconds"))
    }

    /** The first event carries every variable; built on the main thread so no change slips in between. */
    private fun sendInitial(subscription: Subscription) {
        MainThread.post {
            val variables = services[subscription.service] ?: return@post
            val body = buildPropertySet(variables, variables.read())
            subscription.isReady = true
            enqueue(listOf(subscription), body)
        }
    }

    private fun flush() {
        isFlushScheduled = false
        if (isStopped) return
        dropExpired()
        services.forEach { (name, variables) ->
            val current = variables.read()
            val sent = lastSent.getOrPut(name) { HashMap() }
            val changed = current.filter { (key, value) -> sent[key] != value }
            if (changed.isEmpty()) return@forEach
            sent.putAll(changed)
            val targets = subscriptions.values.filter { it.service == name && it.isReady }
            if (targets.isNotEmpty()) enqueue(targets, buildPropertySet(variables, changed))
        }
    }

    private fun enqueue(targets: List<Subscription>, body: String) {
        if (isStopped) return
        runCatching { sender.execute { targets.forEach { deliver(it, body) } } }
    }

    private fun deliver(subscription: Subscription, body: String) {
        if (!subscriptions.containsKey(subscription.sid)) return
        val seq = subscription.seq
        subscription.seq = if (seq >= MAX_SEQ) 1L else seq + 1L
        val isDelivered = runCatching { post(subscription, seq, body) }.getOrDefault(false)
        if (isDelivered) {
            subscription.failures = 0
            return
        }
        subscription.failures++
        if (subscription.failures >= MAX_FAILURES) subscriptions.remove(subscription.sid)
    }

    private fun post(subscription: Subscription, seq: Long, body: String): Boolean {
        val url = subscription.callback
        val port = url.port.takeIf { it > 0 } ?: 80
        val bytes = body.toByteArray(Charsets.UTF_8)
        Socket().use { socket ->
            socket.connect(InetSocketAddress(url.host, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            val head =
                "NOTIFY ${url.file.ifEmpty { "/" }} HTTP/1.1\r\n" +
                    "HOST: ${url.host}:$port\r\n" +
                    "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n" +
                    "NT: upnp:event\r\n" +
                    "NTS: upnp:propchange\r\n" +
                    "SID: ${subscription.sid}\r\n" +
                    "SEQ: $seq\r\n" +
                    "CONTENT-LENGTH: ${bytes.size}\r\n" +
                    "CONNECTION: close\r\n\r\n"
            val output = socket.getOutputStream()
            output.write(head.toByteArray(Charsets.UTF_8))
            output.write(bytes)
            output.flush()
            val status = socket.getInputStream().bufferedReader(Charsets.UTF_8).readLine() ?: return false
            return status.split(' ').getOrNull(1)?.startsWith("2") == true
        }
    }

    private fun dropExpired() {
        val now = System.currentTimeMillis()
        subscriptions.values.filter { it.expiresAt < now }.forEach { subscriptions.remove(it.sid) }
    }

    /** The first http URL of CALLBACK, only when it points at the subscriber itself. */
    private fun parseCallback(request: HttpRequest): URL? {
        val header = request.header("CALLBACK") ?: return null
        val first = Regex("<([^>]+)>").findAll(header).map { it.groupValues[1] }.firstOrNull { it.startsWith("http://", ignoreCase = true) } ?: return null
        val url = runCatching { URL(first) }.getOrNull() ?: return null
        val isSubscriber = runCatching { InetAddress.getByName(url.host) == request.remote }.getOrDefault(false)
        return url.takeIf { isSubscriber }
    }

    /** "Second-N" (kept between 60 and 1800) or "infinite" (1800). */
    private fun parseTimeout(header: String?): Long {
        val seconds = header?.substringAfter("Second-", "")?.trim()?.toLongOrNull() ?: DEFAULT_TIMEOUT_S
        return seconds.coerceIn(MIN_TIMEOUT_S, DEFAULT_TIMEOUT_S)
    }

    private fun buildPropertySet(variables: EventedVariables, values: Map<String, String>): String {
        val properties = variables.lastChangeNamespace?.let { mapOf("LastChange" to buildLastChange(it, values)) } ?: values
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">")
            properties.forEach { (name, value) -> append("<e:property><").append(name).append('>').append(escapeXml(value)).append("</").append(name).append("></e:property>") }
            append("</e:propertyset>")
        }
    }

    private fun buildLastChange(namespace: String, values: Map<String, String>): String =
        buildString {
            append("<Event xmlns=\"").append(namespace).append("\"><InstanceID val=\"0\">")
            values.forEach { (name, value) ->
                append('<').append(name)
                if (name in CHANNEL_VARIABLES) append(" channel=\"Master\"")
                append(" val=\"").append(escapeXml(value)).append("\"/>")
            }
            append("</InstanceID></Event>")
        }

    private companion object {
        const val MODERATION_MS = 200L
        const val MAX_SEQ = 4294967295L
        const val MAX_FAILURES = 3
        const val MIN_TIMEOUT_S = 60L
        const val DEFAULT_TIMEOUT_S = 1800L
        const val CONNECT_TIMEOUT_MS = 2000
        const val READ_TIMEOUT_MS = 3000
        val CHANNEL_VARIABLES = setOf("Volume", "Mute", "VolumeDB", "Loudness")
    }
}
