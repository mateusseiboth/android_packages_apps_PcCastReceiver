// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lineageos.pccastreceiver.CastReceiver
import org.lineageos.pccastreceiver.core.Availability
import org.lineageos.pccastreceiver.core.Consents
import org.lineageos.pccastreceiver.core.Notifier
import org.lineageos.pccastreceiver.core.ReceiveMode
import org.lineageos.pccastreceiver.core.Receiver
import org.lineageos.pccastreceiver.core.Receiving
import org.lineageos.pccastreceiver.dlna.DlnaRenderer
import org.lineageos.pccastreceiver.miracast.MiracastSink

/**
 * Runs while receiving is on: a foreground service (`connectedDevice`) that keeps the ticked receivers
 * up. When the 10 minutes end it turns receiving off, but only after a cast that is playing has ended.
 */
class CastReceiverService : Service() {
    private enum class Kind { MEDIA, SCREEN }

    private val factories: Map<Kind, (Context) -> Receiver> =
        mapOf(
            Kind.MEDIA to { context: Context -> DlnaRenderer(context) },
            Kind.SCREEN to { context: Context -> MiracastSink(context) },
        )
    private val running = mutableMapOf<Kind, Receiver>()
    private var expiry: Job? = null
    private var stopObserving: () -> Unit = {}

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val notification = Notifier.buildServiceNotification(this, Receiving.until(contentResolver))
        startForeground(Notifier.SERVICE_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        stopObserving = Receiving.observe(contentResolver, ::update)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        update()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopObserving()
        expiry?.cancel()
        running.values.forEach { it.stop() }
        running.clear()
        Consents.declineAll()
        super.onDestroy()
    }

    private fun update() {
        val resolver = contentResolver
        expiry?.cancel()
        if (!Availability.isAllowed() || !Receiving.isOn(resolver)) {
            stopSelf()
            return
        }
        sync(Kind.MEDIA, Receiving.isMediaAllowed(resolver))
        sync(Kind.SCREEN, Receiving.isScreenAllowed(resolver) && Availability.isScreenMirroringSupported(this))
        val until = Receiving.until(resolver)
        if (until != Receiving.UNTIL_TURNED_OFF) expiry = CastReceiver.scope.launch { turnOffAt(until) }
        getSystemService(NotificationManager::class.java)
            .notify(Notifier.SERVICE_NOTIFICATION_ID, Notifier.buildServiceNotification(this, until))
    }

    private fun sync(kind: Kind, isWanted: Boolean) {
        val receiver = running[kind]
        if (isWanted && receiver == null) {
            running[kind] = factories.getValue(kind).invoke(this).also { it.start() }
            return
        }
        if (isWanted || receiver == null) return
        running.remove(kind)
        receiver.stop()
    }

    /** At the end of the 10 minutes, or as soon as nothing plays after that. */
    private suspend fun turnOffAt(until: Long) {
        delay(until - System.currentTimeMillis())
        while (withContext(Dispatchers.Main) { running.values.any { it.isBusy } }) delay(BUSY_RECHECK_MS)
        Receiving.setMode(contentResolver, ReceiveMode.OFF)
    }

    companion object {
        private const val BUSY_RECHECK_MS = 30_000L

        /** Starts, updates or stops the service after a change of the receiving state. */
        fun refresh(context: Context) {
            val intent = Intent(context, CastReceiverService::class.java)
            if (!Receiving.isOn(context.contentResolver)) {
                context.stopService(intent)
                return
            }
            context.startForegroundService(intent)
        }
    }
}
