package com.ayaf.personalassistant.voice.audio

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages downloadable high-accuracy offline English ASR models stored under
 * `noBackupFilesDir/voice/<model-dir>/`.
 */
object OfflineAsrModelManager {

    data class Artifact(
        val name: String,
        val expectedBytes: Long,
        val minBytes: Long,
        val stage: String
    )

    enum class Model(
        val id: String,
        val displayName: String,
        val shortName: String,
        val dirRel: String,
        val baseUrl: String,
        val artifacts: List<Artifact>
    ) {
        PARAKEET_06B_V2(
            id = "parakeet_v2",
            displayName = "NVIDIA Parakeet TDT 0.6B v2 (INT8)",
            shortName = "Parakeet 0.6B",
            dirRel = "voice/parakeet-tdt-0.6b-v2",
            baseUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8/resolve/main",
            artifacts = listOf(
                Artifact("tokens.txt", 9_384L, 2_000L, "Downloading vocabulary"),
                Artifact("joiner.int8.onnx", 1_739_080L, 1_000_000L, "Downloading joiner"),
                Artifact("decoder.int8.onnx", 7_257_753L, 5_000_000L, "Downloading decoder"),
                Artifact("encoder.int8.onnx", 652_282_309L, 600_000_000L, "Downloading Parakeet encoder")
            )
        ),
        CANARY_180M(
            id = "canary_180m",
            displayName = "NVIDIA Canary 180M Flash (INT8)",
            shortName = "Canary 180M",
            dirRel = "voice/canary-180m-flash",
            baseUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8/resolve/main",
            artifacts = listOf(
                Artifact("tokens.txt", 53_555L, 10_000L, "Downloading vocabulary"),
                Artifact("decoder.int8.onnx", 74_437_848L, 60_000_000L, "Downloading Canary decoder"),
                Artifact("encoder.int8.onnx", 132_678_643L, 110_000_000L, "Downloading Canary encoder")
            )
        );

        fun expectedSizeMb(): Int {
            val total = artifacts.sumOf { it.expectedBytes }
            return ((total + (1024L * 1024L - 1)) / (1024L * 1024L)).toInt()
        }

        companion object {
            fun fromId(id: String?): Model? = entries.firstOrNull { it.id == id }
        }
    }

    private val LEGACY_DIRS = listOf(
        "voice/funasr-sensevoice",
        "voice/zipformer-en-20m"
    )

    private val downloadLock = Any()

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    data class DownloadProgress(
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val stage: String
    ) {
        val fraction: Float
            get() = if (totalBytes > 0L) (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }

    class DownloadCancelledException : IOException("Download cancelled")

    fun modelDir(context: Context, model: Model): File = File(context.noBackupFilesDir, model.dirRel)

    fun artifactFile(context: Context, model: Model, name: String): File = File(modelDir(context, model), name)

    fun isInstalled(context: Context, model: Model): Boolean {
        val dir = modelDir(context, model)
        return model.artifacts.all { art ->
            val file = File(dir, art.name)
            file.isFile && file.length() >= art.minBytes
        }
    }

    fun installedSizeBytes(context: Context, model: Model): Long {
        if (!isInstalled(context, model)) return 0L
        val dir = modelDir(context, model)
        return model.artifacts.sumOf { File(dir, it.name).length() }
    }

    fun cleanupLegacyModels(context: Context) {
        for (rel in LEGACY_DIRS) {
            val dir = File(context.noBackupFilesDir, rel)
            if (dir.exists()) {
                dir.listFiles()?.forEach { it.delete() }
                dir.delete()
            }
        }
    }

    fun delete(context: Context, model: Model) {
        synchronized(downloadLock) {
            LocalSpeech.releaseCached()
            val dir = modelDir(context, model)
            if (dir.exists()) {
                dir.listFiles()?.forEach { it.delete() }
                dir.delete()
            }
        }
    }

    fun download(
        context: Context,
        model: Model,
        cancel: AtomicBoolean = AtomicBoolean(false),
        onProgress: (DownloadProgress) -> Unit = {}
    ) {
        synchronized(downloadLock) {
            cleanupLegacyModels(context)
            val dir = modelDir(context, model)
            if (!dir.exists() && !dir.mkdirs()) {
                throw IOException("Could not create model directory")
            }

            val totalExpected = model.artifacts.sumOf { it.expectedBytes }
            var completedBeforeFile = 0L

            for (art in model.artifacts) {
                val dest = File(dir, art.name)
                if (!dest.isFile || dest.length() < art.minBytes) {
                    downloadFile(
                        url = "${model.baseUrl}/${art.name}",
                        dest = dest,
                        minBytes = art.minBytes,
                        cancel = cancel
                    ) { fileRead, _ ->
                        onProgress(
                            DownloadProgress(
                                bytesDownloaded = (completedBeforeFile + fileRead).coerceAtMost(totalExpected),
                                totalBytes = totalExpected,
                                stage = art.stage
                            )
                        )
                    }
                }
                completedBeforeFile += dest.length()
            }

            if (!isInstalled(context, model)) {
                throw IOException("Downloaded ${model.shortName} model failed integrity check")
            }
            val finalSize = installedSizeBytes(context, model)
            onProgress(DownloadProgress(finalSize, finalSize, "Ready"))
        }
    }

    private fun downloadFile(
        url: String,
        dest: File,
        minBytes: Long,
        cancel: AtomicBoolean,
        onChunk: (bytesRead: Long, contentLength: Long) -> Unit
    ) {
        if (cancel.get()) throw DownloadCancelledException()
        val temp = File(dest.parentFile, "${dest.name}.part")
        if (temp.exists()) temp.delete()

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "OptimismPlus/1.0")
            .get()
            .build()

        val call = httpClient.newCall(req)
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("Download failed (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw IOException("Empty response body")
                val contentLength = body.contentLength()
                var totalRead = 0L
                var lastReportMs = 0L

                body.byteStream().use { input ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (cancel.get()) {
                                call.cancel()
                                throw DownloadCancelledException()
                            }
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            totalRead += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 120L) {
                                lastReportMs = now
                                onChunk(totalRead, contentLength)
                            }
                        }
                        output.fd.sync()
                    }
                }

                onChunk(totalRead, contentLength)

                if (contentLength > 0L && totalRead != contentLength) {
                    throw IOException("Incomplete download ($totalRead / $contentLength bytes)")
                }
                if (totalRead < minBytes) {
                    throw IOException("Downloaded file unexpectedly small ($totalRead bytes)")
                }
                if (dest.exists() && !dest.delete()) {
                    throw IOException("Could not replace existing file ${dest.name}")
                }
                if (!temp.renameTo(dest)) {
                    throw IOException("Could not finalize ${dest.name}")
                }
            }
        } catch (e: Exception) {
            temp.delete()
            if (cancel.get() && e !is DownloadCancelledException) {
                throw DownloadCancelledException()
            }
            throw e
        }
    }
}
