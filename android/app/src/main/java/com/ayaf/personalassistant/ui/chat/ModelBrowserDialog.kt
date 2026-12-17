package com.ayaf.personalassistant.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ayaf.personalassistant.network.AssistantClient
import com.ayaf.personalassistant.network.ChatProvider
import com.ayaf.personalassistant.network.ProviderKey
import com.ayaf.personalassistant.network.ProviderModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

object PinnedModels {
    private const val KEY = "pinned_models"

    fun get(context: android.content.Context, provider: ChatProvider): List<String> {
        val prefs = context.getSharedPreferences("app_settings", android.content.Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY + provider.id, "") ?: ""
        return if (raw.isBlank()) emptyList() else raw.split(",").filter { it.isNotBlank() }
    }

    fun toggle(context: android.content.Context, provider: ChatProvider, modelId: String): List<String> {
        val current = get(context, provider).toMutableList()
        if (modelId in current) current.remove(modelId) else current.add(modelId)
        context.getSharedPreferences("app_settings", android.content.Context.MODE_PRIVATE)
            .edit().putString(KEY + provider.id, current.joinToString(",")).apply()
        return current
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelBrowserDialog(
    context: android.content.Context,
    key: ProviderKey,
    currentModel: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    kind: String = "chat",
    title: String = "Select Model"
) {
    var models by remember { mutableStateOf<List<ProviderModel>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var searchQuery by remember { mutableStateOf("") }
    var pinned by remember { mutableStateOf(PinnedModels.get(context, key.provider)) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(key, kind) {
        scope.launch(Dispatchers.IO) {
            models = AssistantClient.getProviderModels(key, kind)
            isLoading = false
        }
    }

    val filteredModels = remember(models, searchQuery) {
        if (searchQuery.isBlank()) models
        else models.filter {
            it.id.contains(searchQuery, ignoreCase = true) ||
                it.name.contains(searchQuery, ignoreCase = true)
        }
    }

    val pinnedModels = remember(filteredModels, pinned, kind) {
        if (kind == "chat") filteredModels.filter { it.id in pinned } else emptyList()
    }
    val unpinnedModels = remember(filteredModels, pinned, kind) {
        if (kind == "chat") filteredModels.filter { it.id !in pinned } else filteredModels
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("Search models...") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))

                if (isLoading) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (filteredModels.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (searchQuery.isNotBlank()) "No models found"
                            else "Check your provider endpoint, key, and connection.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 350.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        if (pinnedModels.isNotEmpty()) {
                            item {
                                Text(
                                    "Pinned",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                )
                            }
                            items(pinnedModels) { model ->
                                ModelRow(
                                    model = model,
                                    isCurrent = model.id == currentModel,
                                    isPinned = true,
                                    showPin = true,
                                    showVision = kind == "chat",
                                    onSelect = { onSelect(model.id) },
                                    onTogglePin = {
                                        pinned = PinnedModels.toggle(context, key.provider, model.id)
                                    }
                                )
                            }
                            item {
                                HorizontalDivider(
                                    modifier = Modifier.padding(vertical = 4.dp, horizontal = 12.dp)
                                )
                            }
                        }
                        items(unpinnedModels) { model ->
                            ModelRow(
                                model = model,
                                isCurrent = model.id == currentModel,
                                isPinned = false,
                                showPin = kind == "chat",
                                showVision = kind == "chat",
                                onSelect = { onSelect(model.id) },
                                onTogglePin = {
                                    pinned = PinnedModels.toggle(context, key.provider, model.id)
                                }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        },
        containerColor = MaterialTheme.colorScheme.surface
    )
}

@Composable
fun ModelRow(
    model: ProviderModel,
    isCurrent: Boolean,
    isPinned: Boolean,
    showPin: Boolean = true,
    showVision: Boolean = true,
    onSelect: () -> Unit,
    onTogglePin: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable { onSelect() }
            .padding(vertical = 10.dp, horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(
            selected = isCurrent,
            onClick = onSelect,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = model.name,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = model.id,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (showVision) {
            val badges = buildList {
                if (model.reasoning?.supported == true) add("Reasoning")
                if (model.supportsImages) add("Vision")
            }
            if (badges.isNotEmpty()) {
                Text(
                    badges.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
        if (showPin) {
            IconButton(
                onClick = onTogglePin,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    Icons.Default.Star,
                    contentDescription = if (isPinned) "Unpin" else "Pin",
                    tint = if (isPinned) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
