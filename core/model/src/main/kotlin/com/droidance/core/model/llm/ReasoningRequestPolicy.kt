// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.model.llm

import com.droidance.core.model.llm.models.ReasoningEffort
import com.droidance.core.model.llm.models.ReasoningParameter
import kotlinx.serialization.json.*

object ReasoningRequestPolicy {
    private val STRIPPED_KEYS = setOf("reasoning_effort", "reasoning", "enable_thinking", "thinking")

    /** Normalize the reasoning dialect and omit effort when using model defaults. */
    fun apply(
        request: JsonObject,
        effort: ReasoningEffort,
        parameter: ReasoningParameter,
        forceDefault: Boolean = false
    ): JsonObject = buildJsonObject {
        request.forEach { (key, value) ->
            if (key !in STRIPPED_KEYS) put(key, value)
        }
        if (forceDefault) return@buildJsonObject
        val nested = request["reasoning"] as? JsonObject
        val nestedWithoutEffort = nested?.filterKeys { it != "effort" }.orEmpty()
        when (parameter) {
            ReasoningParameter.REASONING_OBJECT -> {
                if (nestedWithoutEffort.isNotEmpty() || effort.wireValue != null) putJsonObject("reasoning") {
                    nestedWithoutEffort.forEach { (key, value) -> put(key, value) }
                    effort.wireValue?.let { put("effort", it) }
                }
            }
            ReasoningParameter.REASONING_EFFORT -> {
                // Keep other explicitly configured reasoning fields, but never send two effort dialects.
                if (nestedWithoutEffort.isNotEmpty()) put("reasoning", JsonObject(nestedWithoutEffort))
                effort.wireValue?.let { put("reasoning_effort", it) }
            }
            ReasoningParameter.ENABLE_THINKING -> {
                if (effort != ReasoningEffort.DEFAULT) {
                    put("enable_thinking", effort != ReasoningEffort.NONE)
                }
            }
            ReasoningParameter.THINKING_TYPE -> {
                if (effort != ReasoningEffort.DEFAULT) {
                    putJsonObject("thinking") {
                        put("type", if (effort == ReasoningEffort.NONE) "disabled" else "enabled")
                    }
                }
            }
        }
    }
}
