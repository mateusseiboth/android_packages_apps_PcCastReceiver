// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.dlna

import android.content.Context
import java.net.InetAddress
import org.lineageos.pccastreceiver.R
import org.lineageos.pccastreceiver.core.Consents

/** One service of the renderer: its description, its actions and what it sends to subscribers. */
internal class UpnpService(
    val name: String,
    val type: String,
    val scpd: String,
    val actions: Map<String, ActionHandler>,
    val events: EventedVariables,
) {
    val scpdPath = "/dmr/$name/scpd.xml"
    val controlPath = "/dmr/$name/control"
    val eventPath = "/dmr/$name/event"
}

/**
 * AVTransport:1. Every action runs on the main thread. A controller that is not trusted yet gets its
 * URI held until the person accepts (it sees TRANSITIONING meanwhile, and a Play is remembered); once
 * accepted its address is trusted until receiving stops. Actions that change playback need trust.
 */
internal class AvTransport(private val context: Context) {
    /** A SetAVTransportURI from a controller nobody has accepted yet, waiting for the person's answer. */
    private class PendingCast(val remote: InetAddress, var media: Media) {
        var next: Media? = null
        var isPlayRequested = false
        var consentId = 0
    }

    private val trusted = HashSet<InetAddress>()
    private var pending: PendingCast? = null

    private val requestTexts: Map<MediaKind, Int> =
        mapOf(
            MediaKind.VIDEO to R.string.dlna_request_video,
            MediaKind.AUDIO to R.string.dlna_request_audio,
            MediaKind.IMAGE to R.string.dlna_request_image,
        )

    private val seekUnits: Map<String, (String) -> Long> =
        mapOf("REL_TIME" to ::parseTime, "ABS_TIME" to ::parseTime, "TRACK_NR" to ::parseTrack)

    val actions: Map<String, ActionHandler> =
        mapOf(
            "SetAVTransportURI" to ::setUri,
            "SetNextAVTransportURI" to ::setNextUri,
            "GetMediaInfo" to ::getMediaInfo,
            "GetTransportInfo" to ::getTransportInfo,
            "GetPositionInfo" to ::getPositionInfo,
            "GetDeviceCapabilities" to { _: ActionCall -> listOf("PlayMedia" to "NETWORK", "RecMedia" to "NOT_IMPLEMENTED", "RecQualityModes" to "NOT_IMPLEMENTED") },
            "GetTransportSettings" to { _: ActionCall -> listOf("PlayMode" to "NORMAL", "RecQualityMode" to "NOT_IMPLEMENTED") },
            "GetCurrentTransportActions" to { _: ActionCall -> listOf("Actions" to buildTransportActions()) },
            "Play" to ::play,
            "Pause" to ::pause,
            "Stop" to ::stop,
            "Seek" to ::seek,
            "Next" to ::next,
            "Previous" to { _: ActionCall -> throw UpnpFault.transitionNotAvailable() },
            "SetPlayMode" to ::setPlayMode,
        )

    /** The evented state, as every subscriber sees it (without anyone's pending request). */
    fun readEventVariables(): Map<String, String> {
        val media = Playback.current
        val next = Playback.next
        val duration = MediaTime.format(Playback.durationMs)
        return linkedMapOf(
            "TransportState" to Playback.state,
            "TransportStatus" to Playback.status,
            "PlaybackStorageMedium" to (if (media == null) "NONE" else "NETWORK"),
            "CurrentPlayMode" to "NORMAL",
            "TransportPlaySpeed" to "1",
            "NumberOfTracks" to (if (media == null) "0" else "1"),
            "CurrentTrack" to (if (media == null) "0" else "1"),
            "CurrentTrackDuration" to duration,
            "CurrentMediaDuration" to duration,
            "CurrentTrackURI" to media?.uri.orEmpty(),
            "CurrentTrackMetaData" to media?.metadata.orEmpty(),
            "AVTransportURI" to media?.uri.orEmpty(),
            "AVTransportURIMetaData" to media?.metadata.orEmpty(),
            "NextAVTransportURI" to next?.uri.orEmpty(),
            "NextAVTransportURIMetaData" to next?.metadata.orEmpty(),
            "CurrentTransportActions" to buildTransportActions(),
        )
    }

