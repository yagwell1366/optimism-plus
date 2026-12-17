package com.ayaf.personalassistant.network

import java.io.File
import okhttp3.MultipartBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class TranscriptionSettingsTest {
    private val input = TranscriptionSettings(
        VoiceConfig.OPENAI, "https://example.org/proxy/v1", "secret", "custom-asr", "bn"
    )

    @Test
    fun openAiUsesMultipartAndBearer() {
        val file = File.createTempFile("test", ".wav")
        try {
            file.writeText("audio")
            val request = input.request(file, input.apiKey)
            assertEquals("/proxy/v1/audio/transcriptions", request.url.encodedPath)
            assertEquals("Bearer secret", request.header("Authorization"))
            val body = request.body as MultipartBody
            assertEquals(MultipartBody.FORM, body.type)
            val parts = body.parts.associate { part ->
                part.headers!!["Content-Disposition"]!!.substringAfter("name=\"").substringBefore('"') to
                    Buffer().apply { part.body.writeTo(this) }.readUtf8()
            }
            assertEquals(mapOf("model" to "custom-asr", "file" to "audio", "language" to "bn"), parts)
        } finally {
            file.delete()
        }
    }

    @Test
    fun deepgramEncodesParametersAndStreamsWholeWav() {
        val file = File.createTempFile("test", ".wav")
        try {
            file.writeText("RIFF-data")
            val model = "custom/v2&lang=fr"
            val dg = input.copy(mode = VoiceConfig.DEEPGRAM, model = model, language = "en-US")
            val request = dg.request(file, dg.apiKey)
            assertEquals("/proxy/v1/listen", request.url.encodedPath)
            assertEquals(model, request.url.queryParameter("model"))
            assertNull(request.url.queryParameter("lang"))
            assertEquals("en-US", request.url.queryParameter("language"))
            assertEquals("Token secret", request.header("Authorization"))
            assertEquals("audio/wav", request.body!!.contentType().toString())
            assertEquals("RIFF-data", Buffer().apply { request.body!!.writeTo(this) }.readUtf8())
        } finally {
            file.delete()
        }
    }

    @Test
    fun changingEndpointDropsCredentialsAndRejectsInvalidDestinations() {
        assertFalse(input.toString().contains(input.apiKey))
        assertEquals(input.apiKey, input.changeBase(input.base + "/audio/transcriptions/").apiKey)
        assertEquals("", input.changeBase(input.base + "/other").apiKey)
        assertFalse(input.ready(""))
        assertFalse(input.ready("key\nInjected: value"))
        assertFalse(input.copy(language = "en&test").ready("key"))
        assertFalse(input.copy(model = " ").ready("key"))
        for (url in listOf("", "/", "http://example.org", "https://a:b@host", "https://host?x", "https://host#frag")) {
            assertFalse(url, input.changeBase(url).ready("key"))
        }
    }

    @Test
    fun loopbackOmitsEmptyAuthAndLanguageAndAvoidsDuplicateRoute() {
        val local = input.copy(mode = VoiceConfig.DEEPGRAM, language = "")
            .changeBase("http://127.0.0.1:9000/v1/listen/")
        val request = local.request(File("unused"), local.apiKey)
        assertNull(request.header("Authorization"))
        assertEquals("/v1/listen", request.url.encodedPath)
        assertNull(request.url.queryParameter("language"))
    }
}
