package com.ayaf.personalassistant.ui.chat

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import com.ayaf.personalassistant.ui.theme.LocalDarkMode
import com.ayaf.personalassistant.ui.theme.applyPaperBars
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ayaf.personalassistant.ui.theme.paper
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ayaf.personalassistant.memory.DeviceAssistant
import com.ayaf.personalassistant.network.AssistantClient
import com.ayaf.personalassistant.network.ChatProvider
import com.ayaf.personalassistant.network.EmbedderConfig
import com.ayaf.personalassistant.network.ProactiveConfig
import com.ayaf.personalassistant.network.ProviderKey
import com.ayaf.personalassistant.network.ProviderModel
import com.ayaf.personalassistant.network.ReasoningConfig
import com.ayaf.personalassistant.network.TranscriptionSettings
import com.ayaf.personalassistant.network.VoiceConfig
import com.ayaf.personalassistant.network.isLoopbackBase
import com.ayaf.personalassistant.network.isValidEndpointBase
import com.ayaf.personalassistant.ui.goals.GoalsEditorDialog
import com.ayaf.personalassistant.ui.notes.NotesEditorDialog
import com.ayaf.personalassistant.ui.persona.IdentityEditorDialog
import com.ayaf.personalassistant.voice.audio.DeepgramTTS
import com.ayaf.personalassistant.voice.audio.LocalSpeech
import com.ayaf.personalassistant.voice.audio.OfflineAsrModelManager
import com.ayaf.personalassistant.voice.audio.WakeDetector
import com.ayaf.personalassistant.voice.wake.WakeWordService
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal enum class SettingsPage(val title: String) {
    HOME("AI Settings"), MEMORY("Memory"), MODEL("Model"), VOICE("Voice"),
    WAKE("Wake phrase"), IDENTITY("Assistant identity"), NOTES("Notes"), GOALS("Goals")
}

