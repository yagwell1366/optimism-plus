package com.ayaf.personalassistant.ui.chat

import com.ayaf.personalassistant.memory.CheckInJob
import com.ayaf.personalassistant.network.ChatProvider
import android.Manifest
import android.content.pm.PackageManager
import com.ayaf.personalassistant.network.ProviderModel
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.AddBox
import androidx.compose.material.icons.outlined.Settings
import com.ayaf.personalassistant.ui.theme.paper
import com.ayaf.personalassistant.ui.goals.GoalsEditorDialog
import com.ayaf.personalassistant.ui.notes.NotesEditorDialog
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ayaf.personalassistant.agent.AgentLoopResult
import com.ayaf.personalassistant.agent.runAgentLoopStream
import com.ayaf.personalassistant.data.chat.ChatSession
import com.ayaf.personalassistant.data.chat.ChatSessionManager
import com.ayaf.personalassistant.data.chat.SessionRefreshBus
import com.ayaf.personalassistant.network.AssistantClient
import com.ayaf.personalassistant.network.ChatMessage
import com.ayaf.personalassistant.ui.SectionHeader
import com.ayaf.personalassistant.voice.audio.AudioRecorder
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class ChatBubble(
    val role: String,
    val content: String,
    val imagePreviews: List<android.graphics.Bitmap> = emptyList()
) {
    // Only the local transcript needs a label after its temporary previews are gone.
    val historyContent: String get() = when {
        content.isNotBlank() || imagePreviews.isEmpty() -> content
        imagePreviews.size == 1 -> "[Image attached]"
        else -> "[${imagePreviews.size} images attached]"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(modifier: Modifier = Modifier, isActiveTab: Boolean = true) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("app_settings", android.content.Context.MODE_PRIVATE) }
    var showGoals by remember { mutableStateOf(false) }
    var showNotes by remember { mutableStateOf(false) }
    var settingsPage by remember { mutableStateOf<SettingsPage?>(null) }
    var modelRevision by remember { mutableIntStateOf(0) }
    val provider = remember(modelRevision) { ChatProvider.active(prefs) }
    val selectedModel = remember(modelRevision) { provider.model(prefs) }
    val activeKey = remember(modelRevision) { provider.credentials(prefs) }
    var currentSession by remember { mutableStateOf<ChatSession?>(null) }
    var showSessionList by remember { mutableStateOf(false) }
    var inputText by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }
    var selectedImages by remember { mutableStateOf(emptyList<Attachment.Image>()) }
    var selectedMdContent by remember { mutableStateOf<String?>(null) }
    var selectedMdName by remember { mutableStateOf<String?>(null) }
    var agentJob by remember { mutableStateOf<Job?>(null) }
    var streamingText by remember { mutableStateOf("") }
    var isRecording by remember { mutableStateOf(false) }
    var isTranscribing by remember { mutableStateOf(false) }
    var nextWakeSeconds by remember { mutableStateOf<Int?>(null) }
    var chatMode by remember { mutableStateOf(prefs.getBoolean("chat_mode", false)) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var workspaceRevision by remember { mutableIntStateOf(0) }
    LaunchedEffect(workspaceRevision) {
        val session = withContext(Dispatchers.IO) {
            ChatSessionManager.getOrCreateActiveSession(context)
        }
        currentSession = session
        if (session == null) {
            Toast.makeText(context, "Couldn’t open local storage.", Toast.LENGTH_LONG).show()
        }
    }

    // Reload active session when:
    // 1. Chat tab becomes active (user switches back from Schedule)
    // 2. Voice overlay closes (onWindowFocusChanged → SessionRefreshBus)
    // 3. App returns from background (ON_RESUME)
    val refreshTrigger by remember { SessionRefreshBus.refreshTrigger }
    val lifecycleOwner = LocalLifecycleOwner.current
    var lifecycleResumeCount by remember { mutableStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                lifecycleResumeCount++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(isActiveTab, refreshTrigger, lifecycleResumeCount, workspaceRevision) {
        val activeId = ChatSessionManager.getActiveSessionId(context)
        if (activeId != null) {
            val reloaded = withContext(Dispatchers.IO) {
                ChatSessionManager.getSession(context, activeId)
            }
            if (reloaded != null) {
                currentSession = reloaded
            }
        }
    }

    val messages = currentSession?.messages ?: emptyList()

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val path = AudioRecorder.startRecording(context)
            if (path != null) {
                isRecording = true
            }
        }
    }

    var checkingAttachment by remember { mutableStateOf(false) }
    var pickerModel by remember { mutableStateOf<ProviderModel?>(null) }

    fun clearImages() {
        selectedImages.forEach { it.file.delete() }
        selectedImages = emptyList()
    }

    DisposableEffect(Unit) {
        onDispose { selectedImages.forEach { it.file.delete() } }
    }

    fun resetAttachments() {
        pickerModel = null
        if (selectedImages.isNotEmpty() || selectedMdContent != null) {
            clearImages()
            selectedMdContent = null
            selectedMdName = null
            Toast.makeText(context, "Connection changed. Please reattach your file.", Toast.LENGTH_SHORT).show()
        }
    }

    val attachPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            val revision = modelRevision to workspaceRevision
            checkingAttachment = true
            scope.launch {
                val pending = mutableListOf<Attachment.Image>()
                try {
                    // Android can recreate the activity while the system picker is open.
                    // In that case verify the active model again before reading the URI.
                    val model = pickerModel ?: withContext(Dispatchers.IO) {
                        AssistantClient.getProviderModels(activeKey).find { it.id == selectedModel }
                    }
                    requireNotNull(model) { "Couldn’t verify attachment support for this model." }
                    if (revision != (modelRevision to workspaceRevision)) return@launch
                    pickerModel = model
                    val existing = selectedImages
                    val document = withContext(Dispatchers.IO) {
                        var doc: Attachment.Document? = null
                        var bytes = existing.sumOf { it.bytes }
                        require(uris.size <= MAX_IMAGES + 1) { "Choose up to $MAX_IMAGES images and one text file." }
                        for (uri in uris.distinct()) {
                            coroutineContext.ensureActive()
                            when (val item = context.readAttachment(uri, model)) {
                                is Attachment.Image -> {
                                    pending.add(item)
                                    bytes += item.bytes
                                    checkImageBatch(existing.size + pending.size, bytes)
                                }
                                is Attachment.Document -> {
                                    require(doc == null) { "Choose one text file per message." }
                                    doc = item
                                }
                            }
                        }
                        doc
                    }
                    if (model !== pickerModel || revision != (modelRevision to workspaceRevision)) return@launch
                    selectedImages = selectedImages + pending
                    pending.clear()
                    if (document != null) {
                        selectedMdName = document.name
                        selectedMdContent = document.text
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = (e as? IllegalArgumentException)?.message ?: "Could not open this file."
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                } finally {
                    // Cancellation can happen between finishing the IO and returning to Compose.
                    pending.forEach { it.file.delete() }
                    checkingAttachment = false
                }
            }
        }
    }

    fun pickAttachment() {
        if (!activeKey.isConfigured()) {
            settingsPage = SettingsPage.MODEL
            return
        }
        val revision = modelRevision to workspaceRevision
        checkingAttachment = true
        scope.launch {
            try {
                val model = withContext(Dispatchers.IO) {
                    AssistantClient.getProviderModels(activeKey).find { it.id == selectedModel }
                }
                if (revision != (modelRevision to workspaceRevision) || isLoading) return@launch
                if (model == null || !model.supportsText) {
                    Toast.makeText(context, "Couldn’t verify attachment support for this model.", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                if (selectedImages.isNotEmpty() && !model.supportsImages) {
                    clearImages()
                    Toast.makeText(context, "Images removed. This model accepts text only.", Toast.LENGTH_SHORT).show()
                }
                pickerModel = model
                attachPicker.launch(model.attachmentTypes().toTypedArray())
            } catch (_: android.content.ActivityNotFoundException) {
                Toast.makeText(context, "No file picker available.", Toast.LENGTH_SHORT).show()
            } finally {
                checkingAttachment = false
            }
        }
    }

    LaunchedEffect(currentSession, streamingText) {
        val totalItems = messages.size + (if (isLoading) 1 else 0)
        if (totalItems > 0) {
            listState.animateScrollToItem(totalItems - 1)
        }
    }

    if (showGoals) GoalsEditorDialog(context) { showGoals = false }
    if (showNotes) NotesEditorDialog(context) { showNotes = false }
    settingsPage?.let { initialPage ->
        AiSettings(
            initialPage = initialPage,
            prefs = prefs,
            onDismiss = { settingsPage = null },
            onModelSaved = { resetAttachments(); modelRevision++; CheckInJob.refresh(context) },
            onMemorySaved = {
                workspaceRevision++
                CheckInJob.refresh(context)
            }
        )
    }

    fun sendMessage(text: String, images: List<Attachment.Image> = emptyList(), mdContent: String? = null, mdName: String? = null) {
        if (text.isBlank() && images.isEmpty() && mdContent == null) {
            android.util.Log.d("ChatScreen", "early return: blank text + no image + no md")
            return
        }
        if (images.isNotEmpty() && pickerModel?.supportsImages != true) return
        if (mdContent != null && pickerModel?.supportsText != true) return
        if (!activeKey.isConfigured() || isLoading || checkingAttachment) {
            return
        }
        val session = currentSession ?: run {
            settingsPage = SettingsPage.MODEL
            return
        }

        val userMsg = text.ifBlank {
            if (images.isEmpty() && mdContent != null) "Please read this file and discuss it with me." else ""
        }
        val userBubble = ChatBubble("user", userMsg, images.map { it.preview })
        // Bound preview memory even if several consecutive messages carry full batches.
        var remaining = MAX_IMAGES
        val trimmedMessages = (messages + userBubble).takeLast(25).asReversed().map { bubble ->
            if (bubble.imagePreviews.size <= remaining) {
                remaining -= bubble.imagePreviews.size
                bubble
            } else {
                bubble.copy(content = bubble.historyContent, imagePreviews = emptyList())
            }
        }.asReversed()
        val title = userMsg.ifBlank { mdName ?: if (images.size == 1) "Image" else "${images.size} images" }
        val shortTitle = if (title.length > 40) title.take(40) + "..." else title
        val newTitle = if (session.title == "New Chat") shortTitle else session.title
        currentSession = session.copy(
            title = newTitle,
            messages = trimmedMessages,
            updatedAt = System.currentTimeMillis()
        )
        val sessionId = session.id
        scope.launch(Dispatchers.IO) {
            ChatSessionManager.saveSession(context, session.copy(title = newTitle, updatedAt = System.currentTimeMillis()))
            ChatSessionManager.appendMessages(context, sessionId, listOf(userBubble))
        }
        inputText = ""
        selectedImages = emptyList()
        selectedMdContent = null
        selectedMdName = null
        isLoading = true
        streamingText = ""

        agentJob = scope.launch {
            val conversationHistory = trimmedMessages
                .filter { it.role == "user" || it.role == "assistant" }
                .dropLast(1)
                .takeLast(25)
                .map { ChatMessage(it.role, it.historyContent) }

            android.util.Log.d("ChatScreen", "Starting runAgentLoopStream...")
            val result = withContext(Dispatchers.IO) {
                try {
                    runAgentLoopStream(
                        context, userMsg, activeKey, conversationHistory,
                        selectedModel, images.map { it.file.name }, mdContent, mdName,
                        onChunk = { chunk ->
                            if (streamingText.isNotEmpty() && chunk.isNotEmpty()) {
                                val lastChar = streamingText.last()
                                val firstChar = chunk.first()
                                if (lastChar in ".!?,;:" && firstChar != ' ' && firstChar != '\n') {
                                    streamingText += " "
                                }
                            }
                            streamingText += chunk
                        },
                        onStatus = { status ->
                            streamingText += status
                        },
                        mode = if (chatMode) "chat" else "default"
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw kotlinx.coroutines.CancellationException()
                } catch (e: Exception) {
                    android.util.Log.e("ChatScreen", "runAgentLoopStream error", e)
                    AgentLoopResult(text = "Error: ${e.message ?: "Something went wrong"}")
                }
            }
            val fullProcess = streamingText.trim()
            isLoading = false
            agentJob = null
            streamingText = ""
            nextWakeSeconds = result.nextWakeSeconds

            val displayResult: String
            if (result.text.startsWith("[NEW_SESSION]")) {
                displayResult = if (fullProcess.isNotEmpty()) fullProcess else result.text.removePrefix("[NEW_SESSION]")
                val newSession = withContext(Dispatchers.IO) {
                    ChatSessionManager.createNewSession(context)
                }
                if (newSession != null) {
                    val newMsgs = listOf(userBubble, ChatBubble("assistant", displayResult))
                    currentSession = newSession.copy(
                        messages = newMsgs,
                        title = shortTitle,
                        updatedAt = System.currentTimeMillis()
                    )
                    val newSessId = newSession.id
                    val saved = checkNotNull(currentSession)
                    scope.launch(Dispatchers.IO) {
                        ChatSessionManager.saveSession(context, saved)
                        ChatSessionManager.appendMessages(context, newSessId, newMsgs)
                    }
                }
            } else {
                displayResult = if (fullProcess.isNotEmpty()) fullProcess else result.text
                val assistantBubble = ChatBubble("assistant", displayResult)
                val saved = session.copy(
                    title = newTitle,
                    messages = (trimmedMessages + assistantBubble).takeLast(25),
                    updatedAt = System.currentTimeMillis()
                )
                if (currentSession?.id == sessionId) currentSession = saved
                val sessId = sessionId
                scope.launch(Dispatchers.IO) {
                    ChatSessionManager.saveSession(context, saved)
                    ChatSessionManager.appendMessages(context, sessId, listOf(assistantBubble))
                }
            }
        }.also { job ->
            // Tool continuations may still need the original. The bubble only holds its preview.
            job.invokeOnCompletion { images.forEach { it.file.delete() } }
        }
    }

    Column(
        modifier = modifier.fillMaxSize().paper()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .paper(MaterialTheme.colorScheme.primaryContainer)
                .padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            SectionHeader(
                title = "Optimism",
                seal = true,
                subtitle = if (!activeKey.isConfigured()) "Personal assistant" else selectedModel.substringAfterLast('/'),
                modifier = Modifier.weight(1f)
            )
            Row {
                IconButton(onClick = { showSessionList = true }) {
                    Icon(
                        Icons.Outlined.History,
                        contentDescription = "Session History",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = {
                    scope.launch {
                        currentSession = withContext(Dispatchers.IO) {
                            ChatSessionManager.createNewSession(context)
                        }
                    }
                }) {
                    Icon(
                        Icons.Outlined.AddBox,
                        contentDescription = "New Chat",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = {
                    chatMode = !chatMode
                    prefs.edit().putBoolean("chat_mode", chatMode).apply()
                }) {
                    Icon(
                        if (chatMode) Icons.AutoMirrored.Filled.Chat else Icons.Outlined.ChatBubbleOutline,
                        contentDescription = if (chatMode) "Chat mode on" else "Chat mode off",
                        tint = if (chatMode) MaterialTheme.colorScheme.primary
                               else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(enabled = !isLoading, onClick = { settingsPage = SettingsPage.HOME }) {
                    Icon(
                        Icons.Outlined.Settings,
                        contentDescription = "AI Settings",
                        tint = if (!activeKey.isConfigured()) MaterialTheme.colorScheme.error
                               else MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }

        val wakeSecs = nextWakeSeconds
        if (wakeSecs != null && wakeSecs > 0) {
            NextWakeBadge(seconds = wakeSecs)
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(top = 14.dp, bottom = 12.dp)
        ) {
            if (messages.isEmpty()) {
                item {
                    EmptyChatState(
                        modifier = Modifier.fillParentMaxHeight().fillMaxWidth(),
                        configured = activeKey.isConfigured(),
                        onSetup = { settingsPage = SettingsPage.MODEL },
                        onGoals = { showGoals = true },
                        onNotes = { showNotes = true }
                    )
                }
            }

            items(messages) { msg ->
                ChatBubbleView(msg)
            }

            if (isLoading) {
                item {
                    StreamingBubble(streamingText)
                }
            }
        }

        ChatInputBar(
            text = inputText,
            onTextChange = { inputText = it },
            onSend = {
                if ((inputText.isNotBlank() || selectedImages.isNotEmpty() || selectedMdContent != null) && activeKey.isConfigured() && !isLoading) {
                    sendMessage(inputText, selectedImages, selectedMdContent, selectedMdName)
                }
            },
            enabled = !checkingAttachment && !isLoading && !isRecording && !isTranscribing &&
                (inputText.isNotBlank() || selectedImages.isNotEmpty() || selectedMdContent != null) && activeKey.isConfigured(),
            isLoading = isLoading,
            onStop = {
                agentJob?.cancel()
                agentJob = null
                isLoading = false
                streamingText = ""
            },
            imagePreviews = selectedImages.map { it.preview },
            checkingAttachment = checkingAttachment,
            onPickAttachment = ::pickAttachment,
            onClearImage = { index ->
                val removed = selectedImages.getOrNull(index)
                if (removed != null) {
                    selectedImages = selectedImages - removed
                    removed.file.delete()
                }
            },
            mdFileName = selectedMdName,
            onClearMdFile = {
                selectedMdContent = null
                selectedMdName = null
            },
            isRecording = isRecording,
            isTranscribing = isTranscribing,
            onToggleRecording = {
                if (isRecording) {
                    isRecording = false
                    val audioPath = AudioRecorder.stopRecording()
                    if (audioPath != null && activeKey.isConfigured()) {
                        if (!AudioRecorder.hasAudioContent(audioPath)) {
                            File(audioPath).delete()
                        } else {
                            isTranscribing = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    AssistantClient.transcribeAudio(context, audioPath)
                                }
                                isTranscribing = false
                                try {
                                    val json = JSONObject(result)
                                    if (json.has("error")) {
                                        Toast.makeText(context, "Couldn't transcribe. Try again.", Toast.LENGTH_SHORT).show()
                                    } else {
                                        val transcribed = json.getString("text")
                                        if (transcribed.isNotBlank()) {
                                            if (selectedImages.isNotEmpty() || selectedMdContent != null || inputText.isNotBlank() || checkingAttachment) {
                                                inputText = listOf(inputText, transcribed).filter { it.isNotBlank() }.joinToString(" ")
                                            } else {
                                                sendMessage(transcribed)
                                            }
                                        }
                                    }
                                } catch (_: Exception) {
                                    Toast.makeText(context, "Couldn't transcribe. Try again.", Toast.LENGTH_SHORT).show()
                                }
                                File(audioPath).delete()
                            }
                        }
                    } else if (audioPath != null) {
                        File(audioPath).delete()
                    }
                } else {
                    if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        val path = AudioRecorder.startRecording(context)
                        if (path != null) {
                            isRecording = true
                        }
                    } else {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            }
        )
    }

    if (showSessionList) {
        SessionListSheet(
            context = context,
            currentSessionId = currentSession?.id ?: "",
            onSwitch = { session ->
                ChatSessionManager.setActiveSessionId(context, session.id)
                showSessionList = false
                scope.launch {
                    val loaded = withContext(Dispatchers.IO) {
                        ChatSessionManager.getSession(context, session.id)
                    }
                    if (loaded != null) {
                        currentSession = loaded
                    }
                }
            },
            onDelete = { sessionId ->
                scope.launch {
                    withContext(Dispatchers.IO) {
                        ChatSessionManager.deleteSession(context, sessionId)
                    }
                    if (sessionId == currentSession?.id) {
                        currentSession = withContext(Dispatchers.IO) {
                            ChatSessionManager.createNewSession(context)
                        }
                    }
                }
            },
            onNewChat = {
                showSessionList = false
                scope.launch {
                    currentSession = withContext(Dispatchers.IO) {
                        ChatSessionManager.createNewSession(context)
                    }
                }
            },
            onDismiss = { showSessionList = false }
        )
    }
}
