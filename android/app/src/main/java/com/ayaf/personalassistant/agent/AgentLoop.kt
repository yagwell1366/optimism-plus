package com.ayaf.personalassistant.agent

import com.ayaf.personalassistant.data.chat.ChatSessionManager
import com.ayaf.personalassistant.data.goals.TaskStateStore
import com.ayaf.personalassistant.network.AgentResult
import com.ayaf.personalassistant.network.AssistantClient
import com.ayaf.personalassistant.network.ChatMessage
import com.ayaf.personalassistant.network.ProviderKey
import com.ayaf.personalassistant.network.ReasoningConfig
import com.ayaf.personalassistant.persona.IdentityStore
import org.json.JSONArray
import org.json.JSONObject

internal fun getConversationSummary(context: android.content.Context, sessionId: String): String {
    val prefs = context.getSharedPreferences("conversation_summaries", android.content.Context.MODE_PRIVATE)
    return prefs.getString("summary_$sessionId", "") ?: ""
}

internal fun setConversationSummary(context: android.content.Context, sessionId: String, summary: String) {
    val prefs = context.getSharedPreferences("conversation_summaries", android.content.Context.MODE_PRIVATE)
    prefs.edit().putString("summary_$sessionId", summary).apply()
}

internal fun getSummarizedCount(context: android.content.Context, sessionId: String): Int {
    val prefs = context.getSharedPreferences("conversation_summaries", android.content.Context.MODE_PRIVATE)
    return prefs.getInt("count_$sessionId", 0)
}

internal fun setSummarizedCount(context: android.content.Context, sessionId: String, count: Int) {
    val prefs = context.getSharedPreferences("conversation_summaries", android.content.Context.MODE_PRIVATE)
    prefs.edit().putInt("count_$sessionId", count).apply()
}

internal fun getStableSessionId(context: android.content.Context): String {
    val raw = ChatSessionManager.getActiveSessionId(context)
    if (!raw.isNullOrBlank()) return raw
    val newId = java.util.UUID.randomUUID().toString()
    ChatSessionManager.setActiveSessionId(context, newId)
    return newId
}

