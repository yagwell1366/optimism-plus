package com.ayaf.personalassistant.ui.chat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.ayaf.personalassistant.voice.audio.WakeDetector
import com.ayaf.personalassistant.voice.wake.WakeWordService
import kotlinx.coroutines.*

@Composable
fun WakePhraseEditor(phrase: String, edit: (String) -> Unit, testing: Boolean, setTesting: (Boolean) -> Unit) {
    val context = LocalContext.current
    val valid = WakeDetector.valid(phrase)
    var feedback by remember(phrase) { mutableStateOf("") }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) setTesting(true) else feedback = "Microphone permission is needed for testing."
    }
    LaunchedEffect(testing) {
        if (!testing) return@LaunchedEffect
        val paused = WakeWordService.isRunning
        try {
            feedback = "Preparing microphone…"
            if (paused) {
                WakeWordService.pause(context)
                delay(350)
            }
            feedback = withContext(Dispatchers.IO) {
                testPhrase(context, phrase) {
                    withContext(Dispatchers.Main) { feedback = "Say “$phrase” now" }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            feedback = "Couldn’t test the phrase. Check microphone access and try again."
        } finally {
            if (paused) WakeWordService.resume(context)
            setTesting(false)
        }
    }
    OutlinedTextField(
        value = phrase,
        onValueChange = { edit(it.take(48)) },
        label = { Text("Wake phrase") },
        enabled = !testing,
        singleLine = true,
        isError = !valid,
        supportingText = { Text(if (valid) "Try two or three distinct English words." else "Use at least three letters and English words.") },
        modifier = Modifier.fillMaxWidth()
    )
    OutlinedButton(
        enabled = valid,
        onClick = {
            if (testing) { feedback = ""; setTesting(false) }
            else permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    ) { Text(if (testing) "Stop test" else "Test phrase on device") }
    if (feedback.isNotBlank()) Text(feedback, style = MaterialTheme.typography.bodySmall)
}

private suspend fun testPhrase(context: Context, phrase: String, ready: suspend () -> Unit): String {
    check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    val channel = AudioFormat.CHANNEL_IN_MONO
    val format = AudioFormat.ENCODING_PCM_16BIT
    val size = maxOf(8192, AudioRecord.getMinBufferSize(16000, channel, format))
    WakeDetector(context, phrase).use { detector ->
        val mic = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, channel, format, size)
        try {
            mic.startRecording()
            ready()
            val buffer = ByteArray(3200)
            var remaining = 16000 * 6
            while (remaining > 0) {
                currentCoroutineContext().ensureActive()
                val read = mic.read(buffer, 0, buffer.size)
                check(read > 0)
                if (detector.heard(buffer, read)) return "Phrase recognized. Save to use it."
                remaining -= read / 2
            }
            return if (detector.lastHeard.isBlank()) "No speech detected. Try again."
                else "Heard “${detector.lastHeard}”. Try again or choose another phrase."
        } finally {
            mic.release()
        }
    }
}
