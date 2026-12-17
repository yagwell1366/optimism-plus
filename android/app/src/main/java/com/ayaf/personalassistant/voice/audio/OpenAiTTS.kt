package com.ayaf.personalassistant.voice.audio

import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.ayaf.personalassistant.network.ProviderKey
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** Streams spoken audio from an OpenAI-compatible /audio/speech endpoint. */
class OpenAiTTS(
    private val key: ProviderKey,
    private val model: String,
    private val voice: String,
    private val onDone: () -> Unit,
    private val onError: (String) -> Unit,
) {
    private val TAG = "OpenAiTTS"
    @Volatile private var cancelled = false
    @Volatile private var activeCall: Call? = null
    @Volatile private var audioTrack: AudioTrack? = null

    companion object {
        private val JSON = "application/json".toMediaType()
        private val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    fun speak(text: String) {
        Thread {
            if (cancelled) return@Thread
            try {
                val base = key.base.ifBlank { key.provider.defaultBase }.trimEnd('/')
                val payload = JSONObject().apply {
                    put("model", model)
                    put("voice", voice)
                    put("input", text)
                    put("response_format", "pcm")
                }
                val builder = Request.Builder()
                    .url("$base/audio/speech")
                    .header("Content-Type", "application/json")
                    .post(payload.toString().toRequestBody(JSON))
                if (key.value.isNotBlank()) {
                    builder.header("Authorization", "Bearer ${key.value}")
                }
                val call = client.newCall(builder.build())
                activeCall = call
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code}")
                    }
                    val stream = response.body?.byteStream()
                        ?: throw IllegalStateException("Empty audio response")
                    playStream(stream)
                }
                if (!cancelled) onDone()
            } catch (e: Exception) {
                cleanupAudio()
                if (!cancelled) {
                    Log.w(TAG, "OpenAI-compatible TTS failed, falling back to Piper", e)
                    onError(e.message ?: "OpenAI TTS failed")
                }
            } finally {
                activeCall = null
            }
        }.start()
    }

    private fun playStream(stream: InputStream) {
        val header = ByteArray(44)
        var headerRead = 0
        while (headerRead < header.size && !cancelled) {
            val n = stream.read(header, headerRead, header.size - headerRead)
            if (n < 0) break
            headerRead += n
        }
        if (cancelled || headerRead == 0) return

        var sampleRate = 24000
        var channels = AudioFormat.CHANNEL_OUT_MONO
        var bytesPerFrame = 2
        val isWav = headerRead >= 44 &&
            header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() &&
            header[2] == 'F'.code.toByte() && header[3] == 'F'.code.toByte() &&
            header[8] == 'W'.code.toByte() && header[9] == 'A'.code.toByte() &&
            header[10] == 'V'.code.toByte() && header[11] == 'E'.code.toByte()

        if (isWav) {
            val ch = (header[22].toInt() and 0xFF) or ((header[23].toInt() and 0xFF) shl 8)
            val sr = (header[24].toInt() and 0xFF) or
                ((header[25].toInt() and 0xFF) shl 8) or
                ((header[26].toInt() and 0xFF) shl 16) or
                ((header[27].toInt() and 0xFF) shl 24)
            if (sr in 8000..48000) sampleRate = sr
            if (ch == 2) {
                channels = AudioFormat.CHANNEL_OUT_STEREO
                bytesPerFrame = 4
            }
        }

        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channels, AudioFormat.ENCODING_PCM_16BIT)
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(channels)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        val attributes = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_ASSISTANT)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val track = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf, sampleRate * bytesPerFrame))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack = track
        track.play()

        var totalFrames = 0L
        var carryByte: Byte? = null

        fun writeAligned(data: ByteArray, length: Int) {
            if (length <= 0 || cancelled) return
            val combined = if (carryByte != null) {
                ByteArray(length + 1).also {
                    it[0] = carryByte!!
                    System.arraycopy(data, 0, it, 1, length)
                }
            } else {
                data
            }
            val totalLen = if (carryByte != null) length + 1 else length
            carryByte = null
            val remainder = totalLen % bytesPerFrame
            val writable = totalLen - remainder
            if (remainder == 1 && bytesPerFrame == 2) {
                carryByte = combined[writable]
            }
            if (writable > 0) {
                val written = track.write(combined, 0, writable)
                if (written > 0) totalFrames += written / bytesPerFrame
            }
        }

        try {
            if (!isWav) {
                writeAligned(header, headerRead)
            }
            val buffer = ByteArray(8192)
            while (!cancelled) {
                val read = stream.read(buffer)
                if (read < 0) break
                writeAligned(buffer, read)
            }
            if (!cancelled && totalFrames > 0) {
                val deadline = android.os.SystemClock.elapsedRealtime() +
                    (totalFrames * 1000L / sampleRate) + 1500L
                while (!cancelled && track.playbackHeadPosition.toLong() < totalFrames &&
                    android.os.SystemClock.elapsedRealtime() < deadline
                ) {
                    Thread.sleep(25)
                }
            }
        } finally {
            cleanupAudio()
        }
    }

    fun cancel() {
        cancelled = true
        try { activeCall?.cancel() } catch (_: Exception) {}
        cleanupAudio()
    }

    private fun cleanupAudio() {
        try {
            audioTrack?.let {
                try { it.stop() } catch (_: Exception) {}
                it.release()
            }
        } catch (_: Exception) {}
        audioTrack = null
    }
}
