package com.ayaf.personalassistant

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import com.ayaf.personalassistant.memory.DeviceAssistant
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Runs only against a dedicated `.probe` application ID. Synthetic data + real Rust core + loopback SSE. */
class MemoryProbe : Instrumentation() {
    private var testAsrModel: String? = null
    private var testTranscription = false
    private var testGoals = false
    private var testAttachments = false

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        testAsrModel = arguments?.getString("test_asr")
        testAttachments = arguments?.getString("attachments") == "true"
        testGoals = arguments?.getString("goals") == "true"
        testTranscription = arguments?.getString("transcription") == "true"
        start()
    }

    override fun onStart() {
        val results = Bundle()
        try {
            check(targetContext.packageName.endsWith(".probe"))
            if (testAttachments) {
                results.putString("attachments", probeAttachments())
                finish(-1, results)
                return
            }
            if (testGoals) {
                DeviceAssistant.attach(targetContext.applicationContext as android.app.Application)
                val goal = DeviceAssistant.request("POST", "/goals", """{"title":"Offline test"}""").getString("id")
                try {
                    val root = "/goals/$goal"
                    val task = DeviceAssistant.request("POST", "$root/tasks", """{"title":"Call","trigger_at":"2020-01-01T10:00:00Z"}""")
                    val plan = DeviceAssistant.plan(true)
                    check(plan.getString("task_id") == task.getString("id"))
                    val receipt = DeviceAssistant.request("POST", "/device/outreach", plan.toString())
                    check(receipt.getBoolean("accepted"))
                    check(!DeviceAssistant.request("POST", "/device/outreach", plan.toString()).getBoolean("accepted"))
                    val body = JSONObject().put("action","snooze").put("revision", receipt.getLong("revision"))
                    val action = "$root/tasks/${task.getString("id")}/action"
                    check(DeviceAssistant.request("POST", action, body.toString()).getBoolean("accepted"))
                    check(!DeviceAssistant.request("POST", action, body.toString()).getBoolean("accepted"))
                    check(DeviceAssistant.plan(false).getLong("timer_delay") in 880000L..901000L)
                    val scheduler = targetContext.getSystemService(android.app.job.JobScheduler::class.java)
                    com.ayaf.personalassistant.memory.CheckInJob.refresh(targetContext)
                    val until = SystemClock.elapsedRealtime() + 5000
                    while (scheduler.allPendingJobs.isEmpty() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(50)
                    check(scheduler.allPendingJobs.any { it.isPersisted && it.networkType == android.app.job.JobInfo.NETWORK_TYPE_NONE })
                    DeviceAssistant.request("POST", "$root/check_ins", """{"paused":true}""")
                    check(!DeviceAssistant.plan(false).has("timer_delay"))
                    results.putString("goals","PASS offline scheduling, pause, snooze, stale action")
                } finally {
                    DeviceAssistant.request("DELETE","/goals/$goal")
                }
                finish(-1,results)
                return
            }
            if (testTranscription) {
                probeTranscription(targetContext)
                results.putString("transcription", "PASS")
                finish(-1, results)
                return
            }
            DeviceAssistant.attach(targetContext.applicationContext as android.app.Application)
            val start = SystemClock.elapsedRealtime()
            val status = DeviceAssistant.status()
            val loaded = SystemClock.elapsedRealtime()
            check(!status.getBoolean("semantic"))

            val id = DeviceAssistant.request(
                "POST",
                "/memories/remember",
                JSONObject().put("content", "A violet bicycle").put("section", "projects").toString()
            ).getString("id")
            check("violet" in DeviceAssistant.request(
                "POST",
                "/memories/context",
                JSONObject().put("query", "bicycle").toString()
            ).toString())
            val indexed = SystemClock.elapsedRealtime()

            check(DeviceAssistant.configure(JSONObject().put("mode", "local")).getBoolean("semantic"))
            DeviceAssistant.request(
                "PUT",
                "/memories/$id",
                JSONObject().put("content", "A purple bicycle").toString()
            )
            check("purple" in DeviceAssistant.request(
                "POST",
                "/memories/recall",
                JSONObject().put("query", "bicycle").toString()
            ).toString())
            val embedded = SystemClock.elapsedRealtime()

            DeviceAssistant.request("DELETE", "/memories/$id")
            check("purple" !in DeviceAssistant.request(
                "POST",
                "/memories/context",
                JSONObject().put("query", "bicycle").toString()
            ).toString())
            DeviceAssistant.configure(JSONObject().put("mode", "off"))

            val session = DeviceAssistant.request("POST", "/sessions").getString("id")
            DeviceAssistant.request("DELETE", "/sessions/$session")
            check(DeviceAssistant.plan(false).has("delay"))

            val prefs = targetContext.getSharedPreferences("app_settings", 0)
            val scheduler = targetContext.getSystemService(android.app.job.JobScheduler::class.java)
            prefs.edit().putString("openrouter_key", "synthetic").apply()
            try {
                com.ayaf.personalassistant.memory.CheckInJob.refresh(targetContext)
                val deadline = SystemClock.elapsedRealtime() + 5000
                while (scheduler.allPendingJobs.none { it.isPersisted } && SystemClock.elapsedRealtime() < deadline) {
                    SystemClock.sleep(50)
                }
                check(scheduler.allPendingJobs.any { it.isPersisted && it.service.className.endsWith("CheckInJob") })
                results.putString("scheduler", "PASS")
            } finally {
                prefs.edit().remove("openrouter_key").apply()
                scheduler.cancelAll()
            }

            // Exercise the REAL Rust HTTP + SSE streaming path end-to-end against a loopback mock server.
            val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val port = server.localPort
            val serverThread = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { sock ->
                        val input = sock.getInputStream()
                        val headerBuf = ByteArrayOutputStream()
                        var state = 0
                        while (true) {
                            val b = input.read()
                            if (b < 0) break
                            headerBuf.write(b)
                            state = when {
                                state == 0 && b == '\r'.code -> 1
                                state == 1 && b == '\n'.code -> 2
                                state == 2 && b == '\r'.code -> 3
                                state == 3 && b == '\n'.code -> 4
                                b == '\r'.code -> 1
                                else -> 0
                            }
                            if (state == 4) break
                        }
                        val headers = headerBuf.toString("ISO-8859-1")
                        val contentLength = headers.lines()
                            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                            ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
                        var remaining = contentLength
                        val sink = ByteArray(4096)
                        while (remaining > 0) {
                            val n = input.read(sink, 0, minOf(sink.size, remaining))
                            if (n <= 0) break
                            remaining -= n
                        }
                        val sseBody = "data: {\"choices\":[{\"delta\":{\"content\":\"synthetic\"}}]}\n\ndata: [DONE]\n\n"
                        val response = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/event-stream\r\n" +
                            "Content-Length: ${sseBody.toByteArray().size}\r\n" +
                            "Connection: close\r\n\r\n" +
                            sseBody
                        sock.getOutputStream().write(response.toByteArray())
                        sock.getOutputStream().flush()
                    }
                }
                runCatching { server.close() }
            }
            val streamReq = JSONObject()
                .put("provider", "openai")
                .put("device_base", "http://127.0.0.1:$port/v1")
                .put("user_message", "test")
                .toString()
            val stream = DeviceAssistant.stream("/v2/chat/stream", streamReq).toList()
            serverThread.join(2000)
            check(stream.firstOrNull() == "CHUNK:synthetic" && stream.lastOrNull()?.startsWith("RESULT:") == true) {
                "Unexpected stream: $stream"
            }

            results.putString(
                "summary",
                "PASS startup=" + (loaded - start) + "ms write+search=" + (indexed - loaded) + "ms enable+edit+search=" + (embedded - indexed) + "ms"
            )
            val catalogResp = runCatching {
                DeviceAssistant.request("POST", "/v2/models", """{"provider":"openrouter"}""")
            }.getOrNull()
            val catalogArr = catalogResp?.optJSONArray("models")
            val catalog = catalogArr?.length() ?: -1
            results.putString("publicCatalog", catalog.toString())
            if (catalogArr != null && catalog > 0) {
                var miniSupported: Boolean? = null
                var effortCount = 0
                var mandatoryNoNoneOk = true
                for (i in 0 until catalogArr.length()) {
                    val m = catalogArr.getJSONObject(i)
                    val id = m.optString("id")
                    val r = m.optJSONObject("reasoning")
                    if (id == "openai/gpt-4o-mini") {
                        miniSupported = r?.optBoolean("supported", true)
                    }
                    if (r != null && r.optBoolean("supported", false)) {
                        val effs = r.optJSONArray("supported_efforts")
                        if (effs != null && effs.length() > 0) {
                            effortCount++
                            if (r.optBoolean("mandatory", false)) {
                                for (j in 0 until effs.length()) {
                                    if (effs.optString(j) == "none") mandatoryNoNoneOk = false
                                }
                            }
                        }
                    }
                }
                check(miniSupported == false) { "Expected gpt-4o-mini reasoning.supported=false, got $miniSupported" }
                check(effortCount > 10) { "Expected >10 effort-configurable models, got $effortCount" }
                check(mandatoryNoNoneOk) { "Mandatory model exposed illegal 'none' effort" }
                results.putString("reasoningCatalog", "PASS effortModels=$effortCount")
            }

            val asrModel = com.ayaf.personalassistant.voice.audio.OfflineAsrModelManager.Model.fromId(testAsrModel)
            if (asrModel != null) {
                val dlStart = SystemClock.elapsedRealtime()
                com.ayaf.personalassistant.voice.audio.OfflineAsrModelManager.download(targetContext, asrModel)
                val dlDone = SystemClock.elapsedRealtime()
                check(com.ayaf.personalassistant.voice.audio.OfflineAsrModelManager.isInstalled(targetContext, asrModel))

                val wav = java.io.File(targetContext.cacheDir, "asr_test.wav")
                val wavUrl = if (asrModel == com.ayaf.personalassistant.voice.audio.OfflineAsrModelManager.Model.PARAKEET_06B_V2) {
                    "${asrModel.baseUrl}/test_wavs/0.wav"
                } else {
                    "${asrModel.baseUrl}/test_wavs/en.wav"
                }
                java.net.URL(wavUrl).openStream().use { input ->
                    wav.outputStream().use { out -> input.copyTo(out) }
                }

                val t0 = SystemClock.elapsedRealtime()
                val textCold = com.ayaf.personalassistant.voice.audio.LocalSpeech.transcribeWithOfflineModel(
                    targetContext,
                    wav,
                    asrModel
                )
                val t1 = SystemClock.elapsedRealtime()
                val textWarm = com.ayaf.personalassistant.voice.audio.LocalSpeech.transcribeWithOfflineModel(
                    targetContext,
                    wav,
                    asrModel
                )
                val t2 = SystemClock.elapsedRealtime()
                check(textCold.length >= 10 && textCold == textWarm) {
                    "Unexpected ${asrModel.id} output: cold='$textCold' warm='$textWarm'"
                }

                com.ayaf.personalassistant.voice.audio.OfflineAsrModelManager.delete(targetContext, asrModel)
                check(!com.ayaf.personalassistant.voice.audio.OfflineAsrModelManager.isInstalled(targetContext, asrModel))
                wav.delete()

                results.putString(
                    "asr",
                    "PASS model=${asrModel.id} dl=${dlDone - dlStart}ms cold=${t1 - t0}ms warm=${t2 - t1}ms text='$textCold'"
                )
            }
            finish(-1, results)
        } catch (e: Throwable) {
            results.putString("failure", e.stackTraceToString().take(2800))
            finish(0, results)
        }
    }
}
