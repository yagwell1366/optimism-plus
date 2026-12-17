package com.ayaf.personalassistant.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import com.ayaf.personalassistant.R
import com.ayaf.personalassistant.data.chat.ChatSessionManager
import com.ayaf.personalassistant.data.goals.TaskStateStore
import com.ayaf.personalassistant.memory.CheckInJob
import com.ayaf.personalassistant.network.ProactiveConfig
import com.ayaf.personalassistant.voice.VoiceAssistantOverlayService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AutonomousAgentService : Service() {

    private val TAG = "AutonomousAgentService"
    private val CHANNEL_ID = "autonomous_agent"
    private val NOTIFICATION_ID = 3

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var tickJob: Job? = null

    companion object {
        const val ACTION_TICK = "com.ayaf.personalassistant.AUTONOMOUS_TICK"
        const val ACTION_TIMEOUT = "com.ayaf.personalassistant.AUTONOMOUS_TIMEOUT"
        const val ACTION_HEARTBEAT = "com.ayaf.personalassistant.AUTONOMOUS_HEARTBEAT"
        const val ACTION_CLOSE = "com.ayaf.personalassistant.AUTONOMOUS_CLOSE"
        const val EXTRA_GOAL_ID = "goal_id"
        const val EXTRA_USER_RESPONSE = "user_response"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                createNotification("Working..."),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, createNotification("Working..."))
        }

        val action = intent?.action ?: ACTION_TICK
        val goalId = intent?.getStringExtra(EXTRA_GOAL_ID) ?: ""
        val userResponse = intent?.getStringExtra(EXTRA_USER_RESPONSE) ?: ""

        // Only a fresh voice reply can enter the interactive goal loop.
        if (action == ACTION_TICK && goalId.isNotBlank() && userResponse.isNotBlank()) {
            executeTick(goalId, userResponse, intent?.getStringExtra("focus_task"))
        } else {
            if (action != ACTION_CLOSE) CheckInJob.refresh(this)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun executeTick(goalId: String, userResponse: String, focusTask: String?) {
        tickJob?.cancel()
        tickJob = scope.launch {
            val thisTick = coroutineContext[Job]!!
            val prefs = getSharedPreferences("app_settings", Context.MODE_PRIVATE)
            val (activeKey, model) = ProactiveConfig.resolve(prefs)

            if (!activeKey.isConfigured()) {
                Log.e(TAG, "No API key configured")
                stopSelf()
                return@launch
            }

            val resolvedGoalId = goalId

            val taskState = withContext(Dispatchers.IO) {
                TaskStateStore.getFullState(this@AutonomousAgentService, resolvedGoalId)
            }
            if (taskState.has("error")) {
                Log.e(TAG, "Goal not found: $resolvedGoalId")
                stopSelf()
                return@launch
            }

            if (!focusTask.isNullOrEmpty()) {
                taskState.put("focus", org.json.JSONObject().put("task_id", focusTask))
            }
            val goalTitle = taskState.optJSONObject("goal")?.optString("title", "task") ?: "task"
            updateNotification("Working on: $goalTitle")

            val tickResult = withContext(Dispatchers.IO) {
                val result = runAutonomousTick(
                    this@AutonomousAgentService,
                    taskState.toString(),
                    activeKey,
                    model,
                    userResponse,
                    sessionId = ChatSessionManager.getActiveSessionId(this@AutonomousAgentService)
                        ?: "autonomous:$resolvedGoalId",
                    onChunk = { },
                    onStatus = { },
                    onMessage = { message ->
                        if (!thisTick.isActive) false else {
                            showProactiveMessage(message, resolvedGoalId)
                            true
                        }
                    }
                )
                if (result.success) result.nextWakeSeconds.let { seconds ->
                    TaskStateStore.reportNextWake(this@AutonomousAgentService, resolvedGoalId, seconds)
                }
                result
            }

            if (tickResult.success) {
                Log.d(TAG, "Tick completed — next wake: ${tickResult.nextWakeSeconds}s")
            } else {
                Log.e(TAG, "Tick failed: ${tickResult.error}")
            }
            CheckInJob.refresh(this@AutonomousAgentService)
            stopSelf()
        }
    }

    private fun createNotification(contentText: String): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Autonomous Agent",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Autonomous agent proactive task management"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Autonomous Agent")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_mic_notification)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, createNotification(contentText))
    }

    override fun onDestroy() {
        tickJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}

internal fun Context.showProactiveMessage(
    message: String,
    currentGoalId: String,
    target: TaskAction? = null,
    fromScheduler: Boolean = false
) {
    getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        .edit().putLong("last_outreach_time", System.currentTimeMillis()).apply()

    if (!Settings.canDrawOverlays(this) || (fromScheduler &&
            (VoiceAssistantOverlayService.isRunning || com.ayaf.personalassistant.memory.DeviceAssistant.chatInProgress()))) {
        showProactiveNotification(message, target)
        return
    }

    val intent = Intent(this, VoiceAssistantOverlayService::class.java).apply {
        putExtra(VoiceAssistantOverlayService.EXTRA_PROACTIVE_MESSAGE, message)
        putExtra(VoiceAssistantOverlayService.EXTRA_AUTONOMOUS_GOAL_ID, currentGoalId)
        putExtra("focus_task", target?.task)
    }
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    } catch (e: Exception) {
        Log.e("Proactive", "Overlay service failed to start — falling back to notification", e)
        showProactiveNotification(message, target)
    }
}

private fun Context.showProactiveNotification(message: String, target: TaskAction?) {
    val pm = NotificationManager.IMPORTANCE_HIGH
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val channel = NotificationChannel(
            "proactive_messages",
            "Proactive Messages",
            pm
        ).apply {
            description = "Check-in messages from Optimism + when overlay is unavailable"
            enableVibration(true)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
    val pendingIntent = if (launchIntent != null) {
        PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    } else null

    val displayMessage = if (message.length > 200) message.take(200) + "..." else message

    val notification = Notification.Builder(this, "proactive_messages")
        .setContentTitle("Optimism +")
        .setContentText(displayMessage)
        .setStyle(Notification.BigTextStyle().bigText(message))
        .setSmallIcon(R.drawable.ic_mic_notification)
        .apply {
            if (target != null) {
                addAction(target.button(this@showProactiveNotification, "confirmed", "Done"))
                addAction(target.button(this@showProactiveNotification, "snooze", "In 15 min"))
            }
        }
        .setAutoCancel(true)
        .setContentIntent(pendingIntent)
        .build()

    val nm = getSystemService(NotificationManager::class.java)
    nm.notify(target?.tag, 103, notification)
}
