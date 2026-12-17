package com.ayaf.personalassistant.voice.wake

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import com.ayaf.personalassistant.MainActivity
import com.ayaf.personalassistant.R
import com.ayaf.personalassistant.voice.VoiceAssistantOverlayService
import com.ayaf.personalassistant.voice.audio.WakeDetector

class WakeWordService : Service() {

    private val TAG = "WakeWordService"
    private val CHANNEL_ID = "wake_word"
    private val NOTIFICATION_ID = 2

    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var monitorThread: Thread? = null


    @Volatile private var isListening = false
    @Volatile private var isPaused = false
    @Volatile private var isMonitoring = false
    @Volatile private var isWakeWordTriggered = false
    private val phrase get() = getSharedPreferences("app_settings", MODE_PRIVATE)
        .getString("wake_phrase", null) ?: WakeDetector.DEFAULT

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val CHUNK_SIZE = 4096
        private const val BOOT_NOTIFICATION_ID = 3
        private const val BOOT_CHANNEL_ID = "wake_word_boot"

        var isRunning = false
            private set

        fun pause(context: android.content.Context) {
            if (!isRunning) return
            val intent = Intent(context, WakeWordService::class.java)
            intent.action = "PAUSE"
            context.startService(intent)
        }

        fun resume(context: android.content.Context) {
            if (!isRunning) return
            val intent = Intent(context, WakeWordService::class.java)
            intent.action = "RESUME"
            context.startService(intent)
        }

        fun postEnableNotification(context: android.content.Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java)
                val channel = NotificationChannel(
                    BOOT_CHANNEL_ID,
                    "Wake Word",
                    NotificationManager.IMPORTANCE_HIGH
                )
                nm.createNotificationChannel(channel)
            }

            val launchIntent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("start_wake_word", true)
            }
            val pendingIntent = PendingIntent.getActivity(
                context, 0, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = Notification.Builder(context, BOOT_CHANNEL_ID)
                .setContentTitle("Enable voice activation")
                .setContentText("Tap to enable wake word listening")
                .setSmallIcon(R.drawable.ic_mic_notification)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

            val nm = context.getSystemService(NotificationManager::class.java)
            nm.notify(BOOT_NOTIFICATION_ID, notification)
        }

        fun cancelEnableNotification(context: android.content.Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.cancel(BOOT_NOTIFICATION_ID)
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                createNotification(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, createNotification())
        }

        when (intent?.action) {
            "PAUSE" -> {
                Log.d(TAG, "Pausing wake word listening")
                pauseListening()
            }
            "RESUME" -> {
                Log.d(TAG, "Resuming wake word listening")
                resumeListening()
            }
            "RELOAD" -> {
                if (!isPaused) {
                    stopMonitoring()
                    isListening = false
                    startListening()
                }
            }
            else -> startListening()
        }
        return START_REDELIVER_INTENT
    }

    @Volatile private var shouldAutoResume = false

    private fun pauseListening() {
        isPaused = true
        isListening = false
        stopMonitoring()

        shouldAutoResume = true
        Thread {
            try {
                Thread.sleep(10_000)
                if (shouldAutoResume && isPaused && !VoiceAssistantOverlayService.isRunning) {
                    Log.d(TAG, "Auto-resuming after pause timeout (overlay never resumed)")
                    shouldAutoResume = false
                    resumeListening()
                }
            } catch (_: InterruptedException) {}
        }.start()
    }

    private fun resumeListening() {
        if (!isPaused) return
        isPaused = false
        isWakeWordTriggered = false
        shouldAutoResume = false
        startListening()
    }

    private fun upgradeToMicrophoneType() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                startForeground(
                    NOTIFICATION_ID,
                    createNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } catch (e: Exception) {
                Log.e(TAG, "Cannot upgrade to microphone FGS type: ${e.message}")
            }
        }
    }

    private fun startListening() {
        if (isPaused || isListening) return
        isListening = true
        if (isMonitoring) return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }
        isMonitoring = true
        upgradeToMicrophoneType()
        monitorThread = Thread {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBuf, CHUNK_SIZE * 2)
            var record: AudioRecord? = null
            try {
                record = runCatching {
                    AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufferSize
                    )
                }.getOrNull()?.takeIf { it.state == AudioRecord.STATE_INITIALIZED } ?: AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    Log.e(TAG, "AudioRecord failed to initialize")
                    return@Thread
                }
                audioRecord = record
                record.startRecording()
                val buffer = ByteArray(CHUNK_SIZE * 2)
                WakeDetector(this, phrase).use { detector ->
                    while (Thread.currentThread() === monitorThread && !isPaused && !isWakeWordTriggered) {
                        val read = record.read(buffer, 0, buffer.size)
                        if (read <= 0) break
                        if (detector.heard(buffer, read)) {
                            if (Thread.currentThread() === monitorThread && !isPaused) onWakeWordDetected()
                            if (isWakeWordTriggered) break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Local wake detection stopped", e)
            } finally {
                try { record?.stop() } catch (_: Exception) {}
                record?.release()
                if (audioRecord === record) audioRecord = null
                if (Thread.currentThread() === monitorThread) {
                    isMonitoring = false
                    isListening = false
                }
            }
        }.apply { name = "LocalWakeDetector" }
        monitorThread?.start()
    }

    private fun stopMonitoring() {
        isMonitoring = false
        monitorThread?.interrupt()
        monitorThread = null
        try { audioRecord?.stop() } catch (_: Exception) {}
    }

    private var lastTriggerTime = 0L
    private val COOLDOWN_MS = 3000L

    private fun onWakeWordDetected() {
        if (isWakeWordTriggered || !android.provider.Settings.canDrawOverlays(this)) return
        val now = System.currentTimeMillis()
        if (now - lastTriggerTime < COOLDOWN_MS) {
            Log.d(TAG, "Wake word ignored (cooldown)")
            return
        }
        isWakeWordTriggered = true
        lastTriggerTime = now
        stopMonitoring()

        Log.d(TAG, "Wake word triggered, launching overlay")
        val overlayIntent = Intent(this, VoiceAssistantOverlayService::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        try {
            startService(overlayIntent)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Voice overlay unavailable", e)
            pauseListening()
        }
    }

    private fun createNotification(): Notification {


        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Wake Word Listener",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Listening on device")
            .setContentText("Say \"$phrase\" to activate")
            .setSmallIcon(R.drawable.ic_mic_notification)
            .setOngoing(true)
            .build()

        return notif
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val prefs = getSharedPreferences("app_settings", MODE_PRIVATE)
        if (prefs.getBoolean("wake_word_enabled", false)) {
            Log.d(TAG, "Task removed, scheduling restart via broadcast")

            val restartIntent = Intent(this, WakeWordRestartReceiver::class.java)
            val pendingIntent = PendingIntent.getBroadcast(
                this, 999, restartIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 1000,
                pendingIntent
            )
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isListening = false
        isPaused = false
        isRunning = false
        stopMonitoring()

        val prefs = getSharedPreferences("app_settings", MODE_PRIVATE)
        if (prefs.getBoolean("wake_word_enabled", false)) {
            Log.d(TAG, "Service destroyed but wake word still enabled, scheduling restart")
            val restartIntent = Intent(this, WakeWordRestartReceiver::class.java)
            val pendingIntent = PendingIntent.getBroadcast(
                this, 998, restartIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + 3000,
                pendingIntent
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
