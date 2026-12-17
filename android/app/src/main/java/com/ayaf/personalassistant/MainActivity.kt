package com.ayaf.personalassistant

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.view.WindowCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import com.ayaf.personalassistant.data.chat.SessionRefreshBus
import com.ayaf.personalassistant.data.goals.TaskStateStore
import com.ayaf.personalassistant.memory.CheckInJob
import com.ayaf.personalassistant.ui.AppScaffold
import com.ayaf.personalassistant.ui.theme.OptimismPlusTheme
import com.ayaf.personalassistant.voice.audio.LocalSpeech
import com.ayaf.personalassistant.voice.wake.WakeWordService

class MainActivity : ComponentActivity() {

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val channel = android.app.NotificationChannel(
            "jarvis_channel",
            "Optimism +",
            android.app.NotificationManager.IMPORTANCE_HIGH
        )
        (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager).createNotificationChannel(channel)

        // Migrate any legacy Android SQLite goals into the local store and prune retired ASR models
        Thread {
            TaskStateStore.migrateIfNeeded(this)
            com.ayaf.personalassistant.voice.audio.OfflineAsrModelManager.cleanupLegacyModels(this)
        }.start()

        handleWakeWordStart()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        CheckInJob.refresh(this)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            OptimismPlusTheme {
                AppScaffold()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWakeWordStart()
    }

    private fun handleWakeWordStart() {
        if (getSharedPreferences("app_settings", MODE_PRIVATE).getBoolean("wake_word_enabled", false)
            && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            && !WakeWordService.isRunning
        ) {
            startService(Intent(this, WakeWordService::class.java))
            WakeWordService.cancelEnableNotification(this)
        }
    }

    private var lastFocusChangeTime = 0L

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            val now = System.currentTimeMillis()
            if (now - lastFocusChangeTime > 1000) {
                lastFocusChangeTime = now
                SessionRefreshBus.triggerRefresh()
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            LocalSpeech.releaseCached()
        }
    }
}
