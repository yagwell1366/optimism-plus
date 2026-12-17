package com.ayaf.personalassistant.network

import android.content.Context
import android.util.Log
import com.ayaf.personalassistant.data.chat.ChatSessionManager
import com.ayaf.personalassistant.memory.DeviceAssistant
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

object AssistantClient {

    private const val TAG = "AssistantClient"

    fun cancelCurrentStream() {
        DeviceAssistant.cancel()
    }

    private fun encodeImage(path: String): String {
        val file = File(path)
        require(file.length() in 1..8_388_608L) { "Choose an image up to 8 MiB." }
        val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(path, options)
        val mime = options.outMimeType
        require(mime in setOf("image/jpeg", "image/png", "image/webp", "image/gif")) {
            "Choose a JPEG, PNG, WebP or GIF image."
        }
        val data = android.util.Base64.encodeToString(file.readBytes(), android.util.Base64.NO_WRAP)
        return "data:$mime;base64,$data"
    }

    private fun parseAgentResult(json: JSONObject): AgentResult {
        val type = json.getString("type")
        return when (type) {
            "tool_calls" -> {
                val calls = json.getJSONArray("calls")
                val toolCalls = (0 until calls.length()).map { i ->
                    val call = calls.getJSONObject(i)
                    ToolCall(
                        toolCallId = call.getString("tool_call_id"),
                        name = call.getString("name"),
                        arguments = call.getJSONObject("arguments")
                    )
                }
                val rawAssistant = json.optString("assistant_message", "")
                val sysPrompt = json.optString("system_prompt", "")
                val convSummary = json.optString("conversation_summary", "")
                val sumCount = json.optInt("summarized_count", 0)
                AgentResult(
                    type = "tool_calls",
                    toolCalls = toolCalls,
                    assistantMessage = rawAssistant,
                    systemPrompt = sysPrompt,
                    nextWakeSeconds = json.optInt("next_wake_seconds", -1).takeIf { it > 0 },
                    conversationSummary = convSummary,
                    summarizedCount = sumCount
                )
            }
            "response" -> AgentResult(
                type = "response",
                text = json.getString("text"),
                nextWakeSeconds = json.optInt("next_wake_seconds", -1).takeIf { it > 0 },
                conversationSummary = json.optString("conversation_summary", ""),
                summarizedCount = json.optInt("summarized_count", 0)
            )
            "empty" -> AgentResult(
                type = "empty",
                text = json.optString("text", ""),
                nextWakeSeconds = json.optInt("next_wake_seconds", -1).takeIf { it > 0 },
                conversationSummary = json.optString("conversation_summary", ""),
                summarizedCount = json.optInt("summarized_count", 0)
            )
            else -> AgentResult(type = "error", errorMessage = json.optString("message", "Unknown error"))
        }
    }

    private fun parseAgentResultWithWake(json: JSONObject): AgentResult {
        val type = json.getString("type")
        val nextWake = json.optInt("next_wake_seconds", -1)
        return when (type) {
            "tool_calls" -> {
                val calls = json.getJSONArray("calls")
                val toolCalls = (0 until calls.length()).map { i ->
                    val call = calls.getJSONObject(i)
                    ToolCall(
                        toolCallId = call.getString("tool_call_id"),
                        name = call.getString("name"),
                        arguments = call.getJSONObject("arguments")
                    )
                }
                val rawAssistant = json.optString("assistant_message", "")
                val userMessage = json.optString("user_message", "")
                val convSummary = json.optString("conversation_summary", "")
                val sumCount = json.optInt("summarized_count", 0)
                AgentResult(
                    type = "tool_calls",
                    toolCalls = toolCalls,
                    assistantMessage = rawAssistant,
                    text = userMessage,
                    nextWakeSeconds = nextWake,
                    conversationSummary = convSummary,
                    summarizedCount = sumCount
                )
            }
            "response" -> AgentResult(
                type = "response",
                text = json.getString("text"),
                nextWakeSeconds = nextWake,
                conversationSummary = json.optString("conversation_summary", ""),
                summarizedCount = json.optInt("summarized_count", 0)
            )
            "empty" -> AgentResult(
                type = "empty",
                text = json.optString("text", ""),
                nextWakeSeconds = nextWake,
                conversationSummary = json.optString("conversation_summary", ""),
                summarizedCount = json.optInt("summarized_count", 0)
            )
            else -> AgentResult(
                type = "error",
                errorMessage = json.optString("message", "Unknown error"),
                nextWakeSeconds = nextWake
            )
        }
    }

