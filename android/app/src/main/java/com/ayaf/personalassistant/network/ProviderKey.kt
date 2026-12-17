package com.ayaf.personalassistant.network

import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1")

fun isLoopbackBase(base: String): Boolean {
    val host = base.trim().toHttpUrlOrNull()?.host ?: return false
    return host in LOOPBACK_HOSTS
}

fun isValidEndpointBase(base: String): Boolean {
    val clean = base.trim().trimEnd('/')
    if (clean.isEmpty()) return true
    val url = clean.toHttpUrlOrNull() ?: return false
    val allowedScheme = url.isHttps || (url.scheme == "http" && url.host in LOOPBACK_HOSTS)
    return allowedScheme &&
        url.username.isEmpty() &&
        url.password.isEmpty() &&
        url.query == null &&
        url.fragment == null
}

enum class ChatProvider(val id: String, val label: String, val defaultModel: String, val defaultBase: String) {
    OPENAI("openai", "OpenAI compatible", "gpt-4o-mini", "https://api.openai.com/v1"),
    OPENROUTER("openrouter", "OpenRouter", "openai/gpt-4o-mini", "https://openrouter.ai/api/v1");

    fun model(prefs: SharedPreferences): String {
        val legacy = if (this == OPENROUTER) prefs.getString("model", "")?.takeIf { "/" in it } else null
        return prefs.getString("${id}_model", null) ?: legacy ?: defaultModel
    }

    fun root(prefs: SharedPreferences) = prefs.getString("${id}_base", "").orEmpty().trim().trimEnd('/')

    fun effectiveBase(prefs: SharedPreferences) = root(prefs).ifBlank { defaultBase }

    fun credentials(prefs: SharedPreferences) =
        ProviderKey(this, prefs.getString("${id}_key", "").orEmpty().trim(), root(prefs))

    companion object {
        fun byId(id: String?) = entries.firstOrNull { it.id == id } ?: OPENROUTER

        fun active(prefs: SharedPreferences) = byId(prefs.getString("chat_provider", null))
    }
}

// Avoid including secrets in generated data-class debug output.
class ProviderKey(val provider: ChatProvider, val value: String, val base: String = "") {
    fun isBlank() = value.isBlank()
    fun isNotBlank() = value.isNotBlank()
    fun isConfigured() = value.isNotBlank() || isLoopbackBase(base)
}

object EmbedderConfig {
    const val MODE_OFF = "off"
    const val MODE_LOCAL = "local"
    const val MODE_OPENROUTER = "openrouter"
    const val MODE_OPENAI = "openai"

    const val DEFAULT_OPENROUTER_MODEL = "openai/text-embedding-3-small"
    const val DEFAULT_OPENAI_MODEL = "text-embedding-3-small"

    fun mode(prefs: SharedPreferences): String {
        val saved = prefs.getString("embedder_mode", null)
        if (saved != null) return saved
        return if (prefs.getBoolean("memory_embeddings", false)) MODE_LOCAL else MODE_OFF
    }

    fun model(prefs: SharedPreferences, mode: String = mode(prefs)): String = when (mode) {
        MODE_OPENROUTER -> prefs.getString("embedder_openrouter_model", null)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_OPENROUTER_MODEL
        MODE_OPENAI -> prefs.getString("embedder_openai_model", null)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_OPENAI_MODEL
        else -> ""
    }

    fun rawKey(prefs: SharedPreferences, mode: String): String =
        prefs.getString("embedder_${mode}_key", "").orEmpty().trim()

    fun rawBase(prefs: SharedPreferences, mode: String): String =
        prefs.getString("embedder_${mode}_base", "").orEmpty().trim().trimEnd('/')

    fun resolvedProviderKey(prefs: SharedPreferences, mode: String): ProviderKey? {
        val provider = when (mode) {
            MODE_OPENROUTER -> ChatProvider.OPENROUTER
            MODE_OPENAI -> ChatProvider.OPENAI
            else -> return null
        }
        val key = rawKey(prefs, mode).ifBlank { provider.credentials(prefs).value }
        val base = rawBase(prefs, mode).ifBlank { provider.root(prefs) }
        return ProviderKey(provider, key, base)
    }

