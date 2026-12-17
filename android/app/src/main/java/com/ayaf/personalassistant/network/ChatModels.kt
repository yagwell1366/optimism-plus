package com.ayaf.personalassistant.network

import org.json.JSONObject

data class ChatMessage(val role: String, val content: String)

data class ToolCall(
    val toolCallId: String,
    val name: String,
    val arguments: JSONObject
)

data class AgentResult(
    val type: String,
    val text: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
    val errorMessage: String = "",
    val assistantMessage: String = "",
    val nextWakeSeconds: Int? = null,
    val systemPrompt: String = "",
    val conversationSummary: String = "",
    val summarizedCount: Int = 0
)

data class ReasoningCapabilities(
    val supported: Boolean,
    val mandatory: Boolean,
    val supportedEfforts: List<String> = emptyList(),
    val defaultEffort: String? = null,
    val defaultEnabled: Boolean? = null
)

data class ProviderModel(
    val id: String,
    val name: String,
    val supportsText: Boolean,
    val supportsImages: Boolean,
    val reasoning: ReasoningCapabilities? = null
)

data class StreamChunk(
    val isContent: Boolean,
    val text: String = "",
    val result: AgentResult? = null
)
