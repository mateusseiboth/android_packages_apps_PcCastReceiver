// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.ui

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.lineageos.pccastreceiver.R
import org.lineageos.pccastreceiver.core.Availability
import org.lineageos.pccastreceiver.core.Notifier
import org.lineageos.pccastreceiver.core.ReceiveMode
import org.lineageos.pccastreceiver.core.Receiving
import org.lineageos.pccastreceiver.service.CastReceiverService

/** The Quick Settings tile: a tap receives casts for 10 minutes, or turns receiving off. */
class CastReceiverTileService : TileService() {
    private var stopObserving: () -> Unit = {}

    override fun onStartListening() {
        super.onStartListening()
        stopObserving = Receiving.observe(contentResolver, ::updateTile)
        updateTile()
    }

    override fun onStopListening() {
        stopObserving()
        stopObserving = {}
        super.onStopListening()
    }

    override fun onClick() {
        if (!Availability.isAllowed()) return
        val next = if (Receiving.isOn(contentResolver)) ReceiveMode.OFF else ReceiveMode.TEN_MINUTES
        Receiving.setMode(contentResolver, next)
        CastReceiverService.refresh(this)
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val until = Receiving.until(contentResolver)
        val isOn = until > System.currentTimeMillis()
        tile.state = tileStateOf(isOn)
        tile.subtitle = if (isOn) Notifier.describeUntil(this, until) else getString(R.string.mode_off)
        tile.updateTile()
    }

    private fun tileStateOf(isOn: Boolean): Int {
        if (!Availability.isAllowed()) return Tile.STATE_UNAVAILABLE
        return if (isOn) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
    }
}