    fun resolveJson(prefs: SharedPreferences): JSONObject {
        val currentMode = mode(prefs)
        val obj = JSONObject().put("mode", currentMode)
        if (currentMode == MODE_OPENROUTER || currentMode == MODE_OPENAI) {
            val resolved = resolvedProviderKey(prefs, currentMode)
            val modelId = model(prefs, currentMode)
            if (resolved == null || !resolved.isConfigured() || modelId.isBlank()) {
                return JSONObject().put("mode", MODE_OFF)
            }
            obj.put("base_url", resolved.base.ifBlank { resolved.provider.defaultBase })
            obj.put("api_key", resolved.value)
            obj.put("model", modelId)
        }
        return obj
    }

    fun summary(prefs: SharedPreferences): String = when (val m = mode(prefs)) {
        MODE_OFF -> "Keyword"
        MODE_LOCAL -> "Potion 4M"
        MODE_OPENROUTER, MODE_OPENAI -> model(prefs, m).substringAfterLast('/')
        else -> "Keyword"
    }
}

object ProactiveConfig {
    fun useCustom(prefs: SharedPreferences): Boolean =
        prefs.getBoolean("proactive_custom_model", false)

    fun customProvider(prefs: SharedPreferences): ChatProvider =
        ChatProvider.byId(prefs.getString("proactive_provider", null) ?: ChatProvider.active(prefs).id)

    fun customModel(prefs: SharedPreferences, provider: ChatProvider = customProvider(prefs)): String =
        prefs.getString("proactive_${provider.id}_model", null)?.takeIf { it.isNotBlank() }
            ?: provider.model(prefs)

    fun customKey(prefs: SharedPreferences, provider: ChatProvider = customProvider(prefs)): String =
        prefs.getString("proactive_${provider.id}_key", "").orEmpty().trim()

    fun customBase(prefs: SharedPreferences, provider: ChatProvider = customProvider(prefs)): String =
        prefs.getString("proactive_${provider.id}_base", "").orEmpty().trim().trimEnd('/')

    /** By default, proactive check-ins, heartbeats, and maintenance use the active default model. */
    fun resolve(prefs: SharedPreferences): Pair<ProviderKey, String> {
        if (!useCustom(prefs)) {
            val active = ChatProvider.active(prefs)
            return active.credentials(prefs) to active.model(prefs)
        }
        val provider = customProvider(prefs)
        val key = customKey(prefs, provider).ifBlank { provider.credentials(prefs).value }
        val base = customBase(prefs, provider).ifBlank { provider.root(prefs) }
        val model = customModel(prefs, provider)
        return ProviderKey(provider, key, base) to model
    }
}

object VoiceConfig {
    const val LOCAL = "local"
    const val DEEPGRAM = "deepgram"
    const val OPENAI = "openai"

    const val LOCAL_ENGINE_PARAKEET_V2 = "parakeet_v2"
    const val LOCAL_ENGINE_CANARY_180M = "canary_180m"
    const val LOCAL_ENGINE_ZIPFORMER_TINY = "zipformer"

    const val DEFAULT_TTS_MODEL = "tts-1"
    const val DEFAULT_TTS_VOICE = "alloy"
    val OPENAI_TTS_VOICES = listOf("alloy", "ash", "ballad", "coral", "echo", "fable", "nova", "onyx", "sage", "shimmer")

    fun inputMode(prefs: SharedPreferences): String {
        val saved = prefs.getString("voice_input_mode", null)
        if (saved != null) return saved
        return if (prefs.getBoolean("cloud_input", false)) DEEPGRAM else LOCAL
    }

    fun outputMode(prefs: SharedPreferences): String {
        val saved = prefs.getString("voice_output_mode", null)
        if (saved != null) return saved
        return if (prefs.getBoolean("cloud_output", false)) DEEPGRAM else LOCAL
    }