    fun isTrusted(remote: InetAddress): Boolean = remote in trusted

    /** Receiving stopped: forget every trusted controller and the pending question. */
    fun reset() {
        pending?.let { Consents.withdraw(it.consentId) }
        pending = null
        trusted.clear()
    }

    private fun setUri(call: ActionCall): List<Pair<String, String>> {
        val uri = call.require("CurrentURI")
        if (uri.isBlank()) return clear(call)
        val media = Media.create(uri, call.arg("CurrentURIMetaData"))
        if (call.remote in trusted) {
            Playback.load(media)
            return emptyList()
        }
        ask(call.remote, media)
        return emptyList()
    }

    private fun clear(call: ActionCall): List<Pair<String, String>> {
        requireTrusted(call)
        Playback.clear()
        return emptyList()
    }

    private fun setNextUri(call: ActionCall): List<Pair<String, String>> {
        val uri = call.require("NextURI")
        val media = uri.takeIf { it.isNotBlank() }?.let { Media.create(it, call.arg("NextURIMetaData")) }
        val waiting = findPending(call)
        if (waiting != null) {
            waiting.next = media
            return emptyList()
        }
        requireTrusted(call)
        Playback.setNext(media)
        return emptyList()
    }

    private fun getMediaInfo(call: ActionCall): List<Pair<String, String>> {
        val waiting = findPending(call)
        val media = waiting?.media ?: Playback.current
        val next = waiting?.next ?: Playback.next
        return listOf(
            "NrTracks" to (if (media == null) "0" else "1"),
            "MediaDuration" to MediaTime.format(if (waiting == null) Playback.durationMs else 0L),
            "CurrentURI" to media?.uri.orEmpty(),
            "CurrentURIMetaData" to media?.metadata.orEmpty(),
            "NextURI" to next?.uri.orEmpty(),
            "NextURIMetaData" to next?.metadata.orEmpty(),
            "PlayMedium" to (if (media == null) "NONE" else "NETWORK"),
            "RecordMedium" to "NOT_IMPLEMENTED",
            "WriteStatus" to "NOT_IMPLEMENTED",
        )
    }

    private fun getTransportInfo(call: ActionCall): List<Pair<String, String>> {
        val state = findPending(call)?.let { TransportState.TRANSITIONING } ?: Playback.state
        return listOf("CurrentTransportState" to state, "CurrentTransportStatus" to Playback.status, "CurrentSpeed" to "1")
    }

    private fun getPositionInfo(call: ActionCall): List<Pair<String, String>> {
        val waiting = findPending(call)
        val media = waiting?.media ?: Playback.current
        val isOwnPlayback = waiting == null
        val position = MediaTime.format(if (isOwnPlayback) Playback.positionMs else 0L)
        return listOf(
            "Track" to (if (media == null) "0" else "1"),
            "TrackDuration" to MediaTime.format(if (isOwnPlayback) Playback.durationMs else 0L),
            "TrackMetaData" to media?.metadata.orEmpty(),
            "TrackURI" to media?.uri.orEmpty(),
            "RelTime" to position,
            "AbsTime" to position,
            "RelCount" to COUNTER_NOT_IMPLEMENTED,
            "AbsCount" to COUNTER_NOT_IMPLEMENTED,
        )
    }

    private fun play(call: ActionCall): List<Pair<String, String>> {
        val waiting = findPending(call)
        if (waiting != null) {
            waiting.isPlayRequested = true
            return emptyList()
        }
        requireTrusted(call)
        if (Playback.current == null) throw UpnpFault.transitionNotAvailable()
        Playback.play()
        return emptyList()
    }

    private fun pause(call: ActionCall): List<Pair<String, String>> {
        val waiting = findPending(call)
        if (waiting != null) {
            waiting.isPlayRequested = false
            return emptyList()
        }
        requireTrusted(call)
        if (Playback.current == null) throw UpnpFault.transitionNotAvailable()
        Playback.pause()
        return emptyList()
    }

    private fun stop(call: ActionCall): List<Pair<String, String>> {
        val waiting = findPending(call)
        if (waiting != null) {
            waiting.isPlayRequested = false
            return emptyList()
        }
        requireTrusted(call)
        Playback.stop()
        return emptyList()
    }

