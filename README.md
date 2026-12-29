# PcCastReceiver for LineageOS for PCs

The computer as a screen for phones and other devices. Two receivers in one app:

- **Videos, music and photos from apps** (DLNA/UPnP media renderer): a phone app's cast or "play to" button
  sends what it plays, and it plays here in a window.
- **Screen mirroring** (Miracast, Wi-Fi Display sink): the phone's Smart View, Cast or Screen mirroring shows
  its whole screen here, over Wi-Fi Direct.

Google Cast (Chromecast) is Google's proprietary protocol, with receivers that must be certified by Google: it
is not offered. AirPlay is not offered either.

## What it does

| Piece | How |
| --- | --- |
| Receiving | **Off by default.** In the app window or the Quick Settings tile: Off, For 10 minutes (the tile's choice, as Quick Share's visibility) or Until I turn it off. Stored in `Settings.Secure pc_cast_receiver_until` (epoch ms, 0 = off, `Long.MAX_VALUE` = until turned off). When the 10 minutes end during a cast, receiving goes off once the cast ends. |
| What to receive | Two ticks, both on: `pc_cast_receiver_media` (DLNA) and `pc_cast_receiver_screen` (Miracast). Screen mirroring can only be ticked when the system declares Wi-Fi Direct (see below). |
| Asking first | The first cast from a device asks with a notification: Decline or Accept, declined after a minute. For DLNA an accepted device (by its address) plays without asking again until receiving turns off; screen mirroring asks every time. |
| Service | A foreground service (`connectedDevice`) runs only while receiving is on. |
| Users | Installed for the people's users only (`etc/preinstalled-packages-pccastreceiver.xml`), never the headless system user, so it runs in the person's user (user 10 on a single-person PC). |

## Videos, music and photos from apps (DLNA)

When receiving is on and "Videos, music and photos from apps" is ticked, this computer is a UPnP
**MediaRenderer:1** (DLNA DMR-1.50) on every local IPv4 network it is on, Wi-Fi or Ethernet. Apps on a
phone, tablet or another computer on the same network list it under its device name and push a video,
a song or a photo to it: BubbleUPnP, VLC ("Play on"/renderer), Kodi, gallery and music apps with "play
to" or "cast to TV" over DLNA, Windows "Cast to device", foobar2000 and other UPnP control points.

