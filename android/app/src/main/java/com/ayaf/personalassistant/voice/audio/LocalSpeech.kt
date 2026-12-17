package com.ayaf.personalassistant.voice.audio

import android.content.Context
import android.util.Log
import com.ayaf.personalassistant.network.VoiceConfig
import com.k2fsa.sherpa.onnx.*
import java.io.DataInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

private fun transducer(dir: String, suffix: String) = OnlineModelConfig(
    transducer = OnlineTransducerModelConfig(
        encoder = "$dir/encoder-$suffix.int8.onnx",
        decoder = "$dir/decoder-$suffix.onnx",
        joiner = "$dir/joiner-$suffix.int8.onnx"
    ),
    tokens = "$dir/tokens.txt",
    numThreads = 1
)

private fun speechModel() = transducer("wake", "epoch-12-avg-2-chunk-16-left-64")

class WakeDetector(context: Context, phrase: String) : AutoCloseable {
    companion object {
        const val DEFAULT = "Hey computer"
        fun normalize(text: String) = text.lowercase(java.util.Locale.ROOT)
            .replace("'", "").replace(Regex("[^a-z]+"), " ").trim()

        fun valid(text: String) = text.length <= 48 && text.matches(Regex("[a-zA-Z' ]+")) &&
            normalize(text).count { it.isLetter() } >= 3
    }

    private val target = normalize(phrase)
    private val detector = OnlineRecognizer(context.assets, OnlineRecognizerConfig(
        modelConfig = speechModel(), enableEndpoint = true
    ))
    private val stream = detector.createStream("")
    var lastHeard = ""
        private set

    private val converter = PcmConverter()
    private var previousText = ""
    private val paddedTarget = " $target "

    fun heard(samples: ByteArray, count: Int): Boolean {
        stream.acceptWaveform(converter.convert(samples, count), 16000)
        while (detector.isReady(stream)) {
            detector.decode(stream)
            val text = detector.getResult(stream).text
            if (text != previousText) {
                previousText = text
                val words = normalize(text)
                if (words.isNotBlank()) lastHeard = words
                if (paddedTarget in " $words ") return true
            }
            if (detector.isEndpoint(stream)) {
                detector.reset(stream)
                previousText = ""
            }
        }
        return false
    }

    override fun close() {
        stream.release()
        detector.release()
    }
}

internal object NativeAudio {
    init { System.loadLibrary("assistant_audio") }
    external fun phrase(input: CharArray, length: Int, flush: Boolean): Int
    external fun convert(input: ByteArray, length: Int, output: FloatArray): Int
    external fun endpoint(input: ByteArray, length: Int, state: Long): Long
}

// Sherpa consumes the entire float array synchronously, including on a short read.
private class PcmConverter {
    private var samples = FloatArray(0)
    fun convert(bytes: ByteArray, length: Int): FloatArray {
        require(length in 2..8192 && length % 2 == 0 && length <= bytes.size)
        if (samples.size != length / 2) samples = FloatArray(length / 2)
        check(NativeAudio.convert(bytes, length, samples) == samples.size)
        return samples
    }
}

// SpeechEndpoint lives in SpeechSignalProcessor.kt (adaptive noise-floor endpointing).

object LocalSpeech {
    private const val TAG = "LocalSpeech"
    private const val SAMPLE_RATE = 16000
    private const val MAX_PCM_BYTES = SAMPLE_RATE * 2 * 180L // 3 minutes of 16kHz PCM16
    private const val IDLE_RELEASE_MS = 60_000L

    private val STANDALONE_I_REGEX = Regex("\\bi(?=('m|'ve|'ll|'d|\\b))")

