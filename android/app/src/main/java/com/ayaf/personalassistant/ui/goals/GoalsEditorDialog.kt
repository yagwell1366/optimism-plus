package com.ayaf.personalassistant.ui.goals

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import com.ayaf.personalassistant.ui.theme.InkIcon
import com.ayaf.personalassistant.R
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.ayaf.personalassistant.data.goals.TaskStateStore
import com.ayaf.personalassistant.memory.DeviceAssistant
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GoalsEditorDialog(
    context: android.content.Context,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()

    var goals by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var expandedGoalId by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }

    var newGoalTitle by remember { mutableStateOf("") }
    var newGoalDesc by remember { mutableStateOf("") }

    var editingGoalId by remember { mutableStateOf<String?>(null) }
    var editGoalTitle by remember { mutableStateOf("") }
    var editGoalDesc by remember { mutableStateOf("") }

    var newTaskTitle by remember { mutableStateOf("") }
    var newTaskGoalId by remember { mutableStateOf<String?>(null) }

    var editingTaskId by remember { mutableStateOf<String?>(null) }
    var editTaskTitle by remember { mutableStateOf("") }
    var editTaskStatus by remember { mutableStateOf("") }

    fun loadGoals() {
        scope.launch {
            loading = true
            error = null
            try {
                val resp = withContext(Dispatchers.IO) {
                    TaskStateStore.getActiveGoalsJson(context)
                }
                val arr = resp.optJSONArray("goals") ?: JSONArray()
                goals = (0 until arr.length()).map { arr.getJSONObject(it) }
            } catch (e: Exception) {
                error = e.message ?: "Network error"
            }
            loading = false
        }
    }

    fun change(path: String, body: JSONObject, method: String = "PUT") {
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { DeviceAssistant.request(method, path, body.toString()) }
                if (!result.optBoolean("accepted", true)) {
                    error = "The task changed. Reopen Goals to see its latest status."
                    return@launch
                }
                loadGoals()
            } catch (_: Exception) {
                error = "Couldn’t update the plan. Refresh and try again."
            }
        }
    }

    val timeFormat = remember {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault())
    }

    LaunchedEffect(Unit) { loadGoals() }

    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            )
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Goals",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close")
                    }
                }

                if (loading) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                    return@Column
                }

                if (error != null) {
                    Text(
                        error!!,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(16.dp)
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    verticalArrangement = if (goals.isEmpty()) Arrangement.Center else Arrangement.Top
                ) {
                    goals.forEach { goal ->
                        val goalId = goal.optString("id", "")
                        val goalTitle = goal.optString("title", "")
                        val goalDesc = goal.optString("description", "")
                        val taskCount = goal.optInt("task_count", 0)
                        val tasksDone = goal.optInt("tasks_done", 0)
                        val paused = goal.optBoolean("paused")
                        val isExpanded = expandedGoalId == goalId
                        val isEditingGoal = editingGoalId == goalId

                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                if (isEditingGoal) {
                                    OutlinedTextField(
                                        value = editGoalTitle,
                                        onValueChange = { editGoalTitle = it },
                                        label = { Text("Title") },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true,
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    OutlinedTextField(
                                        value = editGoalDesc,
                                        onValueChange = { editGoalDesc = it },
                                        label = { Text("Description") },
                                        modifier = Modifier.fillMaxWidth(),
                                        minLines = 1,
                                        maxLines = 3,
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            scope.launch {
                                                try {
                                                    withContext(Dispatchers.IO) {
                                                        TaskStateStore.updateGoal(
                                                            context, goalId,
                                                            title = editGoalTitle,
                                                            description = editGoalDesc
                                                        )
                                                    }
                                                    editingGoalId = null
                                                    loadGoals()
                                                } catch (e: Exception) {
                                                    error = e.message
                                                }
                                            }
                                        }) { Text("Save") }
                                        TextButton(onClick = { editingGoalId = null }) { Text("Cancel") }
                                    }
                                } else {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                goalTitle,
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            if (goalDesc.isNotBlank()) {
                                                Text(
                                                    goalDesc,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Text(
                                                "$tasksDone/$taskCount tasks done" + if (paused) " · Paused" else "",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        IconButton(onClick = {
                                            expandedGoalId = if (isExpanded) null else goalId
                                        }, modifier = Modifier.size(32.dp)) {
                                            Icon(
                                                if (isExpanded) Icons.Default.KeyboardArrowUp
                                                else Icons.Default.KeyboardArrowDown,
                                                contentDescription = "Expand",
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                        IconButton(onClick = {
                                            editingGoalId = goalId
                                            editGoalTitle = goalTitle
                                            editGoalDesc = goalDesc
                                        }, modifier = Modifier.size(32.dp)) {
                                            Icon(
                                                Icons.Default.Edit,
                                                contentDescription = "Edit",
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                        IconButton(onClick = {
                                            scope.launch {
                                                try {
                                                    withContext(Dispatchers.IO) {
                                                        TaskStateStore.deleteGoal(context, goalId)
                                                    }
                                                    loadGoals()
                                                } catch (e: Exception) {
                                                    error = e.message
                                                }
                                            }
                                        }, modifier = Modifier.size(32.dp)) {
                                            Icon(
                                                Icons.Default.Delete,
                                                contentDescription = "Delete",
                                                modifier = Modifier.size(18.dp),
                                                tint = MaterialTheme.colorScheme.error
                                            )
                                        }
                                    }

                                    if (isExpanded) {
                                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                                        val tasksArr = goal.optJSONArray("tasks") ?: JSONArray()
                                        val deadline = goal.optLong("deadline")
                                        if (deadline > 0) Text(
                                            "Due " + timeFormat.format(Instant.ofEpochMilli(deadline)),
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        TextButton(onClick = {
                                            change("/goals/$goalId/check_ins", JSONObject().put("paused", !paused), "POST")
                                        }) { Text(if (paused) "Resume check-ins" else "Pause check-ins") }
                                        if (tasksArr.length() > 0 && (0 until tasksArr.length()).all {
                                                tasksArr.getJSONObject(it).optString("status") in listOf("confirmed", "skipped")
                                            }) {
                                            TextButton(onClick = {
                                                change("/goals/$goalId", JSONObject().put("status", "completed"))
                                            }) { Text("Finish goal") }
                                        }
                                        for (j in 0 until tasksArr.length()) {
                                            val task = tasksArr.getJSONObject(j)
                                            val taskId = task.optString("id", "")
                                            val taskTitle = task.optString("title", "")
                                            val taskStatus = task.optString("status", "planned")
                                            val isEditingTask = editingTaskId == taskId

                                            if (isEditingTask) {
                                                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                                    OutlinedTextField(
                                                        value = editTaskTitle,
                                                        onValueChange = { editTaskTitle = it },
                                                        label = { Text("Task title") },
                                                        modifier = Modifier.fillMaxWidth(),
                                                        singleLine = true,
                                                        shape = RoundedCornerShape(8.dp)
                                                    )
                                                    Spacer(modifier = Modifier.height(4.dp))
                                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                        FilterChip(
                                                            selected = editTaskStatus == "planned",
                                                            onClick = { editTaskStatus = "planned" },
                                                            label = { Text("Planned") }
                                                        )
                                                        FilterChip(
                                                            selected = editTaskStatus == "confirmed",
                                                            onClick = { editTaskStatus = "confirmed" },
                                                            label = { Text("Done") }
                                                        )
                                                        FilterChip(
                                                            selected = editTaskStatus == "skipped",
                                                            onClick = { editTaskStatus = "skipped" },
                                                            label = { Text("Skip") }
                                                        )
                                                    }
                                                    Spacer(modifier = Modifier.height(8.dp))
                                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                        Button(onClick = {
                                                            scope.launch {
                                                                try {
                                                                    withContext(Dispatchers.IO) {
                                                                        TaskStateStore.updateTask(
                                                                            context, goalId, taskId,
                                                                            title = editTaskTitle,
                                                                            status = editTaskStatus.takeIf { it != taskStatus }
                                                                        ) ?: error("Couldn’t save this task.")
                                                                    }
                                                                    editingTaskId = null
                                                                    loadGoals()
                                                                    expandedGoalId = goalId
                                                                } catch (e: Exception) {
                                                                    error = e.message
                                                                }
                                                            }
                                                        }) { Text("Save") }
                                                        TextButton(onClick = { editingTaskId = null }) { Text("Cancel") }
                                                    }
                                                }
                                            } else {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(vertical = 2.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        taskTitle,
                                                        modifier = Modifier.weight(1f),
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        textDecoration = if (taskStatus == "confirmed")
                                                            TextDecoration.LineThrough else TextDecoration.None,
                                                        color = if (taskStatus == "confirmed")
                                                            MaterialTheme.colorScheme.onSurfaceVariant
                                                        else MaterialTheme.colorScheme.onSurface
                                                    )
                                                    Text(
                                                        when {
                                                            taskStatus == "confirmed" -> "Done"
                                                            taskStatus == "skipped" -> "Skipped"
                                                            taskStatus == "failed" -> "Failed"
                                                            task.optBoolean("blocked") -> "Blocked"
                                                            task.isNull("next_action_at") -> "Waiting"
                                                            taskStatus != "planned" -> "Asked"
                                                            task.optLong("next_action_at") <= System.currentTimeMillis() -> "Ready"
                                                            else -> "Planned"
                                                        },
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                    IconButton(onClick = {
                                                        editingTaskId = taskId
                                                        editTaskTitle = taskTitle
                                                        editTaskStatus = taskStatus
                                                    }, modifier = Modifier.size(28.dp)) {
                                                        Icon(
                                                            Icons.Default.Edit,
                                                            contentDescription = "Edit task",
                                                            modifier = Modifier.size(16.dp)
                                                        )
                                                    }
                                                    IconButton(onClick = {
                                                        scope.launch {
                                                            try {
                                                                withContext(Dispatchers.IO) {
                                                                    if (!TaskStateStore.deleteTask(context, goalId, taskId)) {
                                                                        error("This step may be required by another task. Remove the link first.")
                                                                    }
                                                                }
                                                                loadGoals()
                                                                expandedGoalId = goalId
                                                            } catch (e: Exception) {
                                                                error = e.message
                                                            }
                                                        }
                                                    }, modifier = Modifier.size(28.dp)) {
                                                        Icon(
                                                            Icons.Default.Delete,
                                                            contentDescription = "Delete task",
                                                            modifier = Modifier.size(16.dp),
                                                            tint = MaterialTheme.colorScheme.error
                                                        )
                                                    }
                                                }
                                                if (taskStatus in listOf("planned", "notified", "checking") && !task.optBoolean("blocked")) {
                                                    val next = task.optLong("next_action_at")
                                                    fun act(action: String) {
                                                        val body = JSONObject().put("action", action).put("revision", task.getLong("updated_at"))
                                                        change("/goals/$goalId/tasks/$taskId/action", body, "POST")
                                                    }
                                                    val unlocks = task.optInt("unlocks")
                                                    if (unlocks > 0) Text(
                                                        if (unlocks == 1) "Unlocks 1 step" else "Unlocks $unlocks steps",
                                                        style = MaterialTheme.typography.labelSmall
                                                    )
                                                    if (next > System.currentTimeMillis()) {
                                                        Text("Eligible " + timeFormat.format(Instant.ofEpochMilli(next)),
                                                            style = MaterialTheme.typography.labelSmall)
                                                    }
                                                    Row {
                                                        TextButton(onClick = {
                                                            act("confirmed")
                                                        }) { Text("Done") }
                                                        TextButton(onClick = {
                                                            act("snooze")
                                                        }) { Text("Remind in 15 min") }
                                                    }
                                                }
                                            }
                                        }

                                        if (tasksArr.length() == 0) {
                                            Text(
                                                "No tasks yet.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(vertical = 8.dp)
                                            )
                                        }

                                        Spacer(modifier = Modifier.height(8.dp))
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            OutlinedTextField(
                                                value = if (newTaskGoalId == goalId) newTaskTitle else "",
                                                onValueChange = {
                                                    newTaskGoalId = goalId
                                                    newTaskTitle = it
                                                },
                                                label = { Text("New task") },
                                                modifier = Modifier.weight(1f),
                                                singleLine = true,
                                                shape = RoundedCornerShape(8.dp)
                                            )
                                            IconButton(onClick = {
                                                if (newTaskTitle.isNotBlank() && newTaskGoalId == goalId) {
                                                    scope.launch {
                                                        try {
                                                            withContext(Dispatchers.IO) {
                                                                TaskStateStore.addTask(
                                                                    context, goalId, newTaskTitle
                                                                )
                                                            }
                                                            newTaskTitle = ""
                                                            newTaskGoalId = null
                                                            loadGoals()
                                                            expandedGoalId = goalId
                                                        } catch (e: Exception) {
                                                            error = e.message
                                                        }
                                                    }
                                                }
                                            }) {
                                                Icon(Icons.Default.Add, contentDescription = "Add task")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (goals.isEmpty() && error == null) {
                        InkIcon(
                            R.drawable.ic_summit,
                            Modifier.align(Alignment.CenterHorizontally).size(48.dp)
                        )
                        Text(
                            "No goals yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 12.dp)
                        )
                    }
                }

                HorizontalDivider()

                Column(modifier = Modifier.padding(16.dp)) {
                    OutlinedTextField(
                        value = newGoalTitle,
                        onValueChange = { newGoalTitle = it },
                        label = { Text("Goal title") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(8.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = newGoalDesc,
                        onValueChange = { newGoalDesc = it },
                        label = { Text("Description (optional)") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 1,
                        maxLines = 3,
                        shape = RoundedCornerShape(8.dp)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = {
                            if (newGoalTitle.isBlank()) return@Button
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        TaskStateStore.createGoal(context, newGoalTitle, newGoalDesc)
                                    }
                                    newGoalTitle = ""
                                    newGoalDesc = ""
                                    loadGoals()
                                } catch (e: Exception) {
                                    error = e.message
                                }
                            }
                        },
                        enabled = newGoalTitle.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Add Goal")
                    }
                }
            }
        }
    }
}
