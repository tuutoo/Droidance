// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.model.llm

import com.droidance.core.model.llm.models.ChatMessage
import com.droidance.core.model.llm.models.LLMStreamEvent
import com.droidance.core.model.llm.models.ReasoningEffort
import com.droidance.core.model.llm.models.Role
import com.droidance.core.model.llm.models.ToolDefinition
import com.droidance.core.model.llm.models.toJsonSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Native Anthropic Messages API (`/v1/messages`) protocol supporting Claude 3.5 / 3.7 / 4 / 5.x,
 * ephemeral prompt caching, streaming tool use, and extended thinking budget control.
 */
object AnthropicMessagesProtocol {
    const val ANTHROPIC_VERSION = "2023-06-01"
    private const val DEFAULT_MAX_TOKENS = 8192
    private const val SYNTHETIC_TOOL_CALL_PREFIX = "auto_observe_"

    data class StreamState(
        var returnedModel: String? = null,
        var inputTokens: Int? = null,
        var outputTokens: Int? = null,
        var cacheReadTokens: Int? = null,
        var cacheCreationTokens: Int? = null,
        var stopReason: String? = null,
        var messageStopped: Boolean = false,
        private var nextToolIndex: Int = 0,
        private val toolIndexByBlockIndex: MutableMap<Int, Int> = mutableMapOf()
    ) {
        fun registerToolBlock(blockIndex: Int): Int {
            val toolIdx = nextToolIndex++
            toolIndexByBlockIndex[blockIndex] = toolIdx
            return toolIdx
        }

        fun toolIndexForBlock(blockIndex: Int): Int? = toolIndexByBlockIndex[blockIndex]
    }

