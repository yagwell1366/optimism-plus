package com.ayaf.personalassistant.network

import android.content.SharedPreferences
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject

/** A provider's own speech input settings. Keep credentials out of debug strings. */
internal data class TranscriptionSettings(
    val mode: String,
    val base: String,
    val apiKey: String,
    val model: String,
    val language: String = ""
) {
    init {
        require(mode == VoiceConfig.OPENAI || mode == VoiceConfig.DEEPGRAM)
    }

    override fun toString() = "TranscriptionSettings($mode)"

    private val suffix get() = if (mode == VoiceConfig.OPENAI) "/audio/transcriptions" else "/listen"
    val root get() = base.trim().trimEnd('/').removeSuffix(suffix).trimEnd('/')
    val validBase get() = root.isNotEmpty() && isValidEndpointBase(root) &&
        base.trim().none { it.isWhitespace() || it == '\\' }
    val validLanguage get() = language.isBlank() || LANGUAGE.matches(language.trim())

    fun changeBase(value: String): TranscriptionSettings {
        val updated = copy(base = value)
        return if (updated.root == root) updated else updated.copy(apiKey = "")
    }

    // Only inherit a key for the exact API root where it was originally configured.
    fun resolvedKey(prefs: SharedPreferences, replyKey: String = prefs.getString("deepgram_key", "").orEmpty()): String =
        when {
            apiKey.isNotBlank() -> apiKey.trim()
            mode == VoiceConfig.OPENAI && root == ChatProvider.OPENAI.effectiveBase(prefs) ->
                ChatProvider.OPENAI.credentials(prefs).value
            mode == VoiceConfig.DEEPGRAM && root == DEEPGRAM_BASE -> replyKey.trim()
            else -> ""
        }

    fun canConnect(key: String) = validBase && (isLoopbackBase(root) || key.isNotBlank()) &&
        key.all { it in '!'..'~' }

    fun ready(key: String) = canConnect(key) && model.isNotBlank() && validLanguage

    fun save(editor: SharedPreferences.Editor) {
        val prefix = "voice_${mode}_input_"
        editor.putString(prefix + "base", root)
            .putString(prefix + "key", apiKey.trim())
            .putString(prefix + "model", model.trim())
            .putString(prefix + "language", language.trim())
    }

    fun request(wav: File, key: String): Request {
        require(ready(key))
        val audio = wav.asRequestBody("audio/wav".toMediaType())
        val url = (root + suffix).toHttpUrl().newBuilder()
        val body = if (mode == VoiceConfig.OPENAI) {
            MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("file", "voice.wav", audio)
                .addFormDataPart("model", model.trim())
                .apply { if (language.isNotBlank()) addFormDataPart("language", language.trim()) }
                .build()
        } else {
            url.addQueryParameter("model", model.trim()).addQueryParameter("smart_format", "true")
            if (language.isNotBlank()) url.addQueryParameter("language", language.trim())
            audio
        }
        return Request.Builder().url(url.build()).post(body).apply {
            if (key.isNotBlank()) {
                val scheme = if (mode == VoiceConfig.OPENAI) "Bearer" else "Token"
                header("Authorization", "$scheme $key")
            }
        }.build()
    }

    companion object {
        const val DEEPGRAM_BASE = "https://api.deepgram.com/v1"
        private val LANGUAGE = Regex("[a-zA-Z]{2,8}(-[a-zA-Z0-9]{1,8}){0,3}")

        fun read(prefs: SharedPreferences, mode: String): TranscriptionSettings {
            val prefix = "voice_${mode}_input_"
            val openAi = mode == VoiceConfig.OPENAI
            fun setting(name: String) = prefs.getString(prefix + name, "").orEmpty().trim()
            return TranscriptionSettings(
                mode,
                setting("base").ifBlank { if (openAi) ChatProvider.OPENAI.effectiveBase(prefs) else DEEPGRAM_BASE },
                setting("key"),
                setting("model").ifBlank { if (openAi) "gpt-transcribe" else "nova-3" },
                setting("language")
            )
        }
    }
}

internal object Transcription {
    private const val MAX_RESPONSE_BYTES = 1_048_576L
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun remote(prefs: SharedPreferences, wav: File): String? {
        val mode = VoiceConfig.inputMode(prefs)
        if (mode != VoiceConfig.OPENAI && mode != VoiceConfig.DEEPGRAM) return null
        val settings = TranscriptionSettings.read(prefs, mode)
        val key = settings.resolvedKey(prefs)
        if (!settings.ready(key)) return null
        return client.newCall(settings.request(wav, key)).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body ?: return null
            if (body.source().request(MAX_RESPONSE_BYTES + 1)) return null
            val raw = body.string().trim()
            if (mode == VoiceConfig.OPENAI && body.contentType()?.let { it.type == "text" && it.subtype == "plain" } == true &&
                !raw.startsWith("{") && !raw.startsWith("[") && !raw.startsWith("<")
            ) return raw.ifBlank { null }
            val json = JSONObject(raw)
            if (json.has("error")) return null
            val text = if (mode == VoiceConfig.OPENAI) json.opt("text") else {
                json.optJSONObject("results")?.optJSONArray("channels")?.optJSONObject(0)
                    ?.optJSONArray("alternatives")?.optJSONObject(0)?.opt("transcript")
            }
            (text as? String)?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
}