    private fun seek(call: ActionCall): List<Pair<String, String>> {
        requireTrusted(call)
        if (Playback.current == null) throw UpnpFault.transitionNotAvailable()
        val toMs = seekUnits[call.require("Unit")] ?: throw UpnpFault(UpnpFault.SEEK_MODE_NOT_SUPPORTED, "Seek mode not supported")
        Playback.seekTo(toMs(call.require("Target")))
        return emptyList()
    }

    private fun next(call: ActionCall): List<Pair<String, String>> {
        requireTrusted(call)
        if (!Playback.skipToNext()) throw UpnpFault.transitionNotAvailable()
        return emptyList()
    }

    private fun setPlayMode(call: ActionCall): List<Pair<String, String>> {
        if (call.require("NewPlayMode") != "NORMAL") throw UpnpFault(UpnpFault.PLAY_MODE_NOT_SUPPORTED, "Play mode not supported")
        return emptyList()
    }

    private fun parseTime(target: String): Long = MediaTime.parse(target) ?: throw UpnpFault(UpnpFault.ILLEGAL_SEEK_TARGET, "Illegal seek target")

    /** One track: only track 1 (its start) is a valid target. */
    private fun parseTrack(target: String): Long {
        if (target.trim() != "1") throw UpnpFault(UpnpFault.ILLEGAL_SEEK_TARGET, "Illegal seek target")
        return 0L
    }

    private fun findPending(call: ActionCall): PendingCast? = pending?.takeIf { it.remote == call.remote }

    private fun requireTrusted(call: ActionCall) {
        if (call.remote !in trusted) throw UpnpFault.transitionNotAvailable()
    }

    /** One question per controller; a newer request from another controller replaces the older one. */
    private fun ask(remote: InetAddress, media: Media) {
        val waiting = findPending(ActionCall(remote, emptyMap()))
        if (waiting != null) {
            waiting.media = media
            return
        }
        pending?.let { Consents.withdraw(it.consentId) }
        val request = PendingCast(remote, media)
        pending = request
        request.consentId =
            Consents.ask(context, context.getString(R.string.dlna_request_title), describe(media)) { isAccepted ->
                MainThread.post { onAnswer(request, isAccepted) }
            }
    }

    private fun onAnswer(request: PendingCast, isAccepted: Boolean) {
        if (pending !== request) return
        pending = null
        if (!isAccepted) {
            Playback.notifyChanged()
            return
        }
        trusted += request.remote
        Playback.load(request.media)
        Playback.setNext(request.next)
        if (request.isPlayRequested) Playback.play()
    }

    private fun describe(media: Media): String {
        val title = media.title ?: return context.getString(requestTexts.getValue(media.kind))
        return context.getString(R.string.dlna_request_named, title)
    }

    private fun buildTransportActions(): String {
        val base = TRANSPORT_ACTIONS[Playback.state].orEmpty()
        if (Playback.next == null || base.isEmpty()) return base
        return "$base,Next"
    }

    private companion object {
        /** RelCount and AbsCount are not kept: the largest i4 says so. */
        const val COUNTER_NOT_IMPLEMENTED = "2147483647"

        val TRANSPORT_ACTIONS =
            mapOf(
                TransportState.STOPPED to "Play",
                TransportState.PLAYING to "Pause,Stop,Seek",
                TransportState.PAUSED to "Play,Stop,Seek",
                TransportState.TRANSITIONING to "Stop",
            )
    }
}

/** RenderingControl:1: the renderer's own volume (0 to 100) and mute, on the Master channel. */
internal class RenderingControl(private val isTrusted: (InetAddress) -> Boolean) {
    val actions: Map<String, ActionHandler> =
        mapOf(
            "ListPresets" to { _: ActionCall -> listOf("CurrentPresetNameList" to "FactoryDefaults") },
            "SelectPreset" to ::selectPreset,
            "GetVolume" to ::getVolume,
            "SetVolume" to ::setVolume,
            "GetMute" to ::getMute,
            "SetMute" to ::setMute,
        )

