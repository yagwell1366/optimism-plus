package com.ayaf.personalassistant.agent

import com.ayaf.personalassistant.data.chat.ChatSessionManager
import com.ayaf.personalassistant.data.goals.TaskStateStore
import com.ayaf.personalassistant.network.AgentResult
import com.ayaf.personalassistant.network.AssistantClient
import com.ayaf.personalassistant.network.ChatMessage
import com.ayaf.personalassistant.network.ProviderKey
import com.ayaf.personalassistant.persona.IdentityStore
import com.ayaf.personalassistant.ui.chat.ChatBubble
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class AutonomousTickResult(
    val message: String,
    val nextWakeSeconds: Int,
    val success: Boolean,
    val error: String = ""
)

suspend fun runAutonomousTick(
    context: android.content.Context,
    taskState: String,
    apiKey: ProviderKey,
    model: String,
    userResponse: String = "",
    sessionId: String,
    onChunk: (String) -> Unit,
    onStatus: (String) -> Unit = {},
    onMessage: (String) -> Boolean
): AutonomousTickResult {
    val prefs = context.getSharedPreferences("app_settings", android.content.Context.MODE_PRIVATE)
    val identity = IdentityStore.get(context)
    var iterations = 0
    var consecutiveDuplicates = 0
    var lastToolSignature = ""
    var toolResults = ""
    var assistantMsg = ""
    var textBeforeIteration = 0
    val accumulatedToolMessages = JSONArray()
    var prevAssistantMsg = ""
    var prevToolResults = ""

    val chatSessionId = sessionId.takeIf { it.isNotBlank() }
    val sessionMessages = if (chatSessionId != null) {
        withContext(Dispatchers.IO) {
            ChatSessionManager.getSession(context, chatSessionId)
        }?.messages ?: emptyList()
    } else emptyList()
    val conversationHistory = sessionMessages.takeLast(25).map { ChatMessage(it.role, it.content) }

    val recentAssistantMsgs = sessionMessages.takeLast(25).filter { it.role == "assistant" }
    val lastOutreachMs = prefs.getLong("last_outreach_time", 0L)
    val minsSinceOutreach = if (lastOutreachMs > 0) {
        ((System.currentTimeMillis() - lastOutreachMs) / 60000).toInt()
    } else -1
    val outreachInfo = buildString {
        if (recentAssistantMsgs.isNotEmpty()) {
            append("\n═══ OUTREACH AWARENESS ═══\n")
            append("You have sent ${recentAssistantMsgs.size} message(s) in recent conversation history. ")
            append("Don't repeat yourself — if you already asked about something, don't ask again.\n")
        }
        if (minsSinceOutreach >= 0) {
            append("═══ LAST OUTREACH ═══\n")
            append("You last reached out to the user ${minsSinceOutreach} minute(s) ago.")
            if (minsSinceOutreach < 10) {
                append(" That was very recent. Unless something urgent changed, STAY SILENT — the user just heard from you.")
            } else if (minsSinceOutreach < 20) {
                append(" That was recent. Only reach out if there's a good reason.")
            } else {
                append(" That was a while ago — reasonable to check in if there's something to say.")
            }
            append("\n")
        }
    }
    val perception = buildPerception(context) + outreachInfo

    val conversationSummary = if (chatSessionId != null) getConversationSummary(context, chatSessionId) else ""
    val summarizedCount = if (chatSessionId != null) getSummarizedCount(context, chatSessionId) else 0

    val scheduled = userResponse.isBlank()
    val goalId = JSONObject(taskState).optJSONObject("goal")?.optString("id").orEmpty()
    while (iterations < if (scheduled) 1 else 6) {
        val activeGoals = if (scheduled) "" else TaskStateStore.getActiveGoalsJson(context).toString()
        val currentState = if (iterations == 0 || goalId.isEmpty()) taskState else {
            TaskStateStore.getFullState(context, goalId).toString()
        }

        var lastResult: AgentResult? = null
        val streamedText = StringBuilder()

        val sequence = AssistantClient.processAutonomousTickStream(
            taskState = currentState,
            apiKey = apiKey,
            conversationHistory = conversationHistory,
            model = model,
            userResponse = userResponse,
            perception = perception,
            customSystemPrompt = identity,
            toolResults = toolResults,
            assistantMessage = assistantMsg,
            activeGoals = activeGoals,
            previousToolMessages = accumulatedToolMessages.toString(),
            sessionId = sessionId,
            conversationSummary = conversationSummary,
            summarizedCount = summarizedCount
        )

        for (chunk in sequence) {
            if (chunk.isContent) {
                streamedText.append(chunk.text)
                onChunk(chunk.text)
            } else {
                lastResult = chunk.result
            }
        }

        val result = lastResult ?: AgentResult(
            type = "error",
            errorMessage = "No response from stream",
            nextWakeSeconds = 60
        )

        if (result.conversationSummary.isNotEmpty() && chatSessionId != null) {
            setConversationSummary(context, chatSessionId, result.conversationSummary)
        }
        if (result.summarizedCount > 0 && chatSessionId != null) {
            setSummarizedCount(context, chatSessionId, result.summarizedCount)
        }

        if (result.type == "tool_calls" && !scheduled) {
            val toolNames = result.toolCalls.map { it.name }
            val toolSignature = result.toolCalls.joinToString(",") { "${it.name}:${it.arguments}" }

            if (toolSignature == lastToolSignature) {
                consecutiveDuplicates++
                if (consecutiveDuplicates >= 3) {
                    android.util.Log.w("AutoTick", "Breaking: same tools called $consecutiveDuplicates times in a row")
                    break
                }
            } else {
                consecutiveDuplicates = 0
            }
            lastToolSignature = toolSignature

            val currentTextLen = streamedText.length
            if (currentTextLen == textBeforeIteration) {
                val narration = narrateTools(toolNames)
                onChunk(narration)
            }
            textBeforeIteration = streamedText.length

            onStatus("\n⚡ Executing: ${toolNames.joinToString(", ")}...\n")

            val executedResults = try {
                AssistantClient.executeToolCalls(context, result.toolCalls)
            } catch (e: Exception) {
                android.util.Log.e("AutoTick", "Tool execution failed", e)
                onStatus("\n⚠️ Tool execution failed: ${e.message}\n")
                return AutonomousTickResult(
                    message = "Tool execution failed: ${e.message}",
                    nextWakeSeconds = 60,
                    success = false,
                    error = e.message ?: "Unknown error"
                )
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
        } else if (result.type == "response") {
            val message = result.text.trim()
            if (message.isNotEmpty() && !onMessage(message)) {
                return AutonomousTickResult("", 900, false, "Check-in superseded")
            }
            saveAutonomousMessagesToSession(context, chatSessionId, userResponse, message)
            return AutonomousTickResult(
                message = message,
                nextWakeSeconds = result.nextWakeSeconds?.takeIf { it > 0 }?.coerceIn(60, 604800) ?: 1800,
                success = true
            )
        } else if (result.type == "empty") {
            return AutonomousTickResult(
                message = "",
                nextWakeSeconds = if (result.nextWakeSeconds != null && result.nextWakeSeconds > 0) result.nextWakeSeconds else 300,
                success = true
            )
        } else {
            return AutonomousTickResult(
                message = result.errorMessage,
                nextWakeSeconds = if (result.nextWakeSeconds != null && result.nextWakeSeconds > 0) result.nextWakeSeconds else 60,
                success = false,
                error = result.errorMessage
            )
        }
    }

    return AutonomousTickResult(
        message = "Max iterations reached",
        nextWakeSeconds = 300,
        success = false,
        error = "Max iterations reached"
    )
}

data class HeartbeatResult(
    val shouldTick: Boolean = false,
    val success: Boolean = true,
    val error: String = ""
)

suspend fun runHeartbeat(
    context: android.content.Context,
    apiKey: ProviderKey,
    model: String,
    goalId: String
): HeartbeatResult {
    val prefs = context.getSharedPreferences("app_settings", android.content.Context.MODE_PRIVATE)
    val identity = IdentityStore.get(context)

    val sessionId = ChatSessionManager.getActiveSessionId(context)
    val sessionMessages = if (sessionId != null) {
        withContext(Dispatchers.IO) {
            ChatSessionManager.getSession(context, sessionId)
        }?.messages ?: emptyList()
    } else emptyList()
    val conversationHistory = sessionMessages.takeLast(25).map { ChatMessage(it.role, it.content) }

    val recentAssistantMsgs = sessionMessages.takeLast(25).filter { it.role == "assistant" }
    val lastOutreachMs = prefs.getLong("last_outreach_time", 0L)
    val minsSinceOutreach = if (lastOutreachMs > 0) {
        ((System.currentTimeMillis() - lastOutreachMs) / 60000).toInt()
    } else -1
    val outreachInfo = buildString {
        if (recentAssistantMsgs.isNotEmpty()) {
            append("\n═══ OUTREACH AWARENESS ═══\n")
            append("You have sent ${recentAssistantMsgs.size} message(s) in recent conversation history. ")
            append("Don't repeat yourself — if you already asked about something, don't ask again.\n")
        }
        if (minsSinceOutreach >= 0) {
            append("═══ LAST OUTREACH ═══\n")
            append("You last reached out to the user ${minsSinceOutreach} minute(s) ago.")
            if (minsSinceOutreach < 10) {
                append(" That was very recent. Unless something urgent changed, output SILENT.")
            } else if (minsSinceOutreach < 20) {
                append(" That was recent. Only output TICK if there's a good reason.")
            } else {
                append(" That was a while ago — reasonable to check in if there's something to say.")
            }
            append("\n")
        }
    }

    val perception = buildPerception(context) + outreachInfo
    val selectedGoal = TaskStateStore.getFullState(context, goalId).optJSONObject("goal")
        ?: return HeartbeatResult()
    val activeGoals = JSONObject().put("goals", JSONArray().put(selectedGoal)).toString()

    var lastResult: AgentResult? = null

    val sequence = AssistantClient.processHeartbeatStream(
        apiKey = apiKey,
        conversationHistory = conversationHistory,
        model = model,
        perception = perception,
        customSystemPrompt = identity,
        activeGoals = activeGoals
    )

    for (chunk in sequence) {
        if (!chunk.isContent) {
            lastResult = chunk.result
        }
    }

    if (lastResult == null) {
        android.util.Log.e("Heartbeat", "No response from API")
        return HeartbeatResult(success = false, error = "No response from API")
    }

    val shouldTick = lastResult.type == "tick"
    android.util.Log.d("Heartbeat", "Decision: ${lastResult.type}")

    return HeartbeatResult(
        shouldTick = shouldTick,
        success = true
    )
}

private suspend fun saveAutonomousMessagesToSession(
    context: android.content.Context,
    sessionId: String?,
    userResponse: String,
    assistantMessage: String
) {
    if (sessionId == null) {
        android.util.Log.w("AutoTick", "saveAutonomousMessagesToSession: no active session ID — messages NOT saved")
        return
    }
    val messages = mutableListOf<ChatBubble>()
    if (userResponse.isNotBlank()) {
        messages.add(ChatBubble("user", userResponse))
    }
    if (assistantMessage.isNotBlank()) {
        messages.add(ChatBubble("assistant", assistantMessage))
    }
    if (messages.isNotEmpty()) {
        try {
            withContext(Dispatchers.IO) {
                ChatSessionManager.appendMessages(context, sessionId, messages)
            }
        } catch (e: Exception) {
            android.util.Log.e("AutoTick", "Failed to save messages to session $sessionId", e)
        }
    }
}
