// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.connection

import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentDialog
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.droidance.R
import com.droidance.core.device.air.AirModePairingManager
import com.droidance.core.device.air.AirModePairingManager.PairingState
import com.droidance.core.device.air.AirModePairingManager.PairingTrustState
import com.droidance.settings.GeneralSettingsRepository
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AppShapes
import com.droidance.ui.theme.DroidanceTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Uses the Quick Settings dialog token to keep the system pairing code behind the keypad. */
@AndroidEntryPoint
@RequiresApi(Build.VERSION_CODES.R)
class PairingTileService : TileService() {
    @Inject lateinit var pairing: AirModePairingManager
    @Inject lateinit var settings: GeneralSettingsRepository

    private val scope = MainScope()
    private var listening: Job? = null
    private var panel: ComponentDialog? = null

    override fun onStartListening() {
        super.onStartListening()
        listening?.cancel()
        listening = scope.launch {
            pairing.state.combine(pairing.pairingTrustState, ::Pair).collect { (state, trust) ->
                val localized = ContextCompat.getContextForLanguage(this@PairingTileService)
                val pairingInProgress = state in setOf(PairingState.DISCOVERING, PairingState.AWAITING_CODE, PairingState.PAIRING)
                qsTile?.apply {
                    label = localized.getText(R.string.air_pairing_tile_label)
                    icon = Icon.createWithResource(this@PairingTileService, R.drawable.ic_air_pairing_tile)
                    subtitle = localized.getText(when {
                        pairingInProgress -> R.string.settings_air_state_awaiting_code
                        trust == PairingTrustState.PAIRED -> R.string.settings_air_state_paired
                        else -> R.string.air_pairing_code_title
                    })
                    this.state = if (pairingInProgress) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
                    updateTile()
                }
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) unlockAndRun(::openPanel) else openPanel()
    }

    override fun onDestroy() {
        panel?.dismiss()
        scope.cancel()
        super.onDestroy()
    }

    private fun openPanel() {
        if (panel?.isShowing == true) return
        val localized = ContextCompat.getContextForLanguage(this)
        val dialog = ComponentDialog(localized, R.style.Theme_Droidance_PairingDialog)
        dialog.setCanceledOnTouchOutside(false)
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        dialog.setContentView(ComposeView(dialog.context).apply {
            setContent {
                val mode by settings.themeMode.collectAsStateWithLifecycle()
                DroidanceTheme(mode) { PairingTilePanel(pairing, dialog::dismiss) }
            }
        })
        try {
            showDialog(dialog)
        } catch (_: WindowManager.BadTokenException) {
            Toast.makeText(localized, R.string.air_pairing_tile_window_error, Toast.LENGTH_SHORT).show()
            return
        }
        dialog.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        panel = dialog
        pairing.openInAppPairing()
        dialog.setOnDismissListener {
            if (panel === dialog) {
                panel = null
                pairing.closeInAppPairing()
            }
        }
    }
}

@Composable
private fun PairingTilePanel(pairing: AirModePairingManager, onClose: () -> Unit) {
    val state by pairing.state.collectAsStateWithLifecycle()
    LaunchedEffect(state) {
        if (state == PairingState.CONNECTED) {
            delay(1_500L)
            onClose()
        }
    }
    Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), contentAlignment = Alignment.Center) {
        Surface(
            Modifier.widthIn(max = 360.dp).fillMaxWidth(),
            shape = AppShapes.Card,
            color = MaterialTheme.colorScheme.surfaceBright,
            shadowElevation = 8.dp
        ) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(DroidanceIcons.Link, null, modifier = Modifier.size(20.dp))
                    Text(stringResource(R.string.air_pairing_tile_label), Modifier.weight(1f).padding(start = 8.dp),
                        style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = onClose) {
                        Icon(DroidanceIcons.Close, stringResource(R.string.common_close))
                    }
                }
                PairingCodePad(pairing)
            }
        }
    }
}
