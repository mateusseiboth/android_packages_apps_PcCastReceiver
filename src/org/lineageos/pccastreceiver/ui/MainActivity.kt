// SPDX-License-Identifier: Apache-2.0
package org.lineageos.pccastreceiver.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.lineageos.pccastreceiver.R
import org.lineageos.pccastreceiver.core.Availability
import org.lineageos.pccastreceiver.core.DeviceName
import org.lineageos.pccastreceiver.core.Notifier
import org.lineageos.pccastreceiver.core.ReceiveMode
import org.lineageos.pccastreceiver.core.Receiving
import org.lineageos.pccastreceiver.service.CastReceiverService

/** The Cast receiver window: receive off, for 10 minutes or until turned off, and what to receive. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CastReceiverTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { MainScreen() }
            }
        }
    }
}

private val MODE_LABELS: Map<ReceiveMode, Int> =
    mapOf(
        ReceiveMode.OFF to R.string.mode_off,
        ReceiveMode.TEN_MINUTES to R.string.mode_ten_minutes,
        ReceiveMode.UNTIL_OFF to R.string.mode_until_off,
    )

@Composable
private fun MainScreen() {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val version = rememberSettingsVersion(context)
    val until = remember(version) { Receiving.until(resolver) }
    val mode = Receiving.modeOf(until)
    val isMirroringSupported = remember { Availability.isScreenMirroringSupported(context) }
    val isMediaAllowed = remember(version) { Receiving.isMediaAllowed(resolver) }
    val isScreenAllowed = remember(version) { Receiving.isScreenAllowed(resolver) }
    Column(
        modifier = Modifier.padding(24.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.device_name, DeviceName.get(context)), style = MaterialTheme.typography.bodyLarge)
        Text(stringResource(R.string.receive_title), style = MaterialTheme.typography.titleMedium)
        ReceiveMode.entries.forEach { option ->
            RadioOption(stringResource(MODE_LABELS.getValue(option)), isSelected = option == mode) { setMode(context, option) }
        }
        if (mode != ReceiveMode.OFF) Text(Notifier.describeUntil(context, until), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.kinds_title), style = MaterialTheme.typography.titleMedium)
        CheckOption(
            label = stringResource(R.string.kind_media),
            summary = stringResource(R.string.kind_media_summary),
            isChecked = isMediaAllowed,
            isEnabled = true,
        ) { Receiving.setMediaAllowed(resolver, it) }
        CheckOption(
            label = stringResource(R.string.kind_screen),
            summary = stringResource(if (isMirroringSupported) R.string.kind_screen_summary else R.string.kind_screen_needs_wifi_direct),
            isChecked = isMirroringSupported && isScreenAllowed,
            isEnabled = isMirroringSupported,
        ) { Receiving.setScreenAllowed(resolver, it) }
        if (!isMirroringSupported) {
            OutlinedButton(onClick = { openWifiPreferences(context) }) { Text(stringResource(R.string.open_wifi_preferences)) }
        }
        Text(stringResource(R.string.protected_note), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun RadioOption(label: String, isSelected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().selectable(selected = isSelected, onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = isSelected, onClick = onSelect)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun CheckOption(label: String, summary: String, isChecked: Boolean, isEnabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(value = isChecked, enabled = isEnabled, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = isChecked, onCheckedChange = null, enabled = isEnabled)
        Column(modifier = Modifier.padding(start = 8.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(summary, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** Bumps after every change of the receiving settings and when the 10 minutes run out. */
@Composable
private fun rememberSettingsVersion(context: Context): Int {
    var version by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) {
        val stop = Receiving.observe(context.contentResolver) { version++ }
        onDispose { stop() }
    }
    LaunchedEffect(version) {
        val until = Receiving.until(context.contentResolver)
        if (until == Receiving.UNTIL_TURNED_OFF || until <= System.currentTimeMillis()) return@LaunchedEffect
        delay(until - System.currentTimeMillis())
        version++
    }
    return version
}

private fun setMode(context: Context, mode: ReceiveMode) {
    Receiving.setMode(context.contentResolver, mode)
    CastReceiverService.refresh(context)
}

private fun openWifiPreferences(context: Context) {
    context.startActivity(Intent(Settings.ACTION_WIFI_IP_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