    fun readEventVariables(): Map<String, String> =
        linkedMapOf("Volume" to Playback.volume.toString(), "Mute" to formatBoolean(Playback.isMuted), "PresetNameList" to "FactoryDefaults")

    private fun selectPreset(call: ActionCall): List<Pair<String, String>> {
        requireTrusted(call)
        if (call.require("PresetName") != "FactoryDefaults") throw UpnpFault.invalidArgs()
        Playback.setVolume(100)
        Playback.setMuted(false)
        return emptyList()
    }

    private fun getVolume(call: ActionCall): List<Pair<String, String>> {
        requireMaster(call)
        return listOf("CurrentVolume" to Playback.volume.toString())
    }

    private fun setVolume(call: ActionCall): List<Pair<String, String>> {
        requireMaster(call)
        requireTrusted(call)
        val volume = call.require("DesiredVolume").trim().toIntOrNull()?.takeIf { it in 0..100 } ?: throw UpnpFault.invalidArgs()
        Playback.setVolume(volume)
        return emptyList()
    }

    private fun getMute(call: ActionCall): List<Pair<String, String>> {
        requireMaster(call)
        return listOf("CurrentMute" to formatBoolean(Playback.isMuted))
    }

    private fun setMute(call: ActionCall): List<Pair<String, String>> {
        requireMaster(call)
        requireTrusted(call)
        val isMuted = BOOLEANS[call.require("DesiredMute").trim().lowercase()] ?: throw UpnpFault.invalidArgs()
        Playback.setMuted(isMuted)
        return emptyList()
    }

    private fun requireMaster(call: ActionCall) {
        if (call.require("Channel") != "Master") throw UpnpFault.invalidArgs()
    }

    private fun requireTrusted(call: ActionCall) {
        if (!isTrusted(call.remote)) throw UpnpFault(UpnpFault.NOT_AUTHORIZED, "Action not authorized")
    }

    private fun formatBoolean(value: Boolean): String = if (value) "1" else "0"

    private companion object {
        val BOOLEANS = mapOf("1" to true, "true" to true, "yes" to true, "0" to false, "false" to false, "no" to false)
    }
}

/** ConnectionManager:1: one fixed connection (0) and the formats this renderer plays. */
internal object ConnectionManager {
    /** What MediaPlayer and BitmapFactory open on this system. */
    private val SINK_TYPES =
        listOf(
            "video/mp4", "video/x-matroska", "video/webm", "video/3gpp", "video/mp2t", "video/mpeg", "video/quicktime",
            "video/x-m4v", "application/vnd.apple.mpegurl", "application/x-mpegURL",
            "audio/mpeg", "audio/mp4", "audio/x-m4a", "audio/aac", "audio/x-aac", "audio/flac", "audio/x-flac",
            "audio/ogg", "audio/opus", "audio/wav", "audio/x-wav", "audio/webm", "audio/3gpp", "audio/amr", "audio/x-matroska",
            "image/jpeg", "image/png", "image/gif", "image/webp", "image/bmp", "image/heic", "image/heif", "image/avif",
        )

    val SINK_PROTOCOL_INFO = SINK_TYPES.joinToString(",") { "http-get:*:$it:*" }

    val actions: Map<String, ActionHandler> =
        mapOf(
            "GetProtocolInfo" to { _: ActionCall -> listOf("Source" to "", "Sink" to SINK_PROTOCOL_INFO) },
            "GetCurrentConnectionIDs" to { _: ActionCall -> listOf("ConnectionIDs" to "0") },
            "GetCurrentConnectionInfo" to ::getConnectionInfo,
        )

    fun readEventVariables(): Map<String, String> =
        linkedMapOf("SourceProtocolInfo" to "", "SinkProtocolInfo" to SINK_PROTOCOL_INFO, "CurrentConnectionIDs" to "0")

    private fun getConnectionInfo(call: ActionCall): List<Pair<String, String>> {
        if (call.require("ConnectionID").trim() != "0") throw UpnpFault(706, "Invalid connection reference")
        return listOf(
            "RcsID" to "0",
            "AVTransportID" to "0",
            "ProtocolInfo" to "",
            "PeerConnectionManager" to "",
            "PeerConnectionID" to "-1",
            "Direction" to "Input",
            "Status" to "OK",
        )
    }
}