fun runAgentLoop(
    context: android.content.Context,
    userMessage: String,
    apiKey: ProviderKey,
    history: List<ChatMessage>,
    model: String,
    imageIds: List<String> = emptyList(),
    mdContent: String? = null,
    mdName: String? = null,
    mode: String = "default"
): String {
    val prefs = context.getSharedPreferences("app_settings", android.content.Context.MODE_PRIVATE)
    val reasoningEffort = ReasoningConfig.saved(prefs)
    val perception = buildPerception(context)
    val identity = IdentityStore.get(context)
    val activeGoals = TaskStateStore.getActiveGoalsJson(context).toString()
    val sessionId = getStableSessionId(context)
    var cachedSystemPrompt = ""
    var conversationSummary = getConversationSummary(context, sessionId)
    var summarizedCount = getSummarizedCount(context, sessionId)
    var result = AssistantClient.processMessage(
        userMessage = userMessage,
        apiKey = apiKey,
        conversationHistory = history,
        toolResults = "",
        model = model,
        assistantMessage = "",
        imageIds = imageIds,
        perception = perception,
        mdContent = mdContent ?: "",
        mdName = mdName ?: "",
        customSystemPrompt = identity,
        activeGoals = activeGoals,
        sessionId = sessionId,
        reasoningEffort = reasoningEffort,
        conversationSummary = conversationSummary,
        summarizedCount = summarizedCount,
        mode = mode
    )
    var iterations = 0
    var newSessionCreated = false
    val accumulatedToolMessages = JSONArray()
    var prevAssistantMsg = ""
    var prevToolResults = ""

    if (result.systemPrompt.isNotEmpty()) {
        cachedSystemPrompt = result.systemPrompt
    }
    if (result.conversationSummary.isNotEmpty()) {
        conversationSummary = result.conversationSummary
        setConversationSummary(context, sessionId, conversationSummary)
    }
    if (result.summarizedCount > 0) {
        summarizedCount = result.summarizedCount
        setSummarizedCount(context, sessionId, summarizedCount)
    }

    while (result.type == "tool_calls" && iterations < 15) {
        val toolResults = try {
            AssistantClient.executeToolCalls(context, result.toolCalls)
        } catch (e: Exception) {
            return "I tried to execute an action but it failed: ${e.message}"
        }

        try {
            val resultsArr = JSONArray(toolResults)
            for (i in 0 until resultsArr.length()) {
                val content = resultsArr.getJSONObject(i).optJSONObject("content")
                if (content != null && content.has("new_session_id")) {
                    newSessionCreated = true
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("AgentLoop", "Failed to parse tool results for new_session_id", e)
        }

        if (prevAssistantMsg.isNotBlank()) {
            try { accumulatedToolMessages.put(JSONObject(prevAssistantMsg)) } catch (_: Exception) {}
            try {
                val prevResults = JSONArray(prevToolResults)
                for (i in 0 until prevResults.length()) {
                    val r = prevResults.getJSONObject(i)
                    accumulatedToolMessages.put(JSONObject().apply {
                        put("role", "tool")
                        put("tool_call_id", r.getString("tool_call_id"))
                        put("content", r.optJSONObject("content")?.toString() ?: r.optString("content", ""))
                    })
                }
            } catch (_: Exception) {}
        }
        prevAssistantMsg = result.assistantMessage
        prevToolResults = toolResults

        val currentActiveGoals = if (cachedSystemPrompt.isEmpty()) {
            TaskStateStore.getActiveGoalsJson(context).toString()
        } else ""
        result = AssistantClient.processMessage(
            userMessage = userMessage,
            apiKey = apiKey,
            conversationHistory = history,
            toolResults = toolResults,
            model = model,
            assistantMessage = result.assistantMessage,
            imageIds = imageIds,
            perception = perception,
            mdContent = mdContent ?: "",
            mdName = mdName ?: "",
            customSystemPrompt = identity,
            activeGoals = currentActiveGoals,
            previousToolMessages = accumulatedToolMessages.toString(),
            cachedSystemPrompt = cachedSystemPrompt,
            sessionId = sessionId,
            reasoningEffort = reasoningEffort,
            conversationSummary = conversationSummary,
            summarizedCount = summarizedCount,
            mode = mode
        )
        iterations++
        if (result.systemPrompt.isNotEmpty() && cachedSystemPrompt.isEmpty()) {
            cachedSystemPrompt = result.systemPrompt
        }
        if (result.conversationSummary.isNotEmpty()) {
            conversationSummary = result.conversationSummary
            setConversationSummary(context, sessionId, conversationSummary)
        }
        if (result.summarizedCount > 0) {
            summarizedCount = result.summarizedCount
            setSummarizedCount(context, sessionId, summarizedCount)
        }
    }

    if (result.type == "tool_calls") {
        android.util.Log.w("AgentLoop", "Exited loop with tool_calls after $iterations iterations — calls: ${result.toolCalls.map { it.name }}")
    }

    val responseText = when (result.type) {
        "response" -> result.text
        "empty" -> "I didn't get a response back — try sending that again."
        "error" -> "Something went wrong: ${result.errorMessage}"
        else -> "I wasn't able to complete that request."
    }

    return if (newSessionCreated) "[NEW_SESSION]$responseText" else responseText
}

data class AgentLoopResult(
    val text: String,
    val nextWakeSeconds: Int? = null,
)

suspend fun runAgentLoopStream(
    context: android.content.Context,
    userMessage: String,
    apiKey: ProviderKey,
    history: List<ChatMessage>,
    model: String,
    imageIds: List<String> = emptyList(),
    mdContent: String? = null,
    mdName: String? = null,
    onChunk: (String) -> Unit,
    onStatus: (String) -> Unit = {},
    mode: String = "default"
): AgentLoopResult {
    val prefs = context.getSharedPreferences("app_settings", android.content.Context.MODE_PRIVATE)
    val reasoningEffort = ReasoningConfig.saved(prefs)
    val perception = buildPerception(context)
    val identity = IdentityStore.get(context)
    var newSessionCreated = false
    var iterations = 0
    var consecutiveDuplicates = 0
    var lastToolSignature = ""
    var consecutiveNameDuplicates = 0
    var lastToolNameKey = ""

    var result: AgentResult? = null
    var assistantMsg = ""
    var toolResults = ""
    var textLenBeforeIteration = 0
    var totalTextLen = 0

    val accumulatedToolMessages = JSONArray()
    var prevAssistantMsg = ""
    var prevToolResults = ""

    var emptyRetryCount = 0
    var cachedSystemPrompt = ""
    val sessionId = getStableSessionId(context)
    var conversationSummary = getConversationSummary(context, sessionId)
    var summarizedCount = getSummarizedCount(context, sessionId)

    while (iterations < 15) {
        val currentActiveGoals = if (cachedSystemPrompt.isEmpty()) {
            TaskStateStore.getActiveGoalsJson(context).toString()
        } else ""

        val sequence = AssistantClient.processMessageStream(
            userMessage = userMessage,
            apiKey = apiKey,
            conversationHistory = history,
            toolResults = toolResults,
            model = model,
            assistantMessage = assistantMsg,
            imageIds = imageIds,
            perception = perception,
            mdContent = mdContent ?: "",
            mdName = mdName ?: "",
            customSystemPrompt = identity,
            activeGoals = currentActiveGoals,
            previousToolMessages = accumulatedToolMessages.toString(),
            cachedSystemPrompt = cachedSystemPrompt,
            sessionId = sessionId,
            reasoningEffort = reasoningEffort,
            conversationSummary = conversationSummary,
            summarizedCount = summarizedCount,
            mode = mode
        )

        var lastResult: AgentResult? = null

        for (chunk in sequence) {
            if (chunk.isContent) {
                onChunk(chunk.text)
                totalTextLen += chunk.text.length
            } else {
                lastResult = chunk.result
            }
        }

        result = lastResult
        if (result == null) {
            result = AgentResult(type = "error", errorMessage = "No response from stream")
            break
        }

        if (result.systemPrompt.isNotEmpty() && cachedSystemPrompt.isEmpty()) {
            cachedSystemPrompt = result.systemPrompt
        }
        if (result.conversationSummary.isNotEmpty()) {
            conversationSummary = result.conversationSummary
            setConversationSummary(context, sessionId, conversationSummary)
        }
        if (result.summarizedCount > 0) {
            summarizedCount = result.summarizedCount
            setSummarizedCount(context, sessionId, summarizedCount)
        }

        if (result.type == "empty" && emptyRetryCount < 1) {
            emptyRetryCount++
            android.util.Log.w("AgentLoopStream", "Empty/reasoning-only response, retrying with nudge")
            toolResults = ""
            assistantMsg = ""
            iterations++
            continue
        }

        if (result.type == "tool_calls" && iterations < 15) {
            val toolNames = result.toolCalls.map { it.name }
            val toolSignature = result.toolCalls.joinToString(",") { "${it.name}:${it.arguments}" }
            val toolNameKey = toolNames.sorted().joinToString(",")

            if (toolSignature == lastToolSignature) {
                consecutiveDuplicates++
                if (consecutiveDuplicates >= 3) {
                    android.util.Log.w("AgentLoopStream", "Breaking: same tools called $consecutiveDuplicates times in a row")
                    onStatus("\n⚠️ Stuck in a loop — stopping.\n")
                    break
                }
            } else {
                consecutiveDuplicates = 0
            }
            lastToolSignature = toolSignature

            if (toolNameKey == lastToolNameKey) {
                consecutiveNameDuplicates++
                if (consecutiveNameDuplicates >= 5) {
                    android.util.Log.w("AgentLoopStream", "Breaking: same tool names called $consecutiveNameDuplicates times (varying args)")
                    onStatus("\n⚠️ Stuck on the same tools — stopping.\n")
                    break
                }
            } else {
                consecutiveNameDuplicates = 0
            }
            lastToolNameKey = toolNameKey

            if (totalTextLen == textLenBeforeIteration) {
                val narration = narrateTools(toolNames)
                onChunk(narration)
                totalTextLen += narration.length
            }
            textLenBeforeIteration = totalTextLen

            onStatus("\n⚡ Executing: ${toolNames.joinToString(", ")}...\n")

            val executedResults = try {
                AssistantClient.executeToolCalls(context, result.toolCalls)
            } catch (e: Exception) {
                android.util.Log.e("AgentLoopStream", "Tool execution failed", e)
                onStatus("\n⚠️ Tool execution failed: ${e.message}\n")
                return AgentLoopResult(text = "I tried to execute an action but it failed: ${e.message}")
            }

            try {
                val resultsArr = JSONArray(executedResults)
                var success = 0
                var errors = 0
                for (i in 0 until resultsArr.length()) {
                    val content = resultsArr.getJSONObject(i).optJSONObject("content")
                    if (content != null && content.has("new_session_id")) {
                        newSessionCreated = true
                    }
                    if (content != null && content.has("error")) errors++ else success++
                }
                if (errors > 0) {
                    onStatus("\n⚠️ $success succeeded, $errors failed. Retrying...\n")
                }
            } catch (e: Exception) {
                android.util.Log.w("AgentLoopStream", "Failed to parse tool results for new_session_id", e)
            }

            if (prevAssistantMsg.isNotBlank()) {
                try { accumulatedToolMessages.put(JSONObject(prevAssistantMsg)) } catch (_: Exception) {}
                try {
                    val prevResults = JSONArray(prevToolResults)
                    for (i in 0 until prevResults.length()) {
                        val r = prevResults.getJSONObject(i)
                        accumulatedToolMessages.put(JSONObject().apply {
                            put("role", "tool")
                            put("tool_call_id", r.getString("tool_call_id"))
                            put("content", r.optJSONObject("content")?.toString() ?: r.optString("content", ""))
                        })
                    }
                } catch (_: Exception) {}
            }
            prevAssistantMsg = result.assistantMessage
            prevToolResults = executedResults

            toolResults = executedResults
            assistantMsg = result.assistantMessage
            iterations++
        } else {
            break
        }
    }

    if (result?.type == "tool_calls") {
        android.util.Log.w("AgentLoopStream", "Exited loop with tool_calls after $iterations iterations — calls: ${result.toolCalls.map { it.name }}")
    }

    // Chat can touch several goals. Their individual task timings drive the scheduler.
    val responseText = when (result?.type) {
        "response" -> result.text
        "empty" -> "I'm here, but I didn't catch that. Could you say that again?"
        "error" -> "Something went wrong: ${result.errorMessage}"
        else -> "I wasn't able to complete that request."
    }

    val nextWake = result?.nextWakeSeconds
    return AgentLoopResult(
        text = if (newSessionCreated) "[NEW_SESSION]$responseText" else responseText,
        nextWakeSeconds = nextWake,
    )
}

internal fun narrateTools(toolNames: List<String>): String {
    val descriptions = mapOf(
        "recall" to "Let me check memory",
        "browse" to "Looking through what I know",
        "remember" to "Saving that to memory",
        "revise" to "Updating that memory",
        "delete" to "Cleaning up duplicate memory",
        "get_current_time" to "Let me check the time",
        "create_goal" to "Creating a goal for that",
        "add_task" to "Adding tasks",
        "manage_dependency" to "Setting up task dependencies",
        "complete_task" to "Marking a task done",
        "get_goal_state" to "Checking your goal progress",
        "manage_goal" to "Closing out that goal",
        "stop_autonomous" to "Stopping the autonomous loop",
    )
    val narrations = toolNames.map { descriptions[it] ?: "Working on $it" }.distinct()
    return narrations.joinToString(". ") + ". "
}
