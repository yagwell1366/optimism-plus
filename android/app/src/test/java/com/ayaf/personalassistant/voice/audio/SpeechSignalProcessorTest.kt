package com.ayaf.personalassistant.voice.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class SpeechSignalProcessorTest {

    private fun pcmChunk(samples: Int, amplitude: Int, freqHz: Double = 300.0, dcOffset: Int = 0): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (dcOffset + amplitude * sin(2.0 * PI * freqHz * i / 16000.0))
                .toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun floatTone(samples: Int, amplitude: Float, freqHz: Double = 300.0, dcOffset: Float = 0f): FloatArray {
        return FloatArray(samples) { i ->
            dcOffset + (amplitude * sin(2.0 * PI * freqHz * i / 16000.0)).toFloat()
        }
    }

    @Test
    fun endpointDetectsQuietArmsLengthSpeechBelowOldThreshold() {
        val endpoint = SpeechEndpoint()
        // 300 ms quiet room floor (RMS ~25)
        val room = pcmChunk(2048, amplitude = 35)
        assertFalse(endpoint.accept(room, room.size))
        assertFalse(endpoint.accept(room, room.size))

        // 800 ms quiet arm's-length speech (amplitude 200 -> RMS ~141, well below old 350!)
        val quietSpeech = pcmChunk(2048, amplitude = 200)
        repeat(6) {
            assertFalse(endpoint.accept(quietSpeech, quietSpeech.size))
        }
        assertTrue("Quiet arm's-length speech should be confirmed", endpoint.hasDetectedSpeech)

        // ~1.6 s trailing silence should fire endpoint cleanly (1.4 s threshold)
        var ended = false
        for (i in 0 until 15) {
            if (endpoint.accept(room, room.size)) {
                ended = true
                break
            }
        }
        assertTrue("Endpoint should fire after trailing silence", ended)
    }

    @Test
    fun endpointIgnoresMicOpenPopAndBriefDeskTap() {
        val endpoint = SpeechEndpoint()
        // Mic-open pop during first 80 ms
        val pop = pcmChunk(1280, amplitude = 8000)
        assertFalse(endpoint.accept(pop, pop.size))

        // 2 seconds of silence + a brief 40 ms tap
        val silence = pcmChunk(2048, amplitude = 20)
        repeat(4) { assertFalse(endpoint.accept(silence, silence.size)) }
        val briefTap = pcmChunk(640, amplitude = 5000)
        assertFalse(endpoint.accept(briefTap, briefTap.size))

        // Another 3 seconds of silence must NOT prematurely end recording!
        repeat(24) {
            assertFalse("Brief click/pop must not trigger premature cutoff", endpoint.accept(silence, silence.size))
        }
        assertFalse(endpoint.hasDetectedSpeech)
    }

    @Test
    fun endpointAdaptsToConstantFanNoise() {
        val endpoint = SpeechEndpoint()
        // Steady ambient fan hum (amplitude 565 -> RMS ~400, above old 350!)
        val fan = pcmChunk(2048, amplitude = 565, freqHz = 120.0)
        repeat(20) {
            assertFalse("Steady fan hum should adapt into noise floor", endpoint.accept(fan, fan.size))
        }
        assertFalse(endpoint.hasDetectedSpeech)

        // User speaks over the fan (amplitude 2200 -> RMS ~1555)
        val speech = pcmChunk(2048, amplitude = 2200, freqHz = 350.0)
        repeat(6) { assertFalse(endpoint.accept(speech, speech.size)) }
        assertTrue(endpoint.hasDetectedSpeech)

        // Returns to fan hum -> should stop cleanly after ~1.4 s
        var ended = false
        for (i in 0 until 15) {
            if (endpoint.accept(fan, fan.size)) {
                ended = true
                break
            }
        }
        assertTrue("Should stop when returning to steady fan noise", ended)
    }

    @Test
    fun prepareForAsrNormalizesQuietSpeechDespiteLoudSingleClick() {
        val sr = 16000
        // 4 seconds leading quiet floor + 1.2 s quiet speech (amp 0.012 -> RMS ~0.0085) + 2 s trailing floor
        val total = sr * 7
        val audio = FloatArray(total) { i ->
            when {
                i in (sr * 4) until (sr * 52 / 10) ->
                    (0.012f * sin(2.0 * PI * 320.0 * i / sr)).toFloat() + 0.005f // also add DC offset!
                else ->
                    (0.001f * sin(2.0 * PI * 100.0 * i / sr)).toFloat() + 0.005f
            }
        }
        // Inject a loud finger-tap click of 0.75f (which previously disabled normalization completely!)
        audio[sr * 4 + 100] = 0.75f

        val prepared = SpeechSignalProcessor.prepareForAsr(audio, sr)

        // 1. Trimmed 4s leading + 2s trailing silence down to ~1.86s + 0.16s pad
        assertTrue("Expected trimmedMs < 2500, got ${prepared.trimmedMs}", prepared.trimmedMs in 1500..2500)
        // 2. Boosted quiet speech strongly despite the 0.75f single-sample click
        assertTrue("Expected strong gain > 8x, got ${prepared.appliedGain}", prepared.appliedGain > 8f)
        // 3. Soft limiter kept all samples cleanly inside [-1, 1]
        val maxAbs = prepared.samples.maxOf { abs(it) }
        assertTrue("Soft-limited peak should stay <= 0.99f, got $maxAbs", maxAbs <= 0.99f)
        // 4. Active speech region RMS reached healthy ASR level (~0.08 - 0.14)
        val midStart = (sr * 0.4).toInt()
        val midEnd = (sr * 1.3).toInt().coerceAtMost(prepared.samples.size)
        var energy = 0.0
        for (i in midStart until midEnd) {
            val v = prepared.samples[i].toDouble()
            energy += v * v
        }
        val outRms = sqrt(energy / (midEnd - midStart))
        assertTrue("Output speech RMS should be near ~0.11, got $outRms", outRms in 0.07..0.15)
    }

    @Test
    fun prepareForAsrDoesNotAmplifyPureRoomSilence() {
        val sr = 16000
        val silence = floatTone(sr * 3, amplitude = 0.004f, freqHz = 90.0)
        val prepared = SpeechSignalProcessor.prepareForAsr(silence, sr)
        assertTrue("Pure room tone should not receive huge gain, got ${prepared.appliedGain}", prepared.appliedGain <= 2.1f)
    }

    @Test
    fun prepareForAsrPreservesAlreadyLoudSpeech() {
        val sr = 16000
        val loud = floatTone(sr * 2, amplitude = 0.25f, freqHz = 300.0)
        val prepared = SpeechSignalProcessor.prepareForAsr(loud, sr)
        assertEquals(1.0f, prepared.appliedGain, 0.001f)
    }
}
