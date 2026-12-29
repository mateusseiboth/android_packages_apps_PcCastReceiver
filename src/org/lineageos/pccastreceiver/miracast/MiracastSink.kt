// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.miracast

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.MacAddress
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.WifiP2pManager.ExternalApproverRequestListener
import android.net.wifi.p2p.WifiP2pWfdInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import org.lineageos.pccastreceiver.R
import org.lineageos.pccastreceiver.core.Consents
import org.lineageos.pccastreceiver.core.Notifier
import org.lineageos.pccastreceiver.core.Receiver
import org.lineageos.pccastreceiver.ui.MirrorActivity

/**
 * The Miracast sink: this computer shows up as a screen in the phone's Smart View, Cast or Screen mirroring
 * list, over Wi-Fi Direct.
 *
 * - The Wi-Fi Display information element (WifiP2pManager.setWfdInfo, which sets wpa_supplicant's WFD
 *   subelements) says "primary sink, session available, RTSP on port 7236".
 * - P2P listen mode keeps this computer discoverable.
 * - An external approver for every peer (MacAddress.BROADCAST_ADDRESS) turns incoming connection requests
 *   into our Accept/Decline notification instead of the system dialog. Peers that are screens themselves go
 *   to the system as before. The framework detaches the approver after each decision; it is added again.
 * - Once the group is up, the source's address is the group owner's, or (when this computer owns the
 *   group) the client's lease, which the framework fills in the group it broadcasts.
 *
 * Everything here runs on the main thread.
 */
