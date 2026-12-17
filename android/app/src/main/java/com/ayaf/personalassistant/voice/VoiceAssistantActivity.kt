package com.ayaf.personalassistant.voice

import com.ayaf.personalassistant.network.ChatProvider
import com.ayaf.personalassistant.network.ProviderKey
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ayaf.personalassistant.agent.runAgentLoop
import com.ayaf.personalassistant.network.AssistantClient
import com.ayaf.personalassistant.network.ChatMessage
import com.ayaf.personalassistant.ui.theme.OptimismPlusTheme
import com.ayaf.personalassistant.voice.audio.AudioRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class VoiceAssistantActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val provider = ChatProvider.active(prefs)
        val model = provider.model(prefs)
        val activeKey = provider.credentials(prefs)
        setContent {
            OptimismPlusTheme {
                VoiceAssistantScreen(
                    activeKey = activeKey,
                    model = model,
                    onClose = { finish() }
                )
            }
        }
    }
}

@Composable
fun VoiceAssistantScreen(
    activeKey: ProviderKey,
    model: String,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var isRecording by remember { mutableStateOf(false) }
    var isTranscribing by remember { mutableStateOf(false) }
    var isThinking by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("Listening...") }
    var responseText by remember { mutableStateOf("") }
    var permissionRequested by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            AudioRecorder.setOnAudioChunk { _, _ -> }
            AudioRecorder.cancelRecording()
        }
    }

    fun beginRecording() {
        isRecording = true
        statusText = "Listening..."
        scope.launch(Dispatchers.IO) {
            AudioRecorder.setOnAudioChunk { _, _ -> }
            val path = AudioRecorder.startRecording(context)
            if (path == null) {
                withContext(Dispatchers.Main) {
                    isRecording = false
                    statusText = "Mic error — tap to retry"
                }
            }
        }
    }

    // Auto-start recording on launch
    LaunchedEffect(Unit) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            beginRecording()
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            beginRecording()
        } else {
            statusText = "Microphone permission needed"
        }
    }

    // Request permission if not granted on first launch
    LaunchedEffect(Unit) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED && !permissionRequested) {
            permissionRequested = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Pulsing animation for recording
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(800),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.6f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(800),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseAlpha"
    )

    val isBusy = isTranscribing || isThinking

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            // Swipe down hint at top
            Box(
                modifier = Modifier
                    .width(40.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f))
                    .pointerInput(Unit) {
                        detectVerticalDragGestures { _, dragAmount ->
                            if (dragAmount > 50f) onClose()
                        }
                    }
            )

            Spacer(modifier = Modifier.weight(0.8f))

            // Response text
            if (responseText.isNotBlank()) {
                Text(
                    text = responseText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(40.dp))
            }

            // Status text
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodyMedium,
                color = when {
                    isRecording -> MaterialTheme.colorScheme.error
                    isTranscribing -> MaterialTheme.colorScheme.onSurfaceVariant
                    isThinking -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(48.dp))

            // Pulsing mic button
            Box(
                modifier = Modifier.size(120.dp),
                contentAlignment = Alignment.Center
            ) {
                // Pulse rings
                if (isRecording) {
                    Box(
                        modifier = Modifier
                            .size(120.dp)
                            .scale(pulseScale)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.18f))
                            .alpha(pulseAlpha)
                    )
                    Box(
                        modifier = Modifier
                            .size(100.dp)
                            .scale(pulseScale)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.12f))
                            .alpha(pulseAlpha * 0.7f)
                    )
                }

                // Main button
                val buttonColor = when {
                    isRecording -> MaterialTheme.colorScheme.error
                    isBusy -> MaterialTheme.colorScheme.outline
                    else -> MaterialTheme.colorScheme.primary
                }

                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(buttonColor)
                        .clickable {
                            if (isRecording) {
                                isRecording = false
                                statusText = "Transcribing..."
                                scope.launch {
                                    val audioPath = withContext(Dispatchers.IO) {
                                        AudioRecorder.stopRecording()
                                    }
                                    if (audioPath != null && activeKey.isConfigured()) {
                                        if (!AudioRecorder.hasAudioContent(audioPath)) {
                                            statusText = "No speech detected — tap to retry"
                                            java.io.File(audioPath).delete()
                                        } else {
                                            isTranscribing = true
                                            val result = withContext(Dispatchers.IO) {
                                                AssistantClient.transcribeAudio(context, audioPath)
                                            }
                                            isTranscribing = false
                                            java.io.File(audioPath).delete()

                                            try {
                                                val json = JSONObject(result)
                                                if (json.has("error")) {
                                                    statusText = "Tap to retry"
                                                    responseText = json.getString("error")
                                                } else {
                                                    val transcribed = json.getString("text")
                                                    if (transcribed.isNotBlank()) {
                                                        statusText = ""
                                                        isThinking = true
                                                        val aiResult = withContext(Dispatchers.IO) {
                                                            try {
                                                                runAgentLoop(
                                                                    context,
                                                                    transcribed,
                                                                    activeKey,
                                                                    listOf(ChatMessage("user", transcribed)),
                                                                    model,
                                                                    null
                                                                )
                                                            } catch (e: Exception) {
                                                                "Error: ${e.message ?: "Something went wrong"}"
                                                            }
                                                        }
                                                        isThinking = false
                                                        responseText = aiResult
                                                        statusText = "Tap to speak again"
                                                    } else {
                                                        statusText = "Empty — tap to retry"
                                                    }
                                                }
                                            } catch (_: Exception) {
                                                statusText = "Something went wrong — tap to retry"
                                            }
                                        }
                                    } else if (audioPath != null) {
                                        java.io.File(audioPath).delete()
                                        statusText = "Tap to speak"
                                    }
                                }
                            } else if (!isBusy) {
                                responseText = ""
                                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                    beginRecording()
                                } else {
                                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isRecording) "\u25A0" else "\u25CF",
                        color = MaterialTheme.colorScheme.onPrimary,
                        fontSize = 28.sp
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // Subtle hint
            Text(
                text = "Swipe down to close",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