    private val cacheLock = Any()
    private var cachedOffline: OfflineRecognizer? = null
    private var cachedModel: OfflineAsrModelManager.Model? = null
    private var idleEvictFuture: ScheduledFuture<*>? = null
    private val idleExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "offline-asr-reaper").apply { isDaemon = true }
    }

    fun releaseCached() {
        synchronized(cacheLock) {
            idleEvictFuture?.cancel(false)
            idleEvictFuture = null
            cachedOffline?.let { recognizer ->
                runCatching { recognizer.release() }
            }
            cachedOffline = null
            cachedModel = null
        }
    }

    @Synchronized
    fun transcribe(context: Context, wav: File): String {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val engineId = VoiceConfig.localEngine(prefs)
        val preferred = OfflineAsrModelManager.Model.fromId(engineId)

        // Try preferred downloadable model first, then any other installed high-accuracy model,
        // and always fall back to the bundled 6 MB Zipformer so voice input never fails.
        val candidates = buildList {
            if (preferred != null && OfflineAsrModelManager.isInstalled(appContext, preferred)) {
                add(preferred)
            }
            if (engineId != VoiceConfig.LOCAL_ENGINE_ZIPFORMER_TINY) {
                for (model in OfflineAsrModelManager.Model.entries) {
                    if (model != preferred && OfflineAsrModelManager.isInstalled(appContext, model)) {
                        add(model)
                    }
                }
            }
        }

        for (model in candidates) {
            try {
                return transcribeWithOfflineModel(appContext, wav, model)
            } catch (e: Throwable) {
                Log.w(TAG, "${model.shortName} transcription failed, trying fallback", e)
                releaseCached()
            }
        }

        return transcribeWithZipformer(appContext, wav)
    }

    /**
     * Pre-warms the configured offline ASR recognizer in the background (when installed)
     * so the first utterance doesn't stall 4-5 seconds loading ONNX weights from storage.
     */
    fun warmupIfInstalled(context: Context) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        if (VoiceConfig.inputMode(prefs) != VoiceConfig.LOCAL) return
        val engineId = VoiceConfig.localEngine(prefs)
        if (engineId == VoiceConfig.LOCAL_ENGINE_ZIPFORMER_TINY) return
        val preferred = OfflineAsrModelManager.Model.fromId(engineId)
        val model = when {
            preferred != null && OfflineAsrModelManager.isInstalled(appContext, preferred) -> preferred
            else -> OfflineAsrModelManager.Model.entries.firstOrNull {
                OfflineAsrModelManager.isInstalled(appContext, it)
            }
        } ?: return
        runCatching {
            obtainOfflineRecognizer(appContext, model)
            scheduleIdleEviction()
            Log.d(TAG, "Pre-warmed ${model.shortName}")
        }.onFailure { e ->
            Log.w(TAG, "Warmup failed for ${model.shortName}", e)
        }
    }

    @Synchronized
    fun transcribeWithOfflineModel(
        context: Context,
        wav: File,
        model: OfflineAsrModelManager.Model
    ): String {
        val appContext = context.applicationContext
        check(OfflineAsrModelManager.isInstalled(appContext, model)) {
            "${model.shortName} is not installed"
        }

        val prepared = readPreparedWavSamples(wav)
        val recognizer = obtainOfflineRecognizer(appContext, model)
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(prepared.samples, SAMPLE_RATE)
            recognizer.decode(stream)
            val text = recognizer.getResult(stream).text.trim()
            Log.d(
                TAG,
                "${model.shortName}: ${prepared.originalMs}ms->${prepared.trimmedMs}ms " +
                    "rms=${"%.4f".format(Locale.US, prepared.speechRms)} " +
                    "floor=${"%.4f".format(Locale.US, prepared.noiseFloor)} " +
                    "gain=${"%.1f".format(Locale.US, prepared.appliedGain)}x " +
                    "chars=${text.length}"
            )
            text
        } finally {
            stream.release()
            scheduleIdleEviction()
        }
    }

    private fun obtainOfflineRecognizer(
        context: Context,
        model: OfflineAsrModelManager.Model
    ): OfflineRecognizer {
        synchronized(cacheLock) {
            idleEvictFuture?.cancel(false)
            idleEvictFuture = null
            val existing = cachedOffline
            if (existing != null && cachedModel == model) {
                return existing
            }
            existing?.let { runCatching { it.release() } }
            cachedOffline = null
            cachedModel = null

            val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            val modelConfig = when (model) {
                OfflineAsrModelManager.Model.PARAKEET_06B_V2 -> OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = OfflineAsrModelManager.artifactFile(context, model, "encoder.int8.onnx").absolutePath,
                        decoder = OfflineAsrModelManager.artifactFile(context, model, "decoder.int8.onnx").absolutePath,
                        joiner = OfflineAsrModelManager.artifactFile(context, model, "joiner.int8.onnx").absolutePath
                    ),
                    tokens = OfflineAsrModelManager.artifactFile(context, model, "tokens.txt").absolutePath,
                    numThreads = threads,
                    provider = "cpu",
                    modelType = "nemo_transducer"
                )
                OfflineAsrModelManager.Model.CANARY_180M -> OfflineModelConfig(
                    canary = OfflineCanaryModelConfig(
                        encoder = OfflineAsrModelManager.artifactFile(context, model, "encoder.int8.onnx").absolutePath,
                        decoder = OfflineAsrModelManager.artifactFile(context, model, "decoder.int8.onnx").absolutePath,
                        srcLang = "en",
                        tgtLang = "en",
                        usePnc = true
                    ),
                    tokens = OfflineAsrModelManager.artifactFile(context, model, "tokens.txt").absolutePath,
                    numThreads = threads,
                    provider = "cpu"
                )
            }
            val config = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                modelConfig = modelConfig,
                decodingMethod = "greedy_search"
            )
            val created = OfflineRecognizer(assetManager = null, config = config)
            cachedOffline = created
            cachedModel = model
            return created
        }
    }

    private fun scheduleIdleEviction() {
        synchronized(cacheLock) {
            idleEvictFuture?.cancel(false)
            idleEvictFuture = idleExecutor.schedule(
                { releaseCached() },
                IDLE_RELEASE_MS,
                TimeUnit.MILLISECONDS
            )
        }
    }

    /**
     * Reads 16 kHz mono PCM16 WAV into float samples, removes DC offset, trims excessive
     * leading/trailing silence, and normalizes active speech RMS with soft limiting.
     */
    private fun readPreparedWavSamples(wav: File): SpeechSignalProcessor.PreparedAudio {
        val totalPcmBytes = (wav.length() - 44L).coerceAtMost(MAX_PCM_BYTES)
        require(totalPcmBytes > 0L && totalPcmBytes % 2L == 0L)
        val totalSamples = (totalPcmBytes / 2L).toInt()
        val raw = FloatArray(totalSamples)
        val converter = PcmConverter()
        val buffer = ByteArray(8192)
        var offset = 0
        DataInputStream(wav.inputStream().buffered()).use { input ->
            require(input.skipBytes(44) == 44)
            var remaining = totalPcmBytes
            while (remaining > 0L) {
                val length = minOf(remaining, buffer.size.toLong()).toInt()
                input.readFully(buffer, 0, length)
                val chunk = converter.convert(buffer, length)
                System.arraycopy(chunk, 0, raw, offset, chunk.size)
                offset += chunk.size
                remaining -= length
            }
        }
        return SpeechSignalProcessor.prepareForAsr(raw, SAMPLE_RATE)
    }

    private fun formatAllCaps(raw: String): String {
        val trimmed = raw.trim().replace(Regex("\\s+"), " ")
        if (trimmed.isEmpty() || trimmed.any { it.isLowerCase() }) return trimmed
        val fixedI = STANDALONE_I_REGEX.replace(trimmed.lowercase(Locale.US), "I")
        return fixedI.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(Locale.US) else ch.toString()
        }
    }

    private fun transcribeWithZipformer(context: Context, wav: File): String {
        val prepared = readPreparedWavSamples(wav)
        val recognizer = OnlineRecognizer(
            context.assets,
            OnlineRecognizerConfig(
                modelConfig = speechModel(),
                enableEndpoint = false
            )
        )
        try {
            val stream = recognizer.createStream("")
            try {
                stream.acceptWaveform(prepared.samples, SAMPLE_RATE)
                stream.acceptWaveform(FloatArray(8000), SAMPLE_RATE)
                stream.inputFinished()
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                return formatAllCaps(recognizer.getResult(stream).text)
            } finally {
                stream.release()
            }
        } finally {
            recognizer.release()
        }
    }
}