    fun localEngine(prefs: SharedPreferences): String {
        return when (prefs.getString("voice_local_engine", null)) {
            LOCAL_ENGINE_PARAKEET_V2 -> LOCAL_ENGINE_PARAKEET_V2
            LOCAL_ENGINE_ZIPFORMER_TINY -> LOCAL_ENGINE_ZIPFORMER_TINY
            else -> LOCAL_ENGINE_CANARY_180M
        }
    }

    fun openAiOutputBase(prefs: SharedPreferences): String =
        prefs.getString("voice_openai_output_base", "").orEmpty().trim().trimEnd('/')

    fun openAiOutputKey(prefs: SharedPreferences): String =
        prefs.getString("voice_openai_output_key", "").orEmpty().trim()

    fun openAiOutputModel(prefs: SharedPreferences): String =
        prefs.getString("voice_openai_output_model", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_TTS_MODEL

    fun openAiOutputVoice(prefs: SharedPreferences): String =
        prefs.getString("voice_openai_output_voice", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_TTS_VOICE

    fun resolvedOutputEndpoint(prefs: SharedPreferences): Triple<ProviderKey, String, String> {
        val base = openAiOutputBase(prefs).ifBlank { ChatProvider.OPENAI.root(prefs) }
        val key = openAiOutputKey(prefs).ifBlank { ChatProvider.OPENAI.credentials(prefs).value }
        return Triple(ProviderKey(ChatProvider.OPENAI, key, base), openAiOutputModel(prefs), openAiOutputVoice(prefs))
    }

    fun summary(prefs: SharedPreferences, activeLocalLabel: String? = null): String {
        val input = when (inputMode(prefs)) {
            DEEPGRAM -> "Deepgram"
            OPENAI -> "OpenAI"
            else -> activeLocalLabel ?: "On device"
        }
        val output = when (outputMode(prefs)) {
            DEEPGRAM -> "Deepgram"
            OPENAI -> "OpenAI"
            else -> "Piper"
        }
        return "$input · $output"
    }
}

object ReasoningConfig {
    const val DEFAULT = "default"
    const val NONE = "none"
    const val ON = "on"
    val ALL_EFFORTS = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")

    fun saved(prefs: SharedPreferences): String {
        val raw = prefs.getString("reasoning_effort", null)?.trim()?.lowercase().orEmpty()
        return when (raw) {
            "", "default", "auto" -> DEFAULT
            "off" -> NONE
            else -> raw
        }
    }

    fun effortRank(effort: String): Int? = ALL_EFFORTS.indexOf(effort.trim().lowercase()).takeIf { it >= 0 }

    fun effortLabel(effort: String): String = when (effort.trim().lowercase()) {
        DEFAULT -> "Model default"
        NONE -> "Off"
        ON -> "On"
        "minimal" -> "Minimal"
        "low" -> "Low"
        "medium" -> "Medium"
        "high" -> "High"
        "xhigh" -> "Extra high"
        "max" -> "Max"
        else -> effort.replaceFirstChar(Char::uppercase)
    }

    fun defaultLabel(caps: ReasoningCapabilities?): String {
        if (caps == null) return "Model default"
        if (caps.defaultEnabled == false) return "Default (Off)"
        val def = caps.defaultEffort?.takeIf { it.isNotBlank() }
        if (def != null) return "Default (${effortLabel(def)})"
        if (caps.defaultEnabled == true) return "Default (On)"
        return "Model default"
    }

    fun optionsFor(caps: ReasoningCapabilities?): List<String> {
        if (caps == null) return listOf(DEFAULT) + ALL_EFFORTS
        if (!caps.supported) return emptyList()
        if (caps.supportedEfforts.isEmpty()) {
            return if (caps.mandatory) emptyList() else listOf(DEFAULT, NONE, ON)
        }
        return listOf(DEFAULT) + caps.supportedEfforts
    }

    fun normalizeForModel(selected: String, caps: ReasoningCapabilities?): String {
        val norm = when (val s = selected.trim().lowercase()) {
            "", "default", "auto" -> DEFAULT
            "off" -> NONE
            else -> s
        }
        if (norm == DEFAULT) return DEFAULT

        if (caps == null) {
            return if (norm in ALL_EFFORTS) norm else DEFAULT
        }
        if (!caps.supported) return DEFAULT
        if (caps.supportedEfforts.isEmpty()) {
            if (caps.mandatory) return DEFAULT
            return when {
                norm == NONE -> NONE
                norm == ON || (effortRank(norm)?.let { it >= 1 } == true) -> ON
                else -> DEFAULT
            }
        }
        if (norm in caps.supportedEfforts) return norm
        if (norm == ON) {
            val def = caps.defaultEffort?.takeIf { it != NONE && it in caps.supportedEfforts }
            return def
                ?: caps.supportedEfforts.firstOrNull { it == "medium" }
                ?: caps.supportedEfforts.firstOrNull { it != NONE }
                ?: DEFAULT
        }
        if (norm == NONE) {
            return caps.supportedEfforts.minByOrNull { effortRank(it) ?: Int.MAX_VALUE } ?: DEFAULT
        }
        val target = effortRank(norm) ?: return DEFAULT
        val positives = caps.supportedEfforts.filter { effortRank(it)?.let { r -> r >= 1 } == true }
        if (positives.isEmpty()) return DEFAULT
        return positives.minWithOrNull(
            compareBy<String>(
                { kotlin.math.abs((effortRank(it) ?: Int.MAX_VALUE) - target) },
                { if (caps.defaultEffort == it) 0 else 1 },
                { effortRank(it) ?: Int.MAX_VALUE }
            )
        ) ?: DEFAULT
    }

    /** Deterministic OpenAI reasoning capability lookup (mirrors Rust `infer_openai_reasoning`). */
    fun inferOpenAiCapabilities(modelId: String): ReasoningCapabilities? {
        val id = modelId.trim().lowercase()
        if (id.isEmpty()) return null
        if (id.endsWith("-chat-latest") ||
            id.startsWith("gpt-4") ||
            id.startsWith("gpt-3.5") ||
            id.startsWith("chatgpt-4o") ||
            id == "o1-mini" || id.startsWith("o1-mini-") ||
            id == "o1-preview" || id.startsWith("o1-preview-") ||
            id.startsWith("davinci") ||
            id.startsWith("babbage")
        ) {
            return ReasoningCapabilities(supported = false, mandatory = false)
        }
        if (id == "o1" || id.startsWith("o1-") ||
            id == "o3" || id.startsWith("o3-") ||
            id == "o4-mini" || id.startsWith("o4-mini-")
        ) {
            return ReasoningCapabilities(
                supported = true,
                mandatory = true,
                supportedEfforts = listOf("low", "medium", "high"),
                defaultEffort = "medium",
                defaultEnabled = true
            )
        }
        if (id.startsWith("gpt-5.1-codex")) {
            return ReasoningCapabilities(
                supported = true,
                mandatory = true,
                supportedEfforts = listOf("low", "medium", "high"),
                defaultEffort = "medium",
                defaultEnabled = true
            )
        }
        if (id == "gpt-5.1" || id.startsWith("gpt-5.1-")) {
            return ReasoningCapabilities(
                supported = true,
                mandatory = false,
                supportedEfforts = listOf("none", "low", "medium", "high"),
                defaultEffort = "none",
                defaultEnabled = false
            )
        }
        if (id.startsWith("gpt-5.")) {
            return ReasoningCapabilities(
                supported = true,
                mandatory = false,
                supportedEfforts = listOf("none", "low", "medium", "high", "xhigh"),
                defaultEffort = "medium",
                defaultEnabled = true
            )
        }
        if (id == "gpt-5" || id.startsWith("gpt-5-")) {
            return ReasoningCapabilities(
                supported = true,
                mandatory = true,
                supportedEfforts = listOf("minimal", "low", "medium", "high"),
                defaultEffort = "medium",
                defaultEnabled = true
            )
        }
        if (id == "gpt-6" || id.startsWith("gpt-6-") || id.startsWith("gpt-6.")) {
            return ReasoningCapabilities(
                supported = true,
                mandatory = true,
                supportedEfforts = listOf("low", "medium", "high", "xhigh"),
                defaultEffort = "medium",
                defaultEnabled = true
            )
        }
        return null
    }
}