@Composable
internal fun AiSettings(
    prefs: SharedPreferences,
    initialPage: SettingsPage,
    onDismiss: () -> Unit,
    onModelSaved: () -> Unit,
    onMemorySaved: () -> Unit
) {
    val context = LocalContext.current
    var page by remember { mutableStateOf(initialPage) }
    val home = { page = SettingsPage.HOME }
    val back = { if (page == initialPage) onDismiss() else home() }
    when (page) {
        SettingsPage.IDENTITY -> return IdentityEditorDialog(context = context, onDismiss = home)
        SettingsPage.NOTES -> return NotesEditorDialog(context = context, onDismiss = home)
        SettingsPage.GOALS -> return GoalsEditorDialog(context = context, onDismiss = home)
        else -> Unit
    }

    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val dark = LocalDarkMode.current
        val colors = MaterialTheme.colorScheme
        if (window != null) SideEffect {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.applyPaperBars(dark, colors)
        }
        Surface(Modifier.fillMaxSize(), color = colors.background, contentColor = colors.onBackground) {
            Column(Modifier.paper().safeDrawingPadding().imePadding().widthIn(max = 580.dp)) {
                Row(Modifier.fillMaxWidth().paper(MaterialTheme.colorScheme.primaryContainer).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = back) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                    Text(page.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                }
                key(page) {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                            .padding(horizontal = 22.dp)
                            .padding(top = if (page == SettingsPage.HOME) 0.dp else 16.dp, bottom = 32.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        when (page) {
                            SettingsPage.HOME -> Overview(prefs) { page = it }
                            SettingsPage.MEMORY -> MemorySettings(prefs) { onMemorySaved(); home() }
                            SettingsPage.MODEL -> ModelSettings(prefs) { onModelSaved(); back() }
                            SettingsPage.VOICE -> VoiceSettings(prefs, home)
                            SettingsPage.WAKE -> WakeSettings(prefs, home)
                            else -> Unit
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Overview(prefs: SharedPreferences, open: (SettingsPage) -> Unit) {
    val provider = ChatProvider.active(prefs)
    val model = if (!provider.credentials(prefs).isConfigured()) {
        "Choose a model"
    } else {
        provider.model(prefs).substringAfterLast('/')
    }
    val ctx = LocalContext.current
    val memory = EmbedderConfig.summary(prefs)
    val selectedLocalModel = OfflineAsrModelManager.Model.fromId(VoiceConfig.localEngine(prefs))
    val activeLocalLabel = selectedLocalModel
        ?.takeIf { OfflineAsrModelManager.isInstalled(ctx, it) }
        ?.shortName
    val voice = VoiceConfig.summary(prefs, activeLocalLabel)
    val wake = if (prefs.getBoolean("wake_word_enabled", false)) {
        prefs.getString("wake_phrase", null) ?: WakeDetector.DEFAULT
    } else "Off"

    Group("Assistant") {
        Entry(SettingsPage.MODEL, Icons.Outlined.AutoAwesome, model, open)
        Entry(SettingsPage.MEMORY, Icons.Outlined.Storage, memory, open)
    }
    Group("Personalization") {
        Entry(SettingsPage.IDENTITY, Icons.Outlined.PersonOutline, "", open)
        Entry(SettingsPage.VOICE, Icons.Outlined.GraphicEq, voice, open)
        Entry(SettingsPage.WAKE, Icons.Outlined.MicNone, wake, open)
    }
    Group("Workspace") {
        Entry(SettingsPage.NOTES, Icons.Outlined.Description, "", open)
        Entry(SettingsPage.GOALS, Icons.Outlined.Flag, "", open)
    }
}

@Composable
private fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Text(title.uppercase(), Modifier.padding(start = 3.dp, top = 12.dp), style = MaterialTheme.typography.labelSmall, letterSpacing = 1.8.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.secondaryContainer) { Column(Modifier.paper(MaterialTheme.colorScheme.secondaryContainer), content = content) }
}

@Composable
private fun Entry(page: SettingsPage, icon: ImageVector, detail: String, open: (SettingsPage) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { open(page) }.heightIn(min = 60.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.onSurface)
        Text(page.title, style = MaterialTheme.typography.titleSmall)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Field(
    label: String,
    value: String,
    secret: Boolean = false,
    placeholder: String? = null,
    change: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = change,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = placeholder?.let { { Text(it) } },
        shape = RoundedCornerShape(14.dp),
        singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None
    )
}

@Composable
private fun Hint(text: String, error: Boolean = false) {
    Text(text, style = MaterialTheme.typography.bodyMedium,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Save(enabled: Boolean = true, action: () -> Unit) {
    Button(onClick = action, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
        shape = RoundedCornerShape(15.dp)) { Text("Save") }
}

@Composable
private fun MemorySettings(prefs: SharedPreferences, saved: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var embedMode by remember { mutableStateOf(EmbedderConfig.mode(prefs)) }
    val embedModels = remember {
        mutableStateMapOf(
            EmbedderConfig.MODE_OPENROUTER to EmbedderConfig.model(prefs, EmbedderConfig.MODE_OPENROUTER),
            EmbedderConfig.MODE_OPENAI to EmbedderConfig.model(prefs, EmbedderConfig.MODE_OPENAI),
        )
    }
    val embedKeys = remember {
        mutableStateMapOf(
            EmbedderConfig.MODE_OPENROUTER to EmbedderConfig.rawKey(prefs, EmbedderConfig.MODE_OPENROUTER),
            EmbedderConfig.MODE_OPENAI to EmbedderConfig.rawKey(prefs, EmbedderConfig.MODE_OPENAI),
        )
    }
    val embedBases = remember {
        mutableStateMapOf(
            EmbedderConfig.MODE_OPENROUTER to EmbedderConfig.rawBase(prefs, EmbedderConfig.MODE_OPENROUTER),
            EmbedderConfig.MODE_OPENAI to EmbedderConfig.rawBase(prefs, EmbedderConfig.MODE_OPENAI),
        )
    }
    var browseEmbedModels by remember { mutableStateOf(false) }

    var livingProfile by remember { mutableStateOf(prefs.getBoolean("memory_living_profile", true)) }
    var proactive by remember { mutableStateOf(prefs.getBoolean("memory_proactive", true)) }
    var quietNights by remember { mutableStateOf(prefs.getBoolean("quiet_nights", true)) }
    var useCustomProactive by remember { mutableStateOf(ProactiveConfig.useCustom(prefs)) }
    var proactiveProvider by remember { mutableStateOf(ProactiveConfig.customProvider(prefs)) }
    val proactiveModels = remember {
        mutableStateMapOf(*ChatProvider.entries.map { it to ProactiveConfig.customModel(prefs, it) }.toTypedArray())
    }
    val proactiveKeys = remember {
        mutableStateMapOf(*ChatProvider.entries.map { it to ProactiveConfig.customKey(prefs, it) }.toTypedArray())
    }
    val proactiveBases = remember {
        mutableStateMapOf(*ChatProvider.entries.map { it to ProactiveConfig.customBase(prefs, it) }.toTypedArray())
    }
    var browseProactiveModels by remember { mutableStateOf(false) }
    var maintenance by remember { mutableStateOf(prefs.getBoolean("memory_maintenance", false)) }

    var busy by remember { mutableStateOf(false) }
    var actionStatus by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf("") }

    fun refreshStatus() {
        scope.launch {
            val info = withContext(Dispatchers.IO) { runCatching { DeviceAssistant.status() }.getOrNull() }
            detail = when {
                info == null -> "Couldn’t open local memory."
                else -> buildString {
                    val count = info.optInt("count", 0)
                    val indexed = info.optInt("indexed", 0)
                    val indexing = info.optBoolean("indexing", false)
                    val err = info.optString("error", "")
                    append("$count saved memories")
                    if (info.optBoolean("semantic", false)) {
                        append(if (indexing) " · indexing…" else " · $indexed indexed")
                    } else {
                        append(" · keyword search")
                    }
                    if (info.optBoolean("has_profile", false)) {
                        append(" · profile ready")
                    }
                    if (err.isNotBlank()) {
                        append("\nLast embedder error: $err")
                    }
                }
            }
        }
    }

    LaunchedEffect(Unit) { refreshStatus() }

    if (detail.isNotEmpty()) Hint(detail)

    // ─── Embedder selection ───
    val embedOptions = listOf(
        EmbedderConfig.MODE_OFF,
        EmbedderConfig.MODE_LOCAL,
        EmbedderConfig.MODE_OPENROUTER,
        EmbedderConfig.MODE_OPENAI,
    )
    Choice("Embedder", embedMode, embedOptions, {
        when (it) {
            EmbedderConfig.MODE_OFF -> "Off (Keyword only)"
            EmbedderConfig.MODE_LOCAL -> "On device (Potion 4M)"
            EmbedderConfig.MODE_OPENROUTER -> "OpenRouter"
            else -> "OpenAI compatible"
        }
    }) {
        embedMode = it
        error = ""
    }

    val isRemoteEmbed = embedMode == EmbedderConfig.MODE_OPENROUTER || embedMode == EmbedderConfig.MODE_OPENAI
    val embedProvider = if (embedMode == EmbedderConfig.MODE_OPENROUTER) ChatProvider.OPENROUTER else ChatProvider.OPENAI
    val embedBaseInput = if (isRemoteEmbed) embedBases.getValue(embedMode).trim().trimEnd('/') else ""
    val embedBaseEffective = embedBaseInput.ifBlank { embedProvider.root(prefs) }
    val embedKeyInput = if (isRemoteEmbed) embedKeys.getValue(embedMode).trim() else ""
    val embedKeyEffective = embedKeyInput.ifBlank { embedProvider.credentials(prefs).value }
    val embedModelInput = if (isRemoteEmbed) embedModels.getValue(embedMode).trim() else ""
    val embedProviderKey = ProviderKey(embedProvider, embedKeyEffective, embedBaseEffective)
    val embedBaseValid = !isRemoteEmbed || isValidEndpointBase(embedBaseInput)
    val embedValid = !isRemoteEmbed || (embedBaseValid && embedModelInput.isNotBlank() && embedProviderKey.isConfigured())

    when (embedMode) {
        EmbedderConfig.MODE_OFF -> Hint("Indexed keyword, tag, and section search runs offline with no embedding model.")
        EmbedderConfig.MODE_LOCAL -> Hint("Uses a compact 4 MB English model on this phone. Existing memories index in the background.")
        else -> {
            Hint("Uses ${embedProvider.label} /embeddings. Existing memories re-index in the background; keyword search remains active if offline.")
            var customEmbedBase by remember(embedMode) { mutableStateOf(embedBaseInput.isNotEmpty()) }
            if (customEmbedBase) {
                Field("Embedder API base URL", embedBases.getValue(embedMode), placeholder = embedProvider.effectiveBase(prefs)) {
                    embedBases[embedMode] = it
                }
                if (!embedBaseValid) Hint("Enter an HTTPS API root (or http://localhost / 127.0.0.1).", true)
            } else {
                TextButton(onClick = { customEmbedBase = true }) { Text("Use a custom embedder endpoint") }
            }
            val savedKeyHint = if (embedProvider.credentials(prefs).isNotBlank()) {
                "Leave blank to use saved ${embedProvider.label} key"
            } else {
                "Required unless using localhost"
            }
            Field("Embedder API key (optional)", embedKeys.getValue(embedMode), secret = true, placeholder = savedKeyHint) {
                embedKeys[embedMode] = it
            }
            Field("Embedding model ID", embedModels.getValue(embedMode)) { embedModels[embedMode] = it }
            OutlinedButton(
                onClick = { browseEmbedModels = true },
                enabled = embedBaseValid && embedProviderKey.isConfigured(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Browse embedding models")
            }
            if (!embedProviderKey.isConfigured()) {
                Hint("Add a ${embedProvider.label} API key above or in Model settings.", true)
            }
        }
    }

    HorizontalDivider(Modifier.padding(vertical = 4.dp))

    // ─── Living user profile ───
    Toggle("Living user profile", livingProfile) { livingProfile = it }
    Hint(
        if (livingProfile) "Summarizes saved memories into a cohesive profile using your model after memory updates. Falls back to recent facts offline."
        else "Uses a compact list of recent facts without calling your model to write a profile."
    )

    val activeDefaultProvider = ChatProvider.active(prefs)
    val activeDefaultModel = activeDefaultProvider.model(prefs)
    val (resolvedProactiveKey, resolvedProactiveModel) = ProactiveConfig.resolve(prefs)
    if (livingProfile && resolvedProactiveKey.isConfigured()) {
        OutlinedButton(
            enabled = !busy,
            onClick = {
                busy = true
                error = ""
                actionStatus = "Refreshing profile..."
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching { DeviceAssistant.regenerateProfile(resolvedProactiveKey, resolvedProactiveModel) }.getOrNull()
                    }
                    actionStatus = if (result != null && result.optString("profile").isNotBlank()) {
                        "Profile updated."
                    } else {
                        "No memories to summarize yet, or model unavailable."
                    }
                    busy = false
                    refreshStatus()
                }
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Refresh profile now")
        }
    }

    HorizontalDivider(Modifier.padding(vertical = 4.dp))

    // ─── Proactive check-ins & model selection ───
    Toggle("Proactive check-ins", proactive) { proactive = it }
    Hint("Runs local goal reminders and periodic heartbeats via Android scheduling. Check-ins can use your AI provider in the background.")

    val proactiveBaseInput = proactiveBases.getValue(proactiveProvider).trim().trimEnd('/')
    val proactiveBaseEffective = proactiveBaseInput.ifBlank { proactiveProvider.root(prefs) }
    val proactiveKeyInput = proactiveKeys.getValue(proactiveProvider).trim()
    val proactiveKeyEffective = proactiveKeyInput.ifBlank { proactiveProvider.credentials(prefs).value }
    val proactiveModelInput = proactiveModels.getValue(proactiveProvider).trim()
    val proactiveProviderKey = ProviderKey(proactiveProvider, proactiveKeyEffective, proactiveBaseEffective)
    val proactiveBaseValid = !useCustomProactive || isValidEndpointBase(proactiveBaseInput)
    val proactiveValid = !proactive || !useCustomProactive || (
        proactiveBaseValid && proactiveModelInput.isNotBlank() && proactiveProviderKey.isConfigured()
    )

    if (proactive) {
        Toggle("Quiet from 11 pm to 7 am", quietNights) { quietNights = it }
        Hint("Reminders set for a specific time still come through.")
        Choice(
            "Proactive model",
            if (useCustomProactive) "custom" else "default",
            listOf("default", "custom"),
            { if (it == "default") "Default model" else "Custom model" }
        ) {
            useCustomProactive = it == "custom"
            error = ""
        }
        if (!useCustomProactive) {
            Hint("Uses your selected default model ($activeDefaultModel).")
        } else {
            Choice(
                "Proactive provider",
                proactiveProvider.id,
                ChatProvider.entries.map { it.id },
                { ChatProvider.byId(it).label }
            ) { id -> proactiveProvider = ChatProvider.byId(id) }

            var customProactiveBase by remember(proactiveProvider) { mutableStateOf(proactiveBaseInput.isNotEmpty()) }
            if (customProactiveBase) {
                Field("Proactive API base URL", proactiveBases.getValue(proactiveProvider), placeholder = proactiveProvider.effectiveBase(prefs)) {
                    proactiveBases[proactiveProvider] = it
                }
                if (!proactiveBaseValid) Hint("Enter an HTTPS API root (or http://localhost / 127.0.0.1).", true)
            } else {
                TextButton(onClick = { customProactiveBase = true }) { Text("Use a custom proactive endpoint") }
            }
            val proactiveKeyHint = if (proactiveProvider.credentials(prefs).isNotBlank()) {
                "Leave blank to use saved ${proactiveProvider.label} key"
            } else {
                "Required unless using localhost"
            }
            Field("Proactive API key (optional)", proactiveKeys.getValue(proactiveProvider), secret = true, placeholder = proactiveKeyHint) {
                proactiveKeys[proactiveProvider] = it
            }
            Field("Proactive model ID", proactiveModels.getValue(proactiveProvider)) {
                proactiveModels[proactiveProvider] = it
            }
            OutlinedButton(
                onClick = { browseProactiveModels = true },
                enabled = proactiveBaseValid && proactiveProviderKey.isConfigured(),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Browse all models")
            }
            if (!proactiveProviderKey.isConfigured()) {
                Hint("Add a ${proactiveProvider.label} API key above or in Model settings.", true)
            }
        }

        Toggle("Daily memory cleanup", maintenance) { maintenance = it }
        if (maintenance) {
            Hint("Summarizes past daily logs, older episodes, and older health notes using your proactive model. Replaces originals; details can be lost.")
        }
        if (resolvedProactiveKey.isConfigured()) {
            OutlinedButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    error = ""
                    actionStatus = "Running memory cleanup..."
                    scope.launch {
                        val report = withContext(Dispatchers.IO) {
                            runCatching { DeviceAssistant.maintain(resolvedProactiveKey, resolvedProactiveModel) }.getOrNull()
                        }
                        if (report != null) {
                            val stats = report.optJSONObject("stats")
                            val promoted = stats?.optInt("daily_log_promoted", 0) ?: 0
                            val episodes = stats?.optInt("episodes_compressed", 0) ?: 0
                            val health = stats?.optInt("health_compressed", 0) ?: 0
                            val stale = stats?.optInt("stale_flagged", 0) ?: 0
                            actionStatus = "Cleanup finished: $promoted daily promoted, $episodes episodes compressed, $health health compressed, $stale flagged stale."
                        } else {
                            error = "Cleanup failed. Check your model settings and connection."
                            actionStatus = ""
                        }
                        busy = false
                        refreshStatus()
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Run cleanup now")
            }
        }
    }

    if (actionStatus.isNotEmpty()) Hint(actionStatus)
    if (error.isNotEmpty()) Hint(error, true)

    Save(!busy && embedValid && proactiveValid) {
        busy = true
        error = ""
        val embedConfigJson = JSONObject().put("mode", embedMode).apply {
            if (isRemoteEmbed) {
                put("base_url", embedBaseEffective.ifBlank { embedProvider.defaultBase })
                put("api_key", embedKeyEffective)
                put("model", embedModelInput)
            }
        }
        scope.launch {
            val info = withContext(Dispatchers.IO) {
                runCatching { DeviceAssistant.configure(embedConfigJson, livingProfile) }.getOrNull()
            }
            if (info == null) {
                error = "Couldn’t apply embedder settings. Check your endpoint, key, and model."
                busy = false
                return@launch
            }
            prefs.edit()
                .putString("embedder_mode", embedMode)
                .putBoolean("memory_embeddings", embedMode != EmbedderConfig.MODE_OFF)
                .apply {
                    if (isRemoteEmbed) {
                        putString("embedder_${embedMode}_model", embedModelInput)
                        putString("embedder_${embedMode}_key", embedKeyInput)
                        putString("embedder_${embedMode}_base", embedBaseInput)
                    }
                }
                .putBoolean("memory_living_profile", livingProfile)
                .putBoolean("memory_proactive", proactive)
                .putBoolean("quiet_nights", quietNights)
                .putBoolean("proactive_custom_model", proactive && useCustomProactive)
                .putString("proactive_provider", proactiveProvider.id)
                .putString("proactive_${proactiveProvider.id}_model", proactiveModelInput)
                .putString("proactive_${proactiveProvider.id}_key", proactiveKeyInput)
                .putString("proactive_${proactiveProvider.id}_base", proactiveBaseInput)
                .putBoolean("memory_maintenance", proactive && maintenance)
                .apply()
            saved()
        }
    }

    if (browseEmbedModels && isRemoteEmbed) {
        ModelBrowserDialog(
            context = context,
            key = embedProviderKey,
            currentModel = embedModelInput,
            kind = "embedding",
            title = "Select Embedding Model",
            onSelect = { embedModels[embedMode] = it; browseEmbedModels = false },
            onDismiss = { browseEmbedModels = false }
        )
    }

    if (browseProactiveModels) {
        ModelBrowserDialog(
            context = context,
            key = proactiveProviderKey,
            currentModel = proactiveModelInput,
            kind = "chat",
            title = "Select Proactive Model",
            onSelect = { proactiveModels[proactiveProvider] = it; browseProactiveModels = false },
            onDismiss = { browseProactiveModels = false }
        )
    }
}

@Composable
private fun Choice(label: String, value: String, options: List<String>, name: (String) -> String, select: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Surface(onClick = { expanded = true }, shape = RoundedCornerShape(14.dp)) {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f))
                Text(name(value), color = MaterialTheme.colorScheme.primary)
                Icon(Icons.Outlined.KeyboardArrowDown, null)
            }
        }
        DropdownMenu(expanded, { expanded = false }) {
            options.forEach { id ->
                DropdownMenuItem(text = { Text(name(id)) }, onClick = { select(id); expanded = false })
            }
        }
    }
}

@Composable
private fun ModelSettings(prefs: SharedPreferences, saved: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf(ChatProvider.active(prefs)) }
    val keys = remember { mutableStateMapOf(*ChatProvider.entries.map { it to it.credentials(prefs).value }.toTypedArray()) }
    val models = remember { mutableStateMapOf(*ChatProvider.entries.map { it to it.model(prefs) }.toTypedArray()) }
    val roots = remember { mutableStateMapOf(*ChatProvider.entries.map { it to it.root(prefs) }.toTypedArray()) }
    val base = roots.getValue(provider).trim().trimEnd('/')
    val validBase = isValidEndpointBase(base)
    val model = models.getValue(provider)
    val key = keys.getValue(provider)
    val providerKey = ProviderKey(provider, key.trim(), base)
    var browse by remember { mutableStateOf(false) }
    var effort by remember { mutableStateOf(ReasoningConfig.saved(prefs)) }
    var catalogModels by remember { mutableStateOf<List<ProviderModel>>(emptyList()) }
    var loadingCatalog by remember { mutableStateOf(false) }
    var catalogRevision by remember { mutableIntStateOf(0) }

    LaunchedEffect(provider, base, key.trim(), validBase, catalogRevision) {
        if (validBase && providerKey.isConfigured()) {
            loadingCatalog = true
            catalogModels = withContext(Dispatchers.IO) {
                AssistantClient.getProviderModels(providerKey, "chat")
            }
            loadingCatalog = false
        } else {
            catalogModels = emptyList()
            loadingCatalog = false
        }
    }

    val trimmedModel = model.trim()
    val catalogMatch = remember(catalogModels, trimmedModel) {
        catalogModels.firstOrNull { it.id == trimmedModel }
    }
    val reasoningCaps = remember(catalogMatch, provider, base, trimmedModel) {
        catalogMatch?.reasoning
            ?: if (provider == ChatProvider.OPENAI && (base.isEmpty() || base == ChatProvider.OPENAI.defaultBase)) {
                ReasoningConfig.inferOpenAiCapabilities(trimmedModel)
            } else {
                null
            }
    }
    val reasoningOptions = remember(reasoningCaps) {
        ReasoningConfig.optionsFor(reasoningCaps)
    }
    val effectiveEffort = remember(effort, reasoningCaps) {
        ReasoningConfig.normalizeForModel(effort, reasoningCaps)
    }

    Choice("Provider", provider.id, ChatProvider.entries.map { it.id },
        { ChatProvider.byId(it).label }) { id ->
        provider = ChatProvider.byId(id)
    }
    var custom by remember(provider) { mutableStateOf(base.isNotEmpty()) }
    if (custom) {
        Field("API base URL", roots.getValue(provider), placeholder = provider.defaultBase) { roots[provider] = it }
        if (!validBase) Hint("Enter an HTTPS API root (or http://localhost / 127.0.0.1) without credentials or a query.", true)
    } else {
        TextButton(onClick = { custom = true }) { Text("Use a custom endpoint") }
    }
    val keyPlaceholder = if (isLoopbackBase(base)) "Optional for localhost endpoints" else null
    Field("Provider API key", key, true, placeholder = keyPlaceholder) { keys[provider] = it }
    if (provider == ChatProvider.OPENAI) {
        Field("Model ID", model) { models[provider] = it }
    } else {
        Text(model, style = MaterialTheme.typography.titleMedium)
    }
    OutlinedButton(
        onClick = { browse = true },
        enabled = validBase && providerKey.isConfigured(),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text("Browse all models")
    }
    when {
        provider == ChatProvider.OPENROUTER && !providerKey.isConfigured() -> {
            Hint("Add your OpenRouter API key to view reasoning options for this model.")
        }
        provider == ChatProvider.OPENROUTER && loadingCatalog && catalogMatch == null -> {
            Hint("Checking reasoning options for this model…")
        }
        reasoningCaps != null && !reasoningCaps.supported -> {
            Hint("This model does not support reasoning.")
        }
        reasoningCaps != null && reasoningCaps.mandatory && reasoningCaps.supportedEfforts.isEmpty() -> {
            Hint("Reasoning is always on for this model and can’t be configured.")
        }
        reasoningOptions.isNotEmpty() -> {
            Choice(
                "Reasoning",
                effectiveEffort,
                reasoningOptions,
                { id ->
                    if (id == ReasoningConfig.DEFAULT) ReasoningConfig.defaultLabel(reasoningCaps)
                    else ReasoningConfig.effortLabel(id)
                }
            ) { effort = it }
            if (reasoningCaps?.mandatory == true) {
                Hint("Reasoning is required by this model and can’t be turned off.")
            } else if (reasoningCaps == null) {
                Hint("This endpoint doesn’t advertise reasoning options. Leave on Model default if unsupported.")
            }
        }
    }
    Save(validBase && providerKey.isConfigured() && model.isNotBlank()) {
        prefs.edit()
            .putString("chat_provider", provider.id)
            .putString("${provider.id}_base", base)
            .putString("${provider.id}_key", key.trim())
            .putString("${provider.id}_model", model.trim())
            .apply {
                if (reasoningOptions.isNotEmpty()) {
                    putString("reasoning_effort", effectiveEffort)
                }
            }
            .apply()
        scope.launch(Dispatchers.IO) {
            runCatching { DeviceAssistant.refreshEmbedder() }
        }
        saved()
    }
    if (browse) {
        ModelBrowserDialog(
            context = context,
            key = providerKey,
            currentModel = model,
            onSelect = { models[provider] = it; catalogRevision++; browse = false },
            onDismiss = { browse = false }
        )
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onCheckedChange = change)
    }
}

