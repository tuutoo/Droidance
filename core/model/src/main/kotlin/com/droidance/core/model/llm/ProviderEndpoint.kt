// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.model.llm

import com.droidance.core.model.llm.session.ModelTransport

/** A Provider address is either an API root or a complete endpoint of either protocol. */
object ProviderEndpoint {
    fun resolve(baseUrl: String, transport: ModelTransport): String = apiRoot(baseUrl) + transport.path

    fun resolveGeminiGenerateContent(baseUrl: String, model: String): String {
        val cleanModel = model.trim().removePrefix("models/")
        return "${apiRoot(baseUrl)}/models/$cleanModel:streamGenerateContent?alt=sse"
    }

    fun resolveGeminiInteractions(baseUrl: String): String = "${apiRoot(baseUrl)}/interactions"

    fun apiRoot(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        val suffix = KNOWN_SUFFIXES.firstOrNull { trimmed.endsWith(it) } ?: return trimmed
        return trimmed.removeSuffix(suffix)
    }

    private val KNOWN_SUFFIXES = listOf(
        "/responses",
        "/chat/completions",
        "/interactions",
        "/messages"
    )

    private val ModelTransport.path: String
        get() = when (this) {
            ModelTransport.OPENAI_RESPONSES -> "/responses"
            ModelTransport.GENERIC_CHAT_COMPLETIONS -> "/chat/completions"
            ModelTransport.GEMINI_NATIVE -> "/interactions"
            ModelTransport.ANTHROPIC_MESSAGES -> "/messages"
        }
}
