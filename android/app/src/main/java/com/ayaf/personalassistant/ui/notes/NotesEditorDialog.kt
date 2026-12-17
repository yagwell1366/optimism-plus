package com.ayaf.personalassistant.ui.notes

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import com.ayaf.personalassistant.ui.theme.InkIcon
import com.ayaf.personalassistant.R
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.ayaf.personalassistant.network.AssistantClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotesEditorDialog(
    context: android.content.Context,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()

    var notes by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var newContent by remember { mutableStateOf("") }
    var newExpiry by remember { mutableStateOf("") }
    var editingId by remember { mutableStateOf<String?>(null) }
    var editContent by remember { mutableStateOf("") }
    var editExpiry by remember { mutableStateOf("") }

    fun loadNotes() {
        scope.launch {
            loading = true
            error = null
            try {
                val resp = withContext(Dispatchers.IO) {
                    AssistantClient.listNotes()
                }
                if (resp.optBoolean("success")) {
                    val arr = resp.optJSONArray("notes") ?: JSONArray()
                    notes = (0 until arr.length()).map { arr.getJSONObject(it) }
                } else {
                    error = resp.optString("error", "Failed to load notes")
                }
            } catch (e: Exception) {
                error = e.message ?: "Failed to load notes"
            }
            loading = false
        }
    }

    LaunchedEffect(Unit) { loadNotes() }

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
                        "Notes",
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
                    verticalArrangement = if (notes.isEmpty()) Arrangement.Center else Arrangement.Top
                ) {
                    notes.forEach { note ->
                        val noteId = note.optString("id", "")
                        val isEditing = editingId == noteId
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant
                            )
                        ) {
                            if (isEditing) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    OutlinedTextField(
                                        value = editContent,
                                        onValueChange = { editContent = it },
                                        label = { Text("Content") },
                                        modifier = Modifier.fillMaxWidth(),
                                        minLines = 2,
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    OutlinedTextField(
                                        value = editExpiry,
                                        onValueChange = { editExpiry = it },
                                        label = { Text("Expires in (e.g. 2 hours)") },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true,
                                        shape = RoundedCornerShape(8.dp)
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Button(
                                            onClick = {
                                                scope.launch {
                                                    try {
                                                        withContext(Dispatchers.IO) {
                                                            AssistantClient.updateNote(
                                                                noteId, editContent, editExpiry
                                                            )
                                                        }
                                                        editingId = null
                                                        loadNotes()
                                                    } catch (e: Exception) {
                                                        error = e.message
                                                    }
                                                }
                                            }
                                        ) { Text("Save") }
                                        TextButton(
                                            onClick = { editingId = null }
                                        ) { Text("Cancel") }
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            note.optString("content", ""),
                                            style = MaterialTheme.typography.bodyMedium
                                        )
                                        val expiresAt = note.optLong("expires_at", 0)
                                        if (expiresAt > 0) {
                                            val diff = expiresAt - System.currentTimeMillis()
                                            val expiryStr = when {
                                                diff < 3_600_000 -> "expires in ${diff / 60_000}min"
                                                diff < 86_400_000 -> "expires in ${diff / 3_600_000}h"
                                                else -> "expires in ${diff / 86_400_000}d"
                                            }
                                            Text(
                                                expiryStr,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    IconButton(
                                        onClick = {
                                            editingId = noteId
                                            editContent = note.optString("content", "")
                                            editExpiry = ""
                                        },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Refresh,
                                            contentDescription = "Edit",
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            scope.launch {
                                                try {
                                                    withContext(Dispatchers.IO) {
                                                        AssistantClient.removeNote(noteId)
                                                    }
                                                    loadNotes()
                                                } catch (e: Exception) {
                                                    error = e.message
                                                }
                                            }
                                        },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = "Delete",
                                            modifier = Modifier.size(18.dp),
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (notes.isEmpty() && error == null) {
                        InkIcon(
                            R.drawable.ic_journal,
                            Modifier.align(Alignment.CenterHorizontally).size(48.dp)
                        )
                        Text(
                            "No notes yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.CenterHorizontally).padding(vertical = 12.dp)
                        )
                    }
                }

                HorizontalDivider()

                Column(modifier = Modifier.padding(16.dp)) {
                    OutlinedTextField(
                        value = newContent,
                        onValueChange = { newContent = it },
                        label = { Text("New note") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                        shape = RoundedCornerShape(8.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = newExpiry,
                        onValueChange = { newExpiry = it },
                        label = { Text("Expires in (e.g. 2 hours, 1 day) — optional") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(8.dp)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = {
                            if (newContent.isBlank()) return@Button
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) {
                                        AssistantClient.addNote(newContent, newExpiry)
                                    }
                                    newContent = ""
                                    newExpiry = ""
                                    loadNotes()
                                } catch (e: Exception) {
                                    error = e.message
                                }
                            }
                        },
                        enabled = newContent.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Add Note")
                    }
                }
            }
        }
    }
}
