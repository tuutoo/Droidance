// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.settings

import android.content.Context
import com.droidance.core.model.llm.models.NativeProtocolCapability
import com.droidance.core.model.llm.models.NativeProtocolCatalog
import com.droidance.core.model.llm.models.ProviderConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Bundled native protocol & computer-use capabilities from model_capabilities/native_protocols.json. */
@Singleton
class NativeProtocolCapabilityRepository @Inject constructor(@ApplicationContext context: Context) {
    private val catalog = NativeProtocolCatalog(runCatching {
        context.assets.open("model_capabilities/native_protocols.json").bufferedReader().use { it.readText() }
    }.getOrDefault("{}"))

    fun capability(config: ProviderConfig, model: String): NativeProtocolCapability {
        val transport = config.resolvedTransportOrNull() ?: return NativeProtocolCapability()
        return catalog.capability(transport, config.baseUrl, model)
    }
}
