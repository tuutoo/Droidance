// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.model.llm

import com.droidance.core.model.llm.models.ChatMessage
import com.droidance.core.model.llm.models.GeminiThinkingMode
import com.droidance.core.model.llm.models.LLMStreamEvent
import com.droidance.core.model.llm.models.ReasoningEffort
import com.droidance.core.model.llm.models.Role
import com.droidance.core.model.llm.models.ToolCall
import com.droidance.core.model.llm.models.ToolDefinition
import com.droidance.core.model.llm.models.toJsonSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Per-turn state for Google Gemini Interactions API stateful continuation (`previous_interaction_id`).
 */
class GeminiInteractionsTurnState {
    var previousInteractionId: String? = null
        private set
    private var nextToolIndex = 0
    private val toolIndicesByCallId = mutableMapOf<String, Int>()
    private val announcedCallIds = mutableSetOf<String>()

    fun resetStreamingParser() {
        nextToolIndex = 0
        toolIndicesByCallId.clear()
        announcedCallIds.clear()
    }

    fun resolveToolIndex(callId: String): Int =
        toolIndicesByCallId.getOrPut(callId) { nextToolIndex++ }

    fun announceCall(callId: String): Boolean = announcedCallIds.add(callId)

    fun commitInteraction(interactionId: String?, retained: Boolean = true) {
        previousInteractionId = if (retained) {
            interactionId?.takeIf(String::isNotBlank) ?: previousInteractionId
        } else null
        resetStreamingParser()
    }

    fun abortInteraction() {
        resetStreamingParser()
    }
}

class GeminiStreamFormatException(message: String) : IllegalStateException(message)

object GeminiNativeProtocol {
    private const val SYNTHETIC_TOOL_CALL_PREFIX = "auto_observe_"

    data class Usage(
        val inputTokens: Int,
        val outputTokens: Int,
        val cachedInputTokens: Int,
        val cacheFieldsReported: Boolean,
        val reasoningTokens: Int? = null,
        val inputTokensReported: Boolean = false,
        val outputTokensReported: Boolean = false
    )

    // ====== Gemini Interactions API (Gemini 3.x / 4.x stateful + native computer_use) ======

    fun buildInteractionsRequest(
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition>,
        systemPrompt: String?,
        supportsVision: Boolean,
        maxOutputTokens: Int?,
        state: GeminiInteractionsTurnState,
        includeComputerTool: Boolean,
        reasoningEffort: ReasoningEffort,
        forceDefaultReasoning: Boolean
    ): JsonObject = buildJsonObject {
        state.resetStreamingParser()
        put("model", model.trim().removePrefix("models/"))
        put("stream", true)
        systemPrompt?.takeIf(String::isNotBlank)?.let { put("system_instruction", it) }
        state.previousInteractionId?.let { put("previous_interaction_id", it) }
        put("input", buildInteractionsInput(messages, supportsVision, state.previousInteractionId != null))

        val exposedTools = if (includeComputerTool) {
            tools.filterNot { it.name == "screen_act" }
        } else {
            tools
        }
        if (exposedTools.isNotEmpty() || includeComputerTool) {
            putJsonArray("tools") {
                if (includeComputerTool) {
                    add(buildJsonObject {
                        put("type", "computer_use")
                        put("environment", "mobile")
                    })
                }
                exposedTools.forEach { tool ->
                    add(buildJsonObject {
                        put("type", "function")
                        put("name", tool.name)
                        put("description", tool.description)
                        put("parameters", geminiParametersSchema(tool))
                    })
                }
            }
        }

        val thinkingLevel = if (forceDefaultReasoning) null else interactionsThinkingLevel(reasoningEffort)
        if (maxOutputTokens?.takeIf { it > 0 } != null || thinkingLevel != null) {
            putJsonObject("generation_config") {
                maxOutputTokens?.takeIf { it > 0 }?.let { put("max_output_tokens", it) }
                thinkingLevel?.let { put("thinking_level", it) }
            }
        }
    }

