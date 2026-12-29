// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import org.lineageos.pccastreceiver.R
import org.lineageos.pccastreceiver.service.ActionReceiver
import org.lineageos.pccastreceiver.ui.MainActivity

/**
 * The notifications: the foreground service's one (receiving until when), the questions with Decline
 * and Accept, the PIN to type on the phone, and short messages when a cast could not start.
 */
object Notifier {
    const val SERVICE_NOTIFICATION_ID = 1
    private const val PIN_NOTIFICATION_ID = 2
    private const val MESSAGE_NOTIFICATION_ID = 3
    private const val CONSENT_NOTIFICATION_BASE = 1000
    private const val CHANNEL_REQUESTS = "requests"
    private const val CHANNEL_MESSAGES = "messages"
    private const val CHANNEL_RECEIVING = "receiving"

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_REQUESTS, context.getString(R.string.channel_requests), NotificationManager.IMPORTANCE_HIGH),
                NotificationChannel(CHANNEL_MESSAGES, context.getString(R.string.channel_messages), NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(CHANNEL_RECEIVING, context.getString(R.string.channel_receiving), NotificationManager.IMPORTANCE_MIN),
            )
        )
    }

    /** The foreground service's notification: receiving until when, with Turn off. */
    fun buildServiceNotification(context: Context, until: Long): Notification =
        base(context, CHANNEL_RECEIVING)
            .setOngoing(true)
            .setContentIntent(openApp(context))
            .setContentText(describeUntil(context, until))
            .addAction(broadcast(context, R.string.turn_off, ActionReceiver.ACTION_TURN_OFF, 0))
            .build()

    /** "Receiving until 14:30" or "Receiving until you turn it off". */
    fun describeUntil(context: Context, until: Long): String {
        if (until == Receiving.UNTIL_TURNED_OFF) return context.getString(R.string.receiving_until_off)
        return context.getString(R.string.receiving_until, DateFormat.getTimeFormat(context).format(until))
    }

    fun showConsent(context: Context, id: Int, title: String, text: String) {
        val notification =
            base(context, CHANNEL_REQUESTS)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setTimeoutAfter(Consents.TIMEOUT_MS)
                .addAction(broadcast(context, R.string.decline, ActionReceiver.ACTION_DECLINE, id))
                .addAction(broadcast(context, R.string.accept, ActionReceiver.ACTION_ACCEPT, id))
                .build()
        manager(context).notify(CONSENT_NOTIFICATION_BASE + id, notification)
    }

    fun cancelConsent(context: Context, id: Int) = manager(context).cancel(CONSENT_NOTIFICATION_BASE + id)

    /** The PIN the person types on the other device to finish connecting. */
    fun showPin(context: Context, peerName: String, pin: String) {
        val text = context.getString(R.string.pin_text, peerName, pin)
        val notification =
            base(context, CHANNEL_REQUESTS)
                .setContentTitle(context.getString(R.string.pin_title, pin))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setTimeoutAfter(Consents.TIMEOUT_MS)
                .build()
        manager(context).notify(PIN_NOTIFICATION_ID, notification)
    }

    fun cancelPin(context: Context) = manager(context).cancel(PIN_NOTIFICATION_ID)

    /** A short message: what happened and what to do. */
    fun showMessage(context: Context, text: String) {
        val notification =
            base(context, CHANNEL_MESSAGES)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openApp(context))
                .build()
        manager(context).notify(MESSAGE_NOTIFICATION_ID, notification)
    }

    private fun manager(context: Context): NotificationManager = context.getSystemService(NotificationManager::class.java)

    private fun base(context: Context, channel: String): Notification.Builder =
        Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_cast)
            .setContentTitle(context.getString(R.string.app_name))

    private fun openApp(context: Context): PendingIntent =
        PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun broadcast(context: Context, label: Int, actionName: String, id: Int): Notification.Action {
        val intent =
            Intent(context, ActionReceiver::class.java)
                .setAction(actionName)
                .putExtra(ActionReceiver.EXTRA_ID, id)
        val pending = PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(null, context.getString(label), pending).build()
    }
}
