// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.dlna

import android.net.Uri
import android.util.Xml
import java.io.StringReader
import org.xmlpull.v1.XmlPullParser

internal enum class MediaKind { VIDEO, AUDIO, IMAGE }

/** What a controller asked to play: its address, the DIDL-Lite it sent along, its title and kind. */
internal data class Media(val uri: String, val metadata: String, val title: String?, val kind: MediaKind) {
    companion object {
        /** Only network addresses: a controller must not make this computer open its own files. */
        private val ALLOWED_SCHEMES = setOf("http", "https", "rtsp")

        fun create(uri: String, metadata: String): Media {
            val scheme = Uri.parse(uri.trim()).scheme?.lowercase().orEmpty()
            if (scheme !in ALLOWED_SCHEMES) throw UpnpFault(UpnpFault.RESOURCE_NOT_FOUND, "Resource not found")
            val didl = DidlLite.parse(metadata)
            return Media(uri.trim(), metadata, didl.title, MediaKinds.resolve(didl, uri))
        }
    }
}

/** The parts of a DIDL-Lite item this renderer uses. */
internal class Didl(val title: String?, val upnpClass: String?, val protocolInfo: String?) {
    /** The third field of the protocolInfo (`http-get:*:video/mp4:*`), unless it is a wildcard. */
    val mime: String?
        get() = protocolInfo?.split(':')?.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() && it != "*" }
}

internal object DidlLite {
    private val EMPTY = Didl(null, null, null)

    fun parse(metadata: String): Didl {
        if (metadata.isBlank() || metadata == "NOT_IMPLEMENTED") return EMPTY
        return runCatching { read(metadata) }.getOrDefault(EMPTY)
    }

    private fun read(metadata: String): Didl {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(metadata))
        var title: String? = null
        var upnpClass: String? = null
        var protocolInfo: String? = null
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "title" -> title = title ?: readText(parser).trim().takeIf { it.isNotEmpty() }
                "class" -> upnpClass = upnpClass ?: readText(parser).trim()
                "res" -> protocolInfo = protocolInfo ?: parser.getAttributeValue(null, "protocolInfo")
            }
        }
        return Didl(title, upnpClass, protocolInfo)
    }
}

/** The kind decides how it is shown: from the upnp:class, then the MIME type, then the file extension. */
internal object MediaKinds {
    private val CLASS_KINDS =
        listOf(
            "object.item.imageItem" to MediaKind.IMAGE,
            "object.item.audioItem" to MediaKind.AUDIO,
            "object.item.videoItem" to MediaKind.VIDEO,
        )
    private val MIME_KINDS = mapOf("image" to MediaKind.IMAGE, "audio" to MediaKind.AUDIO, "video" to MediaKind.VIDEO)
    private val EXTENSION_KINDS: Map<String, MediaKind> =
        listOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif").associateWith { MediaKind.IMAGE } +
            listOf("mp3", "flac", "m4a", "aac", "ogg", "oga", "opus", "wav", "amr", "mka").associateWith { MediaKind.AUDIO }

    fun resolve(didl: Didl, uri: String): MediaKind =
        CLASS_KINDS.firstOrNull { didl.upnpClass?.startsWith(it.first) == true }?.second
            ?: MIME_KINDS[didl.mime?.substringBefore('/')?.lowercase()]
            ?: EXTENSION_KINDS[extensionOf(uri)]
            ?: MediaKind.VIDEO

    private fun extensionOf(uri: String): String =
        Uri.parse(uri).lastPathSegment?.substringAfterLast('.', "")?.lowercase().orEmpty()
}

/** All text inside the current element, nested markup dropped; leaves the parser on its end tag. */
internal fun readText(parser: XmlPullParser): String {
    val depth = parser.depth
    val text = StringBuilder()
    while (true) {
        val event = parser.next()
        if (event == XmlPullParser.END_DOCUMENT) return text.toString()
        if (event == XmlPullParser.END_TAG && parser.depth == depth) return text.toString()
        if (event == XmlPullParser.TEXT) text.append(parser.text)
    }
}
