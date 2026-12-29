// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.dlna

/** A state variable of a service description (SCPD). */
internal class StateVariable(
    val name: String,
    val type: String = "string",
    val sendsEvents: Boolean = false,
    val allowed: List<String> = emptyList(),
    val range: IntRange? = null,
)

internal class Argument(val name: String, val isOut: Boolean, val related: String)

internal class ActionSpec(val name: String, val arguments: List<Argument>)

private fun input(name: String, related: String) = Argument(name, isOut = false, related = related)

private fun output(name: String, related: String) = Argument(name, isOut = true, related = related)

private val INSTANCE = input("InstanceID", "A_ARG_TYPE_InstanceID")

/** The three services of a UPnP MediaRenderer:1, described as their standard templates define them. */
internal object ServiceSpecs {
    const val DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    const val RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"
    const val CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:1"

    val AV_TRANSPORT_VARIABLES =
        listOf(
            StateVariable("TransportState", allowed = listOf("STOPPED", "PAUSED_PLAYBACK", "PLAYING", "TRANSITIONING", "NO_MEDIA_PRESENT")),
            StateVariable("TransportStatus", allowed = listOf("OK", "ERROR_OCCURRED")),
            StateVariable("PlaybackStorageMedium", allowed = listOf("NONE", "NETWORK")),
            StateVariable("RecordStorageMedium", allowed = listOf("NOT_IMPLEMENTED")),
            StateVariable("PossiblePlaybackStorageMedia"),
            StateVariable("PossibleRecordStorageMedia"),
            StateVariable("CurrentPlayMode", allowed = listOf("NORMAL")),
            StateVariable("TransportPlaySpeed", allowed = listOf("1")),
            StateVariable("RecordMediumWriteStatus", allowed = listOf("NOT_IMPLEMENTED")),
            StateVariable("CurrentRecordQualityMode", allowed = listOf("NOT_IMPLEMENTED")),
            StateVariable("PossibleRecordQualityModes"),
            StateVariable("NumberOfTracks", type = "ui4", range = 0..1),
            StateVariable("CurrentTrack", type = "ui4", range = 0..1),
            StateVariable("CurrentTrackDuration"),
            StateVariable("CurrentMediaDuration"),
            StateVariable("CurrentTrackMetaData"),
            StateVariable("CurrentTrackURI"),
            StateVariable("AVTransportURI"),
            StateVariable("AVTransportURIMetaData"),
            StateVariable("NextAVTransportURI"),
            StateVariable("NextAVTransportURIMetaData"),
            StateVariable("RelativeTimePosition"),
            StateVariable("AbsoluteTimePosition"),
            StateVariable("RelativeCounterPosition", type = "i4"),
            StateVariable("AbsoluteCounterPosition", type = "i4"),
            StateVariable("CurrentTransportActions"),
            StateVariable("LastChange", sendsEvents = true),
            StateVariable("A_ARG_TYPE_SeekMode", allowed = listOf("REL_TIME", "ABS_TIME", "TRACK_NR")),
            StateVariable("A_ARG_TYPE_SeekTarget"),
            StateVariable("A_ARG_TYPE_InstanceID", type = "ui4"),
        )

