// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.model.llm.models

import com.droidance.core.model.llm.session.ModelTransport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI

enum class GeminiThinkingMode {
    NONE,
    BUDGET,
    LEVEL
}

data class NativeProtocolCapability(
    val nativeComputerTool: Boolean = false,
    val geminiInteractions: Boolean = false,
    val geminiThinkingMode: GeminiThinkingMode = GeminiThinkingMode.NONE
)

/**
 * Data-driven capability catalog for native multimodal protocols.
 * Unknown or older models default safely to standard function calling without native computer tools.
 */
class NativeProtocolCatalog(raw: String) {
    private val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()

    fun capability(transport: ModelTransport, baseUrl: String, model: String): NativeProtocolCapability {
        val host = runCatching { URI(baseUrl.trim()).host?.lowercase() }.getOrNull()
        val cleanModel = model.trim().removePrefix("models/")
        return when (transport) {
            ModelTransport.OPENAI_RESPONSES -> NativeProtocolCapability(
                nativeComputerTool = matchesRuleSet(root?.get("openai_computer_use"), host, cleanModel)
            )
            ModelTransport.GEMINI_NATIVE -> {
                val interactions = matchesRuleSet(root?.get("gemini_interactions"), host, cleanModel)
                val computerUse = interactions && matchesRuleSet(root?.get("gemini_computer_use"), host, cleanModel)
                val thinkingMode = when {
                    matchesRuleSet(root?.get("gemini_thinking_level"), host, cleanModel) -> GeminiThinkingMode.LEVEL
                    matchesRuleSet(root?.get("gemini_thinking_budget"), host, cleanModel) -> GeminiThinkingMode.BUDGET
                    else -> GeminiThinkingMode.NONE
                }
                NativeProtocolCapability(
                    nativeComputerTool = computerUse,
                    geminiInteractions = interactions,
                    geminiThinkingMode = thinkingMode
                )
            }
            ModelTransport.ANTHROPIC_MESSAGES,
            ModelTransport.GENERIC_CHAT_COMPLETIONS -> NativeProtocolCapability()
        }
    }

    private fun matchesRuleSet(element: JsonElement?, host: String?, model: String): Boolean {
        val rules = (element as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        return rules.any { rule -> matchesRule(rule, host, model) }
    }

    private fun matchesRule(rule: JsonObject, host: String?, model: String): Boolean {
        val hosts = (rule["hosts"] as? JsonArray)?.mapNotNull { it.string()?.lowercase() }.orEmpty()
        if (hosts.isNotEmpty() && (host == null || host !in hosts)) return false
        val excludePrefixes = (rule["exclude_prefixes"] as? JsonArray)?.mapNotNull { it.string() }.orEmpty()
        if (excludePrefixes.any { it.isNotBlank() && model.startsWith(it, ignoreCase = true) }) return false
        val ids = (rule["ids"] as? JsonArray)?.mapNotNull { it.string() }.orEmpty()
        if (ids.any { it.equals(model, ignoreCase = true) }) return true
        val prefixes = (rule["prefixes"] as? JsonArray)?.mapNotNull { it.string() }.orEmpty()
        return prefixes.any { it.isNotBlank() && model.startsWith(it, ignoreCase = true) }
    }

    private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    companion object {
        val EMPTY = NativeProtocolCatalog("{}")
    }
}
