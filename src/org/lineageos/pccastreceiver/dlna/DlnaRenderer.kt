// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.dlna

import android.content.Context
import android.net.wifi.WifiManager
import java.util.UUID
import org.lineageos.pccastreceiver.core.DeviceName
import org.lineageos.pccastreceiver.core.Receiver

/**
 * The DLNA/UPnP MediaRenderer: phone apps (BubbleUPnP, VLC, gallery apps with "play to") find it over
 * SSDP and push a video, song or photo, which plays in the player window. The HTTP server serves the
 * descriptions, control and eventing; the state is [Playback], on the main thread.
 */
class DlnaRenderer(private val context: Context) : Receiver {
    private val udn = "uuid:" + findUuid(context)
    private val avTransport = AvTransport(context)
    private val renderingControl = RenderingControl { avTransport.isTrusted(it) }
    private val services: List<UpnpService> =
        listOf(
            UpnpService(
                "AVTransport",
                ServiceSpecs.AV_TRANSPORT,
                Descriptions.buildScpd(ServiceSpecs.AV_TRANSPORT_ACTIONS, ServiceSpecs.AV_TRANSPORT_VARIABLES),
                avTransport.actions,
                EventedVariables(AVT_EVENT_NAMESPACE) { avTransport.readEventVariables() },
            ),
            UpnpService(
                "RenderingControl",
                ServiceSpecs.RENDERING_CONTROL,
                Descriptions.buildScpd(ServiceSpecs.RENDERING_CONTROL_ACTIONS, ServiceSpecs.RENDERING_CONTROL_VARIABLES),
                renderingControl.actions,
                EventedVariables(RCS_EVENT_NAMESPACE) { renderingControl.readEventVariables() },
            ),
            UpnpService(
                "ConnectionManager",
                ServiceSpecs.CONNECTION_MANAGER,
                Descriptions.buildScpd(ServiceSpecs.CONNECTION_MANAGER_ACTIONS, ServiceSpecs.CONNECTION_MANAGER_VARIABLES),
                ConnectionManager.actions,
                EventedVariables(null) { ConnectionManager.readEventVariables() },
            ),
        )
    private val eventing = Eventing(services.associate { it.name to it.events })
    private val routes: Map<String, (HttpRequest) -> HttpResponse> = buildRoutes()
    private val onPlaybackChanged: () -> Unit = { eventing.onChanged() }
    private var http: HttpServer? = null
    private var ssdp: Ssdp? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override val isBusy: Boolean
        get() = Playback.isBusy

    override fun start() {
        val server = HttpServer(::route)
        server.start()
        if (server.port == 0) return
        http = server
        ssdp = Ssdp(udn, server.port).also { it.start() }
        Playback.addListener(onPlaybackChanged)
        multicastLock =
            context.getSystemService(WifiManager::class.java)?.createMulticastLock("pccastreceiver-dlna")?.apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    override fun stop() {
        ssdp?.stop()
        ssdp = null
        http?.stop()
        http = null
        eventing.stop()
        Playback.removeListener(onPlaybackChanged)
        avTransport.reset()
        Playback.clear()
        multicastLock?.release()
        multicastLock = null
    }

    private fun route(request: HttpRequest): HttpResponse {
        val handler = routes["${request.method} ${request.path}"] ?: return findFallback(request)
        return handler(request)
    }

    /** A known path with the wrong method gets 405, anything else 404. */
    private fun findFallback(request: HttpRequest): HttpResponse {
        val isKnownPath = routes.keys.any { it.substringAfter(' ') == request.path }
        if (isKnownPath) return HttpResponse.empty(405, "Method Not Allowed")
        return HttpResponse.empty(404, "Not Found")
    }

    private fun buildRoutes(): Map<String, (HttpRequest) -> HttpResponse> {
        val routes = HashMap<String, (HttpRequest) -> HttpResponse>()
        routes["GET $DESCRIPTION_PATH"] = { _: HttpRequest -> HttpResponse.xml(200, "OK", Descriptions.buildDevice(udn, DeviceName.get(context), services)) }
        services.forEach { service ->
            routes["GET ${service.scpdPath}"] = { _: HttpRequest -> HttpResponse.xml(200, "OK", service.scpd) }
            routes["POST ${service.controlPath}"] = { request: HttpRequest -> control(service, request) }
            routes["SUBSCRIBE ${service.eventPath}"] = { request: HttpRequest -> eventing.onSubscribe(request, service.name) }
            routes["UNSUBSCRIBE ${service.eventPath}"] = { request: HttpRequest -> eventing.onUnsubscribe(request) }
        }
        return routes
    }

    /** SOAP control: the action runs on the main thread; faults go back with HTTP 500. */
    private fun control(service: UpnpService, request: HttpRequest): HttpResponse {
        val soap = Soap.parse(request.bodyText, request.header("SOAPACTION")) ?: return fault(UpnpFault(UpnpFault.INVALID_ACTION, "Invalid Action"))
        val handler = service.actions[soap.action] ?: return fault(UpnpFault(UpnpFault.INVALID_ACTION, "Invalid Action"))
        val call = ActionCall(request.remote, soap.args)
        return try {
            requireInstance(call)
            val out = MainThread.call { handler(call) }
            HttpResponse.xml(200, "OK", Soap.buildResponse(service.type, soap.action, out), listOf("EXT" to ""))
        } catch (e: UpnpFault) {
            fault(e)
        }
    }

    /** One instance only: InstanceID 0. */
    private fun requireInstance(call: ActionCall) {
        if (!call.has("InstanceID")) return
        if (call.arg("InstanceID").trim() != "0") throw UpnpFault(UpnpFault.INVALID_INSTANCE_ID, "Invalid InstanceID")
    }

    private fun fault(fault: UpnpFault): HttpResponse = HttpResponse.xml(500, "Internal Server Error", Soap.buildFault(fault), listOf("EXT" to ""))

    companion object {
        const val DESCRIPTION_PATH = "/dmr/description.xml"
        private const val AVT_EVENT_NAMESPACE = "urn:schemas-upnp-org:metadata-1-0/AVT/"
        private const val RCS_EVENT_NAMESPACE = "urn:schemas-upnp-org:metadata-1-0/RCS/"
        private const val PREFS = "dlna"
        private const val KEY_UUID = "udn"

        /** The renderer's UDN stays the same across starts, so controllers remember this computer. */
        private fun findUuid(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.getString(KEY_UUID, null)?.let { return it }
            val uuid = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_UUID, uuid).apply()
            return uuid
        }
    }
}
