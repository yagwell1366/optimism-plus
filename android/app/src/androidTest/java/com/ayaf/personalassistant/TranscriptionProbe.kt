package com.ayaf.personalassistant

import android.content.Context
import com.ayaf.personalassistant.network.AssistantClient
import com.ayaf.personalassistant.network.Transcription
import com.ayaf.personalassistant.network.TranscriptionSettings
import com.ayaf.personalassistant.network.VoiceConfig
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import okio.buffer
import okio.source
import org.json.JSONObject

/** Run the isolated instrumentation runner with -e transcription true. No external network. */
internal fun probeTranscription(context: Context) {
    check(context.packageName.endsWith(".probe"))
    val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
    val wav = File.createTempFile("quiet", ".wav", context.cacheDir)
    val pcmBytes = 32000
    wav.writeBytes(ByteBuffer.allocate(44 + pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(36 + pcmBytes).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2)
        .putShort(16).put("data".toByteArray()).putInt(pcmBytes).array())
    val before = prefs.all
    try {
        prefs.edit().putString("openai_key", "chat").putString("deepgram_key", "reply")
            .putBoolean("cloud_input", true).remove("voice_input_mode").apply()
        check(VoiceConfig.inputMode(prefs) == VoiceConfig.DEEPGRAM)
        val dg = TranscriptionSettings.read(prefs, VoiceConfig.DEEPGRAM)
        val ai = TranscriptionSettings.read(prefs, VoiceConfig.OPENAI)
        check(ai.resolvedKey(prefs) == "chat" && dg.resolvedKey(prefs) == "reply")
        check(ai.changeBase("https://example.org/v1").resolvedKey(prefs).isEmpty())
        check(dg.changeBase("https://example.org/v1").resolvedKey(prefs).isEmpty())
        prefs.edit().putString("voice_input_mode", VoiceConfig.LOCAL).apply()
        check(Transcription.remote(prefs, wav) == null)
        val offline = JSONObject(AssistantClient.transcribeAudio(context, wav.path)).getString("text")

        fun exercise(settings: TranscriptionSettings, status: Int, response: String, expected: String) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val base = "http://127.0.0.1:${server.localPort}/v1"
                val config = settings.changeBase(base).copy(apiKey = "test-key", language = "bn")
                prefs.edit().putString("voice_input_mode", config.mode).also { config.save(it) }.apply()
                check(config == TranscriptionSettings.read(prefs, config.mode))
                val task = FutureTask {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val source = socket.source().buffer()
                        val path = source.readUtf8LineStrict()
                        val headers = generateSequence { source.readUtf8LineStrict().ifEmpty { null } }
                            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                        val body = source.readByteArray(headers.getValue("content-length").toLong())
                        if (config.mode == VoiceConfig.OPENAI) {
                            check(path.startsWith("POST /v1/audio/transcriptions "))
                            check(headers["authorization"] == "Bearer test-key")
                            check(String(body).contains("name=\"language\"") && String(body).contains("\r\n\r\nbn\r\n"))
                        } else {
                            check(path.startsWith("POST /v1/listen?") && path.contains("language=bn"))
                            check(headers["authorization"] == "Token test-key")
                            check(body.contentEquals(wav.readBytes()))
                        }
                        val payload = response.toByteArray()
                        val head = "HTTP/1.1 $status Test\r\nContent-Type: application/json\r\n" +
                            "Connection: close\r\nContent-Length: ${payload.size}\r\n\r\n"
                        socket.getOutputStream().write(head.toByteArray() + payload)
                    }
                }
                thread(isDaemon = true) { task.run() }
                val result = JSONObject(AssistantClient.transcribeAudio(context, wav.path))
                task.get(6, TimeUnit.SECONDS)
                check(result.getString("text") == expected)
            }
        }
        exercise(ai, 200, """{"text":" hello "}""", "hello")
        exercise(dg, 200, """{"results":{"channels":[{"alternatives":[{"transcript":"yes"}]}]}}""", "yes")
        exercise(ai, 401, """{"error":"invalid token"}""", offline)
        exercise(dg, 200, """{"results":{}}""", offline)
        exercise(ai, 200, "<html>unexpected</html>", offline)
    } finally {
        wav.delete()
        val editor = prefs.edit()
        for (name in prefs.all.keys) {
            if (!name.startsWith("voice_") && name !in setOf("cloud_input", "openai_key", "deepgram_key")) continue
            when (val old = before[name]) {
                null -> editor.remove(name)
                is String -> editor.putString(name, old)
                is Boolean -> editor.putBoolean(name, old)
            }
        }
        editor.apply()
    }
}