| Piece | How |
| --- | --- |
| Discovery | SSDP on `239.255.255.250:1900`, joined on each IPv4 interface with multicast (a Wi-Fi multicast lock while running). M-SEARCH for `ssdp:all`, `upnp:rootdevice`, the UDN, the device type or one of the three service types gets a unicast answer after a random delay of up to `min(MX, 1)` s, whose `LOCATION` is the address of the interface that faces the asker. `ssdp:alive` at start, every 10 minutes (`max-age=1800`) and on interfaces that come up later; `ssdp:byebye` when receiving stops. |
| Description | A small HTTP/1.1 server on port 49494 (any free port if taken), IPv4, one request per connection, 16 connections at most, bodies up to 64 KiB, answered only for local networks. `/dmr/description.xml` names the device (Settings > About > Device name), a UDN kept across starts, and AVTransport:1, RenderingControl:1 and ConnectionManager:1 with their SCPDs. |
| Consent | The first `SetAVTransportURI` from a device on the network shows a notification ("A device on your network wants to play ...") with Decline and Accept; declined after a minute. The control point gets its answer right away and sees `TRANSITIONING` meanwhile; a Play sent before the answer runs on Accept. An accepted address is trusted until receiving stops; Decline drops the request (Play then fails with error 701). Every action that changes playback, volume or mute needs that trust; the state can be read by anyone on the network. |
| Playback | `android.media.MediaPlayer` for video and music (HTTP, HTTPS, RTSP and HLS addresses; MP4, MKV, WebM, MPEG-TS, MP3, AAC, FLAC, Ogg, Opus, WAV and what else the system's codecs open), the photo fetched over HTTP (64 MiB at most, scaled to 4096 pixels) and decoded with `BitmapFactory`. The kind comes from the DIDL-Lite `upnp:class`, then the MIME type of the `protocolInfo`, then the file extension. `file:` and `content:` addresses are refused. |
| Window | The player window opens when something starts playing: the video with its aspect ratio kept, the photo, or the title of the music. The control point drives it; Space pauses and resumes, Escape or Back closes it, and closing it stops playback (the media stays loaded for the next Play). Volume (0 to 100) and mute are the renderer's own, applied to the player. Turning receiving off closes the window. |
| Actions | AVTransport: SetAVTransportURI, SetNextAVTransportURI (played when the current one ends), Play, Pause, Stop, Seek (`REL_TIME`, `ABS_TIME`, `TRACK_NR` 1), Next, Previous (701), GetTransportInfo, GetPositionInfo, GetMediaInfo, GetTransportSettings, GetDeviceCapabilities, GetCurrentTransportActions, SetPlayMode (`NORMAL`). RenderingControl: Get/SetVolume, Get/SetMute (channel `Master`), ListPresets, SelectPreset (`FactoryDefaults`). ConnectionManager: GetProtocolInfo, GetCurrentConnectionIDs (`0`), GetCurrentConnectionInfo. Errors are UPnP SOAP faults with HTTP 500. |
| Events | GENA on each service's event URL: SUBSCRIBE (timeout between 60 and 1800 s), renewal by SID, UNSUBSCRIBE. The first event carries the whole state, then only what changed, at most every 200 ms; AVTransport and RenderingControl send `LastChange` (InstanceID 0), ConnectionManager its variables. No per-second position events: control points read GetPositionInfo. A callback must point at the subscriber's own address; a subscriber that fails three times is dropped. |

The code is in `src/org/lineageos/pccastreceiver/dlna`: `DlnaRenderer` (the receiver and its routes),
`Ssdp`, `HttpServer`, `Soap`, `Descriptions` (device and SCPD documents), `Services` (the three
services' actions), `Eventing` (GENA), `Playback` (the state and the MediaPlayer, on the main thread) and
`PlayerView` (what `ui/PlayerActivity` reads).

### Not done

- Playlists in one URI (`object.container`, M3U/PLS sent as the media), and Previous.
- Protected content: what a streaming app protects with DRM is not sent over DLNA in the first place.
- Formats the system cannot decode (for example AVI and some older codecs) end with "Couldn't play ...".
- IPv6-only networks, and devices on another subnet than this computer (SSDP does not cross routers).
- Google Cast (Chromecast): a proprietary protocol whose receiver needs Google's certificates; apps that
  only offer Google Cast do not see this computer.

## Screen mirroring (Miracast)

### Turning it on

Wi-Fi Direct is off on these PCs until the person turns it on in Settings > Network & internet > Internet >
Network preferences > Wi-Fi Direct and restarts (device repo, `wifi/pc-wifi-features.sh`), and only radios with a
P2P device can do it (Intel, Qualcomm Atheros, MediaTek mt76, Broadcom brcmfmac; not Realtek rtw88/rtw89, Marvell
mwifiex or most USB dongles). Without `android.hardware.wifi.direct` the tick is greyed out and the window offers a
button to Wi-Fi preferences.

The phone lists this computer under its **Wi-Fi Direct name** (Settings > Network & internet > Internet > Network
preferences > Wi-Fi Direct), which can differ from the device name the DLNA renderer uses.

### How it works

1. **Discovery.** `WifiP2pManager.setWfdInfo` (CONFIGURE_WIFI_DISPLAY, platform signature) sets the Wi-Fi
   Display device information that wpa_supplicant puts in its P2P probe responses (`CONFIG_WIFI_DISPLAY` is on
   in AOSP's supplicant): primary sink, session available, RTSP control port 7236, 50 Mbit/s. Listen mode
   (`WifiP2pManager.startListening`) keeps this computer discoverable while the phone searches.
2. **Connection.** An external approver for every peer (`addExternalApprover` with
   `MacAddress.BROADCAST_ADDRESS`, MANAGE_WIFI_NETWORK_SELECTION) receives incoming Wi-Fi Direct requests: the
   app asks the person, then answers with `setConnectionRequestResult`. Push-button and "this computer shows a
   PIN" requests are accepted directly (the PIN shows in a notification or in the system dialog); a phone that shows a PIN to type
   here is handed to the system dialog, which has the field. Peers that announce themselves as screens are
   not ours and go to the system as before. The framework detaches the approver after every decision, so it
   is added again each time.
3. **Address.** When the phone owns the group, it is the group owner address. When this computer owns it, the
   phone got a lease from the DHCP server Tethering runs on the group interface (`wifi/PcTetheringOverlay` in
   the device repo); the Wi-Fi Direct service copies that lease into the group's client list and broadcasts the
   group again, and the app waits for it.
4. **Control (RTSP, `miracast/WfdControl.kt`).** The sink connects to the phone's control port: M1/M2 OPTIONS,
   M3 capabilities (H.264 Constrained Baseline and High up to level 4.2, every progressive CEA mode, VESA modes
   up to 1920x1200, handheld modes; LPCM and AAC 48 kHz stereo; RTP over UDP on an even port from 19000; no
   content protection), M4 choices, M5 triggers, M6 SETUP, M7 PLAY, M16 keep-alives, TEARDOWN. Parameters the
   source asks for that the sink does not have are left out of the answer. Windows's `intel_friendly_name` is
   answered with the device name.
5. **Media (`miracast/RtpReceiver.kt`, `TsDemuxer.kt`).** RTP (payload type 33) carrying an MPEG-2 transport
   stream: PAT, PMT, then H.264 (stream type 0x1B), AAC ADTS (0x0F) or LPCM (0x83, also 0x80). A gap in the RTP
   sequence numbers, a dropped frame or a new window surface asks the phone for a key frame
   (`wfd_idr_request`, at most once a second).
6. **Picture and sound (`VideoDecoder.kt`, `AudioOutput.kt`).** The platform H.264 decoder (MediaCodec, low
   latency) draws straight into the window's SurfaceView and shows each frame as soon as it is decoded. LPCM
   goes to an AudioTrack (byte swapped); AAC goes through the platform AAC decoder first. Audio writes never
   block, so the sound stays close to the picture.
7. **Window (`ui/MirrorActivity.kt`).** Resizable, the picture keeps its shape with black bars. A minimized
   window gives its surface back and the decoder starts again at the next key frame. Closing the window or
   Escape sends TEARDOWN and removes the Wi-Fi Direct group.

### What can mirror here

Anything with a Miracast source that accepts a sink without HDCP:

- Samsung Galaxy phones and tablets (Smart View), Xiaomi, Redmi and POCO (Cast), Huawei and Honor (Wireless
  projection), and other Android phones whose quick settings have Screen mirroring or Wireless display.
- Windows 10 and 11 (Win+K, Cast, or "Project to a wireless display").
- Not Google Pixel phones and others whose cast menu only has Google Cast: Android dropped Miracast from AOSP's
  own settings long ago. Not iPhones (AirPlay only).

**HDCP is not supported.** Miracast protects content with HDCP 2.x, which needs licensed keys a free system
cannot hold. Protected content stays black or refuses to start on every phone: Netflix, Prime Video, Disney+,
Max, and most paid video and some banking apps. Sources that demand HDCP for the whole session will not connect
at all; I do not know of a phone that does this for its ordinary screen.

### Not done

UIBC (controlling the phone with this computer's mouse and keyboard), Miracast over the local network
(Microsoft's MS-MICE, used by Windows when both are on the same network: Windows falls back to Wi-Fi Direct),
the R2 extensions (HEVC, 4K), audio-only sessions, and more than one session at a time.

### History

AOSP had a Wi-Fi Display sink once (`frameworks/av/media/libstagefright/wifi-display/sink`, a test tool, never
used by the system) and removed it; only the source is left there (`WifiDisplaySource`, used by
`MediaPlayerService::listenForRemoteDisplay`), and the sink's tables of video modes are in its
`VideoFormats.cpp`. [MiracleCast](https://github.com/albfan/miraclecast) (LGPL-2.1-or-later) is a full Linux sink,
but it drives wpa_supplicant and DHCP itself and plays with GStreamer, which on Android would fight the Wi-Fi
service that owns the supplicant. This app talks to Android's Wi-Fi Direct service instead and has its own
small RTSP, RTP and transport stream code on top of the platform decoders.

## Build

Platform signed, in `system_ext`, not privileged. No libraries beyond AndroidX Compose (the main window) and
kotlinx.coroutines. `etc/default-permissions-pccastreceiver.xml` grants notifications, nearby Wi-Fi devices
and local network access at first boot.

## Credits

- The [Wi-Fi Display Technical Specification](https://www.wi-fi.org/discover-wi-fi/miracast) (Wi-Fi Alliance):
  the RTSP exchange, the parameters and their formats.
- AOSP's Wi-Fi Display source (`frameworks/av/media/libstagefright/wifi-display`, Apache-2.0): read for what a
  source expects from a sink, and its video mode tables. No code from it is used.
- [MiracleCast](https://github.com/albfan/miraclecast) by David Herrmann and contributors (LGPL-2.1-or-later):
  read for how a sink answers real sources. No code from it is used.
- [UPnP Device Architecture](https://openconnectivity.org/developer/specifications/upnp-resources/upnp/) and the
  UPnP AV MediaRenderer, AVTransport, RenderingControl and ConnectionManager service templates (Open
  Connectivity Foundation), and the DLNA guidelines.
- Material Icons "cast" (Google, Apache-2.0): the app icon.
- Built on [LineageOS](https://lineageos.org/) and the [Android Open Source Project](https://source.android.com/).

Miracast is a trademark of the Wi-Fi Alliance; DLNA is a trademark of the Digital Living Network Alliance.
This app is not certified by either.

License: Apache-2.0 (`LICENSE`).