    private fun buildInteractionsInput(
        messages: List<ChatMessage>,
        supportsVision: Boolean,
        continuing: Boolean
    ): JsonArray {
        val projected = ProviderMessageProjection.forOpenAiCompatible(messages)
        val toolNamesById = collectToolNamesById(projected)
        val source = if (!continuing) {
            projected
        } else {
            projected.asReversed().takeWhile { it.role != Role.ASSISTANT }.asReversed()
        }
        return buildJsonArray {
            source.forEach { msg ->
                when (msg.role) {
                    Role.TOOL -> {
                        val callId = msg.toolCallId?.takeIf(String::isNotBlank)
                        if (callId != null && !callId.startsWith(SYNTHETIC_TOOL_CALL_PREFIX)) {
                            add(buildJsonObject {
                                put("type", "function_result")
                                put("call_id", callId)
                                toolNamesById[callId]?.let { put("name", it) }
                                put("result", msg.content)
                            })
                        } else if (msg.content.isNotBlank()) {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", msg.content)
                            })
                        }
                    }
                    Role.ASSISTANT -> {
                        if (msg.content.isNotBlank()) {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", msg.content)
                            })
                        }
                        msg.toolCalls.orEmpty().forEach { tc ->
                            add(buildJsonObject {
                                put("type", "function_call")
                                put("id", tc.id)
                                put("name", tc.name)
                                put("arguments", parseJsonObjectOrWrap(tc.arguments))
                            })
                        }
                    }
                    else -> {
                        if (msg.content.isNotBlank()) {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", msg.content)
                            })
                        }
                        if (supportsVision) {
                            msg.imageList().forEach { base64 ->
                                add(buildJsonObject {
                                    put("type", "image")
                                    put("data", base64)
                                    put("mime_type", detectMimeType(base64))
                                })
                            }
                        }
                    }
                }
            }
        }
    }

    fun parseInteractionsEvent(
        json: JsonObject,
        state: GeminiInteractionsTurnState,
        eventTypeHint: String? = null
    ): List<LLMStreamEvent> {
        val type = json["event_type"]?.jsonPrimitive?.contentOrNull
            ?: json["type"]?.jsonPrimitive?.contentOrNull
            ?: eventTypeHint
            ?: return emptyList()
        return when (type) {
            "interaction.start" -> emptyList()
            "content.delta" -> {
                val delta = json["delta"] as? JsonObject ?: return emptyList()
                when (delta["type"]?.jsonPrimitive?.contentOrNull) {
                    "text" -> delta["text"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf(String::isNotEmpty)
                        ?.let { listOf(LLMStreamEvent.Content(it)) }
                        .orEmpty()
                    "thought" -> (delta["thought"]?.jsonPrimitive?.contentOrNull
                        ?: delta["text"]?.jsonPrimitive?.contentOrNull)
                        ?.takeIf(String::isNotEmpty)
                        ?.let { listOf(LLMStreamEvent.ReasoningChunk(it)) }
                        .orEmpty()
                    "function_call" -> parseInteractionToolCall(delta, state)
                    "computer_call", "computer_use" -> parseInteractionComputerCall(delta, state)
                    else -> emptyList()
                }
            }
            "interaction.complete", "interaction.completed" -> {
                val interaction = (json["interaction"] as? JsonObject) ?: json
                val id = interaction["id"]?.jsonPrimitive?.contentOrNull
                val outputs = (interaction["outputs"] as? JsonArray).orEmpty()
                val fallbackEvents = mutableListOf<LLMStreamEvent>()
                outputs.mapNotNull { it as? JsonObject }.forEach { output ->
                    when (output["type"]?.jsonPrimitive?.contentOrNull) {
                        "function_call" -> {
                            val callId = output["id"]?.jsonPrimitive?.contentOrNull
                                ?: output["call_id"]?.jsonPrimitive?.contentOrNull
                            if (callId == null || state.announceCall(callId)) {
                                fallbackEvents += parseInteractionToolCall(output, state, alreadyAnnounced = true)
                            }
                        }
                        "computer_call", "computer_use" -> {
                            val callId = output["id"]?.jsonPrimitive?.contentOrNull
                                ?: output["call_id"]?.jsonPrimitive?.contentOrNull
                            if (callId == null || state.announceCall(callId)) {
                                fallbackEvents += parseInteractionComputerCall(output, state, alreadyAnnounced = true)
                            }
                        }
                    }
                }
                state.commitInteraction(id, retained = id != null)
                fallbackEvents
            }
            "interaction.failed", "error" -> {
                val error = json["error"] as? JsonObject
                val message = error?.get("message")?.jsonPrimitive?.contentOrNull
                    ?: json["message"]?.jsonPrimitive?.contentOrNull
                    ?: "Gemini interaction failed"
                throw ProviderHttpException.fromResponse(400, "Gemini", json.toString())
            }
            else -> emptyList()
        }
    }

    fun interactionsUsage(json: JsonObject): Usage? {
        val interaction = (json["interaction"] as? JsonObject) ?: json
        val usage = interaction["usage"] as? JsonObject ?: return null
        val input = (usage["total_input_tokens"] ?: usage["input_tokens"])?.jsonPrimitive?.intOrNull
        val output = (usage["total_output_tokens"] ?: usage["output_tokens"])?.jsonPrimitive?.intOrNull
        val cached = (usage["total_cached_tokens"] ?: usage["cached_input_tokens"] ?: usage["cached_tokens"])?.jsonPrimitive?.intOrNull
        val thoughts = (usage["total_thought_tokens"] ?: usage["thought_tokens"])?.jsonPrimitive?.intOrNull
        return Usage(
            inputTokens = input?.coerceAtLeast(0) ?: 0,
            outputTokens = output?.coerceAtLeast(0) ?: 0,
            cachedInputTokens = cached?.coerceAtLeast(0) ?: 0,
            cacheFieldsReported = cached != null,
            reasoningTokens = thoughts?.coerceAtLeast(0),
            inputTokensReported = input != null,
            outputTokensReported = output != null
        )
    }

    private fun parseInteractionToolCall(
        obj: JsonObject,
        state: GeminiInteractionsTurnState,
        alreadyAnnounced: Boolean = false
    ): List<LLMStreamEvent> {
        val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
        val callId = obj["id"]?.jsonPrimitive?.contentOrNull
            ?: obj["call_id"]?.jsonPrimitive?.contentOrNull
            ?: "gemini_call_${java.util.UUID.randomUUID().toString().take(8)}"
        if (!alreadyAnnounced) state.announceCall(callId)
        val index = state.resolveToolIndex(callId)
        val argsElement = obj["arguments"] ?: obj["args"]
        val argsJson = when (argsElement) {
            is JsonObject -> argsElement.toString()
            is JsonPrimitive -> if (argsElement.isString) argsElement.content else "{}"
            else -> "{}"
        }
        val mapped = maybeNormalizeGeminiComputerFunction(name, argsJson)
        return listOf(LLMStreamEvent.ToolCallChunk(
            index = index,
            id = callId,
            name = mapped.first,
            arguments = mapped.second
        ))
    }

    private fun parseInteractionComputerCall(
        obj: JsonObject,
        state: GeminiInteractionsTurnState,
        alreadyAnnounced: Boolean = false
    ): List<LLMStreamEvent> {
        val callId = obj["id"]?.jsonPrimitive?.contentOrNull
            ?: obj["call_id"]?.jsonPrimitive?.contentOrNull
            ?: "gemini_cu_${java.util.UUID.randomUUID().toString().take(8)}"
        if (!alreadyAnnounced) state.announceCall(callId)
        val index = state.resolveToolIndex(callId)
        val actionsArray = obj["actions"] as? JsonArray
        val normalized = if (actionsArray != null) {
            actionsArray.mapNotNull { (it as? JsonObject)?.let(::normalizeMobileComputerAction) }
        } else {
            val actionObj = (obj["action"] as? JsonObject) ?: obj
            listOfNotNull(normalizeMobileComputerAction(actionObj))
        }
        if (normalized.isEmpty()) return emptyList()
        return listOf(LLMStreamEvent.ToolCallChunk(
            index = index,
            id = callId,
            name = "screen_act",
            arguments = buildJsonObject { put("actions", JsonArray(normalized)) }.toString()
        ))
    }

    // ====== Gemini GenerateContent SSE (Universal: Gemini 1.5 / 2.0 / 2.5 / 3.x / 4.x) ======

    fun buildGenerateContentRequest(
        messages: List<ChatMessage>,
        tools: List<ToolDefinition>,
        systemPrompt: String?,
        supportsVision: Boolean,
        maxOutputTokens: Int?,
        thinkingMode: GeminiThinkingMode,
        reasoningEffort: ReasoningEffort,
        forceDefaultReasoning: Boolean,
        requireToolCall: Boolean = false
    ): JsonObject = buildJsonObject {
        systemPrompt?.takeIf(String::isNotBlank)?.let { prompt ->
            putJsonObject("systemInstruction") {
                putJsonArray("parts") {
                    add(buildJsonObject { put("text", prompt) })
                }
            }
        }
        put("contents", buildGenerateContentContents(messages, supportsVision))
        if (tools.isNotEmpty()) {
            putJsonArray("tools") {
                add(buildJsonObject {
                    putJsonArray("functionDeclarations") {
                        tools.forEach { tool ->
                            add(buildJsonObject {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", geminiParametersSchema(tool))
                            })
                        }
                    }
                })
            }
            if (requireToolCall) {
                putJsonObject("toolConfig") {
                    putJsonObject("functionCallingConfig") {
                        put("mode", "ANY")
                    }
                }
            }
        }
        val thinkingConfig = if (forceDefaultReasoning) null else buildThinkingConfig(thinkingMode, reasoningEffort)
        if (maxOutputTokens?.takeIf { it > 0 } != null || thinkingConfig != null) {
            putJsonObject("generationConfig") {
                maxOutputTokens?.takeIf { it > 0 }?.let { put("maxOutputTokens", it) }
                thinkingConfig?.let { put("thinkingConfig", it) }
            }
        }
    }

    private fun buildGenerateContentContents(
        messages: List<ChatMessage>,
        supportsVision: Boolean
    ): JsonArray {
        val projected = ProviderMessageProjection.forOpenAiCompatible(messages)
        val toolNamesById = collectToolNamesById(projected)
        val turns = mutableListOf<Pair<String, MutableList<JsonObject>>>()

        fun appendParts(role: String, parts: List<JsonObject>) {
            if (parts.isEmpty()) return
            val last = turns.lastOrNull()
            if (last != null && last.first == role) {
                last.second.addAll(parts)
            } else {
                turns += role to parts.toMutableList()
            }
        }

        projected.forEach { msg ->
            when (msg.role) {
                Role.ASSISTANT -> {
                    val parts = mutableListOf<JsonObject>()
                    if (msg.content.isNotBlank()) {
                        parts += buildJsonObject { put("text", msg.content) }
                    }
                    msg.toolCalls.orEmpty().forEach { tc ->
                        parts += buildJsonObject {
                            putJsonObject("functionCall") {
                                put("name", tc.name)
                                put("args", parseJsonObjectOrWrap(tc.arguments))
                            }
                        }
                    }
                    appendParts("model", parts)
                }
                Role.TOOL -> {
                    val callId = msg.toolCallId?.takeIf(String::isNotBlank)
                    val fnName = callId?.let(toolNamesById::get)
                    if (fnName != null && !callId.startsWith(SYNTHETIC_TOOL_CALL_PREFIX)) {
                        appendParts("user", listOf(buildJsonObject {
                            putJsonObject("functionResponse") {
                                put("name", fnName)
                                putJsonObject("response") {
                                    put("output", msg.content)
                                }
                            }
                        }))
                    } else if (msg.content.isNotBlank()) {
                        appendParts("user", listOf(buildJsonObject { put("text", msg.content) }))
                    }
                }
                else -> {
                    val parts = mutableListOf<JsonObject>()
                    if (msg.content.isNotBlank()) {
                        parts += buildJsonObject { put("text", msg.content) }
                    }
                    if (supportsVision) {
                        msg.imageList().forEach { base64 ->
                            parts += buildJsonObject {
                                putJsonObject("inlineData") {
                                    put("mimeType", detectMimeType(base64))
                                    put("data", base64)
                                }
                            }
                        }
                    }
                    appendParts("user", parts)
                }
            }
        }
        return buildJsonArray {
            turns.forEach { (role, parts) ->
                add(buildJsonObject {
                    put("role", role)
                    put("parts", JsonArray(parts))
                })
            }
        }
    }

    data class GenerateContentChunkResult(
        val events: List<LLMStreamEvent>,
        val usage: Usage?,
        val finishReason: String?,
        val returnedModel: String?
    )

    fun parseGenerateContentChunk(
        json: JsonObject,
        nextToolIndex: () -> Int
    ): GenerateContentChunkResult {
        val events = mutableListOf<LLMStreamEvent>()
        val returnedModel = json["modelVersion"]?.jsonPrimitive?.contentOrNull
        val candidates = json["candidates"] as? JsonArray
        val first = candidates?.firstOrNull() as? JsonObject
        val finishReason = first?.get("finishReason")?.jsonPrimitive?.contentOrNull
        val parts = ((first?.get("content") as? JsonObject)?.get("parts") as? JsonArray).orEmpty()
        parts.mapNotNull { it as? JsonObject }.forEach { part ->
            val isThought = part["thought"]?.jsonPrimitive?.booleanOrNull == true
            val text = part["text"]?.jsonPrimitive?.contentOrNull
            if (!text.isNullOrEmpty()) {
                events += if (isThought) LLMStreamEvent.ReasoningChunk(text) else LLMStreamEvent.Content(text)
            }
            val fn = part["functionCall"] as? JsonObject
            if (fn != null) {
                val name = fn["name"]?.jsonPrimitive?.contentOrNull
                if (!name.isNullOrBlank()) {
                    val id = fn["id"]?.jsonPrimitive?.contentOrNull
                        ?: "gemini_fn_${java.util.UUID.randomUUID().toString().take(8)}"
                    val args = (fn["args"] as? JsonObject)?.toString() ?: "{}"
                    val mapped = maybeNormalizeGeminiComputerFunction(name, args)
                    events += LLMStreamEvent.ToolCallChunk(
                        index = nextToolIndex(),
                        id = id,
                        name = mapped.first,
                        arguments = mapped.second
                    )
                }
            }
        }
        val usageMeta = json["usageMetadata"] as? JsonObject
        val usage = usageMeta?.let { u ->
            val prompt = u["promptTokenCount"]?.jsonPrimitive?.intOrNull
            val candidatesTokens = u["candidatesTokenCount"]?.jsonPrimitive?.intOrNull
            val thoughts = u["thoughtsTokenCount"]?.jsonPrimitive?.intOrNull
            val cached = u["cachedContentTokenCount"]?.jsonPrimitive?.intOrNull
            val outputTotal = if (candidatesTokens != null || thoughts != null) {
                (candidatesTokens ?: 0) + (thoughts ?: 0)
            } else null
            Usage(
                inputTokens = prompt?.coerceAtLeast(0) ?: 0,
                outputTokens = outputTotal?.coerceAtLeast(0) ?: 0,
                cachedInputTokens = cached?.coerceAtLeast(0) ?: 0,
                cacheFieldsReported = cached != null,
                reasoningTokens = thoughts?.coerceAtLeast(0),
                inputTokensReported = prompt != null,
                outputTokensReported = outputTotal != null
            )
        }
        return GenerateContentChunkResult(events, usage, finishReason, returnedModel)
    }

    // ====== Helpers ======

    private fun buildThinkingConfig(mode: GeminiThinkingMode, effort: ReasoningEffort): JsonObject? {
        if (effort == ReasoningEffort.DEFAULT) return null
        return when (mode) {
            GeminiThinkingMode.NONE -> null
            GeminiThinkingMode.BUDGET -> {
                val budget = when (effort) {
                    ReasoningEffort.NONE -> 0
                    ReasoningEffort.MINIMAL -> 512
                    ReasoningEffort.LOW -> 1024
                    ReasoningEffort.MEDIUM -> 8192
                    ReasoningEffort.HIGH -> 24576
                    ReasoningEffort.XHIGH, ReasoningEffort.MAX -> 32768
                    ReasoningEffort.DEFAULT -> return null
                }
                buildJsonObject { put("thinkingBudget", budget) }
            }
            GeminiThinkingMode.LEVEL -> {
                val level = interactionsThinkingLevel(effort) ?: return null
                buildJsonObject { put("thinkingLevel", level) }
            }
        }
    }

    private fun interactionsThinkingLevel(effort: ReasoningEffort): String? = when (effort) {
        ReasoningEffort.MINIMAL -> "minimal"
        ReasoningEffort.LOW -> "low"
        ReasoningEffort.MEDIUM -> "medium"
        ReasoningEffort.HIGH -> "high"
        ReasoningEffort.XHIGH, ReasoningEffort.MAX -> "high"
        ReasoningEffort.NONE, ReasoningEffort.DEFAULT -> null
    }

    /** Translate Gemini built-in mobile computer-use actions into Droidance screen_act JSON. */
    internal fun maybeNormalizeGeminiComputerFunction(name: String, argsJson: String): Pair<String, String> {
        val args = runCatching { Json.parseToJsonElement(argsJson) as? JsonObject }.getOrNull() ?: return name to argsJson
        val normalized = normalizeMobileComputerAction(JsonObject(args + ("action" to JsonPrimitive(name))))
            ?: return name to argsJson
        return "screen_act" to buildJsonObject { put("actions", JsonArray(listOf(normalized))) }.toString()
    }

    internal fun normalizeMobileComputerAction(action: JsonObject): JsonObject? {
        val type = (action["action"] ?: action["type"] ?: action["name"])?.jsonPrimitive?.contentOrNull?.lowercase()
            ?: return null
        val x = action["x"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 1000)
        val y = action["y"]?.jsonPrimitive?.intOrNull?.coerceIn(0, 1000)
        return when (type) {
            "click_at", "click", "tap" -> {
                if (x == null || y == null) return null
                buildJsonObject { put("op", "click"); put("x", x); put("y", y) }
            }
            "type_text_at" -> {
                val text = action["text"]?.jsonPrimitive?.contentOrNull ?: return null
                val clear = action["clear_before_typing"]?.jsonPrimitive?.booleanOrNull ?: false
                buildJsonObject {
                    put("op", "type_text")
                    if (x != null && y != null) { put("x", x); put("y", y) }
                    put("text", text)
                    put("clear", clear)
                }
            }
            "scroll_document", "scroll_at", "scroll" -> {
                val dir = action["direction"]?.jsonPrimitive?.contentOrNull?.lowercase()
                    ?.takeIf { it in setOf("up", "down", "left", "right") } ?: "down"
                buildJsonObject { put("op", "scroll"); put("direction", dir); put("amount", "medium") }
            }
            "drag_and_drop" -> {
                val sx = (action["x"] ?: action["start_x"])?.jsonPrimitive?.intOrNull?.coerceIn(0, 1000) ?: return null
                val sy = (action["y"] ?: action["start_y"])?.jsonPrimitive?.intOrNull?.coerceIn(0, 1000) ?: return null
                val ex = (action["destination_x"] ?: action["end_x"])?.jsonPrimitive?.intOrNull?.coerceIn(0, 1000) ?: return null
                val ey = (action["destination_y"] ?: action["end_y"])?.jsonPrimitive?.intOrNull?.coerceIn(0, 1000) ?: return null
                buildJsonObject {
                    put("op", "drag"); put("startX", sx); put("startY", sy); put("endX", ex); put("endY", ey)
                }
            }
            "navigate_back", "go_back" -> buildJsonObject { put("op", "press_key"); put("key", "BACK") }
            "go_home" -> buildJsonObject { put("op", "press_key"); put("key", "HOME") }
            "key_combination", "press_key" -> {
                val raw = (action["keys"] ?: action["key"])?.jsonPrimitive?.contentOrNull?.trim()?.uppercase() ?: return null
                val mapped = when (raw) { "RETURN" -> "ENTER"; "BACKSPACE" -> "DEL"; else -> raw }
                buildJsonObject { put("op", "press_key"); put("key", mapped) }
            }
            "wait_5_seconds", "wait" -> buildJsonObject {
                put("op", "wait")
                put("ms", (action["ms"]?.jsonPrimitive?.intOrNull ?: 2000).coerceIn(100, 5000))
            }
            "screenshot" -> buildJsonObject { put("op", "screenshot") }
            else -> null
        }
    }

    private fun geminiParametersSchema(tool: ToolDefinition): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            tool.parameters.forEach { (name, param) ->
                put(name, stripUnsupportedSchemaKeywords(param.toJsonSchema()))
            }
        }
        val required = tool.parameters.filter { it.value.required }.keys
        if (required.isNotEmpty()) {
            putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
        }
    }

    /** Older Gemini generateContent endpoints reject JSON Schema keywords like additionalProperties. */
    private fun stripUnsupportedSchemaKeywords(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.filterKeys { it != "additionalProperties" }.mapValues { (_, v) ->
            stripUnsupportedSchemaKeywords(v)
        })
        is JsonArray -> JsonArray(element.map(::stripUnsupportedSchemaKeywords))
        else -> element
    }

    private fun collectToolNamesById(messages: List<ChatMessage>): Map<String, String> = buildMap {
        messages.forEach { msg ->
            msg.toolCalls.orEmpty().forEach { tc ->
                if (tc.id.isNotBlank() && tc.name.isNotBlank()) put(tc.id, tc.name)
            }
        }
    }

    private fun parseJsonObjectOrWrap(raw: String): JsonObject =
        runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: buildJsonObject { put("raw", raw) }

    private fun ChatMessage.imageList(): List<String> =
        imageBase64List.ifEmpty { listOfNotNull(imageBase64) }

    private fun detectMimeType(base64: String): String = when {
        base64.startsWith("iVBOR") -> "image/png"
        base64.startsWith("/9j/") -> "image/jpeg"
        base64.startsWith("UklGR") -> "image/webp"
        else -> "image/jpeg"
    }
}