@Composable
private fun TranscriptionFields(
    input: TranscriptionSettings,
    resolvedKey: String,
    change: (TranscriptionSettings) -> Unit
) {
    val openAi = input.mode == VoiceConfig.OPENAI
    val route = if (openAi) "/audio/transcriptions" else "/listen"
    Hint("Recordings go to this provider. If transcription fails, your phone tries again locally.")
    Field("API base URL", input.base) { change(input.changeBase(it)) }
    if (!input.validBase) {
        Hint("Use HTTPS or local HTTP on localhost or 127.0.0.1. Leave out query parameters.", true)
    } else {
        Hint("Posts to ${input.root}$route")
    }
    val keyLabel = when {
        input.apiKey.isBlank() && resolvedKey.isNotBlank() ->
            if (openAi) "Using saved OpenAI key" else "Using Deepgram reply key"
        isLoopbackBase(input.root) -> "Transcription API key (optional)"
        else -> "Transcription API key"
    }
    Field(keyLabel, input.apiKey, secret = true) { change(input.copy(apiKey = it)) }
    if (input.validBase && !input.canConnect(resolvedKey)) {
        Hint("Enter a valid key for this endpoint.", true)
    }
    Field("Transcription model ID", input.model) { change(input.copy(model = it)) }
    if (openAi) {
        var browse by remember { mutableStateOf(false) }
        OutlinedButton(
            onClick = { browse = true },
            enabled = input.canConnect(resolvedKey),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Browse models") }
        if (browse) {
            val provider = remember(input.root, resolvedKey) {
                ProviderKey(ChatProvider.OPENAI, resolvedKey, input.root)
            }
            ModelBrowserDialog(
                context = LocalContext.current,
                key = provider,
                currentModel = input.model,
                kind = "audio",
                title = "Select transcription model",
                onSelect = { change(input.copy(model = it)); browse = false },
                onDismiss = { browse = false }
            )
        }
    }
    Field("Language code (optional)", input.language, placeholder = "Provider default") {
        change(input.copy(language = it))
    }
    if (!input.validLanguage) Hint("Use a code such as en or bn.", true)
}

@Composable
private fun VoiceSettings(prefs: SharedPreferences, saved: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var inputMode by remember { mutableStateOf(VoiceConfig.inputMode(prefs)) }
    var outputMode by remember { mutableStateOf(VoiceConfig.outputMode(prefs)) }

    var localEngine by remember { mutableStateOf(VoiceConfig.localEngine(prefs)) }
    var installRefresh by remember { mutableStateOf(0) }
    var downloading by remember { mutableStateOf(false) }
    var downloadingModel by remember { mutableStateOf<OfflineAsrModelManager.Model?>(null) }
    var downloadProgress by remember { mutableStateOf<OfflineAsrModelManager.DownloadProgress?>(null) }
    var downloadError by remember { mutableStateOf("") }
    var downloadCancel by remember { mutableStateOf<AtomicBoolean?>(null) }

    DisposableEffect(Unit) {
        onDispose { downloadCancel?.set(true) }
    }

    var deepgramKey by remember { mutableStateOf(prefs.getString("deepgram_key", "").orEmpty()) }
    var deepgramVoice by remember { mutableStateOf(prefs.getString("tts_voice", null) ?: DeepgramTTS.VOICES.first()) }

    val speechInputs = remember {
        mutableStateMapOf(
            VoiceConfig.OPENAI to TranscriptionSettings.read(prefs, VoiceConfig.OPENAI),
            VoiceConfig.DEEPGRAM to TranscriptionSettings.read(prefs, VoiceConfig.DEEPGRAM)
        )
    }
    val input = speechInputs[inputMode]
    val inputKey = input?.resolvedKey(prefs, deepgramKey).orEmpty()

    var openAiOutBase by remember { mutableStateOf(VoiceConfig.openAiOutputBase(prefs)) }
    var openAiOutKey by remember { mutableStateOf(VoiceConfig.openAiOutputKey(prefs)) }
    var openAiOutModel by remember { mutableStateOf(VoiceConfig.openAiOutputModel(prefs)) }
    var openAiOutVoice by remember { mutableStateOf(VoiceConfig.openAiOutputVoice(prefs)) }
    var browseOutputModel by remember { mutableStateOf(false) }

    val modes = listOf(VoiceConfig.LOCAL, VoiceConfig.DEEPGRAM, VoiceConfig.OPENAI)
    Choice("Speech input", inputMode, modes, {
        when (it) {
            VoiceConfig.LOCAL -> "On device"
            VoiceConfig.DEEPGRAM -> "Deepgram compatible"
            else -> "OpenAI compatible"
        }
    }) { inputMode = it }

    val usesOpenAiOut = outputMode == VoiceConfig.OPENAI
    if (inputMode == VoiceConfig.LOCAL && outputMode == VoiceConfig.LOCAL) {
        Hint("Wake word, speech recognition, and Piper spoken replies all run locally on this device.")
    }

    if (inputMode == VoiceConfig.LOCAL) {
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        val totalRamGb = remember(context) {
            val am = context.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            (mi.totalMem / (1024L * 1024L * 1024L)).toInt().coerceAtLeast(1)
        }
        val localEngines = listOf(
            VoiceConfig.LOCAL_ENGINE_CANARY_180M,
            VoiceConfig.LOCAL_ENGINE_PARAKEET_V2,
            VoiceConfig.LOCAL_ENGINE_ZIPFORMER_TINY
        )
        Choice("On-device English speech model", localEngine, localEngines, {
            when (it) {
                VoiceConfig.LOCAL_ENGINE_CANARY_180M ->
                    "Canary 180M Flash (${OfflineAsrModelManager.Model.CANARY_180M.expectedSizeMb()} MB, recommended)"
                VoiceConfig.LOCAL_ENGINE_PARAKEET_V2 ->
                    "Parakeet TDT 0.6B v2 (${OfflineAsrModelManager.Model.PARAKEET_06B_V2.expectedSizeMb()} MB, 6+ GB RAM)"
                else -> "Built-in Zipformer (6 MB, ultra-light)"
            }
        }) {
            if (!downloading) {
                localEngine = it
                downloadError = ""
            }
        }

        val selectedModel = OfflineAsrModelManager.Model.fromId(localEngine)
        if (selectedModel != null) {
            val isInstalled = remember(selectedModel, installRefresh) {
                OfflineAsrModelManager.isInstalled(context, selectedModel)
            }
            val installedMb = remember(selectedModel, installRefresh) {
                (OfflineAsrModelManager.installedSizeBytes(context, selectedModel) / (1024L * 1024L)).toInt()
            }
            val lowRamForParakeet = selectedModel == OfflineAsrModelManager.Model.PARAKEET_06B_V2 && totalRamGb < 6
            if (lowRamForParakeet) {
                Hint("Parakeet 0.6B needs ~1 GB free RAM (recommended for 6+ GB devices). This device has ~${totalRamGb} GB RAM — use Canary 180M Flash to avoid out-of-memory crashes.", true)
            }
            if (downloading && downloadingModel == selectedModel) {
                val p = downloadProgress
                val mbDone = ((p?.bytesDownloaded ?: 0L) / (1024L * 1024L)).toInt()
                val mbTotal = ((p?.totalBytes ?: 0L) / (1024L * 1024L)).toInt()
                    .coerceAtLeast(selectedModel.expectedSizeMb())
                Hint("${p?.stage ?: "Starting download"} ($mbDone / $mbTotal MB)")
                LinearProgressIndicator(
                    progress = { p?.fraction ?: 0f },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = { downloadCancel?.set(true) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Cancel download")
                }
            } else if (isInstalled) {
                Hint("${selectedModel.displayName} installed ($installedMb MB). Runs 100% locally with punctuation and capitalization.")
                OutlinedButton(
                    onClick = {
                        downloadError = ""
                        scope.launch {
                            withContext(Dispatchers.IO) { OfflineAsrModelManager.delete(context, selectedModel) }
                            installRefresh++
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Delete ${selectedModel.shortName} model")
                }
            } else {
                val sizeMb = selectedModel.expectedSizeMb()
                val desc = if (selectedModel == OfflineAsrModelManager.Model.PARAKEET_06B_V2) {
                    "Highest local English accuracy (NVIDIA Parakeet TDT 0.6B v2, ~$sizeMb MB). Fast transducer decoding with punctuation; falls back to built-in 6 MB model until downloaded."
                } else {
                    "High-accuracy fast English model (NVIDIA Canary 180M Flash, ~$sizeMb MB) with lower RAM usage and full punctuation."
                }
                Hint(desc)
                Button(
                    onClick = {
                        downloadError = ""
                        val cancel = AtomicBoolean(false)
                        downloadCancel = cancel
                        downloadingModel = selectedModel
                        downloading = true
                        downloadProgress = OfflineAsrModelManager.DownloadProgress(0L, sizeMb * 1024L * 1024L, "Connecting")
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    OfflineAsrModelManager.download(context, selectedModel, cancel) { progress ->
                                        scope.launch(Dispatchers.Main) {
                                            downloadProgress = progress
                                        }
                                    }
                                }
                                installRefresh++
                            } catch (_: OfflineAsrModelManager.DownloadCancelledException) {
                                downloadError = "Download cancelled."
                            } catch (e: Exception) {
                                downloadError = e.message?.takeIf { it.isNotBlank() } ?: "Download failed."
                            } finally {
                                downloading = false
                                downloadingModel = null
                                downloadCancel = null
                            }
                        }
                    },
                    enabled = !downloading,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Download ${selectedModel.shortName} (~$sizeMb MB)")
                }
            }
            if (downloadError.isNotEmpty()) {
                Hint(downloadError, true)
            }
        } else {
            Hint("Uses the bundled 6 MB English Zipformer model with minimal RAM.")
        }
    }

    if (input != null) {
        key(inputMode) {
            TranscriptionFields(input, inputKey) { speechInputs[inputMode] = it }
        }
    }

    HorizontalDivider(Modifier.padding(vertical = 4.dp))
    Choice("Spoken replies", outputMode, modes, {
        when (it) {
            VoiceConfig.LOCAL -> "Piper"
            VoiceConfig.DEEPGRAM -> "Deepgram"
            else -> "OpenAI compatible"
        }
    }) { outputMode = it }

    if (outputMode == VoiceConfig.DEEPGRAM) {
        Hint("Deepgram receives reply text.")
        Field("Deepgram reply API key", deepgramKey, true) { deepgramKey = it }
        Choice("Deepgram voice", deepgramVoice, DeepgramTTS.VOICES,
            { it.removePrefix("aura-2-").removeSuffix("-en").replaceFirstChar(Char::uppercase) }) {
            deepgramVoice = it
        }
    }

    val savedOpenAiKey = ChatProvider.OPENAI.credentials(prefs).value
    val savedOpenAiBase = ChatProvider.OPENAI.root(prefs)
    val openAiOutEffectiveBase = openAiOutBase.trim().trimEnd('/').ifBlank { savedOpenAiBase }
    val openAiOutEffectiveKey = openAiOutKey.trim().ifBlank { savedOpenAiKey }
    val openAiOutProviderKey = ProviderKey(ChatProvider.OPENAI, openAiOutEffectiveKey, openAiOutEffectiveBase)
    val openAiOutBaseValid = !usesOpenAiOut || isValidEndpointBase(openAiOutBase)
    val openAiOutValid = !usesOpenAiOut || (
        openAiOutBaseValid && openAiOutModel.isNotBlank() && openAiOutVoice.isNotBlank() && openAiOutProviderKey.isConfigured()
    )

    if (usesOpenAiOut) {
        HorizontalDivider(Modifier.padding(vertical = 4.dp))
        Hint("Spoken replies use an OpenAI-compatible /audio/speech endpoint and fall back to Piper if unreachable.")
        var customOutBase by remember { mutableStateOf(openAiOutBase.isNotEmpty()) }
        if (customOutBase) {
            Field("Spoken replies API base URL", openAiOutBase, placeholder = ChatProvider.OPENAI.effectiveBase(prefs)) {
                openAiOutBase = it
            }
            if (!openAiOutBaseValid) Hint("Enter an HTTPS API root (or http://localhost / 127.0.0.1).", true)
        } else {
            TextButton(onClick = { customOutBase = true }) { Text("Use a custom spoken replies endpoint") }
        }
        Field(
            "Spoken replies API key (optional)",
            openAiOutKey,
            secret = true,
            placeholder = if (savedOpenAiKey.isNotBlank()) "Leave blank to use saved OpenAI key" else "Required unless using localhost"
        ) { openAiOutKey = it }
        Field("Speech model ID", openAiOutModel, placeholder = VoiceConfig.DEFAULT_TTS_MODEL) {
            openAiOutModel = it
        }
        OutlinedButton(
            onClick = { browseOutputModel = true },
            enabled = openAiOutBaseValid && openAiOutProviderKey.isConfigured(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Browse models")
        }
        Field("Voice name", openAiOutVoice, placeholder = VoiceConfig.DEFAULT_TTS_VOICE) {
            openAiOutVoice = it
        }
        if (openAiOutVoice in VoiceConfig.OPENAI_TTS_VOICES) {
            Choice("Preset voice", openAiOutVoice, VoiceConfig.OPENAI_TTS_VOICES,
                { it.replaceFirstChar(Char::uppercase) }) { openAiOutVoice = it }
        }
        if (!openAiOutProviderKey.isConfigured()) {
            Hint("Enter an API key above or in OpenAI-compatible Model settings.", true)
        }
    }

    val deepgramValid = outputMode != VoiceConfig.DEEPGRAM || deepgramKey.isNotBlank()

    Save(!downloading && deepgramValid && (input == null || input.ready(inputKey)) && openAiOutValid) {
        val editor = prefs.edit()
        input?.save(editor)
        editor
            .putString("voice_input_mode", inputMode)
            .putString("voice_output_mode", outputMode)
            .putString("voice_local_engine", localEngine)
            .putBoolean("cloud_input", inputMode == VoiceConfig.DEEPGRAM)
            .putBoolean("cloud_output", outputMode == VoiceConfig.DEEPGRAM)
            .putString("deepgram_key", deepgramKey.trim())
            .putString("tts_voice", deepgramVoice)
            .putString("voice_openai_output_base", openAiOutBase.trim().trimEnd('/'))
            .putString("voice_openai_output_key", openAiOutKey.trim())
            .putString("voice_openai_output_model", openAiOutModel.trim().ifBlank { VoiceConfig.DEFAULT_TTS_MODEL })
            .putString("voice_openai_output_voice", openAiOutVoice.trim().ifBlank { VoiceConfig.DEFAULT_TTS_VOICE })
            .apply()
        LocalSpeech.releaseCached()
        saved()
    }

    if (browseOutputModel) {
        ModelBrowserDialog(
            context = context,
            key = openAiOutProviderKey,
            currentModel = openAiOutModel,
            kind = "audio",
            title = "Select Speech Model",
            onSelect = { openAiOutModel = it; browseOutputModel = false },
            onDismiss = { browseOutputModel = false }
        )
    }
}

@Composable
private fun WakeSettings(prefs: SharedPreferences, saved: () -> Unit) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(prefs.getBoolean("wake_word_enabled", false)) }
    var phrase by remember { mutableStateOf(prefs.getString("wake_phrase", null) ?: WakeDetector.DEFAULT) }
    var testing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    fun applyWake() {
        val service = Intent(context, WakeWordService::class.java)
        prefs.edit().putString("wake_phrase", phrase.trim()).putBoolean("wake_word_enabled", enabled).apply()
        if (enabled) {
            if (WakeWordService.isRunning) service.action = "RELOAD"
            context.startService(service)
        } else if (WakeWordService.isRunning) context.stopService(service)
        saved()
    }
    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) applyWake() else error = "Allow microphone access to enable listening."
    }
    fun requestMic() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            applyWake()
        } else mic.launch(Manifest.permission.RECORD_AUDIO)
    }
    val overlay = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Settings.canDrawOverlays(context)) requestMic()
        else error = "Allow display over other apps to open the assistant hands-free."
    }
    Toggle("Listen on this device", enabled) { enabled = it; error = "" }
    WakePhraseEditor(phrase, { phrase = it }, testing, { testing = it })
    if (error.isNotEmpty()) Hint(error, true)
    if (enabled && !Settings.canDrawOverlays(context)) Hint("Android needs permission to show the assistant over other apps.")
    Save(!testing && WakeDetector.valid(phrase)) {
        when {
            !enabled -> applyWake()
            Settings.canDrawOverlays(context) -> requestMic()
            else -> overlay.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")))
        }
    }
}
