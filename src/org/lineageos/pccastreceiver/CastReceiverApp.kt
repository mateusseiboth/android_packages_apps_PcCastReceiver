// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver

import android.app.Application
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.lineageos.pccastreceiver.core.Notifier

class CastReceiverApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CastReceiver.init(this)
        Notifier.createChannels(this)
    }
}

/** The process-wide context and the scope every receiver's network work runs on. */
object CastReceiver {
    lateinit var app: Context
        private set

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(context: Context) {
        app = context.applicationContext
    }
}
