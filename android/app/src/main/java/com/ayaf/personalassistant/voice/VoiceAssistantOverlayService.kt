package com.ayaf.personalassistant.voice

import com.ayaf.personalassistant.network.ChatProvider
import com.ayaf.personalassistant.network.ProviderKey
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.SharedPreferences
import androidx.compose.ui.graphics.toArgb
import com.ayaf.personalassistant.ui.theme.DARK_MODE
import com.ayaf.personalassistant.ui.theme.appearancePrefs
import com.ayaf.personalassistant.ui.theme.paperColors
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.ayaf.personalassistant.R
import com.ayaf.personalassistant.agent.AgentLoopResult
import com.ayaf.personalassistant.agent.AutonomousAgentService
import com.ayaf.personalassistant.agent.runAgentLoopStream
import com.ayaf.personalassistant.data.chat.ChatSession
import com.ayaf.personalassistant.data.chat.ChatSessionManager
import com.ayaf.personalassistant.network.AssistantClient
import com.ayaf.personalassistant.network.ChatMessage
import com.ayaf.personalassistant.ui.chat.ChatBubble
import com.ayaf.personalassistant.voice.audio.AudioRecorder
import com.ayaf.personalassistant.voice.audio.LocalSpeech
import com.ayaf.personalassistant.voice.audio.SpeechEndpoint
import com.ayaf.personalassistant.voice.audio.TTSManager
import com.ayaf.personalassistant.voice.wake.WakeWordService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class VoiceAssistantOverlayService : Service() {

    companion object {
        const val EXTRA_PROACTIVE_MESSAGE = "proactive_message"
        const val EXTRA_AUTONOMOUS_GOAL_ID = "autonomous_goal_id"

        @Volatile var isRunning = false
            private set

        private const val MAX_HISTORY = 25
        private const val IDLE_HIDE_DELAY = 5000L
    }

    private var palette = paperColors(false)
    private var closeButton: ImageView? = null
    private val appearanceListener = SharedPreferences.OnSharedPreferenceChangeListener { settings, key ->
        if (key == DARK_MODE || key == null) {
            palette = paperColors(settings.getBoolean(DARK_MODE, false))
            (overlayView?.background as? GradientDrawable)?.apply {
                setColor(palette.background.toArgb())
                setStroke(dp(1), palette.outlineVariant.toArgb())
            }
            responseTextView?.setTextColor(palette.onSurface.toArgb())
            closeButton?.setColorFilter(palette.onSurfaceVariant.toArgb())
            micIcon?.setColorFilter(palette.onPrimary.toArgb())
            muteIcon?.setColorFilter(if (isMuted) palette.secondary.toArgb() else palette.onSurfaceVariant.toArgb())
            chatModeIcon?.setColorFilter(if (isChatMode) palette.primary.toArgb() else palette.onSurfaceVariant.toArgb())
            updateStatus(statusText)
            updateMicButton()
        }
    }

    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var proactiveMessage: String = ""
    private var autonomousGoalId: String = ""
    private var focusTask: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var responseTextView: TextView? = null
    private var statusTextView: TextView? = null
    private var micButton: View? = null
    private var micIcon: ImageView? = null
    private var muteIcon: ImageView? = null
    private var chatModeIcon: ImageView? = null

    @Volatile private var isRecording = false
    @Volatile private var isStartingRecording = false
    @Volatile private var isTranscribing = false
    @Volatile private var isThinking = false
    @Volatile private var isMuted = false
    @Volatile private var isChatMode = false
    @Volatile private var isProcessing = false
    @Volatile private var activeGeneration: Int = 0
    private var cachedNotification: Notification? = null

    private fun loadMuteState() {
        val prefs = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        isMuted = prefs.getBoolean("overlay_muted", false)
    }

    private fun saveMuteState() {
        getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("overlay_muted", isMuted).apply()
    }
    @Volatile private var isActive = false
    private var statusText = ""
    private var responseText = ""
    private val streamingTextBuffer = StringBuffer()
    private val renderPending = java.util.concurrent.atomic.AtomicBoolean()
    private var agentJob: Job? = null
    private var streamingTtsSession: TTSManager.StreamingTtsSession? = null

    private val textUpdateRunnable = Runnable {
        renderPending.set(false)
        val text = streamingTextBuffer.toString()
        if (text.isEmpty()) return@Runnable
        responseTextView?.text = text
        responseTextView?.visibility = if (text.isNotBlank()) View.VISIBLE else View.GONE
    }

    private val conversationHistory = mutableListOf<ChatMessage>()
    private val circleDrawables = mutableMapOf<Int, GradientDrawable>()
    private val idleHideRunnable = Runnable { hideOverlayIdle() }
    private lateinit var activeKey: ProviderKey
    private lateinit var model: String

    override fun onCreate() {
        super.onCreate()
        palette = paperColors(appearancePrefs.getBoolean(DARK_MODE, false))
        appearancePrefs.registerOnSharedPreferenceChangeListener(appearanceListener)
        isRunning = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        TTSManager.init(this)
        WakeWordService.pause(this)
        conversationHistory.clear()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                1,
                createNotification(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(1, createNotification())
        }

        // Pause wake word service to avoid mic conflict
        if (WakeWordService.isRunning) {
            WakeWordService.pause(this)
        }

        proactiveMessage = intent?.getStringExtra(EXTRA_PROACTIVE_MESSAGE) ?: ""
        autonomousGoalId = intent?.getStringExtra(EXTRA_AUTONOMOUS_GOAL_ID) ?: ""

        focusTask = intent?.getStringExtra("focus_task")
        isChatMode = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .getBoolean("chat_mode", false)
        chatModeIcon?.setColorFilter(if (isChatMode) palette.primary.toArgb() else palette.onSurfaceVariant.toArgb())

        if (overlayView != null && proactiveMessage.isNotBlank()) {
            streamingTtsSession?.stop()
            streamingTtsSession = null
            activeGeneration++
            AssistantClient.cancelCurrentStream()
            agentJob?.cancel()
            agentJob = null
            TTSManager.stop()
            if (isRecording) {
                isRecording = false
                AudioRecorder.setOnAudioChunk { _, _ -> }
                try { AudioRecorder.cancelRecording() } catch (_: Exception) {}
            }
            isProcessing = false
            isThinking = false
            clearStreamingText()
            responseText = ""
            try {
                overlayView?.let { windowManager.removeView(it) }
            } catch (_: Exception) {}
            overlayView = null
        }
        if (overlayView == null) {
            showOverlay()
        }

        return START_NOT_STICKY
    }

    fun upgradeToMicrophoneType() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                startForeground(
                    1,
                    createNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } catch (e: Exception) {
                Log.e("VoiceOverlay", "Cannot upgrade to microphone FGS type: ${e.message}")
            }
        }
    }

    private fun createNotification(): Notification {
        cachedNotification?.let { return it }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                "voice_overlay",
                "Optimism + Voice",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }

        val notif = Notification.Builder(this, "voice_overlay")
            .setContentTitle("Optimism + Voice")
            .setContentText("Active")
            .setSmallIcon(R.drawable.ic_mic_notification)
            .setOngoing(true)
            .build()
        cachedNotification = notif
        return notif
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun makeCircle(color: Int): GradientDrawable {
        return circleDrawables.getOrPut(color) {
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
        }
    }

    private fun showOverlay() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            horizontalMargin = 0.15f
        }
        layoutParams = params

        val prefs = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        val provider = ChatProvider.active(prefs)
        activeKey = provider.credentials(prefs)
        model = provider.model(prefs)

        // Load conversation history
        val activeId = ChatSessionManager.getActiveSessionId(this)
        isChatMode = prefs.getBoolean("chat_mode", false)
        if (activeId != null) {
            Thread {
                val session = ChatSessionManager.getSession(this, activeId)
                handler.post {
                    if (!isRunning) return@post
                    conversationHistory.clear()
                    session?.messages?.forEach { msg ->
                        conversationHistory.add(ChatMessage(msg.role, msg.content))
                    }
                    while (conversationHistory.size > MAX_HISTORY) {
                        conversationHistory.removeAt(0)
                    }
                }
            }.start()
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(palette.background.toArgb())
                setStroke(dp(1), palette.outlineVariant.toArgb())
            }
            elevation = dp(5).toFloat()
        }

        // Response text
        responseTextView = TextView(this).apply {
            maxLines = 4
            setTextColor(palette.onSurface.toArgb())
            textSize = 14f
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.2f)
            visibility = View.GONE
            maxWidth = dp(280)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(4)) }
        }
        container.addView(responseTextView)

        // Status text
        statusTextView = TextView(this).apply {
            setTextColor(palette.onSurfaceVariant.toArgb())
            textSize = 12f
            gravity = Gravity.CENTER
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(8)) }
        }
        container.addView(statusTextView)

        // Mic button frame (draggable)
        val pulseFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
        }

        micButton = View(this).apply {
            background = makeCircle(palette.primary.toArgb())
            val lp = FrameLayout.LayoutParams(dp(48), dp(48))
            lp.gravity = Gravity.CENTER
            layoutParams = lp
        }
        pulseFrame.addView(micButton)

        micIcon = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_btn_speak_now)
            setColorFilter(palette.onPrimary.toArgb())
            val lp = FrameLayout.LayoutParams(dp(24), dp(24))
            lp.gravity = Gravity.CENTER
            layoutParams = lp
        }
        pulseFrame.addView(micIcon)

        container.addView(pulseFrame)

        // Bottom row: mute + close
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(6), 0, 0) }
            layoutParams = lp
        }

        muteIcon = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_lock_silent_mode_off)
            setColorFilter(palette.onSurfaceVariant.toArgb())
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                setMargins(dp(12), 0, dp(12), 0)
            }
        }
        bottomRow.addView(muteIcon)

        loadMuteState()
        if (isMuted) {
            muteIcon?.setImageResource(android.R.drawable.ic_lock_silent_mode)
            muteIcon?.setColorFilter(palette.secondary.toArgb())
        }

        chatModeIcon = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_compass)
            setColorFilter(if (isChatMode) palette.primary.toArgb() else palette.onSurfaceVariant.toArgb())
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                setMargins(dp(12), 0, dp(12), 0)
            }
        }
        bottomRow.addView(chatModeIcon)

        val closeIcon = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(palette.onSurfaceVariant.toArgb())
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                setMargins(dp(12), 0, dp(12), 0)
            }
        }
        closeButton = closeIcon
        bottomRow.addView(closeIcon)

        container.addView(bottomRow)

        // Drag handling on pulseFrame
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var dragged = false
        var lastUpdateX = 0
        var lastUpdateY = 0

        pulseFrame.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (dx > 5 || dy > 5) dragged = true
                    val newX = initialX + dx.toInt()
                    val newY = initialY + dy.toInt()
                    if (kotlin.math.abs(newX - lastUpdateX) > 2 || kotlin.math.abs(newY - lastUpdateY) > 2) {
                        params.x = newX
                        params.y = newY
                        lastUpdateX = newX
                        lastUpdateY = newY
                        windowManager.updateViewLayout(overlayView, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) onMicClick()
                    true
                }
                else -> false
            }
        }

        muteIcon?.setOnClickListener { onMuteClick() }
        chatModeIcon?.setOnClickListener { onChatModeClick() }
        closeIcon.setOnClickListener { stopSelf() }

        overlayView = container
        windowManager.addView(container, params)

        // Pre-warm offline ASR weights while the user begins speaking so the first turn is fast.
        Thread({
            LocalSpeech.warmupIfInstalled(this)
        }, "asr-overlay-warmup").apply { isDaemon = true }.start()

        // Auto-start
        if (proactiveMessage.isNotBlank()) {
            responseText = proactiveMessage
            responseTextView?.text = proactiveMessage
            responseTextView?.visibility = View.VISIBLE
            updateStatus("Speaking...")
            val ttsSession = TTSManager.beginStreamingTts {
                updateStatus(if (isMuted) "Muted" else "Listening...")
                streamingTtsSession = null
                if (!isMuted && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    beginRecording()
                }
            }
            streamingTtsSession = ttsSession
            ttsSession.feedText(proactiveMessage)
            ttsSession.finish()
        } else if (!isMuted && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            beginRecording()
        } else {
            updateStatus("Mic permission needed — open app to grant")
        }
    }

    private fun onMicClick() {
        isActive = true
        updateOverlayAlpha()
        if (isProcessing || isStartingRecording) {
            return
        } else if (isRecording) {
            stopRecordingAndTranscribe()
        } else if (isThinking || streamingTtsSession != null) {
            streamingTtsSession?.stop()
            streamingTtsSession = null
            activeGeneration++
            AssistantClient.cancelCurrentStream()
            agentJob?.cancel()
            agentJob = null
            TTSManager.stop()
            isThinking = false
            clearStreamingText()
            responseText = ""
            responseTextView?.text = ""
            responseTextView?.visibility = View.GONE
            updateStatus(if (isMuted) "Muted" else "Listening...")
            updateMicButton()
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                beginRecording()
            }
        } else if (!isTranscribing) {
            streamingTtsSession?.stop()
            streamingTtsSession = null
            responseText = ""
            clearStreamingText()
            responseTextView?.text = ""
            responseTextView?.visibility = View.GONE
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                beginRecording()
            }
        }
    }

    private fun onMuteClick() {
        isMuted = !isMuted
        saveMuteState()
        if (isMuted) {
            muteIcon?.setImageResource(android.R.drawable.ic_lock_silent_mode)
            muteIcon?.setColorFilter(palette.secondary.toArgb())
            isStartingRecording = false
            if (isRecording) {
                isRecording = false
                isProcessing = false
                AudioRecorder.setOnAudioChunk { _, _ -> }
                try { AudioRecorder.cancelRecording() } catch (_: Exception) {}
                updateMicButton()
            }
            updateStatus("Muted")
        } else {
            muteIcon?.setImageResource(android.R.drawable.ic_lock_silent_mode_off)
            muteIcon?.setColorFilter(palette.onSurfaceVariant.toArgb())
            updateStatus("Listening...")
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                beginRecording()
            }
        }
    }

    private fun onChatModeClick() {
        isChatMode = !isChatMode
        getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("chat_mode", isChatMode).apply()
        chatModeIcon?.setColorFilter(if (isChatMode) palette.primary.toArgb() else palette.onSurfaceVariant.toArgb())
        updateStatus(if (isChatMode) "Chat mode on" else "Chat mode off")
        handler.postDelayed({
            if (!isRecording && !isThinking && !isTranscribing) {
                updateStatus(if (isMuted) "Muted" else "Listening...")
            }
        }, 1500)
    }

    private fun updateStatus(text: String) {
        statusText = text
        handler.post {
            statusTextView?.text = text
            statusTextView?.visibility = if (text.isNotBlank()) View.VISIBLE else View.GONE
            statusTextView?.setTextColor(when {
                isRecording -> palette.error.toArgb()
                isTranscribing -> palette.onSurfaceVariant.toArgb()
                isThinking -> palette.primary.toArgb()
                isMuted -> palette.secondary.toArgb()
                else -> palette.onSurfaceVariant.toArgb()
            })
        }
    }

    private fun updateMicButton() {
        handler.post {
            val color = when {
                isRecording -> palette.error.toArgb()
                isThinking -> palette.secondary.toArgb()
                isTranscribing -> palette.outline.toArgb()
                isMuted -> palette.outline.toArgb()
                else -> palette.primary.toArgb()
            }
            micButton?.background = makeCircle(color)
            micIcon?.setImageResource(
                when {
                    isRecording -> android.R.drawable.ic_media_pause
                    isThinking -> android.R.drawable.ic_popup_sync
                    else -> android.R.drawable.ic_btn_speak_now
                }
            )
        }
    }

    private fun updateOverlayAlpha() {
        val isSpeaking = responseText.isNotBlank() || streamingTextBuffer.isNotEmpty()
        val active = isActive || isRecording || isTranscribing || isThinking || isSpeaking
        handler.removeCallbacks(idleHideRunnable)
        if (active) {
            handler.post {
                overlayView?.visibility = View.VISIBLE
                overlayView?.alpha = 1f
            }
        } else {
            handler.postDelayed(idleHideRunnable, IDLE_HIDE_DELAY)
        }
    }

    private fun hideOverlayIdle() {
        if (!isActive && !isRecording && !isTranscribing && !isThinking &&
            responseText.isBlank() && streamingTextBuffer.isEmpty()) {
            handler.post { overlayView?.alpha = 0.2f }
        }
    }

    private fun clearStreamingText() {
        handler.removeCallbacks(textUpdateRunnable)
        renderPending.set(false)
        streamingTextBuffer.setLength(0)
    }

    private fun feedStreamingText(chunk: String, generation: Int, session: TTSManager.StreamingTtsSession) {
        synchronized(streamingTextBuffer) {
            if (generation != activeGeneration) return
            streamingTextBuffer.append(chunk)
            // Throttle instead of postponing every update until the stream goes quiet.
            if (renderPending.compareAndSet(false, true)) handler.postDelayed(textUpdateRunnable, 80)
        }
        session.feedText(chunk)
    }

    private fun beginRecording(listeningPrompt: String = "Listening...") {
        if (!isMuted && !isRecording && !isStartingRecording && streamingTtsSession == null && !isThinking && !isTranscribing) {
            isStartingRecording = true
            upgradeToMicrophoneType()
            updateStatus("Starting mic...")

            Thread {
                try {
                    var attempts = 0
                    while (isRunning && !isMuted && !isRecording && attempts < 15) {
                        attempts++
                        val endpoint = SpeechEndpoint()
                        AudioRecorder.setOnAudioChunk { bytes, length ->
                            if (endpoint.accept(bytes, length)) {
                                val detected = endpoint.hasDetectedSpeech
                                handler.post {
                                    if (isRecording) stopRecordingAndTranscribe(fromEndpoint = true, hasSpeech = detected)
                                }
                            }
                        }
                        if (AudioRecorder.startRecording(this) != null) {
                            handler.post {
                                isStartingRecording = false
                                if (!isRunning || isMuted) {
                                    AudioRecorder.cancelRecording()
                                    return@post
                                }
                                isRecording = true
                                isProcessing = false
                                updateStatus(listeningPrompt)
                                updateMicButton()
                            }
                            return@Thread
                        }

                        try { Thread.sleep(150) } catch (_: InterruptedException) { return@Thread }
                    }
                    isStartingRecording = false
                    handler.post {
                        if (isRunning && !isMuted && !isRecording) {
                            updateStatus("Mic unavailable — tap to retry")
                            updateMicButton()
                        }
                    }
                } catch (_: Throwable) {
                    isStartingRecording = false
                }
            }.start()
        }
    }

    private fun stopRecordingAndTranscribe(fromEndpoint: Boolean = false, hasSpeech: Boolean = true) {
        if (isProcessing) return
        isProcessing = true
        isRecording = false
        AudioRecorder.setOnAudioChunk { _, _ -> }
        updateMicButton()

        Thread {
            val audioPath = AudioRecorder.stopRecording()
            handler.post {
                if (!isProcessing) {
                    audioPath?.let { java.io.File(it).delete() }
                    return@post
                }
                if (fromEndpoint && !hasSpeech) {
                    audioPath?.let { java.io.File(it).delete() }
                    isProcessing = false
                    beginRecording()
                } else if (audioPath != null && activeKey.isConfigured()) {
                    if (!AudioRecorder.hasAudioContent(audioPath)) {
                        java.io.File(audioPath).delete()
                        isProcessing = false
                        beginRecording()
                    } else {
                        updateStatus("Transcribing...")
                        processAudio(audioPath)
                    }
                } else if (audioPath != null) {
                    java.io.File(audioPath).delete()
                    isProcessing = false
                    beginRecording()
                } else {
                    isProcessing = false
                    beginRecording()
                }
            }
        }.start()
    }

    private fun processAudio(audioPath: String) {
        isTranscribing = true
        updateMicButton()
        Thread {
            val result = AssistantClient.transcribeAudio(this, audioPath)
            isTranscribing = false
            java.io.File(audioPath).delete()

            handler.post {
                if (!isProcessing) return@post
                try {
                    val json = JSONObject(result)
                    if (json.has("error")) {
                        responseText = json.getString("error")
                        responseTextView?.text = responseText
                        responseTextView?.visibility = View.VISIBLE
                        isProcessing = false
                        beginRecording()
                    } else {
                        val transcribed = json.getString("text")
                        if (transcribed.isNotBlank()) {
                            processWithAI(transcribed)
                        } else {
                            isProcessing = false
                            beginRecording("Didn't catch that — listening...")
                        }
                    }
                } catch (_: Exception) {
                    isProcessing = false
                    beginRecording()
                }
            }
        }.start()
    }

    private fun processWithAI(transcribed: String) {
        if (autonomousGoalId.isNotEmpty()) {
            isThinking = true
            updateStatus("Thinking...")
            updateMicButton()
            val intent = Intent(this, AutonomousAgentService::class.java).apply {
                action = AutonomousAgentService.ACTION_TICK
                putExtra(AutonomousAgentService.EXTRA_GOAL_ID, autonomousGoalId)
                putExtra("focus_task", focusTask)
                putExtra(AutonomousAgentService.EXTRA_USER_RESPONSE, transcribed)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            isThinking = false
            updateStatus("Listening...")
            updateMicButton()
            return
        }

        isProcessing = false
        activeGeneration++
        val gen = activeGeneration

        isThinking = true
        updateStatus("Thinking...")
        updateMicButton()

        val ttsSession = TTSManager.beginStreamingTts {
            if (gen == activeGeneration) {
                updateStatus(if (isMuted) "Muted" else "Listening...")
                streamingTtsSession = null
                beginRecording()
            }
        }
        streamingTtsSession = ttsSession

        clearStreamingText()

        agentJob = coroutineScope.launch {
            val rawResult = withContext(Dispatchers.IO) {
                try {
                    runAgentLoopStream(
                        this@VoiceAssistantOverlayService,
                        transcribed,
                        activeKey,
                        conversationHistory.toList(),
                        model,
                        null,
                        onChunk = { chunk ->
                            if (gen == activeGeneration) {
                                if (streamingTextBuffer.isEmpty()) updateStatus("Speaking...")
                                feedStreamingText(chunk, gen, ttsSession)
                            }
                        },
                        onStatus = { status ->
                            if (gen == activeGeneration) {
                                val clean = status.trim().replace("\n", " ").trim()
                                if (clean.isNotBlank()) {
                                    updateStatus(clean)
                                }
                            }
                        },
                        mode = if (isChatMode) "chat" else "default"
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AgentLoopResult(text = "Error: ${e.message ?: "Something went wrong"}")
                }
            }

            if (gen != activeGeneration) return@launch

            val reply = rawResult.text.removePrefix("[NEW_SESSION]")
            if (streamingTextBuffer.isEmpty() && !reply.startsWith("Error:")) ttsSession.feedText(reply)
            ttsSession.finish()
            isThinking = false
            clearStreamingText()
            responseText = reply
            responseTextView?.text = reply
            responseTextView?.visibility = if (reply.isNotBlank()) View.VISIBLE else View.GONE
            updateMicButton()

            val aiResult: String
            if (rawResult.text.startsWith("[NEW_SESSION]")) {
                aiResult = rawResult.text.removePrefix("[NEW_SESSION]")
                conversationHistory.clear()
                conversationHistory.add(ChatMessage("user", transcribed))
                conversationHistory.add(ChatMessage("assistant", aiResult))
                withContext(Dispatchers.IO) {
                    val newSession = ChatSessionManager.createNewSession(this@VoiceAssistantOverlayService)
                        ?: return@withContext
                    val title = if (transcribed.length > 40) transcribed.take(40) + "..." else transcribed
                    ChatSessionManager.saveSession(this@VoiceAssistantOverlayService, newSession.copy(
                        title = title,
                        updatedAt = System.currentTimeMillis()
                    ))
                    ChatSessionManager.appendMessages(this@VoiceAssistantOverlayService, newSession.id, listOf(
                        ChatBubble("user", transcribed),
                        ChatBubble("assistant", aiResult)
                    ))
                }
            } else {
                aiResult = rawResult.text
                conversationHistory.add(ChatMessage("user", transcribed))
                conversationHistory.add(ChatMessage("assistant", aiResult))
                while (conversationHistory.size > MAX_HISTORY) {
                    conversationHistory.removeAt(0)
                }

                val sessionId = ChatSessionManager.getActiveSessionId(this@VoiceAssistantOverlayService)
                if (sessionId != null) {
                    withContext(Dispatchers.IO) {
                        val session = ChatSessionManager.getSession(this@VoiceAssistantOverlayService, sessionId)
                        val title = if (session != null && session.title == "New Chat" && session.messages.isEmpty()) {
                            if (transcribed.length > 40) transcribed.take(40) + "..." else transcribed
                        } else session?.title ?: "New Chat"
                        ChatSessionManager.saveSession(this@VoiceAssistantOverlayService, ChatSession(
                            id = sessionId,
                            title = title,
                            createdAt = session?.createdAt ?: System.currentTimeMillis(),
                            updatedAt = System.currentTimeMillis(),
                            messages = emptyList()
                        ))
                        ChatSessionManager.appendMessages(this@VoiceAssistantOverlayService, sessionId, listOf(
                            ChatBubble("user", transcribed),
                            ChatBubble("assistant", aiResult)
                        ))
                    }
                }
            }

        }
    }

    override fun onDestroy() {
        appearancePrefs.unregisterOnSharedPreferenceChangeListener(appearanceListener)
        isRunning = false
        isStartingRecording = false
        activeGeneration++
        clearStreamingText()
        AssistantClient.cancelCurrentStream()
        agentJob?.cancel()
        agentJob = null
        coroutineScope.cancel()

        streamingTtsSession?.stop()
        streamingTtsSession = null
        TTSManager.stop()

        AudioRecorder.setOnAudioChunk { _, _ -> }
        try {
            AudioRecorder.cancelRecording()
        } catch (_: Exception) {}

        try {
            overlayView?.let { windowManager.removeView(it) }
        } catch (_: Exception) {}
        overlayView = null

        val prefs = getSharedPreferences("app_settings", MODE_PRIVATE)
        if (prefs.getBoolean("wake_word_enabled", false)) {
            Thread {
                Thread.sleep(500)
                if (WakeWordService.isRunning) {
                    WakeWordService.resume(this)
                } else {
                    val intent = Intent(this, WakeWordService::class.java)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(intent)
                    } else {
                        startService(intent)
                    }
                }
            }.start()
        }

        super.onDestroy()
    }
}
