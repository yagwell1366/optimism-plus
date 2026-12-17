package com.ayaf.personalassistant.voice.audio

import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure-Kotlin speech signal processing helpers shared by real-time voice endpointing
 * and offline ASR pre-processing (Canary 180M Flash, Parakeet 0.6B, Zipformer).
 */
internal object SpeechSignalProcessor {

    const val SAMPLE_RATE = 16_000
    private const val FRAME_SAMPLES = 320 // 20 ms at 16 kHz
    private const val TARGET_ACTIVE_RMS = 0.11f
    private const val MAX_GAIN = 24f
    private const val MIN_SPEECH_RMS_FOR_BOOST = 0.0008f
    private const val LEAD_PAD_FRAMES = 15 // 300 ms
    private const val TRAIL_PAD_FRAMES = 18 // 360 ms
    private const val END_ZERO_PAD_SAMPLES = 2560 // 160 ms

    data class PreparedAudio(
        val samples: FloatArray,
        val rawPeak: Float,
        val speechRms: Float,
        val noiseFloor: Float,
        val appliedGain: Float,
        val originalMs: Int,
        val trimmedMs: Int
    )

    /**
     * Prepares mono 16 kHz float audio in [-1, 1] for offline ASR:
     * 1. Removes DC offset.
     * 2. Estimates ambient noise floor and active-speech RMS (immune to single-sample clicks/pops).
     * 3. Trims long leading/trailing silence (preventing Canary/NeMo premature EOS on quiet prefixes).
     * 4. Normalizes active speech RMS to TARGET_ACTIVE_RMS with soft limiting (no harsh clipping).
     * 5. Appends a short 160 ms silent tail so encoder-decoder models finish the final phoneme cleanly.
     */
    fun prepareForAsr(input: FloatArray, sampleRate: Int = SAMPLE_RATE): PreparedAudio {
        if (input.isEmpty()) {
            return PreparedAudio(FloatArray(0), 0f, 0f, 0f, 1f, 0, 0)
        }
        val frameSize = (sampleRate / 50).coerceAtLeast(1) // 20 ms
        val originalMs = (input.size * 1000L / sampleRate).toInt()

        // 1. Remove DC offset and measure raw peak.
        var sum = 0.0
        for (v in input) sum += v
        val mean = (sum / input.size).toFloat()

        val centered = FloatArray(input.size)
        var rawPeak = 0f
        for (i in input.indices) {
            val v = input[i] - mean
            centered[i] = v
            val a = abs(v)
            if (a > rawPeak) rawPeak = a
        }

        // 2. Compute 20 ms frame RMS values.
        val frameCount = (centered.size + frameSize - 1) / frameSize
        val frameRms = FloatArray(frameCount)
        for (f in 0 until frameCount) {
            val start = f * frameSize
            val end = minOf(start + frameSize, centered.size)
            var energy = 0.0
            for (i in start until end) {
                val v = centered[i].toDouble()
                energy += v * v
            }
            frameRms[f] = sqrt(energy / (end - start)).toFloat()
        }

        val sortedRms = frameRms.copyOf().apply { sort() }
        val noiseFloor = sortedRms[((sortedRms.size - 1) * 0.15f).toInt().coerceIn(0, sortedRms.lastIndex)]
        val activeGate = maxOf(0.0018f, noiseFloor * 2.2f, noiseFloor + 0.0012f)

        // 3. Find speech bounds using 2-of-3 frame cluster to ignore isolated clicks/taps.
        var firstCluster = -1
        var lastCluster = -1
        var firstSingle = -1
        var lastSingle = -1
        for (f in 0 until frameCount) {
            if (frameRms[f] >= activeGate) {
                if (firstSingle < 0) firstSingle = f
                lastSingle = f
            }
            val lo = maxOf(0, f - 1)
            val hi = minOf(frameCount - 1, f + 1)
            var count = 0
            for (k in lo..hi) {
                if (frameRms[k] >= activeGate) count++
            }
            if (count >= 2 && frameRms[f] >= activeGate) {
                if (firstCluster < 0) firstCluster = f
                lastCluster = f
            }
        }

        val speechStartFrame = if (firstCluster >= 0) firstCluster else firstSingle
        val speechEndFrame = if (lastCluster >= 0) lastCluster else lastSingle

        val trimStartSample: Int
        val trimEndSample: Int
        if (speechStartFrame >= 0 && speechEndFrame >= speechStartFrame) {
            val startF = (speechStartFrame - LEAD_PAD_FRAMES).coerceAtLeast(0)
            val endF = (speechEndFrame + 1 + TRAIL_PAD_FRAMES).coerceAtMost(frameCount)
            trimStartSample = startF * frameSize
            trimEndSample = minOf(endF * frameSize, centered.size)
        } else {
            trimStartSample = 0
            trimEndSample = centered.size
        }

        val trimmedLen = (trimEndSample - trimStartSample).coerceAtLeast(1)
        val trimmedMs = (trimmedLen * 1000L / sampleRate).toInt()

        // 4. Compute robust active-speech RMS inside the trimmed window.
        val activeValues = ArrayList<Float>(frameCount)
        val startFrameIdx = trimStartSample / frameSize
        val endFrameIdx = ((trimEndSample + frameSize - 1) / frameSize).coerceAtMost(frameCount)
        for (f in startFrameIdx until endFrameIdx) {
            if (frameRms[f] >= activeGate) {
                activeValues.add(frameRms[f])
            }
        }
        val speechRms = if (activeValues.isNotEmpty()) {
            activeValues.sort()
            activeValues[((activeValues.size - 1) * 0.80f).toInt().coerceIn(0, activeValues.lastIndex)]
        } else {
            sortedRms[((sortedRms.size - 1) * 0.90f).toInt().coerceIn(0, sortedRms.lastIndex)]
        }

        // 5. Compute gain with noise-floor protection + smooth soft-limiter knee.
        val appliedGain = if (speechRms >= MIN_SPEECH_RMS_FOR_BOOST && speechRms < TARGET_ACTIVE_RMS) {
            val snr = speechRms / maxOf(noiseFloor, 0.0005f)
            val maxSafeGain = if (snr < 1.35f) {
                2.0f
            } else if (noiseFloor > 0.001f) {
                minOf(MAX_GAIN, (0.045f / noiseFloor).coerceAtLeast(3.0f))
            } else {
                MAX_GAIN
            }
            (TARGET_ACTIVE_RMS / speechRms).coerceIn(1.0f, maxSafeGain)
        } else {
            1.0f
        }

        val padSamples = if (sampleRate == SAMPLE_RATE) END_ZERO_PAD_SAMPLES else (sampleRate * 160 / 1000)
        val out = FloatArray(trimmedLen + padSamples)
        for (i in 0 until trimmedLen) {
            val scaled = centered[trimStartSample + i] * appliedGain
            out[i] = softLimit(scaled)
        }
        // Remaining padSamples stay 0.0f.
        return PreparedAudio(
            samples = out,
            rawPeak = rawPeak,
            speechRms = speechRms,
            noiseFloor = noiseFloor,
            appliedGain = appliedGain,
            originalMs = originalMs,
            trimmedMs = trimmedMs
        )
    }

