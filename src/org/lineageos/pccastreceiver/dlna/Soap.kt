// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.dlna

import android.util.Xml
import java.io.StringReader
import java.net.InetAddress
import org.xmlpull.v1.XmlPullParser

/** A UPnP error, sent back as a SOAP fault with HTTP 500. */
internal class UpnpFault(val code: Int, val description: String) : Exception(description) {
    companion object {
        const val INVALID_ACTION = 401
        const val INVALID_ARGS = 402
        const val ACTION_FAILED = 501
        const val NOT_AUTHORIZED = 606
        const val TRANSITION_NOT_AVAILABLE = 701
        const val NO_CONTENTS = 702
        const val SEEK_MODE_NOT_SUPPORTED = 710
        const val ILLEGAL_SEEK_TARGET = 711
        const val PLAY_MODE_NOT_SUPPORTED = 712
        const val RESOURCE_NOT_FOUND = 716
        const val INVALID_INSTANCE_ID = 718

        fun invalidArgs() = UpnpFault(INVALID_ARGS, "Invalid Args")

        fun transitionNotAvailable() = UpnpFault(TRANSITION_NOT_AVAILABLE, "Transition not available")
    }
}

/** One action call: who sent it and its in arguments. */
internal class ActionCall(val remote: InetAddress, private val args: Map<String, String>) {
    fun arg(name: String): String = args[name] ?: ""

    fun require(name: String): String = args[name] ?: throw UpnpFault.invalidArgs()

    fun has(name: String): Boolean = args.containsKey(name)
}

/** What a control request asked: the action, the service type it named and the arguments. */
internal class SoapRequest(val action: String, val serviceType: String, val args: Map<String, String>)

internal typealias ActionHandler = (ActionCall) -> List<Pair<String, String>>

internal object Soap {
    private const val ENVELOPE_START =
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>"
    private const val ENVELOPE_END = "</s:Body></s:Envelope>"

    /** The action is the first element in the Body; the SOAPACTION header names it when the body is odd. */
    fun parse(body: String, soapActionHeader: String?): SoapRequest? {
        val parsed = runCatching { read(body) }.getOrNull()
        if (parsed != null) return parsed
        val header = soapActionHeader?.trim()?.trim('"') ?: return null
        val action = header.substringAfter('#', "").takeIf { it.isNotEmpty() } ?: return null
        return SoapRequest(action, header.substringBefore('#'), emptyMap())
    }

    fun buildResponse(serviceType: String, action: String, out: List<Pair<String, String>>): String =
        buildString {
            append(ENVELOPE_START)
            append("<u:").append(action).append("Response xmlns:u=\"").append(serviceType).append("\">")
            out.forEach { (name, value) -> append('<').append(name).append('>').append(escapeXml(value)).append("</").append(name).append('>') }
            append("</u:").append(action).append("Response>")
            append(ENVELOPE_END)
        }

    fun buildFault(fault: UpnpFault): String =
        ENVELOPE_START +
            "<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>" +
            "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>${fault.code}</errorCode>" +
            "<errorDescription>${escapeXml(fault.description)}</errorDescription></UPnPError>" +
            "</detail></s:Fault>" +
            ENVELOPE_END

    private fun read(body: String): SoapRequest? {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(body))
        if (!skipToBody(parser)) return null
        val bodyDepth = parser.depth
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == bodyDepth) return null
            if (parser.eventType == XmlPullParser.START_TAG) return readAction(parser)
        }
        return null
    }

    private fun skipToBody(parser: XmlPullParser): Boolean {
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "Body") return true
        }
        return false
    }

    private fun readAction(parser: XmlPullParser): SoapRequest {
        val action = parser.name
        val serviceType = parser.namespace.orEmpty()
        val actionDepth = parser.depth
        val args = LinkedHashMap<String, String>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.depth == actionDepth) break
            if (parser.eventType == XmlPullParser.START_TAG) args[parser.name] = readText(parser)
        }
        return SoapRequest(action, serviceType, args)
    }
}