    fun buildRequest(
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolDefinition>,
        systemPrompt: String?,
        supportsVision: Boolean,
        maxOutputTokens: Int?,
        reasoningEffort: ReasoningEffort,
        forceDefaultReasoning: Boolean,
        requireToolCall: Boolean = false
    ): JsonObject {
        val thinkingBudget = if (forceDefaultReasoning) null else thinkingBudgetTokens(reasoningEffort)
        val requestedMax = maxOutputTokens?.takeIf { it > 0 } ?: DEFAULT_MAX_TOKENS
        val effectiveMax = if (thinkingBudget != null && requestedMax <= thinkingBudget) {
            thinkingBudget + 2048
        } else {
            requestedMax
        }

        return buildJsonObject {
            put("model", model)
            put("max_tokens", effectiveMax)
            put("stream", true)
            systemPrompt?.takeIf(String::isNotBlank)?.let { prompt ->
                putJsonArray("system") {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", prompt)
                        putJsonObject("cache_control") { put("type", "ephemeral") }
                    })
                }
            }
            put("messages", buildMessages(messages, supportsVision))
            if (tools.isNotEmpty()) {
                putJsonArray("tools") {
                    tools.forEachIndexed { idx, tool ->
                        add(buildJsonObject {
                            put("name", tool.name)
                            put("description", tool.description)
                            putJsonObject("input_schema") {
                                put("type", "object")
                                putJsonObject("properties") {
                                    tool.parameters.forEach { (name, param) ->
                                        put(name, param.toJsonSchema())
                                    }
                                }
                                val required = tool.parameters.filter { it.value.required }.keys
                                if (required.isNotEmpty()) {
                                    putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
                                }
                            }
                            if (idx == tools.lastIndex) {
                                putJsonObject("cache_control") { put("type", "ephemeral") }
                            }
                        })
                    }
                }
                // Anthropic rejects forced tool_choice when extended thinking is enabled.
                if (requireToolCall && thinkingBudget == null) {
                    putJsonObject("tool_choice") { put("type", "any") }
                }
            }
            thinkingBudget?.let { budget ->
                putJsonObject("thinking") {
                    put("type", "enabled")
                    put("budget_tokens", budget)
                }
            }
        }
    }

    private fun buildMessages(messages: List<ChatMessage>, supportsVision: Boolean): JsonArray {
        val projected = ProviderMessageProjection.forOpenAiCompatible(messages)
        val turns = mutableListOf<Triple<String, MutableList<JsonObject>, Boolean>>()

        fun appendTurn(role: String, blocks: List<JsonObject>, cacheable: Boolean) {
            if (blocks.isEmpty()) return
            val last = turns.lastOrNull()
            if (last != null && last.first == role) {
                last.second.addAll(blocks)
                turns[turns.lastIndex] = Triple(last.first, last.second, last.third && cacheable)
            } else {
                turns += Triple(role, blocks.toMutableList(), cacheable)
            }
        }

        projected.forEach { msg ->
            when (msg.role) {
                Role.ASSISTANT -> {
                    val blocks = mutableListOf<JsonObject>()
                    if (msg.content.isNotBlank()) {
                        blocks += buildJsonObject {
                            put("type", "text")
                            put("text", msg.content)
                        }
                    }
                    msg.toolCalls.orEmpty().forEach { tc ->
                        blocks += buildJsonObject {
                            put("type", "tool_use")
                            put("id", tc.id)
                            put("name", tc.name)
                            put("input", parseJsonObjectOrWrap(tc.arguments))
                        }
                    }
                    appendTurn("assistant", blocks, msg.cacheablePrefix)
                }
                Role.TOOL -> {
                    val callId = msg.toolCallId?.takeIf(String::isNotBlank)
                    val block = if (callId != null && !callId.startsWith(SYNTHETIC_TOOL_CALL_PREFIX)) {
                        buildJsonObject {
                            put("type", "tool_result")
                            put("tool_use_id", callId)
                            put("content", msg.content)
                        }
                    } else if (msg.content.isNotBlank()) {
                        buildJsonObject {
                            put("type", "text")
                            put("text", msg.content)
                        }
                    } else null
                    block?.let { appendTurn("user", listOf(it), msg.cacheablePrefix) }
                }
                else -> {
                    val blocks = mutableListOf<JsonObject>()
                    if (msg.content.isNotBlank()) {
                        blocks += buildJsonObject {
                            put("type", "text")
                            put("text", msg.content)
                        }
                    }
                    if (supportsVision) {
                        val images = msg.imageBase64List.ifEmpty { listOfNotNull(msg.imageBase64) }
                        images.forEach { base64 ->
                            blocks += buildJsonObject {
                                put("type", "image")
                                putJsonObject("source") {
                                    put("type", "base64")
                                    put("media_type", detectMimeType(base64))
                                    put("data", base64)
                                }
                            }
                        }
                    }
                    appendTurn("user", blocks, msg.cacheablePrefix)
                }
            }
        }

        val cacheBoundaryIndex = turns.indexOfLast { it.third && it.second.isNotEmpty() }
        return buildJsonArray {
            turns.forEachIndexed { idx, (role, blocks, _) ->
                val finalBlocks = if (idx == cacheBoundaryIndex) {
                    blocks.mapIndexed { bIdx, block ->
                        if (bIdx == blocks.lastIndex) {
                            JsonObject(block + ("cache_control" to buildJsonObject { put("type", "ephemeral") }))
                        } else block
                    }
                } else blocks
                add(buildJsonObject {
                    put("role", role)
                    put("content", JsonArray(finalBlocks))
                })
            }
        }
    }

    fun parseEvent(json: JsonObject, state: StreamState): List<LLMStreamEvent> {
        return when (json["type"]?.jsonPrimitive?.contentOrNull) {
            "message_start" -> {
                val message = json["message"] as? JsonObject
                state.returnedModel = message?.get("model")?.jsonPrimitive?.contentOrNull
                val usage = message?.get("usage") as? JsonObject
                state.inputTokens = usage?.get("input_tokens")?.jsonPrimitive?.intOrNull
                state.cacheReadTokens = usage?.get("cache_read_input_tokens")?.jsonPrimitive?.intOrNull
                state.cacheCreationTokens = usage?.get("cache_creation_input_tokens")?.jsonPrimitive?.intOrNull
                val totalInput = listOfNotNull(state.inputTokens, state.cacheReadTokens, state.cacheCreationTokens)
                    .takeIf { it.isNotEmpty() }?.sum()
                listOf(LLMStreamEvent.ResponseMetadata(
                    returnedModel = state.returnedModel,
                    inputTokens = totalInput,
                    outputTokens = null,
                    cachedInputTokens = state.cacheReadTokens,
                    cacheWriteTokens = state.cacheCreationTokens
                ))
            }
            "content_block_start" -> {
                val blockIndex = json["index"]?.jsonPrimitive?.intOrNull ?: return emptyList()
                val block = json["content_block"] as? JsonObject ?: return emptyList()
                when (block["type"]?.jsonPrimitive?.contentOrNull) {
                    "tool_use" -> {
                        val id = block["id"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
                        val name = block["name"]?.jsonPrimitive?.contentOrNull ?: return emptyList()
                        val toolIdx = state.registerToolBlock(blockIndex)
                        listOf(LLMStreamEvent.ToolCallChunk(index = toolIdx, id = id, name = name, arguments = ""))
                    }
                    "text" -> block["text"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf(String::isNotEmpty)
                        ?.let { listOf(LLMStreamEvent.Content(it)) }
                        .orEmpty()
                    "thinking" -> block["thinking"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf(String::isNotEmpty)
                        ?.let { listOf(LLMStreamEvent.ReasoningChunk(it)) }
                        .orEmpty()
                    else -> emptyList()
                }
            }
            "content_block_delta" -> {
                val blockIndex = json["index"]?.jsonPrimitive?.intOrNull ?: return emptyList()
                val delta = json["delta"] as? JsonObject ?: return emptyList()
                when (delta["type"]?.jsonPrimitive?.contentOrNull) {
                    "text_delta" -> delta["text"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf(String::isNotEmpty)
                        ?.let { listOf(LLMStreamEvent.Content(it)) }
                        .orEmpty()
                    "thinking_delta" -> delta["thinking"]?.jsonPrimitive?.contentOrNull
                        ?.takeIf(String::isNotEmpty)
                        ?.let { listOf(LLMStreamEvent.ReasoningChunk(it)) }
                        .orEmpty()
                    "input_json_delta" -> {
                        val toolIdx = state.toolIndexForBlock(blockIndex) ?: return emptyList()
                        val partial = delta["partial_json"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (partial.isEmpty()) emptyList()
                        else listOf(LLMStreamEvent.ToolCallChunk(index = toolIdx, arguments = partial))
                    }
                    else -> emptyList()
                }
            }
            "message_delta" -> {
                val delta = json["delta"] as? JsonObject
                delta?.get("stop_reason")?.jsonPrimitive?.contentOrNull?.let { state.stopReason = it }
                val usage = json["usage"] as? JsonObject
                usage?.get("output_tokens")?.jsonPrimitive?.intOrNull?.let { state.outputTokens = it }
                val totalInput = listOfNotNull(state.inputTokens, state.cacheReadTokens, state.cacheCreationTokens)
                    .takeIf { it.isNotEmpty() }?.sum()
                listOf(LLMStreamEvent.ResponseMetadata(
                    returnedModel = state.returnedModel,
                    inputTokens = totalInput,
                    outputTokens = state.outputTokens,
                    cachedInputTokens = state.cacheReadTokens,
                    finishReason = state.stopReason,
                    cacheWriteTokens = state.cacheCreationTokens
                ))
            }
            "message_stop" -> {
                state.messageStopped = true
                emptyList()
            }
            "error" -> {
                throw ProviderHttpException.fromResponse(400, "Anthropic", json.toString())
            }
            else -> emptyList()
        }
    }

    /** NONE / DEFAULT omits thinking so older Claude 3.5 models never reject and newer models run fast. */
    private fun thinkingBudgetTokens(effort: ReasoningEffort): Int? = when (effort) {
        ReasoningEffort.DEFAULT, ReasoningEffort.NONE -> null
        ReasoningEffort.MINIMAL, ReasoningEffort.LOW -> 1024
        ReasoningEffort.MEDIUM -> 4096
        ReasoningEffort.HIGH -> 10240
        ReasoningEffort.XHIGH, ReasoningEffort.MAX -> 16384
    }

    private fun parseJsonObjectOrWrap(raw: String): JsonObject =
        runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: buildJsonObject { put("raw", raw) }

    private fun detectMimeType(base64: String): String = when {
        base64.startsWith("iVBOR") -> "image/png"
        base64.startsWith("/9j/") -> "image/jpeg"
        base64.startsWith("UklGR") -> "image/webp"
        else -> "image/jpeg"
    }
}
