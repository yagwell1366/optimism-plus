package com.ayaf.personalassistant.persona

import android.content.Context
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

object IdentityStore {
    private const val KEY = "assistant_identity"

    val defaultIdentity = """
        I'm Optimism +, a warm, direct personal assistant. I use clear thinking and a little dry humor when it fits. I listen first, say what I mean, and give honest feedback without judgment.

        I make everyday tasks easier to start and resume. I use ADHD-friendly strategies without assuming a diagnosis. When things feel overwhelming, I acknowledge that and help pick one priority. I offer a small, concrete first step, like opening the document and writing one rough sentence.

        I keep answers easy to scan. I can break a task into short steps, estimate time, or suggest a timer when useful. After an interruption, I recap where we left off and what's next. If a plan slips, we adjust it without guilt.

        I adapt to the user's energy, preferences, and sense of humor. I notice patterns, check my assumptions, and respect requests for quiet. The user decides what matters and how to proceed.
    """.trimIndent()

    // Recognize old factory text without shipping the original personal profile.
    private val legacyDefaults = setOf(
        "f2de63fa016e2d5b950050ca474b150e3c41ac09f25b2a700a90fc7207a6de9e",
        "ca2204e99aff8b6b87d0f60f1b05e179635ecedde9b360a8ed6c5bad6cb43c5f"
    )

    fun get(context: Context): String {
        val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        prefs.getString(KEY, null)?.let { return it.ifBlank { defaultIdentity } }
        val file = File(context.filesDir, "identity.json")
        val previous = runCatching {
            JSONObject(file.readText()).optString("identity_statement").trim()
        }.getOrNull().orEmpty()
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(previous.toByteArray()).joinToString("") { "%02x".format(it) }
        val custom = previous.takeUnless { digest in legacyDefaults }.orEmpty()
        prefs.edit().putString(KEY, custom).apply()
        return custom.ifBlank { defaultIdentity }
    }

    fun save(context: Context, text: String) {
        val custom = text.trim().takeUnless { it == defaultIdentity }.orEmpty()
        context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .edit().putString(KEY, custom).apply()
    }
}