    val AV_TRANSPORT_ACTIONS =
        listOf(
            ActionSpec(
                "SetAVTransportURI",
                listOf(INSTANCE, input("CurrentURI", "AVTransportURI"), input("CurrentURIMetaData", "AVTransportURIMetaData")),
            ),
            ActionSpec(
                "SetNextAVTransportURI",
                listOf(INSTANCE, input("NextURI", "NextAVTransportURI"), input("NextURIMetaData", "NextAVTransportURIMetaData")),
            ),
            ActionSpec(
                "GetMediaInfo",
                listOf(
                    INSTANCE,
                    output("NrTracks", "NumberOfTracks"),
                    output("MediaDuration", "CurrentMediaDuration"),
                    output("CurrentURI", "AVTransportURI"),
                    output("CurrentURIMetaData", "AVTransportURIMetaData"),
                    output("NextURI", "NextAVTransportURI"),
                    output("NextURIMetaData", "NextAVTransportURIMetaData"),
                    output("PlayMedium", "PlaybackStorageMedium"),
                    output("RecordMedium", "RecordStorageMedium"),
                    output("WriteStatus", "RecordMediumWriteStatus"),
                ),
            ),
            ActionSpec(
                "GetTransportInfo",
                listOf(
                    INSTANCE,
                    output("CurrentTransportState", "TransportState"),
                    output("CurrentTransportStatus", "TransportStatus"),
                    output("CurrentSpeed", "TransportPlaySpeed"),
                ),
            ),
            ActionSpec(
                "GetPositionInfo",
                listOf(
                    INSTANCE,
                    output("Track", "CurrentTrack"),
                    output("TrackDuration", "CurrentTrackDuration"),
                    output("TrackMetaData", "CurrentTrackMetaData"),
                    output("TrackURI", "CurrentTrackURI"),
                    output("RelTime", "RelativeTimePosition"),
                    output("AbsTime", "AbsoluteTimePosition"),
                    output("RelCount", "RelativeCounterPosition"),
                    output("AbsCount", "AbsoluteCounterPosition"),
                ),
            ),
            ActionSpec(
                "GetDeviceCapabilities",
                listOf(
                    INSTANCE,
                    output("PlayMedia", "PossiblePlaybackStorageMedia"),
                    output("RecMedia", "PossibleRecordStorageMedia"),
                    output("RecQualityModes", "PossibleRecordQualityModes"),
                ),
            ),
            ActionSpec(
                "GetTransportSettings",
                listOf(INSTANCE, output("PlayMode", "CurrentPlayMode"), output("RecQualityMode", "CurrentRecordQualityMode")),
            ),
            ActionSpec("Stop", listOf(INSTANCE)),
            ActionSpec("Play", listOf(INSTANCE, input("Speed", "TransportPlaySpeed"))),
            ActionSpec("Pause", listOf(INSTANCE)),
            ActionSpec("Seek", listOf(INSTANCE, input("Unit", "A_ARG_TYPE_SeekMode"), input("Target", "A_ARG_TYPE_SeekTarget"))),
            ActionSpec("Next", listOf(INSTANCE)),
            ActionSpec("Previous", listOf(INSTANCE)),
            ActionSpec("SetPlayMode", listOf(INSTANCE, input("NewPlayMode", "CurrentPlayMode"))),
            ActionSpec("GetCurrentTransportActions", listOf(INSTANCE, output("Actions", "CurrentTransportActions"))),
        )

    val RENDERING_CONTROL_VARIABLES =
        listOf(
            StateVariable("LastChange", sendsEvents = true),
            StateVariable("PresetNameList"),
            StateVariable("Mute", type = "boolean"),
            StateVariable("Volume", type = "ui2", range = 0..100),
            StateVariable("A_ARG_TYPE_Channel", allowed = listOf("Master")),
            StateVariable("A_ARG_TYPE_InstanceID", type = "ui4"),
            StateVariable("A_ARG_TYPE_PresetName", allowed = listOf("FactoryDefaults")),
        )

    private val CHANNEL = input("Channel", "A_ARG_TYPE_Channel")

    val RENDERING_CONTROL_ACTIONS =
        listOf(
            ActionSpec("ListPresets", listOf(INSTANCE, output("CurrentPresetNameList", "PresetNameList"))),
            ActionSpec("SelectPreset", listOf(INSTANCE, input("PresetName", "A_ARG_TYPE_PresetName"))),
            ActionSpec("GetMute", listOf(INSTANCE, CHANNEL, output("CurrentMute", "Mute"))),
            ActionSpec("SetMute", listOf(INSTANCE, CHANNEL, input("DesiredMute", "Mute"))),
            ActionSpec("GetVolume", listOf(INSTANCE, CHANNEL, output("CurrentVolume", "Volume"))),
            ActionSpec("SetVolume", listOf(INSTANCE, CHANNEL, input("DesiredVolume", "Volume"))),
        )

    val CONNECTION_MANAGER_VARIABLES =
        listOf(
            StateVariable("SourceProtocolInfo", sendsEvents = true),
            StateVariable("SinkProtocolInfo", sendsEvents = true),
            StateVariable("CurrentConnectionIDs", sendsEvents = true),
            StateVariable(
                "A_ARG_TYPE_ConnectionStatus",
                allowed = listOf("OK", "ContentFormatMismatch", "InsufficientBandwidth", "UnreliableChannel", "Unknown"),
            ),
            StateVariable("A_ARG_TYPE_ConnectionManager"),
            StateVariable("A_ARG_TYPE_Direction", allowed = listOf("Input", "Output")),
            StateVariable("A_ARG_TYPE_ProtocolInfo"),
            StateVariable("A_ARG_TYPE_ConnectionID", type = "i4"),
            StateVariable("A_ARG_TYPE_AVTransportID", type = "i4"),
            StateVariable("A_ARG_TYPE_RcsID", type = "i4"),
        )

