// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.core

/**
 * One way of receiving casts (the DLNA media renderer, the Miracast sink). The service starts it when
 * receiving turns on with its kind ticked and stops it when either goes off. Both calls come on the main
 * thread; network work runs on [org.lineageos.pccastreceiver.CastReceiver.scope].
 */
interface Receiver {
    /** Something is playing or mirroring now: receiving stays on past its 10 minutes until it ends. */
    val isBusy: Boolean

    fun start()

    fun stop()
}