    private fun softLimit(x: Float): Float {
        val a = abs(x)
        if (a <= 0.85f) return x
        // Smoothly compress peaks above 0.85 into [0.85, 0.98] without harsh digital clipping.
        val knee = 0.85f + 0.13f * tanh(((a - 0.85f) / 0.13f).toDouble()).toFloat()
        return sign(x) * knee
    }
}

/**
 * Adaptive, noise-floor-tracking speech endpoint detector for 16 kHz mono PCM16 audio.
 *
 * Replaces the old fixed RMS > 350 check so:
 * - Quiet / arm's-length speech (~RMS 100-300) is reliably detected instead of hanging.
 * - Initial mic-open transients (first 120 ms) and isolated clicks/taps (< 80 ms) do not
 *   trigger premature 2-second cutoffs that force the user to repeat themselves.
 * - Ambient room hum / fan noise is tracked in the noise floor instead of recording forever.
 */
class SpeechEndpoint {
    companion object {
        private const val FRAME_SAMPLES = 320 // 20 ms at 16 kHz
        private const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val STARTUP_IGNORE_FRAMES = 6 // 120 ms
        private const val TRAILING_SILENCE_FRAMES = 70 // 1.4 s after speech ends
        private const val MAX_FRAMES = 2250 // 45 s safety cap
        private const val MIN_SPEECH_RMS = 90.0
        private const val MIN_CONTINUE_RMS = 65.0
        private const val MIN_CONFIRM_BURST_FRAMES = 4 // 80 ms contiguous speech
        private const val MIN_CONFIRM_TOTAL_FRAMES = 7 // 140 ms cumulative speech
    }

