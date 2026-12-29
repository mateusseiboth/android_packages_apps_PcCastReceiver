// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.lineageos.pccastreceiver.core.Consents
import org.lineageos.pccastreceiver.core.ReceiveMode
import org.lineageos.pccastreceiver.core.Receiving

/** The notifications' buttons: Accept, Decline and Turn off. */
class ActionReceiver : BroadcastReceiver() {
    private val actions: Map<String, (Context, Int) -> Unit> =
        mapOf(
            ACTION_ACCEPT to { _, id -> Consents.answer(id, true) },
            ACTION_DECLINE to { _, id -> Consents.answer(id, false) },
            ACTION_TURN_OFF to { context, _ -> turnOff(context) },
        )

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        actions[action]?.invoke(context, intent.getIntExtra(EXTRA_ID, 0))
    }

    private fun turnOff(context: Context) {
        Receiving.setMode(context.contentResolver, ReceiveMode.OFF)
        CastReceiverService.refresh(context)
    }

    companion object {
        const val ACTION_ACCEPT = "org.lineageos.pccastreceiver.action.ACCEPT"
        const val ACTION_DECLINE = "org.lineageos.pccastreceiver.action.DECLINE"
        const val ACTION_TURN_OFF = "org.lineageos.pccastreceiver.action.TURN_OFF"
        const val EXTRA_ID = "id"
    }
}
