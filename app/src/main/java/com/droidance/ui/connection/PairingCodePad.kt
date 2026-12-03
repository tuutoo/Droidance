// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.connection

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droidance.R
import com.droidance.core.device.air.AirModePairingManager
import com.droidance.core.device.air.AirModePairingManager.PairingState
import com.droidance.core.device.air.AirModePairingManager.PairingTrustState
import com.droidance.core.device.air.messageRes
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AppShapes
import com.droidance.ui.theme.StatusSuccess

@Composable
internal fun PairingCodePad(pairing: AirModePairingManager, onDone: (() -> Unit)? = null) {
    val state by pairing.state.collectAsStateWithLifecycle()
    val trust by pairing.pairingTrustState.collectAsStateWithLifecycle()
    val failure by pairing.failure.collectAsStateWithLifecycle()
    val scheme = MaterialTheme.colorScheme
    var code by remember { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current

    val ready = state == PairingState.CONNECTED
    val paired = trust == PairingTrustState.PAIRED
    val accepting = !paired && state in setOf(PairingState.DISCOVERING, PairingState.AWAITING_CODE)
    LaunchedEffect(accepting) {
        if (accepting && code.length == 6) code = ""
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (ready) {
            Icon(DroidanceIcons.CheckCircle, null, tint = StatusSuccess, modifier = Modifier.size(38.dp))
            Text(stringResource(R.string.settings_air_state_connected), style = MaterialTheme.typography.titleMedium)
            if (onDone != null) {
                Button(onDone, Modifier.fillMaxWidth(), shape = AppShapes.Control) {
                    Text(stringResource(R.string.air_pairing_code_done))
                }
            }
            return@Column
        }

        if (!paired) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                repeat(6) { index ->
                    Surface(
                        modifier = Modifier.weight(1f).height(38.dp),
                        shape = AppShapes.Control,
                        color = scheme.surfaceVariant,
                        border = BorderStroke(1.dp, if (accepting && index == code.length) scheme.onSurface else scheme.outlineVariant)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(code.getOrNull(index)?.toString().orEmpty(), fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        }

        val message = failure?.messageRes() ?: when (state) {
            PairingState.PAIRING -> R.string.settings_air_pairing_hint
            PairingState.CONNECTING -> R.string.settings_air_reconnecting_hint
            PairingState.IDLE -> if (paired) R.string.air_pairing_code_reconnect else R.string.air_pairing_code_wait
            PairingState.DISCOVERING -> R.string.air_pairing_code_wait
            else -> R.string.air_pairing_code_enter
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (state == PairingState.PAIRING || state == PairingState.CONNECTING) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            }
            Text(stringResource(message), color = if (failure != null) scheme.error else scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall)
        }

        if (state == PairingState.IDLE) {
            Button(
                onClick = {
                    if (paired) pairing.reconnect()
                    else pairing.startDiscovery(AirModePairingManager.PairingInput.APP)
                },
                modifier = Modifier.fillMaxWidth(), shape = AppShapes.Control
            ) {
                Text(stringResource(R.string.connection_retry))
            }
        }
        if (failure != null) {
            val context = LocalContext.current
            TextButton(onClick = {
                clipboard.setText(AnnotatedString(pairing.pairingDiagnostic()))
                Toast.makeText(context, R.string.air_pairing_diagnostic_copied, Toast.LENGTH_SHORT).show()
            }) {
                Text(stringResource(R.string.air_pairing_copy_diagnostic))
            }
        }

        if (!paired && state != PairingState.IDLE) {
            listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"),
                listOf(null, "0", "⌫")).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    row.forEach { digit ->
                        if (digit == null) {
                            Spacer(Modifier.weight(1f))
                        } else {
                            Surface(
                                onClick = {
                                    if (digit == "⌫") code = code.dropLast(1)
                                    else if (code.length < 6) {
                                        val next = code + digit
                                        code = if (next.length < 6 || pairing.submitInAppPairingCode(next)) next else ""
                                    }
                                },
                                enabled = accepting,
                                shape = AppShapes.Control,
                                color = scheme.surfaceVariant,
                                modifier = Modifier.weight(1f).height(42.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    if (digit == "⌫") {
                                        Icon(DroidanceIcons.ArrowBack, stringResource(R.string.air_pairing_code_delete),
                                            modifier = Modifier.size(18.dp))
                                    } else Text(digit, style = MaterialTheme.typography.titleMedium)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
