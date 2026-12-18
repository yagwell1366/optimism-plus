package com.ayaf.personalassistant.memory

import android.app.Application
import android.content.Context
import com.ayaf.personalassistant.network.EmbedderConfig
import com.ayaf.personalassistant.network.ProviderKey
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class AssistantApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        DeviceAssistant.attach(this)
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            com.ayaf.personalassistant.voice.audio.LocalSpeech.releaseCached()
        }
    }
}

object DeviceAssistant {
    private lateinit var app: Application
    private val prefs get() = app.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
    private val started = AtomicBoolean(false)

    // This process owns the outbox. Discard interrupted sends on first access,
    // before a new selection can be written. Never touch the user's original.
    private val assistantDir by lazy {
        app.noBackupFilesDir.resolve("assistant").apply {
            mkdirs()
            // Older builds left temporary picker copies behind after crashes.
            val legacy = Regex("""chat_-?[0-9]+[.](jpg|png|webp|gif)""")
            app.cacheDir.listFiles()?.forEach { file ->
                if (legacy.matches(file.name) && file.isFile) file.delete()
            }
            resolve("outbox").listFiles()?.forEach { file ->
                if (file.isFile && runCatching { UUID.fromString(file.name) }.isSuccess) file.delete()
            }
        }
    }

    internal fun newChatImage(): File {
        val dir = assistantDir.resolve("outbox")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException()
        return dir.resolve(UUID.randomUUID().toString()).also {
            if (!it.createNewFile()) throw IOException()
        }
    }

    private fun ensureStarted() {
        if (started.get()) return
        synchronized(this) {
            if (started.get()) return
            val potionDir = ensurePotionAssets(assistantDir.resolve("potion"))
            NativeAssistantBridge.nativeStart(
                assistantDir.absolutePath,
                potionDir.absolutePath,
                EmbedderConfig.resolveJson(prefs).toString(),
                prefs.getBoolean("memory_living_profile", true),
            )
            started.set(true)
        }
    }

    /** Extracts bundled Potion-4M weights once into no-backup app storage so Rust maps them directly. */
    private fun ensurePotionAssets(targetDir: File): File {
        targetDir.mkdirs()
        for (name in arrayOf("vocab.txt", "weights.bin")) {
            val dest = targetDir.resolve(name)
            if (dest.isFile && dest.length() > 0L) continue
            runCatching {
                val tmp = targetDir.resolve("$name.tmp")
                app.assets.open("potion/$name").use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
            }
        }
        return targetDir
    }

    internal fun attach(application: Application) {
        app = application
    }

    fun status(): JSONObject {
        ensureStarted()
        return JSONObject(NativeAssistantBridge.nativeStatus())
    }

    fun configure(embedderConfig: JSONObject, livingProfile: Boolean? = null): JSONObject {
        ensureStarted()
        val tri = when (livingProfile) {
            true -> 1
            false -> 0
            null -> -1
        }
        return JSONObject(NativeAssistantBridge.nativeConfigure(embedderConfig.toString(), tri))
    }

    fun refreshEmbedder(): JSONObject =
        configure(EmbedderConfig.resolveJson(prefs), prefs.getBoolean("memory_living_profile", true))

    fun maintain(key: ProviderKey, model: String): JSONObject {
        ensureStarted()
        return JSONObject(
            NativeAssistantBridge.nativeMaintain(key.provider.id, key.base, model, key.value)
        )
    }

    fun regenerateProfile(key: ProviderKey, model: String): JSONObject {
        ensureStarted()
        return JSONObject(
            NativeAssistantBridge.nativeRegenerateProfile(key.provider.id, key.base, model, key.value)
        )
    }

    fun plan(claim: Boolean): JSONObject {
        ensureStarted()
        return JSONObject(NativeAssistantBridge.nativePlan(claim))
    }

    fun request(method: String, path: String, body: String? = null): JSONObject {
        ensureStarted()
        val result = try {
            JSONObject(NativeAssistantBridge.nativeRequest(method, path, body ?: ""))
        } catch (_: Exception) {
            // Never expose request bodies or internal error details in logcat.
            throw IOException("Couldn’t complete this device operation.")
        }
        if (method != "GET" && (path.startsWith("/goals") || path == "/device/next_wake" || path == "/v2/chat")) {
            CheckInJob.refresh(app)
        }
        return result
    }

    fun optional(method: String, path: String, body: String? = null): JSONObject? =
        try { request(method, path, body) } catch (_: Exception) { null }

    private val activeStreamHandle = AtomicLong(0L)

    fun chatInProgress() = activeStreamHandle.get() != 0L

    fun cancel() {
        val handle = activeStreamHandle.get()
        if (handle != 0L) {
            NativeAssistantBridge.nativeCancelStream(handle)
        }
    }

    fun stream(path: String, body: String): Sequence<String> = sequence {
        ensureStarted()
        val stopped = AtomicBoolean(false)
        var handle = 0L
        try {
            handle = NativeAssistantBridge.nativeStartStream(path, body)
            if (handle == 0L) {
                throw IOException("Failed to start stream")
            }
            if (path == "/v2/chat/stream") {
                activeStreamHandle.set(handle)
            }
            while (true) {
                val event = NativeAssistantBridge.nativeNextStreamEvent(handle) ?: break
                if (stopped.get()) break
                yield(event)
            }
        } catch (_: Exception) {
            if (!stopped.get()) {
                val error = JSONObject()
                    .put("type", "error")
                    .put("message", "Check your model settings and connection.")
                yield("RESULT:$error")
            }
        } finally {
            stopped.set(true)
            if (handle != 0L) {
                activeStreamHandle.compareAndSet(handle, 0L)
                runCatching { NativeAssistantBridge.nativeCloseStream(handle) }
            }
            CheckInJob.refresh(app)
        }
    }
}
