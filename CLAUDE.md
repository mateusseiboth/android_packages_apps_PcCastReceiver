# PcCastReceiver: notes for agents

- Never run `m`/`lunch`/Soong, kotlinc or javac here unless the owner allows compiling that day. No tests in
  this project. Read every change twice: it compiles for the first time in the full OTA build.
- Off by default (opt-in): nothing listens, announces or answers until the person turns receiving on
  (`Settings.Secure pc_cast_receiver_until`, epoch ms, 0 = off, Long.MAX_VALUE = until turned off). The kinds
  (`pc_cast_receiver_media`, `pc_cast_receiver_screen`) are 1 unless unticked. Never in the headless system
  user (`etc/preinstalled-packages-pccastreceiver.xml`, `core/Receiving.kt` Availability).
- Two receivers behind `core/Receiver.kt`, started by `service/CastReceiverService.kt` from a kind -> factory
  map: `dlna/DlnaRenderer.kt` (UPnP MediaRenderer) and `miracast/MiracastSink.kt` (Wi-Fi Display sink).
- Every incoming cast from someone new asks first (`core/Consents.kt`, a notification with Decline and Accept,
  declined after 60 s). Keep it that way: nothing plays before the person accepts.
- Miracast: WFD IE through `WifiP2pManager.setWfdInfo` (CONFIGURE_WIFI_DISPLAY), incoming requests through
  an external approver on `MacAddress.BROADCAST_ADDRESS` (MANAGE_WIFI_NETWORK_SELECTION; the framework detaches
  it after each decision, so it is added again), P2P listen mode. Peers that are sinks go to the system
  (`CONNECTION_REQUEST_DEFER_TO_SERVICE`). No HDCP, no UIBC. RTSP, RTP, the TS demuxer and the decoders are
  ours (Kotlin, `miracast/`); AOSP's sink was removed from frameworks/av long ago, only the source is left.
- Media3/ExoPlayer is not in the tree: the renderer plays with `android.media.MediaPlayer`.
- Google Cast is proprietary and out of scope.
- Map/strategy tables instead of if/else chains. Names start with an English verb or prefix.
- UI text: English in `res/values`, pt-BR in `res/values-pt`; what happened and what to do, no em dash, no
  design explanations.
- README in English ending with Credits. Commits: no AI attribution lines.
