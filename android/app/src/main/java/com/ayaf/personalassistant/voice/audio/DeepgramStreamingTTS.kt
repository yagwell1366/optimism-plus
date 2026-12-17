package com.ayaf.personalassistant.voice.audio

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

class DeepgramStreamingTTS(
    private val apiKey: String,
    private val voice: String,
    private val onDone: (() -> Unit)? = null,
    private val onError: (String) -> Unit,
) {
    private val TAG = "DeepgramStreamingTTS"

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var isStarted = false
    @Volatile private var isClosed = false
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var pendingFlushes = 0
    @Volatile private var stopRequested = false

    companion object {
        private val sharedClient = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(120, TimeUnit.SECONDS)
            .build()
    }

    private val url = "wss://api.deepgram.com/v1/speak" +
        "?model=$voice" +
        "&encoding=linear16" +
        "&sample_rate=24000"

    private val sampleRate = 24000

    fun start() {
        if (isStarted) return
        isStarted = true

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Token $apiKey")
            .build()

        webSocket = sharedClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.d(TAG, "WebSocket connected to Deepgram TTS")
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                Log.d(TAG, "Received audio frame: ${bytes.size} bytes")
                writeAudio(bytes.toByteArray())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val msg = org.json.JSONObject(text)
                    if (msg.optString("type") == "Flushed") {
                        pendingFlushes = (pendingFlushes - 1).coerceAtLeast(0)
                        Log.d(TAG, "Flushed received, pendingFlushes=$pendingFlushes")
                        if (stopRequested && pendingFlushes == 0) {
                            sendCloseAndDrain()
                        }
                    }
                } catch (_: Exception) {}
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "WebSocket closed: $code $reason")
                drainAndFinish()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "WebSocket failure", t)
                response?.close()
                if (!isClosed) {
                    if (totalSamplesWritten > 0) {
                        drainAndFinish()
                    } else {
                        isClosed = true
                        cleanupAudio()
                        onError(t.message ?: "Deepgram TTS connection failed")
                    }
                }
            }
        })

        Log.d(TAG, "Deepgram streaming TTS started with voice $voice")
    }

    fun speak(text: String) {
        if (!isStarted || isClosed) return
        try {
            val msg = org.json.JSONObject().apply {
                put("type", "Speak")
                put("text", text)
            }.toString()
            webSocket?.send(msg)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send Speak", e)
        }
    }

    fun flush() {
        if (!isStarted || isClosed) return
        try {
            val msg = org.json.JSONObject().put("type", "Flush").toString()
            webSocket?.send(msg)
            pendingFlushes++
            Log.d(TAG, "Sent Flush, pendingFlushes=$pendingFlushes")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send Flush", e)
        }
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false
        stopRequested = true

        if (pendingFlushes == 0) {
            sendCloseAndDrain()
        } else {
            Log.d(TAG, "stop() called with $pendingFlushes pending flushes — waiting for Flushed responses")
            Thread {
                Thread.sleep(60_000)
                if (!isClosed && stopRequested) {
                    Log.d(TAG, "Flush timeout (60s) — forcing close")
                    sendCloseAndDrain()
                }
            }.start()
        }
    }

    private fun sendCloseAndDrain() {
        if (isClosed) return
        try {
            val msg = org.json.JSONObject().put("type", "Close").toString()
            webSocket?.send(msg)
            Log.d(TAG, "Sent Close")
        } catch (_: Exception) {}

        Thread {
            Thread.sleep(10_000)
            if (!isClosed) {
                Log.d(TAG, "Post-close timeout, draining")
                try {
                    webSocket?.close(1000, "Normal closure")
                } catch (_: Exception) {}
                webSocket = null
                drainAndFinish()
            }
        }.start()
    }

    fun cancel() {
        isStarted = false
        isClosed = true
        try {
            webSocket?.close(1000, "Cancelled")
        } catch (_: Exception) {}
        webSocket = null
        cleanupAudio()
    }

    private fun ensureAudioTrack() {
        if (audioTrack != null) return
        val bufferSize = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        audioTrack = AudioTrack(
            AudioManager.STREAM_MUSIC,
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(bufferSize, sampleRate * 2),
            AudioTrack.MODE_STREAM,
        )
        audioTrack?.play()
        Log.d(TAG, "AudioTrack created and playing (stream mode)")
    }

    private fun writeAudio(pcmBytes: ByteArray) {
        if (isClosed) return
        try {
            ensureAudioTrack()
            audioTrack?.write(pcmBytes, 0, pcmBytes.size)
            totalSamplesWritten += pcmBytes.size / 2
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write audio", e)
        }
    }

    private var totalSamplesWritten = 0

    private fun drainAndFinish() {
        if (isClosed) return
        isClosed = true

        try {
            val track = audioTrack
            if (track != null) {
                val playedFrames = track.playbackHeadPosition
                val remainingFrames = totalSamplesWritten - playedFrames
                val drainMs = remainingFrames.toLong() * 1000 / sampleRate
                Log.d(TAG, "Draining audio: $remainingFrames frames remaining (~${drainMs}ms)")
                if (drainMs > 0) {
                    Thread.sleep(drainMs + 100)
                }
                track.stop()
                track.release()
            }
        } catch (_: Exception) {}
        audioTrack = null

        Log.d(TAG, "TTS playback done")
        onDone?.invoke()
    }

    private fun cleanupAudio() {
        try {
            val track = audioTrack
            if (track != null) {
                track.stop()
                track.release()
            }
        } catch (_: Exception) {}
        audioTrack = null
    }
}
