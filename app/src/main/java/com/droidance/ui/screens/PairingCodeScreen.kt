// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.screens

import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.MultiWindowModeChangedInfo
import androidx.core.util.Consumer
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droidance.R
import com.droidance.core.device.air.AirModePairingManager
import com.droidance.core.device.air.AirModePairingManager.PairingState
import com.droidance.settings.SystemSettingsNavigator
import com.droidance.ui.connection.PairingCodePad
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AppShapes
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
internal class PairingCodeViewModel @Inject constructor(
    val pairing: AirModePairingManager,
    private val settings: SystemSettingsNavigator
) : ViewModel() {
    fun openSettings(adjacent: Boolean): Boolean {
        pairing.prepareInAppPairingSettings()
        return runCatching { settings.openWirelessDebuggingSettings(adjacent) }.isSuccess
    }
}

@Composable
internal fun PairingCodeScreen(
    onBack: () -> Unit,
    onDone: () -> Unit,
    viewModel: PairingCodeViewModel = hiltViewModel()
) {
    val pairing = viewModel.pairing
    val context = LocalContext.current
    val activity = context.componentActivity()
    var multiWindow by remember(activity) { mutableStateOf(activity?.isInMultiWindowMode == true) }
    val state by pairing.state.collectAsStateWithLifecycle()
    val trust by pairing.pairingTrustState.collectAsStateWithLifecycle()

    DisposableEffect(pairing) {
        pairing.openInAppPairing()
        onDispose { pairing.closeInAppPairing() }
    }
    DisposableEffect(activity) {
        val listener = Consumer<MultiWindowModeChangedInfo> { multiWindow = it.isInMultiWindowMode }
        activity?.addOnMultiWindowModeChangedListener(listener)
        onDispose { activity?.removeOnMultiWindowModeChangedListener(listener) }
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()) {
        Row(Modifier.fillMaxWidth().padding(end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(DroidanceIcons.ArrowBack, stringResource(R.string.common_back))
            }
            Text(stringResource(R.string.air_pairing_code_title), style = MaterialTheme.typography.titleMedium)
        }
        Box(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 400.dp).fillMaxWidth().padding(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PairingCodePad(pairing, onDone)
                if (state == PairingState.DISCOVERING ||
                    (state == PairingState.IDLE && trust == AirModePairingManager.PairingTrustState.PAIRED)) {
                    Text(stringResource(if (multiWindow) R.string.air_pairing_split_open_beside else R.string.air_pairing_split_needed),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val openSettings = {
                        if (!viewModel.openSettings(adjacent = multiWindow)) {
                            Toast.makeText(context, R.string.connection_settings_unavailable, Toast.LENGTH_SHORT).show()
                        }
                    }
                    if (multiWindow) {
                        Button(openSettings, Modifier.fillMaxWidth(), shape = AppShapes.Control) {
                            Text(stringResource(R.string.settings_air_open_wireless_debugging))
                        }
                    } else {
                        OutlinedButton(openSettings, Modifier.fillMaxWidth(), shape = AppShapes.Control) {
                            Text(stringResource(R.string.settings_air_open_wireless_debugging))
                        }
                    }
                }
            }
        }
    }
}

private tailrec fun Context.componentActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.componentActivity()
    else -> null
}
