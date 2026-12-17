package com.ayaf.personalassistant.agent

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.ayaf.personalassistant.memory.DeviceAssistant
import org.json.JSONObject

/** Notification actions are tied to a single revision, including for repeating tasks. */
internal data class TaskAction(val goal: String, val task: String, val revision: Long) {
    val tag get() = task

    fun button(context: Context, action: String, label: String): Notification.Action {
        val intent = Intent(context, TaskActionReceiver::class.java).apply {
            data = Uri.Builder().scheme("optimism").authority("tasks")
                .appendPath(goal).appendPath(task).appendPath(revision.toString()).appendPath(action).build()
        }
        val pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(null, label, pending).build()
    }
}

class TaskActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val parts = intent.data?.pathSegments ?: return
        if (parts.size != 4) return
        val (goal, task, version, action) = parts
        val target = TaskAction(goal, task, version.toLongOrNull() ?: return)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val body = JSONObject().put("action", action).put("revision", target.revision)
                val result = DeviceAssistant.optional("POST", "/goals/$goal/tasks/$task/action", body.toString())
                if (result?.optBoolean("accepted") != true) return@launch
                context.getSystemService(NotificationManager::class.java).cancel(target.tag, 103)
            } finally {
                pending.finish()
            }
        }
    }
}
