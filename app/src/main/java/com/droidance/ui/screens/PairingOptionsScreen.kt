// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.ui.screens

import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.droidance.R
import com.droidance.ui.connection.ConnectionChoiceCard
import com.droidance.ui.connection.PairingGuide
import com.droidance.ui.connection.PairingGuideAnimation
import com.droidance.ui.connection.PairingTileService
import com.droidance.ui.icons.DroidanceIcons
import com.droidance.ui.theme.AppShapes

@Composable
internal fun PairingOptionsScreen(onBack: () -> Unit, onEnterCode: () -> Unit) {
    var guide by rememberSaveable { mutableStateOf(PairingGuide.SPLIT) }
    SubScreenScaffold(stringResource(R.string.air_pairing_other_methods), onBack) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ConnectionChoiceCard(
                    stringResource(R.string.air_pairing_split), stringResource(R.string.air_pairing_split_summary),
                    DroidanceIcons.Smartphone, selected = guide == PairingGuide.SPLIT
                ) { guide = PairingGuide.SPLIT }
                ConnectionChoiceCard(
                    stringResource(R.string.air_pairing_tile), stringResource(R.string.air_pairing_tile_summary),
                    ImageVector.vectorResource(R.drawable.ic_air_pairing_tile), selected = guide == PairingGuide.TILE
                ) { guide = PairingGuide.TILE }
            }
            SettingsCardGroup {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    PairingGuideAnimation(guide)
                    if (guide == PairingGuide.SPLIT) {
                        PairingSteps(listOf(R.string.air_pairing_split_step_open, R.string.air_pairing_split_step_window,
                            R.string.air_pairing_step_settings, R.string.air_pairing_step_type))
                        Button(onEnterCode, Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = AppShapes.Control) {
                            Text(stringResource(R.string.air_pairing_open_code))
                        }
                    } else {
                        TileGuide()
                    }
                }
            }
        }
    }
}

@Composable
private fun TileGuide() {
    val context = LocalContext.current
    val label = stringResource(R.string.air_pairing_tile_label)
    val canRequestTile = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    var tileAdded by rememberSaveable { mutableStateOf(false) }
    var manual by rememberSaveable { mutableStateOf(!canRequestTile) }
    PairingSteps(listOf(
        if (manual) R.string.air_pairing_tile_step_manual else R.string.air_pairing_tile_step_add,
        R.string.air_pairing_step_settings, R.string.air_pairing_tile_step_tap, R.string.air_pairing_step_type
    ))
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Button(
            onClick = {
                val manager = context.getSystemService(StatusBarManager::class.java)
                if (manager == null) {
                    manual = true
                } else {
                    runCatching {
                        manager.requestAddTileService(
                            ComponentName(context, PairingTileService::class.java),
                            label, Icon.createWithResource(context, R.drawable.ic_air_pairing_tile),
                            context.mainExecutor
                        ) { result ->
                            tileAdded = result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                                result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                            manual = !tileAdded
                        }
                    }.onFailure { manual = true }
                }
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            enabled = !tileAdded,
            shape = AppShapes.Control
        ) {
            Text(stringResource(if (tileAdded) R.string.air_pairing_tile_added else R.string.air_pairing_tile_add))
        }
    }
}

@Composable
private fun PairingSteps(steps: List<Int>) {
    Column {
        steps.forEachIndexed { index, step ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.width(24.dp).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(24.dp).background(MaterialTheme.colorScheme.surfaceVariant, CircleShape),
                        contentAlignment = Alignment.Center) {
                        Text((index + 1).toString(), style = MaterialTheme.typography.labelMedium)
                    }
                    if (index < steps.lastIndex) Box(Modifier.width(1.dp).weight(1f)
                        .background(MaterialTheme.colorScheme.outlineVariant))
                }
                Text(stringResource(step), Modifier.weight(1f).padding(top = 2.dp, bottom = 12.dp),
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
