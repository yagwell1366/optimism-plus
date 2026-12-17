package com.ayaf.personalassistant.data.goals

import android.content.Context
import android.util.Log
import com.ayaf.personalassistant.memory.DeviceAssistant
import org.json.JSONArray
import org.json.JSONObject

data class Goal(
    val id: String,
    val title: String,
    val description: String,
    val status: String,
    val createdAt: Long,
    val deadline: Long,
    val completedAt: Long,
    val metadata: JSONObject
)

data class Task(
    val id: String,
    val goalId: String,
    val title: String,
    val description: String,
    val status: String,
    val priority: String,
    val orderIndex: Int,
    val dependsOn: List<String>,
    val checkAfterSeconds: Int,
    val repeatIntervalSeconds: Int = 0,
    val notifiedAt: Long,
    val checkedAt: Long,
    val retryCount: Int,
    val maxRetries: Int,
    val userResponse: String,
    val createdAt: Long,
    val updatedAt: Long
)

data class TaskEvent(
    val id: Long,
    val taskId: String,
    val eventType: String,
    val eventData: JSONObject,
    val timestamp: Long
)

/** On-device goal and task state store backed by the local SQLite repository. */
object TaskStateStore {

    private const val TAG = "TaskStateStore"
    private const val PREFS_NAME = "goal_migration"
    private const val KEY_MIGRATED = "migrated_local_goals"
    private const val LEGACY_KEY_MIGRATED = "migrated_to_server"

    private fun fetch(path: String): JSONObject? = DeviceAssistant.optional("GET", path)

    private fun postJson(path: String, body: JSONObject): JSONObject? =
        DeviceAssistant.optional("POST", path, body.toString())

    private fun putJson(path: String, body: JSONObject): JSONObject? =
        DeviceAssistant.optional("PUT", path, body.toString())

    private fun delete(path: String): Boolean = DeviceAssistant.optional("DELETE", path) != null

    // ─── One-time legacy Android SQLite migration ───

