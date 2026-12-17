package com.ayaf.personalassistant.agent

import android.content.pm.PackageManager

fun PackageManager.getLauncherActivities(): Set<String> {
    val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
        addCategory(android.content.Intent.CATEGORY_HOME)
    }
    return queryIntentActivities(intent, 0).map { it.activityInfo.packageName }.toSet()
}

fun getForegroundApp(context: android.content.Context): String? {
    return try {
        val usageStatsManager = context.getSystemService(android.content.Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
        val now = System.currentTimeMillis()
        val events = usageStatsManager.queryEvents(now - 300000, now)
        if (events == null) return null

        val ownPackage = context.packageName
        val launcherPackages = context.packageManager.getLauncherActivities()
        var recentPkg: String? = null
        var recentTime = 0L
        val event = android.app.usage.UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND) {
                val pkg = event.packageName
                if (pkg != ownPackage && pkg !in launcherPackages && event.timeStamp > recentTime) {
                    recentTime = event.timeStamp
                    recentPkg = pkg
                }
            }
        }
        if (recentPkg == null) return null

        val pm = context.packageManager
        val appName = try {
            val appInfo = pm.getApplicationInfo(recentPkg, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            recentPkg
        }
        appName
    } catch (e: Exception) {
        android.util.Log.e("ForegroundApp", "Error", e)
        null
    }
}

fun buildPerception(context: android.content.Context): String {
    val now = java.util.Calendar.getInstance()
    val timeFormat = java.text.SimpleDateFormat("EEEE, MMMM d, yyyy, h:mm a", java.util.Locale.getDefault())
    timeFormat.timeZone = java.util.TimeZone.getDefault()
    val currentTime = timeFormat.format(now.time)

    val tzOffset = now.timeZone.getOffset(now.timeInMillis) / 3600000.0
    val tzString = "UTC${if (tzOffset >= 0) "+" else ""}${tzOffset}"

    val batteryIntent = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
    val batteryLevel = batteryIntent?.let {
        val level = it.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = it.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) (level * 100 / scale) else -1
    } ?: -1
    val charging = batteryIntent?.let {
        val status = it.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
        status == android.os.BatteryManager.BATTERY_STATUS_CHARGING || status == android.os.BatteryManager.BATTERY_STATUS_FULL
    } ?: false

    val hour = now.get(java.util.Calendar.HOUR_OF_DAY)
    val timeOfDay = when (hour) {
        in 5..8 -> "early morning"
        in 9..11 -> "morning"
        in 12..13 -> "midday"
        in 14..17 -> "afternoon"
        in 18..21 -> "evening"
        in 22..23 -> "late night"
        else -> "night"
    }

    val sb = StringBuilder()
    sb.append("Current time: $currentTime ($tzString)\n")
    sb.append("Time of day: $timeOfDay\n")
    if (batteryLevel >= 0) {
        sb.append("Device battery: $batteryLevel%${if (charging) ", charging" else ", on battery"}\n")
    }

    val foregroundApp = getForegroundApp(context)
    if (foregroundApp != null) {
        sb.append("Active app: $foregroundApp\n")
    }

    return sb.toString().trim()
}
