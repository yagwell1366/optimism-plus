package com.ayaf.personalassistant

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import com.ayaf.personalassistant.data.chat.ChatSessionManager
import com.ayaf.personalassistant.memory.DeviceAssistant
import com.ayaf.personalassistant.ui.chat.PREVIEW_EDGE
import com.ayaf.personalassistant.ui.chat.readImageAttachment
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject
import okio.buffer
import okio.source

// Camera-sized, repeatable JPEG. Never read the device's existing photos.
private fun testJpeg(): ByteArray {
    val frame = ByteArray(4000 * 3000 * 3 / 2)
    java.util.Random(42).nextBytes(frame)
    frame.fill(128.toByte(), 4000 * 3000)
    val output = ByteArrayOutputStream()
    check(YuvImage(frame, ImageFormat.NV21, 4000, 3000, null)
        .compressToJpeg(Rect(0, 0, 4000, 3000), 70, output))
    return output.toByteArray()
}

private fun AccessibilityNodeInfo.lookup(label: String): AccessibilityNodeInfo? {
    if (contentDescription?.toString() == label || text?.toString() == label) return this
    for (i in 0 until childCount) getChild(i)?.lookup(label)?.let { return it }
    return null
}

private fun Instrumentation.find(label: String): AccessibilityNodeInfo {
    val deadline = SystemClock.elapsedRealtime() + 12_000
    while (SystemClock.elapsedRealtime() < deadline) {
        waitForIdleSync()
        if (Build.VERSION.SDK_INT >= 33) uiAutomation.clearCache()
        val root = uiAutomation.rootInActiveWindow
        if (root?.packageName?.toString() == targetContext.packageName) {
            root.lookup(label)?.let { return it }
        }
        SystemClock.sleep(100)
    }
    error("Couldn't find $label in the isolated chat")
}

