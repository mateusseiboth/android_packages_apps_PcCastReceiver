// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.core

import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings

/** Off, on for 10 minutes (as Quick Share's visibility), or on until the person turns it off. */
enum class ReceiveMode { OFF, TEN_MINUTES, UNTIL_OFF }

/**
 * Whether this computer answers casts, and which kinds. Stored in the person's secure settings so
 * Settings and SystemUI can read it: `pc_cast_receiver_until` is the moment receiving ends (epoch ms,
 * 0 = off, Long.MAX_VALUE = until turned off); `pc_cast_receiver_media` (DLNA) and
 * `pc_cast_receiver_screen` (Miracast) are 1 unless the person unticks them. Off by default.
 */
object Receiving {
    const val KEY_UNTIL = "pc_cast_receiver_until"
    const val KEY_MEDIA = "pc_cast_receiver_media"
    const val KEY_SCREEN = "pc_cast_receiver_screen"
    const val DURATION_MS = 10 * 60 * 1000L
    const val UNTIL_TURNED_OFF = Long.MAX_VALUE

    private val UNTIL_BY_MODE: Map<ReceiveMode, () -> Long> =
        mapOf(
            ReceiveMode.OFF to { 0L },
            ReceiveMode.TEN_MINUTES to { System.currentTimeMillis() + DURATION_MS },
            ReceiveMode.UNTIL_OFF to { UNTIL_TURNED_OFF },
        )

    fun until(resolver: ContentResolver): Long = Settings.Secure.getLong(resolver, KEY_UNTIL, 0L)

    fun isOn(resolver: ContentResolver): Boolean = until(resolver) > System.currentTimeMillis()

    fun modeOf(until: Long): ReceiveMode {
        if (until == UNTIL_TURNED_OFF) return ReceiveMode.UNTIL_OFF
        if (until > System.currentTimeMillis()) return ReceiveMode.TEN_MINUTES
        return ReceiveMode.OFF
    }

    fun setMode(resolver: ContentResolver, mode: ReceiveMode) {
        Settings.Secure.putLong(resolver, KEY_UNTIL, UNTIL_BY_MODE.getValue(mode).invoke())
    }

    fun isMediaAllowed(resolver: ContentResolver): Boolean = Settings.Secure.getInt(resolver, KEY_MEDIA, 1) != 0

    fun isScreenAllowed(resolver: ContentResolver): Boolean = Settings.Secure.getInt(resolver, KEY_SCREEN, 1) != 0

    fun setMediaAllowed(resolver: ContentResolver, isAllowed: Boolean) {
        Settings.Secure.putInt(resolver, KEY_MEDIA, if (isAllowed) 1 else 0)
    }

    fun setScreenAllowed(resolver: ContentResolver, isAllowed: Boolean) {
        Settings.Secure.putInt(resolver, KEY_SCREEN, if (isAllowed) 1 else 0)
    }

    /** Calls [onChanged] on the main thread after every change of the three keys; returns what stops it. */
    fun observe(resolver: ContentResolver, onChanged: () -> Unit): () -> Unit {
        val observer =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = onChanged()
            }
        listOf(KEY_UNTIL, KEY_MEDIA, KEY_SCREEN).forEach {
            resolver.registerContentObserver(Settings.Secure.getUriFor(it), false, observer)
        }
        return { resolver.unregisterContentObserver(observer) }
    }
}

/** Whether this app may run here, and what this computer can receive. */
object Availability {
    /** Never in the headless system user (the login screen). */
    fun isAllowed(): Boolean = !(UserManager.isHeadlessSystemUserMode() && Process.myUserHandle() == UserHandle.SYSTEM)

    /**
     * Screen mirroring needs Wi-Fi Direct, which is off until the person turns it on in Wi-Fi preferences
     * (and missing on radios without a P2P device): the feature is only declared when it works.
     */
    fun isScreenMirroringSupported(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
}

/** The name phones list for the media renderer: the device name from Settings > About, or the model. */
object DeviceName {
    fun get(context: Context): String =
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL
}
