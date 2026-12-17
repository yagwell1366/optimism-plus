package com.ayaf.personalassistant.ui.persona

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ayaf.personalassistant.persona.IdentityStore

@Composable
fun IdentityEditorDialog(context: Context, onDismiss: () -> Unit) {
    var draft by rememberSaveable { mutableStateOf(IdentityStore.get(context)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Assistant identity") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Describe how you want your assistant to talk, plan and check in. " +
                        "Your model receives these instructions with each chat.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text("Personal instructions") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 5,
                    maxLines = 12
                )
                TextButton(
                    onClick = { draft = IdentityStore.defaultIdentity },
                    enabled = draft != IdentityStore.defaultIdentity
                ) { Text("Restore default") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            Button(
                enabled = draft.isNotBlank(),
                onClick = {
                    IdentityStore.save(context, draft)
                    onDismiss()
                }
            ) { Text("Save") }
        }
    )
}