private fun Instrumentation.click(label: String) {
    val deadline = SystemClock.elapsedRealtime() + 5_000
    do {
        var node = find(label)
        while (!node.isClickable) node = checkNotNull(node.parent)
        if (node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
        SystemClock.sleep(100)
    } while (SystemClock.elapsedRealtime() < deadline)
    error("$label stayed disabled")
}

private fun ServerSocket.serveVision(jpeg: ByteArray, png: ByteArray) {
    soTimeout = 30_000
    val chat = "POST /v1/chat/completions"
    for ((index, route) in listOf("GET /v1/models", chat, chat).withIndex()) {
        accept().use { socket ->
            socket.soTimeout = 10_000
            val source = socket.source().buffer()
            check(source.readUtf8LineStrict().startsWith("$route "))
            val headers = generateSequence { source.readUtf8LineStrict().ifEmpty { null } }
                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            val (mime, body) = if (route.startsWith("GET")) {
                "application/json" to """{"data":[{"id":"vision","input_modalities":["text","image"]}]}"""
            } else {
                val len = headers.getValue("content-length").toLong()
                check(len in 1L..13_000_000L)
                val messages = JSONObject(source.readUtf8(len)).getJSONArray("messages")
                val turn = (messages.length() - 1 downTo 0).map { messages.getJSONObject(it) }
                    .first { it.getString("role") == "user" }
                val parts = turn.getJSONArray("content")
                val expected = if (index == 1) listOf("png" to png, "jpeg" to jpeg) else listOf("png" to png)
                check(parts.length() == expected.size) { "Unexpected text or missing image" }
                expected.forEachIndexed { i, (format, bytes) ->
                    val part = parts.getJSONObject(i)
                    check(part.getString("type") == "image_url")
                    val url = part.getJSONObject("image_url").getString("url")
                    check(url == "data:image/$format;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP))
                }
                val reply = if (index == 1) "Received pair" else "Received single"
                "text/event-stream" to "data: {\"choices\":[{\"delta\":{\"content\":\"$reply\"}}]}\n\ndata: [DONE]\n\n"
            }
            val response = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\n" +
                "Connection: close\r\nContent-Length: ${body.length}\r\n\r\n$body"
            socket.getOutputStream().write(response.toByteArray())
        }
    }
}

/** Run unlocked on Android 10+. Substitute only the system picker's result. */
internal fun Instrumentation.probeAttachments(): String {
    check(targetContext.packageName.endsWith(".probe") && Build.VERSION.SDK_INT >= 29)
    DeviceAssistant.attach(targetContext.applicationContext as android.app.Application)
    val jpeg = testJpeg()
    val start = SystemClock.elapsedRealtime()
    val image = readImageAttachment(jpeg.inputStream(), "image/jpeg")
    val took = SystemClock.elapsedRealtime() - start
    val outbox = checkNotNull(image.file.parentFile)
    check(image.file.delete())
    check(maxOf(image.preview.width, image.preview.height) in 1..PREVIEW_EDGE)
    check(runCatching { readImageAttachment(jpeg.inputStream(), "image/png") }.isFailure)
    check(runCatching { readImageAttachment(jpeg.inputStream(0, 64), "image/jpeg") }.isFailure)
    @Suppress("DEPRECATION")
    val formats = listOf("image/png" to Bitmap.CompressFormat.PNG, "image/webp" to Bitmap.CompressFormat.WEBP)
    val small = Bitmap.createBitmap(640, 1280, Bitmap.Config.ARGB_8888)
    for ((mime, format) in formats) {
        val output = ByteArrayOutputStream()
        check(small.compress(format, 85, output))
        val item = readImageAttachment(output.toByteArray().inputStream(), mime)
        check(item.file.delete() && item.preview.height <= PREVIEW_EDGE)
    }
    val gif = Base64.decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==", Base64.DEFAULT)
    val pixel = readImageAttachment(gif.inputStream(), "image/gif")
    check(pixel.file.delete() && pixel.preview.width == 1)
    check(outbox.listFiles()?.isEmpty() == true)

    val resolver = targetContext.contentResolver
    val prefs = targetContext.getSharedPreferences("app_settings", 0)
    val before = prefs.all
    val previous = ChatSessionManager.getActiveSessionId(targetContext)
    var testSession: String? = null
    val png = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    val created = mutableListOf<android.net.Uri>()
    fun stage(format: String, bytes: ByteArray) {
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "probe.$format")
            put(MediaStore.Images.Media.MIME_TYPE, "image/$format")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }))
        created.add(uri)
        checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
    }
    var pickCount = 0
    val picker = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            if (intent.action != Intent.ACTION_OPEN_DOCUMENT) return null
            check(intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
            check("image/jpeg" in intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES).orEmpty())
            val result = when (++pickCount) {
                1 -> Intent().apply {
                    clipData = ClipData.newRawUri("first", created[0]).apply {
                        addItem(ClipData.Item(created[1]))
                    }
                }
                2 -> Intent().setData(created[0])
                else -> Intent().setData(created[1])
            }
            return Instrumentation.ActivityResult(Activity.RESULT_OK, result)
        }
    }
    try {
        testSession = checkNotNull(ChatSessionManager.createNewSession(targetContext)).id
        stage("jpeg", jpeg)
        stage("png", png)
        addMonitor(picker)
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            prefs.edit().putString("chat_provider", "openai").remove("openai_key")
                .putString("openai_base", "http://127.0.0.1:${server.localPort}/v1")
                .putString("openai_model", "vision").putBoolean("memory_proactive", false).apply()
            val task = FutureTask { server.serveVision(jpeg, png) }
            thread(isDaemon = true) { task.run() }
            val activity = startActivitySync(Intent(targetContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            try {
                click("Attach")
                find("Selected image 2 of 2")
                click("Remove image 1 of 2")
                find("Selected image")
                check(outbox.listFiles()?.size == 1)
                click("Attach")
                find("Selected image 2 of 2")
                click("Send")
                find("Received pair")
                find("Attached image 2 of 2")
                check(outbox.listFiles()?.isEmpty() == true)
                click("Attach")
                find("Selected image")
                click("Send")
                task.get(15, TimeUnit.SECONDS)
                find("Received single")
                find("Attached image")
                check(outbox.listFiles()?.isEmpty() == true)
            } finally {
                runOnMainSync { activity.finish() }
            }
        }
    } finally {
        removeMonitor(picker)
        created.forEach { resolver.delete(it, null, null) }
        testSession?.let { ChatSessionManager.deleteSession(targetContext, it) }
        ChatSessionManager.setActiveSessionId(targetContext, previous)
        val editor = prefs.edit()
        for (name in listOf("chat_provider", "openai_base", "openai_model", "openai_key", "memory_proactive")) {
            when (val old = before[name]) {
                is String -> editor.putString(name, old)
                is Boolean -> editor.putBoolean(name, old)
                else -> editor.remove(name)
            }
        }
        editor.apply()
    }
    return "PASS ${jpeg.size} bytes, ${image.preview.width}x${image.preview.height} in ${took}ms, multi-select, remove, append, captionless pair and single, cleanup"
}
