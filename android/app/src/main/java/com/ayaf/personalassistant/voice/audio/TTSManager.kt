package com.ayaf.personalassistant.voice.audio

import android.content.Context
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.ayaf.personalassistant.network.VoiceConfig
import com.k2fsa.sherpa.onnx.*
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object TTSManager {
    private val worker = Executors.newSingleThreadExecutor()
    private val playback = Executors.newSingleThreadExecutor()
    // One playing and one prepared segment at most, across all sessions.
    private val slots = java.util.concurrent.Semaphore(2)
    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    @Volatile private var current: StreamingTtsSession? = null

    fun init(context: Context) {
        app = context.applicationContext
    }

    private val piper by lazy {
        // The native phonemizer needs a filesystem directory, unlike the ONNX assets.
        val data = File(app.noBackupFilesDir, "piper-v1/espeak-ng-data")
        fun copy(path: String, dest: File) {
            val children = app.assets.list(path).orEmpty()
            if (children.isEmpty()) {
                app.assets.open(path).use { src -> dest.outputStream().use { src.copyTo(it) } }
            } else {
                dest.mkdirs()
                children.forEach { copy("$path/$it", File(dest, it)) }
            }
        }
        val ready = File(data.parentFile, "ready")
        if (!ready.exists()) {
            copy("piper/espeak-ng-data", data)
            ready.createNewFile()
        }
        OfflineTts(app.assets, OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = "piper/en_US-lessac-low.onnx",
                    tokens = "piper/tokens.txt",
                    dataDir = data.absolutePath
                ),
                numThreads = 2
            )
        ))
    }

    fun stop() {
        current?.stop()
        current = null
    }

    fun beginStreamingTts(onDone: () -> Unit): StreamingTtsSession {
        stop()
        return StreamingTtsSession(onDone).also { current = it }
    }

    class StreamingTtsSession(private val onDone: () -> Unit) {
        private val prefs = app.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        private val mode = VoiceConfig.outputMode(prefs)
        private val deepgramKey = if (mode == VoiceConfig.DEEPGRAM) {
            prefs.getString("deepgram_key", "").orEmpty().trim()
        } else ""
        private val openAiEndpoint = if (mode == VoiceConfig.OPENAI) {
            VoiceConfig.resolvedOutputEndpoint(prefs).takeIf { it.first.isConfigured() }
        } else null
        private val useRemote = deepgramKey.isNotBlank() || openAiEndpoint != null

        private val cloudText = StringBuilder()
        private val pending = CharArray(180)
        private var used = 0
        private var finished = false
        private val completed = AtomicBoolean()
        @Volatile private var stopped = false
        private var deepgram: DeepgramStreamingTTS? = null
        private var openAi: OpenAiTTS? = null

        init {
            if (!useRemote) worker.execute {
                if (!stopped) try { piper } catch (e: Exception) {
                    Log.w("Piper", "Voice warmup failed", e)
                }
            }
        }

        @Synchronized fun feedText(chunk: String) {
            if (finished || stopped) return
            if (useRemote) cloudText.append(chunk) else appendLocal(chunk)
        }

        private fun appendLocal(text: String) {
            var offset = 0
            while (offset < text.length && !stopped) {
                val count = minOf(pending.size - used, text.length - offset)
                text.toCharArray(pending, used, offset, offset + count)
                used += count
                offset += count
                drain(false)
            }
        }

        private fun drain(flush: Boolean) {
            while (used > 0) {
                val result = NativeAudio.phrase(pending, used, flush)
                check(result >= 0)
                val consumed = result ushr 16
                if (consumed == 0) {
                    check(used < pending.size && !flush)
                    break
                }
                val part = String(pending, 0, result and 65535).trim()
                pending.copyInto(pending, 0, consumed, used)
                used -= consumed
                if (part.isNotEmpty()) enqueue(part)
            }
        }

        @Synchronized fun finish() {
            if (finished || stopped) return
            finished = true
            if (!useRemote) return finishLocal()
            val reply = cloudText.toString().replace(Regex("[*_#`>]"), "").trim()
            if (reply.isBlank()) return done()

            val fallback: (String) -> Unit = {
                if (!stopped) {
                    appendLocal(reply)
                    finishLocal()
                }
            }

            if (openAiEndpoint != null) {
                val (key, model, voice) = openAiEndpoint
                openAi = OpenAiTTS(key, model, voice, ::done, fallback).also {
                    it.speak(reply)
                }
                return
            }

            val voice = prefs.getString("tts_voice", null) ?: DeepgramTTS.VOICES.first()
            deepgram = DeepgramStreamingTTS(deepgramKey, voice, ::done, fallback).also {
                it.start()
                reply.chunked(1800).forEach { segment -> it.speak(segment) }
                it.flush()
                it.stop()
            }
        }

        private fun finishLocal() {
            drain(true)
            worker.execute { playback.execute { done() } }
        }

        private fun enqueue(part: String) {
            worker.execute {
                if (stopped) return@execute
                slots.acquireUninterruptibly()
                try {
                    if (stopped) {
                        slots.release()
                        return@execute
                    }
                    val audio = piper.generate(part, 0, 1f)
                    playback.execute {
                        try {
                            if (!stopped && audio.samples.isNotEmpty()) play(audio)
                        } catch (e: Exception) {
                            Log.e("Piper", "Local playback failed", e)
                        } finally {
                            slots.release()
                        }
                    }
                } catch (e: Exception) {
                    slots.release()
                    Log.e("Piper", "Local synthesis failed", e)
                }
            }
        }

        private fun play(audio: GeneratedAudio) {
            val format = AudioFormat.Builder().setSampleRate(audio.sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            val track = AudioTrack.Builder().setAudioFormat(format)
                .setBufferSizeInBytes(audio.samples.size * 4)
                .setTransferMode(AudioTrack.MODE_STATIC).build()
            try {
                val written = track.write(audio.samples, 0, audio.samples.size, AudioTrack.WRITE_BLOCKING)
                if (written <= 0 || stopped) return
                track.play()
                val deadline = android.os.SystemClock.elapsedRealtime() + written * 1000L / audio.sampleRate + 1000
                while (!stopped && track.playbackHeadPosition < written &&
                    android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
            } finally {
                track.release()
            }
        }

        private fun done() {
            if (completed.compareAndSet(false, true)) main.post {
                if (!stopped && current === this) {
                    current = null
                    onDone()
                }
            }
        }

        @Synchronized fun stop() {
            stopped = true
            deepgram?.cancel()
            openAi?.cancel()
        }
    }
}