    fun transcribeAudio(context: Context, audioPath: String): String {
        return try {
            val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            val path = File(audioPath)
            if (!path.exists()) {
                return """{"error":"Audio file not found"}"""
            }
            require(path.length() > 44)

            val text = try {
                Transcription.remote(prefs, path)
            } catch (_: Exception) {
                // Never log credentials, provider responses, or private endpoint URLs.
                Log.w(TAG, "Remote transcription unavailable, using on-device recognition")
                null
            } ?: com.ayaf.personalassistant.voice.audio.LocalSpeech.transcribe(context, path)
            JSONObject().put("text", text).toString()
        } catch (e: Exception) {
            Log.w(TAG, "Transcription failed", e)
            """{"error":"Transcription failed"}"""
        }
    }

    private class Catalog(
        val key: ProviderKey,
        val kind: String,
        val models: List<ProviderModel>,
        val expires: Long
    )
    private var catalog: Catalog? = null

    @Synchronized
    fun getProviderModels(key: ProviderKey, kind: String = "chat"): List<ProviderModel> {
        catalog?.let {
            if (it.kind == kind &&
                it.key.provider == key.provider &&
                it.key.value == key.value &&
                it.key.base == key.base &&
                android.os.SystemClock.elapsedRealtime() < it.expires
            ) return it.models
        }
        return try {
            val body = JSONObject()
                .put("provider", key.provider.id)
                .put("api_key", key.value)
                .put("device_base", key.base)
                .put("kind", kind)
            val json = DeviceAssistant.request("POST", "/v2/models", body.toString())
            val modelsArr = json.getJSONArray("models")
            (0 until modelsArr.length()).map { i ->
                val m = modelsArr.getJSONObject(i)
                val inputs = m.optJSONArray("input_modalities") ?: JSONArray()
                val types = (0 until inputs.length()).map { inputs.optString(it) }
                val reasoningObj = m.optJSONObject("reasoning")
                val reasoning = reasoningObj?.let { r ->
                    val effArr = r.optJSONArray("supported_efforts")
                    val efforts = if (effArr != null) {
                        (0 until effArr.length()).mapNotNull { idx ->
                            effArr.optString(idx).trim().takeIf { it.isNotEmpty() }
                        }
                    } else emptyList()
                    val defaultEff = r.optString("default_effort", "").trim().takeIf { it.isNotEmpty() }
                    val defaultEnabled = if (r.has("default_enabled") && !r.isNull("default_enabled")) {
                        r.optBoolean("default_enabled")
                    } else null
                    ReasoningCapabilities(
                        supported = r.optBoolean("supported", false),
                        mandatory = r.optBoolean("mandatory", false),
                        supportedEfforts = efforts,
                        defaultEffort = defaultEff,
                        defaultEnabled = defaultEnabled
                    )
                }
                ProviderModel(
                    id = m.getString("id"),
                    name = m.optString("name", m.getString("id")),
                    supportsText = "text" in types,
                    supportsImages = "image" in types && "text" in types,
                    reasoning = reasoning
                )
            }.also {
                if (it.isNotEmpty()) catalog = Catalog(
                    key, kind, it, android.os.SystemClock.elapsedRealtime() + 60_000
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun buildHistoryJson(conversationHistory: List<ChatMessage>): String {
        val historyJson = JSONArray()
        conversationHistory.forEach { msg ->
            historyJson.put(JSONObject().apply {
                put("role", msg.role)
                put("content", msg.content)
            })
        }
        return historyJson.toString()
    }

    private fun parseStreamLine(line: String): StreamChunk? {
        return when {
            line.startsWith("CHUNK:") -> StreamChunk(isContent = true, text = line.substring(6))
            line.startsWith("RESULT:") -> {
                val json = JSONObject(line.substring(7))
                StreamChunk(isContent = false, result = parseAgentResult(json))
            }
            else -> null
        }
    }

    private fun parseStreamLineWithWake(line: String): StreamChunk? {
        return when {
            line.startsWith("CHUNK:") -> {
                val chunkText = line.substring(6)
                if (!chunkText.contains("[NEXT_WAKE:")) {
                    StreamChunk(isContent = true, text = chunkText)
                } else null
            }
            line.startsWith("RESULT:") -> {
                val json = JSONObject(line.substring(7))
                StreamChunk(isContent = false, result = parseAgentResultWithWake(json))
            }
            else -> null
        }
    }

    fun processMessage(
        userMessage: String,
        apiKey: ProviderKey,
        conversationHistory: List<ChatMessage>,
        toolResults: String = "",
        model: String,
        assistantMessage: String = "",
        imagePath: String? = null,
        perception: String = "",
        mdContent: String = "",
        mdName: String = "",
        customSystemPrompt: String = "",
        activeGoals: String = "",
        previousToolMessages: String = "",
        cachedSystemPrompt: String = "",
        sessionId: String = "",
        reasoningEffort: String = ReasoningConfig.DEFAULT,
        conversationSummary: String = "",
        summarizedCount: Int = 0,
        mode: String = "default"
    ): AgentResult {
        return try {
            val body = JSONObject().apply {
                put("user_message", userMessage)
                put("provider", apiKey.provider.id)
                put("api_key", apiKey.value)
                put("device_base", apiKey.base)
                put("conversation_history", buildHistoryJson(conversationHistory))
                put("tool_results", toolResults)
                put("model", model)
                put("assistant_message", assistantMessage)
                put("image_data", imagePath?.let(::encodeImage) ?: "")
                put("perception", perception)
                put("md_content", mdContent)
                put("md_name", mdName)
                put("custom_system_prompt", customSystemPrompt)
                put("active_goals", activeGoals)
                put("previous_tool_messages", previousToolMessages)
                put("cached_system_prompt", cachedSystemPrompt)
                put("session_id", sessionId)
                put("reasoning_effort", reasoningEffort)
                put("conversation_summary", conversationSummary)
                put("summarized_count", summarizedCount)
                put("mode", mode)
            }
            val response = DeviceAssistant.request("POST", "/v2/chat", body.toString())
            parseAgentResult(response)
        } catch (e: Exception) {
            Log.e(TAG, "processMessage error", e)
            AgentResult(type = "error", errorMessage = "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun processMessageStream(
        userMessage: String,
        apiKey: ProviderKey,
        conversationHistory: List<ChatMessage>,
        toolResults: String = "",
        model: String,
        assistantMessage: String = "",
        imagePath: String? = null,
        perception: String = "",
        mdContent: String = "",
        mdName: String = "",
        customSystemPrompt: String = "",
        activeGoals: String = "",
        previousToolMessages: String = "",
        cachedSystemPrompt: String = "",
        sessionId: String = "",
        reasoningEffort: String = ReasoningConfig.DEFAULT,
        conversationSummary: String = "",
        summarizedCount: Int = 0,
        mode: String = "default"
    ): Sequence<StreamChunk> = sequence {
        val body = JSONObject().apply {
            put("user_message", userMessage)
            put("provider", apiKey.provider.id)
            put("api_key", apiKey.value)
            put("device_base", apiKey.base)
            put("conversation_history", buildHistoryJson(conversationHistory))
            put("tool_results", toolResults)
            put("model", model)
            put("assistant_message", assistantMessage)
            put("image_data", imagePath?.let(::encodeImage) ?: "")
            put("perception", perception)
            put("md_content", mdContent)
            put("md_name", mdName)
            put("custom_system_prompt", customSystemPrompt)
            put("active_goals", activeGoals)
            put("previous_tool_messages", previousToolMessages)
            put("cached_system_prompt", cachedSystemPrompt)
            put("session_id", sessionId)
            put("reasoning_effort", reasoningEffort)
            put("conversation_summary", conversationSummary)
            put("summarized_count", summarizedCount)
            put("mode", mode)
        }
        for (line in DeviceAssistant.stream("/v2/chat/stream", body.toString())) {
            parseStreamLine(line)?.let { yield(it) }
        }
    }

    fun processAutonomousTickStream(
        taskState: String,
        apiKey: ProviderKey,
        conversationHistory: List<ChatMessage>,
        model: String,
        userResponse: String = "",
        perception: String = "",
        customSystemPrompt: String = "",
        toolResults: String = "",
        assistantMessage: String = "",
        activeGoals: String = "",
        previousToolMessages: String = "",
        sessionId: String = "",
        conversationSummary: String = "",
        summarizedCount: Int = 0
    ): Sequence<StreamChunk> = sequence {
        val body = JSONObject().apply {
            put("task_state", taskState)
            put("provider", apiKey.provider.id)
            put("api_key", apiKey.value)
            put("device_base", apiKey.base)
            put("conversation_history", buildHistoryJson(conversationHistory))
            put("model", model)
            put("user_response", userResponse)
            put("perception", perception)
            put("custom_system_prompt", customSystemPrompt)
            put("tool_results", toolResults)
            put("assistant_message", assistantMessage)
            put("active_goals", activeGoals)
            put("previous_tool_messages", previousToolMessages)
            put("session_id", sessionId)
            put("conversation_summary", conversationSummary)
            put("summarized_count", summarizedCount)
        }
        for (line in DeviceAssistant.stream("/v2/autonomous/stream", body.toString())) {
            parseStreamLineWithWake(line)?.let { yield(it) }
        }
    }

    fun processHeartbeatStream(
        apiKey: ProviderKey,
        conversationHistory: List<ChatMessage>,
        model: String,
        perception: String = "",
        customSystemPrompt: String = "",
        activeGoals: String = "",
        toolResults: String = "",
        assistantMessage: String = ""
    ): Sequence<StreamChunk> = sequence {
        val body = JSONObject().apply {
            put("provider", apiKey.provider.id)
            put("api_key", apiKey.value)
            put("device_base", apiKey.base)
            put("conversation_history", buildHistoryJson(conversationHistory))
            put("model", model)
            put("perception", perception)
            put("custom_system_prompt", customSystemPrompt)
            put("active_goals", activeGoals)
            put("tool_results", toolResults)
            put("assistant_message", assistantMessage)
        }
        for (line in DeviceAssistant.stream("/v2/heartbeat/stream", body.toString())) {
            if (line.startsWith("RESULT:")) {
                val json = JSONObject(line.substring(7))
                val shouldTick = json.optBoolean("should_tick", false)
                val result = AgentResult(
                    type = if (shouldTick) "tick" else "silent",
                    text = "",
                    errorMessage = json.optString("error", "")
                )
                yield(StreamChunk(isContent = false, result = result))
            }
        }
    }

    fun executeToolCalls(
        context: Context,
        toolCalls: List<ToolCall>
    ): String {
        val results = JSONArray()

        for (call in toolCalls) {
            val content = try {
                when (call.name) {
                    "get_current_time" -> executeGetCurrentTime()
                    "new_session" -> executeNewSession(context)
                    else -> JSONObject().put("error", "Unknown device tool: '${call.name}'.")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Tool execution failed for ${call.name}", e)
                val errorHint = when (e) {
                    is org.json.JSONException -> "Check the arguments — a required field is missing or has the wrong type."
                    is SecurityException -> "Permission denied. This action is not allowed."
                    is IllegalArgumentException -> "Invalid argument: ${e.message}"
                    else -> e.message ?: "Unknown error"
                }
                JSONObject().apply {
                    put("error", "Tool '${call.name}' failed: ${e.javaClass.simpleName} — $errorHint")
                    put("tool_name", call.name)
                    put("recoverable", true)
                }
            }

            results.put(JSONObject().apply {
                put("tool_call_id", call.toolCallId)
                put("content", content)
            })
        }

        return results.toString()
    }

    private fun executeGetCurrentTime(): JSONObject {
        val tzOffset = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 3600000.0
        val tz = TimeZone.getTimeZone(TimeZone.getDefault().id)
        val now = Calendar.getInstance(tz)
        val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
        isoFormat.timeZone = tz
        val isoTime = isoFormat.format(now.time)
        val offsetStr = if (tzOffset >= 0) "UTC+$tzOffset" else "UTC$tzOffset"
        val localFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        localFormat.timeZone = tz
        val localTime = localFormat.format(now.time)
        return JSONObject().apply {
            put("current_time", isoTime)
            put("timezone_offset", offsetStr)
            put("timezone_note", "The user's local time is $localTime ($offsetStr). Use the user's local time for goal scheduling in ISO 8601 format.")
        }
    }

    private fun executeNewSession(context: Context): JSONObject {
        val session = ChatSessionManager.createNewSession(context)
            ?: return JSONObject().apply {
                put("success", false)
                put("message", "Couldn’t create a session.")
            }
        return JSONObject().apply {
            put("success", true)
            put("new_session_id", session.id)
            put("message", "Started a new conversation session.")
        }
    }

    fun listNotes(): JSONObject = DeviceAssistant.request("GET", "/notes")

    fun addNote(content: String, expiresIn: String, tags: JSONArray? = null): JSONObject {
        val body = JSONObject().apply {
            put("content", content)
            if (expiresIn.isNotBlank()) put("expires_in", expiresIn)
            if (tags != null) put("tags", tags)
        }
        return DeviceAssistant.request("POST", "/notes", body.toString())
    }

    fun updateNote(noteId: String, content: String, expiresIn: String): JSONObject {
        val body = JSONObject().apply {
            if (content.isNotBlank()) put("content", content)
            if (expiresIn.isNotBlank()) put("expires_in", expiresIn)
        }
        return DeviceAssistant.request("PUT", "/notes/$noteId", body.toString())
    }

    fun removeNote(noteId: String): JSONObject = DeviceAssistant.request("DELETE", "/notes/$noteId")
}
