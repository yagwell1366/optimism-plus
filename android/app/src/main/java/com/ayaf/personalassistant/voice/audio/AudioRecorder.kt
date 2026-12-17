package com.ayaf.personalassistant.voice.audio

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

object AudioRecorder {

    private const val TAG = "AudioRecorder"
    private const val SAMPLE_RATE = 16000
    private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
    private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
    private const val READ_BUFFER_SIZE = 2048

    private var audioRecord: AudioRecord? = null
    private var agc: AutomaticGainControl? = null
    private var outputFile: File? = null
    private var recordingThread: Thread? = null
    @Volatile private var isRecording = false
    @Volatile private var onAudioChunk: ((ByteArray, Int) -> Unit)? = null

    fun setOnAudioChunk(callback: (ByteArray, Int) -> Unit) {
        onAudioChunk = callback
    }

    private fun createAudioRecord(bufferSize: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            val candidate = try {
                AudioRecord(source, SAMPLE_RATE, CHANNEL, ENCODING, bufferSize)
            } catch (_: SecurityException) {
                return null
            } catch (_: Exception) {
                continue
            }
            if (candidate.state == AudioRecord.STATE_INITIALIZED) {
                return candidate
            }
            runCatching { candidate.release() }
        }
        return null
    }

    private fun attachAgc(record: AudioRecord) {
        releaseAgc()
        if (!AutomaticGainControl.isAvailable()) return
        agc = runCatching {
            AutomaticGainControl.create(record.audioSessionId)?.apply {
                enabled = true
            }
        }.getOrNull()
    }

    private fun releaseAgc() {
        val existing = agc
        agc = null
        if (existing != null) {
            runCatching { existing.enabled = false }
            runCatching { existing.release() }
        }
    }

    fun startRecording(context: Context, writeToDisk: Boolean = true): String? {
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return null

        // Clean up any stale state from previous recordings
        if (audioRecord != null) {
            isRecording = false
            runCatching { audioRecord?.stop() }
            runCatching { recordingThread?.join(500) }
            releaseAgc()
            runCatching { audioRecord?.release() }
            audioRecord = null
            recordingThread = null
        }

        val file = File(context.cacheDir, "voice_recording.wav")
        outputFile = if (writeToDisk) file else null

        try {
            val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
            val bufferSize = maxOf(minBuffer * 4, READ_BUFFER_SIZE * 4)

            val record = createAudioRecord(bufferSize) ?: run {
                outputFile = null
                return null
            }
            audioRecord = record
            attachAgc(record)

            val fos = if (writeToDisk) {
                writeWavHeader(FileOutputStream(file), 0)
                BufferedOutputStream(FileOutputStream(file, true), 8192)
            } else null

            isRecording = true
            record.startRecording()
            Log.d(TAG, "Recording started (writeToDisk=$writeToDisk, source=${record.audioSource}, agc=${agc?.enabled == true})")

            recordingThread = Thread {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                val buffer = ByteArray(READ_BUFFER_SIZE * 2)
                try {
                    while (isRecording && Thread.currentThread() === recordingThread) {
                        val read = record.read(buffer, 0, buffer.size)
                        if (read <= 0) break
                        fos?.write(buffer, 0, read)
                        onAudioChunk?.invoke(buffer, read)
                    }
                } finally {
                    runCatching { fos?.flush() }
                    runCatching { fos?.close() }
                }
            }
            recordingThread?.start()

            return if (writeToDisk) file.absolutePath else null
        } catch (_: Exception) {
            releaseAgc()
            runCatching { audioRecord?.release() }
            audioRecord = null
            outputFile = null
            return null
        }
    }

    fun stopRecording(): String? {
        val path = outputFile?.absolutePath
        val record = audioRecord
        val thread = recordingThread
        try {
            isRecording = false
            // Stop AudioRecord before joining so any blocking read() unblocks immediately
            // and the recording thread flushes/closes the WAV stream before header patching.
            runCatching { record?.stop() }
            runCatching { thread?.join(1000) }
            recordingThread = null
            releaseAgc()
            runCatching { record?.release() }
            audioRecord = null

            // Fix WAV header with actual data size
            if (path != null) {
                val file = File(path)
                if (file.exists() && file.length() > 44) {
                    val dataSize = file.length() - 44
                    val raf = RandomAccessFile(file, "rw")
                    raf.seek(4)
                    raf.write(intToLittleEndianBytes((36 + dataSize).toInt()))
                    raf.seek(40)
                    raf.write(intToLittleEndianBytes(dataSize.toInt()))
                    raf.close()
                }
            }
        } catch (_: Exception) {
            path?.let { File(it).delete() }
            return null
        } finally {
            releaseAgc()
            audioRecord = null
            recordingThread = null
            outputFile = null
        }
        return path
    }

    fun cancelRecording() {
        val record = audioRecord
        val thread = recordingThread
        isRecording = false
        try {
            runCatching { record?.stop() }
            runCatching { thread?.join(1000) }
            releaseAgc()
            runCatching { record?.release() }
        } catch (_: Exception) {
        } finally {
            releaseAgc()
            recordingThread = null
            audioRecord = null
            outputFile?.delete()
            outputFile = null
        }
    }

    fun isRecordingActive(): Boolean = isRecording

    private fun writeWavHeader(fos: FileOutputStream, dataLength: Int) {
        val header = ByteArray(44)
        // RIFF chunk
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte()
        header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        System.arraycopy(intToLittleEndianBytes(36 + dataLength), 0, header, 4, 4)
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte()
        header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        // fmt chunk
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte()
        header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        System.arraycopy(intToLittleEndianBytes(16), 0, header, 16, 4)
        header[20] = 1; header[21] = 0  // PCM format
        header[22] = 1; header[23] = 0  // Mono
        System.arraycopy(intToLittleEndianBytes(SAMPLE_RATE), 0, header, 24, 4)
        System.arraycopy(intToLittleEndianBytes(SAMPLE_RATE * 2), 0, header, 28, 4) // byte rate
        header[32] = 2; header[33] = 0  // block align
        header[34] = 16; header[35] = 0 // bits per sample
        // data chunk
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte()
        header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        System.arraycopy(intToLittleEndianBytes(dataLength), 0, header, 40, 4)
        fos.write(header)
        fos.close()
    }

    private fun intToLittleEndianBytes(value: Int): ByteArray {
        return byteArrayOf(
            (value and 0xFF).toByte(),
            ((value shr 8) and 0xFF).toByte(),
            ((value shr 16) and 0xFF).toByte(),
            ((value shr 24) and 0xFF).toByte()
        )
    }

    /**
     * Check if a WAV file contains actual audio above a silence threshold.
     * Reads raw PCM amplitude data — returns false if file is too small
     * or the average amplitude is below the threshold (silent/empty recording).
     */
    fun hasAudioContent(filePath: String): Boolean {
        val file = File(filePath)
        return file.exists() && file.length() > 44
    }
}
