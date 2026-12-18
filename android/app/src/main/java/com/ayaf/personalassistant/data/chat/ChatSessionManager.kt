package com.ayaf.personalassistant.data.chat

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import com.ayaf.personalassistant.memory.DeviceAssistant
import com.ayaf.personalassistant.ui.chat.ChatBubble
import org.json.JSONArray
import org.json.JSONObject

data class ChatSession(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val messages: List<ChatBubble>,
    val messageCount: Int = messages.size
)

object SessionRefreshBus {
    val refreshTrigger = mutableStateOf(0)
    fun triggerRefresh() {
        refreshTrigger.value++
    }
}

object ChatSessionManager {

    private const val PREFS_NAME = "device_session"
    private const val ACTIVE_KEY = "active_session_id"
    private const val MAX_MESSAGES_IN_MEMORY = 20

    private fun executeRequest(
        method: String,
        path: String,
        body: String? = null,
    ): JSONObject? = DeviceAssistant.optional(method, path, body)

    fun getAllSessions(context: Context): List<ChatSession> {
        val json = executeRequest("GET", "/sessions") ?: return emptyList()
        val arr = json.optJSONArray("sessions") ?: return emptyList()
        return (0 until arr.length()).map { i ->
            val obj = arr.getJSONObject(i)
            ChatSession(
                id = obj.getString("id"),
                title = obj.optString("title", "New Chat"),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                messages = emptyList(),
                messageCount = obj.optInt("messageCount", 0),
            )
        }.sortedByDescending { it.updatedAt }
    }

    fun getSession(context: Context, id: String): ChatSession? {
        val json = executeRequest("GET", "/sessions/$id") ?: return null
        val msgsArr = json.optJSONArray("messages") ?: JSONArray()
        val messages = (0 until msgsArr.length()).map { i ->
            val m = msgsArr.getJSONObject(i)
            ChatBubble(m.getString("role"), m.getString("content"))
        }
        val trimmed = messages.takeLast(MAX_MESSAGES_IN_MEMORY)
        return ChatSession(
            id = json.getString("id"),
            title = json.optString("title", "New Chat"),
            createdAt = json.optLong("createdAt", System.currentTimeMillis()),
            updatedAt = json.optLong("updatedAt", System.currentTimeMillis()),
            messages = trimmed,
            messageCount = json.optInt("messageCount", trimmed.size),
        )
    }

    fun saveSession(context: Context, session: ChatSession) {
        val body = JSONObject().apply {
            put("title", session.title)
            put("updated_at", session.updatedAt)
        }
        executeRequest("PUT", "/sessions/${session.id}", body.toString())
    }

    fun appendMessages(context: Context, sessionId: String, messages: List<ChatBubble>) {
        val arr = JSONArray()
        messages.forEach { msg ->
            arr.put(JSONObject().apply {
                put("role", msg.role)
                put("content", msg.historyContent)
            })
        }
        val body = JSONObject().apply { put("messages", arr) }
        executeRequest("POST", "/sessions/$sessionId/messages", body.toString())
    }

    fun deleteSession(context: Context, id: String) {
        executeRequest("DELETE", "/sessions/$id")
        if (getActiveSessionId(context) == id) {
            setActiveSessionId(context, null)
        }
    }

    fun getActiveSessionId(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(ACTIVE_KEY, null)
    }

    fun setActiveSessionId(context: Context, id: String?) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            if (id != null) putString(ACTIVE_KEY, id) else remove(ACTIVE_KEY)
        }.apply()
    }

    fun createNewSession(context: Context): ChatSession? {
        val body = JSONObject().apply { put("title", "New Chat") }
        val json = executeRequest("POST", "/sessions", body.toString())
            ?: return null
        val session = ChatSession(
            id = json.getString("id"),
            title = json.optString("title", "New Chat"),
            createdAt = json.optLong("createdAt", System.currentTimeMillis()),
            updatedAt = json.optLong("updatedAt", System.currentTimeMillis()),
            messages = emptyList(),
        )
        setActiveSessionId(context, session.id)
        return session
    }

    @Synchronized
    fun getOrCreateActiveSession(context: Context): ChatSession? {
        val activeId = getActiveSessionId(context)
        if (activeId != null) {
            val session = getSession(context, activeId)
            if (session != null) return session
        }
        return createNewSession(context)
    }
}