class MiracastSink(private val context: Context) : Receiver {
    private val manager: WifiP2pManager? = context.getSystemService(WifiP2pManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var channel: WifiP2pManager.Channel? = null
    private var isRunning = false
    private var session: MirrorSession? = null
    private var question: Int? = null
    private var accepted: AcceptedPeer? = null
    private var hasGroup = false

    /** The current group was made for a cast, so it is ours to remove when the cast ends. */
    private var isCastGroup = false

    /** The peer the person accepted, waiting for the group to come up. */
    private class AcceptedPeer(val device: WifiP2pDevice, val name: String, val acceptedAt: Long)

    override val isBusy: Boolean
        get() = session != null || accepted != null

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                broadcastHandlers[intent.action]?.invoke(intent)
            }
        }

    private val broadcastHandlers: Map<String, (Intent) -> Unit> =
        mapOf(
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION to ::onStateChanged,
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION to ::onConnectionChanged,
        )

    private val approver =
        object : ExternalApproverRequestListener {
            override fun onAttached(deviceAddress: MacAddress?) {}

            override fun onDetached(deviceAddress: MacAddress?, reason: Int) {
                val isKept = reason == ExternalApproverRequestListener.APPROVER_DETACH_REASON_REMOVE ||
                    reason == ExternalApproverRequestListener.APPROVER_DETACH_REASON_FAILURE
                if (isRunning && isKept) handler.post { addApprover() }
            }

            // The framework passes the peer from its peer list, which can miss a device it has not seen yet.
            override fun onConnectionRequested(requestType: Int, config: WifiP2pConfig?, device: WifiP2pDevice?) {
                val request = config ?: return
                onRequest(request, device ?: WifiP2pDevice().apply { deviceAddress = request.deviceAddress })
            }

            override fun onPinGenerated(deviceAddress: MacAddress?, pin: String?) {
                if (pin.isNullOrEmpty()) return
                Notifier.showPin(context, accepted?.name ?: context.getString(R.string.unknown_device), pin)
            }
        }

    override fun start() {
        val p2p = manager ?: return
        isRunning = true
        channel = p2p.initialize(context, Looper.getMainLooper()) { if (isRunning) handler.post { restartChannel() } }
        val filter =
            IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        announce()
    }

    override fun stop() {
        if (!isRunning) return
        isRunning = false
        runCatching { context.unregisterReceiver(receiver) }
        question?.let { Consents.withdraw(it) }
        question = null
        accepted = null
        session?.stop()
        session = null
        val p2p = manager ?: return
        val current = channel ?: return
        runCatching {
            p2p.removeExternalApprover(current, MacAddress.BROADCAST_ADDRESS, null)
            p2p.stopListening(current, null)
            p2p.setWfdInfo(current, WifiP2pWfdInfo().apply { isEnabled = false }, null)
            if (isCastGroup) p2p.removeGroup(current, null)
        }.onFailure { Log.w(TAG, "could not stop Wi-Fi Direct cleanly", it) }
        current.close()
        channel = null
    }

    /** Sink information, our approver and listen mode; again whenever Wi-Fi Direct comes back. */
    private fun announce() {
        setSessionAvailable(session == null)
        addApprover()
        startListening()
    }

    private fun restartChannel() {
        val p2p = manager ?: return
        channel?.close()
        channel = p2p.initialize(context, Looper.getMainLooper()) { if (isRunning) handler.post { restartChannel() } }
        announce()
    }

    private fun setSessionAvailable(isAvailable: Boolean) {
        val current = channel ?: return
        val info =
            WifiP2pWfdInfo().apply {
                isEnabled = true
                setDeviceType(WifiP2pWfdInfo.DEVICE_TYPE_PRIMARY_SINK)
                isSessionAvailable = isAvailable
                controlPort = DEFAULT_CONTROL_PORT
                maxThroughput = MAX_THROUGHPUT_MBPS
            }
        runCatching { manager?.setWfdInfo(current, info, logOnFailure("setWfdInfo")) }
            .onFailure { Log.w(TAG, "setWfdInfo refused", it) }
    }

    private fun addApprover() {
        val current = channel ?: return
        if (!isRunning) return
        runCatching { manager?.addExternalApprover(current, MacAddress.BROADCAST_ADDRESS, approver) }
            .onFailure { Log.w(TAG, "addExternalApprover refused", it) }
    }

    private fun startListening() {
        val current = channel ?: return
        if (!isRunning || hasGroup) return
        runCatching { manager?.startListening(current, logOnFailure("startListening")) }
            .onFailure { Log.w(TAG, "startListening refused", it) }
    }

    private fun onStateChanged(intent: Intent) {
        val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, WifiP2pManager.WIFI_P2P_STATE_DISABLED)
        if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED) announce()
    }

    /**
     * A request to connect: screens (sinks) are not ours to answer; anything else may be a phone that wants
     * to mirror. One session at a time.
     */
    private fun onRequest(config: WifiP2pConfig, device: WifiP2pDevice) {
        if (isScreen(device)) {
            answer(device, WifiP2pManager.CONNECTION_REQUEST_DEFER_TO_SERVICE)
            return
        }
        if (session != null || question != null) {
            answer(device, WifiP2pManager.CONNECTION_REQUEST_REJECT)
            return
        }
        val name = nameOf(device)
        question =
            Consents.ask(context, context.getString(R.string.mirror_request_title, name), context.getString(R.string.mirror_request_text)) { isAccepted ->
                handler.post { onAnswer(config, device, name, isAccepted) }
            }
    }

    private fun onAnswer(config: WifiP2pConfig, device: WifiP2pDevice, name: String, isAccepted: Boolean) {
        question = null
        if (!isRunning) return
        if (!isAccepted) {
            answer(device, WifiP2pManager.CONNECTION_REQUEST_REJECT)
            return
        }
        accepted = AcceptedPeer(device, name, SystemClock.elapsedRealtime())
        handler.postDelayed({ forgetStaleAcceptance() }, GROUP_WAIT_MS + 1000)
        // A phone that shows a PIN wants it typed here: the system dialog has the field for it.
        val result = if (config.wps?.setup == WpsInfo.KEYPAD) WifiP2pManager.CONNECTION_REQUEST_DEFER_TO_SERVICE else WifiP2pManager.CONNECTION_REQUEST_ACCEPT
        answer(device, result)
    }

    private fun answer(device: WifiP2pDevice, result: Int) {
        val current = channel ?: return
        runCatching { manager?.setConnectionRequestResult(current, MacAddress.fromString(device.deviceAddress), result, logOnFailure("setConnectionRequestResult")) }
            .onFailure { Log.w(TAG, "setConnectionRequestResult refused", it) }
    }

    private fun onConnectionChanged(intent: Intent) {
        val info = intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java) ?: return
        val group = intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_GROUP, WifiP2pGroup::class.java)
        if (!info.groupFormed || group == null) {
            onGroupGone()
            return
        }
        hasGroup = true
        val peer = accepted ?: return
        isCastGroup = true
        if (session != null) return
        val source = findSourceAddress(info, group) ?: return
        accepted = null
        Notifier.cancelPin(context)
        startSession(peer, source)
    }

    /**
     * The group owner's address when the phone owns the group; when this computer does, the client's lease,
     * which comes in a later broadcast once the DHCP server gave it.
     */
    private fun findSourceAddress(info: WifiP2pInfo, group: WifiP2pGroup): InetAddress? {
        if (!info.isGroupOwner) return info.groupOwnerAddress
        return group.clientList.firstNotNullOfOrNull { it.ipAddress as? Inet4Address }
    }

    private fun startSession(peer: AcceptedPeer, source: InetAddress) {
        val port = peer.device.getWfdInfo()?.controlPort?.takeIf { it > 0 } ?: DEFAULT_CONTROL_PORT
        val created = MirrorSession(context, peer.name, source, port) { ended, isFailure -> handler.post { onSessionEnded(ended, isFailure) } }
        session = created
        MirrorSessions.current = created
        setSessionAvailable(false)
        created.start()
        context.startActivity(Intent(context, MirrorActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun onSessionEnded(ended: MirrorSession, isFailure: Boolean) {
        if (session !== ended) return
        session = null
        if (MirrorSessions.current === ended) MirrorSessions.current = null
        if (isFailure) Notifier.showMessage(context, context.getString(R.string.mirror_failed, ended.peerName))
        if (isRunning) setSessionAvailable(true)
        val current = channel ?: return
        if (isCastGroup) manager?.removeGroup(current, null)
    }

    private fun onGroupGone() {
        hasGroup = false
        isCastGroup = false
        session?.stop()
        if (isRunning) startListening()
    }

    /** The person accepted but no usable group came: say so and let the phone try again. */
    private fun forgetStaleAcceptance() {
        val peer = accepted ?: return
        if (SystemClock.elapsedRealtime() - peer.acceptedAt < GROUP_WAIT_MS) return
        accepted = null
        Notifier.cancelPin(context)
        Notifier.showMessage(context, context.getString(R.string.mirror_failed, peer.name))
        val current = channel ?: return
        if (isCastGroup) manager?.removeGroup(current, null)
    }

    private fun nameOf(device: WifiP2pDevice): String = device.deviceName?.takeIf { it.isNotBlank() } ?: context.getString(R.string.unknown_device)

    private fun logOnFailure(what: String): WifiP2pManager.ActionListener =
        object : WifiP2pManager.ActionListener {
            override fun onSuccess() {}

            override fun onFailure(reason: Int) {
                Log.w(TAG, "$what failed: $reason")
            }
        }

    private companion object {
        const val TAG = "PcCastReceiver"
        const val DEFAULT_CONTROL_PORT = 7236
        const val MAX_THROUGHPUT_MBPS = 50
        const val GROUP_WAIT_MS = 45_000L

        /** A peer that announces itself as a screen (a sink), not a source. */
        fun isScreen(device: WifiP2pDevice): Boolean {
            val info = device.getWfdInfo()?.takeIf { it.isEnabled } ?: return false
            return info.deviceType == WifiP2pWfdInfo.DEVICE_TYPE_PRIMARY_SINK || info.deviceType == WifiP2pWfdInfo.DEVICE_TYPE_SECONDARY_SINK
        }
    }
}
