package com.ayaf.personalassistant.voice

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.service.quicksettings.TileService
import android.util.Log

class VoiceAssistantTileService : TileService() {

    override fun onClick() {
        super.onClick()
        Log.d("VoiceTile", "Tile clicked")

        if (!Settings.canDrawOverlays(this)) {
            Log.d("VoiceTile", "Overlay permission not granted, opening settings")
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            try {
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    val pending = android.app.PendingIntent.getActivity(
                        this, 0, intent, android.app.PendingIntent.FLAG_IMMUTABLE
                    )
                    startActivityAndCollapse(pending)
                } else {
                    startActivity(intent)
                }
            } catch (e: Exception) {
                Log.e("VoiceTile", "Failed to open overlay settings", e)
            }
            return
        }

        Log.d("VoiceTile", "Starting overlay service")
        val intent = Intent(this, VoiceAssistantOverlayService::class.java)
        try {
            startService(intent)
            Log.d("VoiceTile", "Service started successfully")
        } catch (e: Exception) {
            Log.e("VoiceTile", "Failed to start overlay service", e)
        }
    }
}