    private val remainder = ByteArray(FRAME_BYTES)
    private var remainderBytes = 0

    private var totalFrames = 0
    private var noiseFloorRms = -1.0
    private var inSpeech = false
    private var activeBurstFrames = 0
    private var totalActiveFrames = 0
    private var silenceFramesSinceSpeech = 0
    @Volatile private var speechConfirmed = false
    @Volatile private var finished = false

    val hasDetectedSpeech: Boolean
        get() = speechConfirmed

    fun accept(bytes: ByteArray, length: Int): Boolean {
        if (finished || length <= 0) return false
        val safeLen = minOf(length, bytes.size)
        var offset = 0

        if (remainderBytes > 0) {
            val need = FRAME_BYTES - remainderBytes
            val take = minOf(need, safeLen)
            System.arraycopy(bytes, 0, remainder, remainderBytes, take)
            remainderBytes += take
            offset += take
            if (remainderBytes == FRAME_BYTES) {
                remainderBytes = 0
                if (processFrame(remainder, 0)) return true
            }
        }

        while (offset + FRAME_BYTES <= safeLen) {
            if (processFrame(bytes, offset)) return true
            offset += FRAME_BYTES
        }

        val leftover = safeLen - offset
        if (leftover > 0) {
            System.arraycopy(bytes, offset, remainder, 0, leftover)
            remainderBytes = leftover
        }
        return false
    }

    private fun processFrame(buf: ByteArray, offset: Int): Boolean {
        totalFrames++

        // DC-removed RMS in int16 units [0..32768].
        var sum = 0.0
        var idx = offset
        for (i in 0 until FRAME_SAMPLES) {
            val s = (buf[idx].toInt() and 0xFF) or (buf[idx + 1].toInt() shl 8)
            sum += s
            idx += 2
        }
        val mean = sum / FRAME_SAMPLES

        var energy = 0.0
        idx = offset
        for (i in 0 until FRAME_SAMPLES) {
            val s = ((buf[idx].toInt() and 0xFF) or (buf[idx + 1].toInt() shl 8)).toDouble() - mean
            energy += s * s
            idx += 2
        }
        val rms = sqrt(energy / FRAME_SAMPLES)

        if (noiseFloorRms < 0.0) {
            // Avoid seeding the noise floor with an initial mic-open pop.
            if (rms <= 800.0 || totalFrames >= STARTUP_IGNORE_FRAMES) {
                noiseFloorRms = rms.coerceIn(20.0, 2000.0)
            }
        }

        val floor = if (noiseFloorRms < 0.0) 40.0 else noiseFloorRms
        val startThreshold = maxOf(MIN_SPEECH_RMS, floor * 2.5, floor + 70.0)
        val continueThreshold = maxOf(MIN_CONTINUE_RMS, floor * 1.8, floor + 45.0)
        val threshold = if (inSpeech) continueThreshold else startThreshold

        val isStartup = totalFrames <= STARTUP_IGNORE_FRAMES
        val active = !isStartup && rms >= threshold

        if (active) {
            inSpeech = true
            activeBurstFrames++
            totalActiveFrames++
            silenceFramesSinceSpeech = 0
            if (activeBurstFrames >= MIN_CONFIRM_BURST_FRAMES ||
                totalActiveFrames >= MIN_CONFIRM_TOTAL_FRAMES
            ) {
                speechConfirmed = true
            }
        } else {
            inSpeech = false
            activeBurstFrames = 0
            if (speechConfirmed) {
                silenceFramesSinceSpeech++
            }
            // Adapt noise floor only on non-speech frames.
            if (noiseFloorRms >= 0.0) {
                val alpha = if (rms < noiseFloorRms) 0.15 else 0.03
                noiseFloorRms = (noiseFloorRms * (1.0 - alpha) + rms * alpha).coerceIn(15.0, 2500.0)
            }
        }

        if (totalFrames >= MAX_FRAMES ||
            (speechConfirmed && silenceFramesSinceSpeech >= TRAILING_SILENCE_FRAMES)
        ) {
            finished = true
            return true
        }
        return false
    }
}