    fun migrateIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_MIGRATED, false) || prefs.getBoolean(LEGACY_KEY_MIGRATED, false)) return

        val dbHelper = TaskStateDb(context)
        val db = dbHelper.readableDatabase

        val goals = mutableListOf<Goal>()
        val cursor = db.query(TaskStateDb.TABLE_GOALS, null, null, null, null, null, "created_at ASC")
        cursor.use {
            while (it.moveToNext()) {
                goals.add(Goal(
                    id = it.getString(it.getColumnIndexOrThrow("id")),
                    title = it.getString(it.getColumnIndexOrThrow("title")),
                    description = it.getString(it.getColumnIndexOrThrow("description")),
                    status = it.getString(it.getColumnIndexOrThrow("status")),
                    createdAt = it.getLong(it.getColumnIndexOrThrow("created_at")),
                    deadline = it.getLong(it.getColumnIndexOrThrow("deadline")),
                    completedAt = it.getLong(it.getColumnIndexOrThrow("completed_at")),
                    metadata = JSONObject(it.getString(it.getColumnIndexOrThrow("metadata")))
                ))
            }
        }

        if (goals.isEmpty()) {
            prefs.edit().putBoolean(KEY_MIGRATED, true).apply()
            dbHelper.close()
            return
        }

        Log.d(TAG, "Migrating ${goals.size} legacy local goals")
        var migrated = 0
        for (goal in goals) {
            val tasks = mutableListOf<Task>()
            val tCursor = db.query(TaskStateDb.TABLE_TASKS, null, "goal_id = ?", arrayOf(goal.id), null, null, "order_index ASC")
            tCursor.use {
                while (it.moveToNext()) {
                    val dependsStr = it.getString(it.getColumnIndexOrThrow("depends_on"))
                    val dependsOn = if (dependsStr.isBlank()) emptyList() else dependsStr.split(",").filter { d -> d.isNotBlank() }
                    tasks.add(Task(
                        id = it.getString(it.getColumnIndexOrThrow("id")),
                        goalId = it.getString(it.getColumnIndexOrThrow("goal_id")),
                        title = it.getString(it.getColumnIndexOrThrow("title")),
                        description = it.getString(it.getColumnIndexOrThrow("description")),
                        status = it.getString(it.getColumnIndexOrThrow("status")),
                        priority = it.getString(it.getColumnIndexOrThrow("priority")),
                        orderIndex = it.getInt(it.getColumnIndexOrThrow("order_index")),
                        dependsOn = dependsOn,
                        checkAfterSeconds = it.getInt(it.getColumnIndexOrThrow("check_after_seconds")),
                        repeatIntervalSeconds = it.getInt(it.getColumnIndexOrThrow("repeat_interval_seconds")),
                        notifiedAt = it.getLong(it.getColumnIndexOrThrow("notified_at")),
                        checkedAt = it.getLong(it.getColumnIndexOrThrow("checked_at")),
                        retryCount = it.getInt(it.getColumnIndexOrThrow("retry_count")),
                        maxRetries = it.getInt(it.getColumnIndexOrThrow("max_retries")),
                        userResponse = it.getString(it.getColumnIndexOrThrow("user_response")),
                        createdAt = it.getLong(it.getColumnIndexOrThrow("created_at")),
                        updatedAt = it.getLong(it.getColumnIndexOrThrow("updated_at"))
                    ))
                }
            }

            val goalJson = JSONObject().apply {
                put("id", goal.id)
                put("title", goal.title)
                put("description", goal.description)
                put("status", goal.status)
                put("created_at", goal.createdAt)
                put("deadline", goal.deadline)
                put("completed_at", goal.completedAt)
                put("metadata", goal.metadata)
            }
            val tasksArray = JSONArray()
            for (t in tasks) {
                tasksArray.put(JSONObject().apply {
                    put("id", t.id)
                    put("goal_id", t.goalId)
                    put("title", t.title)
                    put("description", t.description)
                    put("status", t.status)
                    put("priority", t.priority)
                    put("order_index", t.orderIndex)
                    put("depends_on", JSONArray(t.dependsOn))
                    put("check_after_seconds", t.checkAfterSeconds)
                    put("repeat_interval_seconds", t.repeatIntervalSeconds)
                    put("notified_at", t.notifiedAt)
                    put("checked_at", t.checkedAt)
                    put("retry_count", t.retryCount)
                    put("max_retries", t.maxRetries)
                    put("user_response", t.userResponse)
                    put("created_at", t.createdAt)
                    put("updated_at", t.updatedAt)
                })
            }
            val body = JSONObject().apply {
                put("goal", goalJson)
                put("tasks", tasksArray)
            }
            val result = postJson("/goals/migrate", body)
            if (result != null) {
                migrated++
            } else {
                Log.e(TAG, "Failed to migrate goal ${goal.id}")
            }
        }

        if (migrated == goals.size) {
            prefs.edit().putBoolean(KEY_MIGRATED, true).apply()
        }
        dbHelper.close()
    }

    // ─── Read operations ───

    fun getActiveGoals(context: Context): List<Goal> {
        val response = fetch("/goals") ?: return emptyList()
        val goalsArray = response.optJSONArray("goals") ?: return emptyList()
        val result = mutableListOf<Goal>()
        for (i in 0 until goalsArray.length()) {
            val g = goalsArray.getJSONObject(i)
            result.add(Goal(
                id = g.getString("id"),
                title = g.optString("title"),
                description = g.optString("description"),
                status = g.optString("status", "active"),
                createdAt = g.optLong("created_at", 0),
                deadline = g.optLong("deadline", 0),
                completedAt = 0,
                metadata = JSONObject().apply {
                    val us = g.optString("user_status", "")
                    if (us.isNotBlank()) put("user_status", us)
                }
            ))
        }
        return result
    }

    fun getGoal(context: Context, goalId: String): Goal? {
        val response = fetch("/goals/$goalId") ?: return null
        if (response.has("error")) return null
        val g = response.optJSONObject("goal") ?: return null
        return Goal(
            id = g.getString("id"),
            title = g.optString("title"),
            description = g.optString("description"),
            status = g.optString("status", "active"),
            createdAt = g.optLong("created_at", 0),
            deadline = g.optLong("deadline", 0),
            completedAt = g.optLong("completed_at", 0),
            metadata = g.optJSONObject("metadata") ?: JSONObject()
        )
    }

    fun getTasksForGoal(context: Context, goalId: String): List<Task> {
        val response = fetch("/goals/$goalId") ?: return emptyList()
        if (response.has("error")) return emptyList()
        val tasksArray = response.optJSONArray("tasks") ?: return emptyList()
        return parseTaskList(tasksArray)
    }

    fun getFullState(context: Context, goalId: String): JSONObject {
        return fetch("/goals/$goalId") ?: JSONObject().put("error", "Goal not found")
    }

    fun getActiveGoalsJson(context: Context): JSONObject {
        return fetch("/goals") ?: JSONObject().put("goals", JSONArray()).put("count", 0)
    }

    fun reportNextWake(context: Context, goalId: String, nextWakeSeconds: Int): Boolean {
        val body = JSONObject().apply {
            put("goal_id", goalId)
            put("next_wake_seconds", nextWakeSeconds)
        }
        return postJson("/device/next_wake", body) != null
    }

    // ─── Goal CRUD ───

    fun createGoal(context: Context, title: String, description: String = "", deadline: Long = 0): JSONObject? {
        val body = JSONObject().apply {
            put("title", title)
            put("description", description)
            put("deadline", deadline)
        }
        return postJson("/goals", body)
    }

    fun updateGoal(context: Context, goalId: String, title: String? = null, description: String? = null, deadline: Long? = null, status: String? = null): JSONObject? {
        val body = JSONObject().apply {
            if (title != null) put("title", title)
            if (description != null) put("description", description)
            if (deadline != null) put("deadline", deadline)
            if (status != null) put("status", status)
        }
        return putJson("/goals/$goalId", body)
    }

    fun deleteGoal(context: Context, goalId: String): Boolean {
        return delete("/goals/$goalId")
    }

    fun addTask(context: Context, goalId: String, title: String, description: String = "", priority: String = "normal", checkAfterSeconds: Int = 300, repeatIntervalSeconds: Int = 0): JSONObject? {
        val body = JSONObject().apply {
            put("title", title)
            put("description", description)
            put("priority", priority)
            put("check_after_seconds", checkAfterSeconds)
            if (repeatIntervalSeconds > 0) put("repeat_interval_seconds", repeatIntervalSeconds)
        }
        return postJson("/goals/$goalId/tasks", body)
    }

    fun updateTask(context: Context, goalId: String, taskId: String, title: String? = null, description: String? = null, status: String? = null): JSONObject? {
        val body = JSONObject().apply {
            if (title != null) put("title", title)
            if (description != null) put("description", description)
            if (status != null) put("status", status)
        }
        return putJson("/goals/$goalId/tasks/$taskId", body)
    }

    fun deleteTask(context: Context, goalId: String, taskId: String): Boolean {
        return delete("/goals/$goalId/tasks/$taskId")
    }

    // ─── Internal helpers ───

    private fun parseTaskList(arr: JSONArray): List<Task> {
        val result = mutableListOf<Task>()
        for (i in 0 until arr.length()) {
            val t = arr.getJSONObject(i)
            val dependsArr = t.optJSONArray("depends_on")
            val dependsOn = mutableListOf<String>()
            if (dependsArr != null) {
                for (j in 0 until dependsArr.length()) {
                    dependsOn.add(dependsArr.getString(j))
                }
            }
            result.add(Task(
                id = t.getString("id"),
                goalId = t.optString("goal_id"),
                title = t.optString("title"),
                description = t.optString("description"),
                status = t.optString("status", "planned"),
                priority = t.optString("priority", "normal"),
                orderIndex = t.optInt("order_index", 0),
                dependsOn = dependsOn,
                checkAfterSeconds = t.optInt("check_after_seconds", 300),
                repeatIntervalSeconds = t.optInt("repeat_interval_seconds", 0),
                notifiedAt = t.optLong("notified_at", 0),
                checkedAt = t.optLong("checked_at", 0),
                retryCount = t.optInt("retry_count", 0),
                maxRetries = t.optInt("max_retries", 3),
                userResponse = t.optString("user_response", ""),
                createdAt = t.optLong("created_at", 0),
                updatedAt = t.optLong("updated_at", 0)
            ))
        }
        return result
    }
}
