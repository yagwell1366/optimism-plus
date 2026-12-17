package com.ayaf.personalassistant.voice.wake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.ayaf.personalassistant.memory.CheckInJob

class BootReceiver : BroadcastReceiver() {

    private val TAG = "BootReceiver"

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON"
        ) return

        CheckInJob.refresh(context)

        val prefs = context.getSharedPreferences("app_settings", Context.MODE_PRIVATE)
        if (prefs.getBoolean("wake_word_enabled", false)) {
            Log.d(TAG, "Boot completed, posting notification to enable wake word")
            WakeWordService.postEnableNotification(context)
        }
    }
}