    val CONNECTION_MANAGER_ACTIONS =
        listOf(
            ActionSpec("GetProtocolInfo", listOf(output("Source", "SourceProtocolInfo"), output("Sink", "SinkProtocolInfo"))),
            ActionSpec("GetCurrentConnectionIDs", listOf(output("ConnectionIDs", "CurrentConnectionIDs"))),
            ActionSpec(
                "GetCurrentConnectionInfo",
                listOf(
                    input("ConnectionID", "A_ARG_TYPE_ConnectionID"),
                    output("RcsID", "A_ARG_TYPE_RcsID"),
                    output("AVTransportID", "A_ARG_TYPE_AVTransportID"),
                    output("ProtocolInfo", "A_ARG_TYPE_ProtocolInfo"),
                    output("PeerConnectionManager", "A_ARG_TYPE_ConnectionManager"),
                    output("PeerConnectionID", "A_ARG_TYPE_ConnectionID"),
                    output("Direction", "A_ARG_TYPE_Direction"),
                    output("Status", "A_ARG_TYPE_ConnectionStatus"),
                ),
            ),
        )
}

/** The XML documents a controller fetches: the device description and each service's SCPD. */
internal object Descriptions {
    private const val XML_HEADER = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
    private const val SPEC_VERSION = "<specVersion><major>1</major><minor>0</minor></specVersion>"

    fun buildDevice(udn: String, friendlyName: String, services: List<UpnpService>): String =
        buildString {
            append(XML_HEADER)
            append("<root xmlns=\"urn:schemas-upnp-org:device-1-0\" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">")
            append(SPEC_VERSION)
            append("<device>")
            append("<deviceType>").append(ServiceSpecs.DEVICE_TYPE).append("</deviceType>")
            append("<friendlyName>").append(escapeXml(friendlyName)).append("</friendlyName>")
            append("<manufacturer>LineageOS for PCs</manufacturer>")
            append("<manufacturerURL>https://github.com/mateusseiboth/android_device_pc_x86_64</manufacturerURL>")
            append("<modelDescription>Cast receiver</modelDescription>")
            append("<modelName>PcCastReceiver</modelName>")
            append("<modelNumber>1.0</modelNumber>")
            append("<UDN>").append(udn).append("</UDN>")
            append("<dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>")
            append("<serviceList>")
            services.forEach { service ->
                append("<service>")
                append("<serviceType>").append(service.type).append("</serviceType>")
                append("<serviceId>urn:upnp-org:serviceId:").append(service.name).append("</serviceId>")
                append("<SCPDURL>").append(service.scpdPath).append("</SCPDURL>")
                append("<controlURL>").append(service.controlPath).append("</controlURL>")
                append("<eventSubURL>").append(service.eventPath).append("</eventSubURL>")
                append("</service>")
            }
            append("</serviceList>")
            append("</device></root>")
        }

    fun buildScpd(actions: List<ActionSpec>, variables: List<StateVariable>): String =
        buildString {
            append(XML_HEADER)
            append("<scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">")
            append(SPEC_VERSION)
            append("<actionList>")
            actions.forEach { appendAction(it) }
            append("</actionList>")
            append("<serviceStateTable>")
            variables.forEach { appendVariable(it) }
            append("</serviceStateTable>")
            append("</scpd>")
        }

    private fun StringBuilder.appendAction(action: ActionSpec) {
        append("<action><name>").append(action.name).append("</name><argumentList>")
        action.arguments.forEach { argument ->
            append("<argument><name>").append(argument.name).append("</name>")
            append("<direction>").append(if (argument.isOut) "out" else "in").append("</direction>")
            append("<relatedStateVariable>").append(argument.related).append("</relatedStateVariable></argument>")
        }
        append("</argumentList></action>")
    }

    private fun StringBuilder.appendVariable(variable: StateVariable) {
        append("<stateVariable sendEvents=\"").append(if (variable.sendsEvents) "yes" else "no").append("\">")
        append("<name>").append(variable.name).append("</name>")
        append("<dataType>").append(variable.type).append("</dataType>")
        if (variable.allowed.isNotEmpty()) {
            append("<allowedValueList>")
            variable.allowed.forEach { append("<allowedValue>").append(it).append("</allowedValue>") }
            append("</allowedValueList>")
        }
        variable.range?.let {
            append("<allowedValueRange><minimum>").append(it.first).append("</minimum><maximum>").append(it.last)
            append("</maximum><step>1</step></allowedValueRange>")
        }
        append("</stateVariable>")
    }
}
