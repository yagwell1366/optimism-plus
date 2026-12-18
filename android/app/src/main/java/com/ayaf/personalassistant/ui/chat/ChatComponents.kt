package com.ayaf.personalassistant.ui.chat

import android.graphics.Bitmap
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp
import com.ayaf.personalassistant.R
import com.ayaf.personalassistant.ui.theme.*
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ayaf.personalassistant.text.stripMarkdown

@Composable
internal fun EmptyChatState(
    modifier: Modifier,
    configured: Boolean,
    onSetup: () -> Unit,
    onGoals: () -> Unit,
    onNotes: () -> Unit
) {
    val now by produceState(initialValue = LocalDateTime.now()) {
        while (true) {
            value = LocalDateTime.now()
            kotlinx.coroutines.delay(60_000)
        }
    }
    val greeting = when (now.hour) {
        in 5..11 -> "Good morning"
        in 12..16 -> "Good afternoon"
        in 17..22 -> "Good evening"
        else -> "Hello"
    }
    val date = remember(now.toLocalDate()) {
        now.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale.ENGLISH)).uppercase(Locale.ENGLISH)
    }
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()).padding(vertical = 16.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) == 0) {
            Box(Modifier.size(88.dp).clip(CircleShape).paper(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                InkIcon(R.drawable.ic_ginkgo, Modifier.size(67.dp))
            }
            Spacer(Modifier.height(24.dp))
        }
        Text(date, style = MaterialTheme.typography.labelSmall, letterSpacing = 2.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(7.dp))
        Text(greeting, style = MaterialTheme.typography.headlineLarge, color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center)
        if (!configured) {
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onSetup) { Text("Set up your model") }
        }
        Spacer(Modifier.height(if (configured) 36.dp else 16.dp))
        Row(
            Modifier.widthIn(max = 410.dp).fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            WorkspaceLink(Modifier.weight(1f), R.drawable.ic_summit, "Goals", onGoals)
            WorkspaceLink(Modifier.weight(1f), R.drawable.ic_journal, "Notes", onNotes)
        }
    }
}

@Composable
private fun WorkspaceLink(modifier: Modifier, icon: Int, label: String, action: () -> Unit) {
    Row(
        modifier.fillMaxHeight().heightIn(min = 76.dp).clip(RoundedCornerShape(15.dp))
            .paper(MaterialTheme.colorScheme.primaryContainer).clickable(onClick = action).padding(horizontal = 10.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        InkIcon(icon, Modifier.size(36.dp))
        Text(label, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
fun NextWakeBadge(seconds: Int) {
    val label = when {
        seconds < 60 -> "${seconds}s"
        seconds < 3600 -> "${seconds / 60} min"
        else -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
            tonalElevation = 1.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    Icons.Default.Schedule,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Text(
                    text = "Next check-in: $label",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
        }
    }
}

private fun imageLabel(label: String, index: Int, count: Int) =
    if (count == 1) label else "$label ${index + 1} of $count"

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatBubbleView(msg: ChatBubble) {
    val isUser = msg.role == "user"
    val displayText = if (isUser) msg.content else msg.content.stripMarkdown()
    val clipboardManager = LocalClipboardManager.current
    val context = LocalContext.current
    var showCopiedToast by remember { mutableStateOf(false) }

    if (showCopiedToast) {
        LaunchedEffect(showCopiedToast) {
            kotlinx.coroutines.delay(1500)
            showCopiedToast = false
        }
        Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Box(
            modifier = Modifier
                .widthIn(max = 300.dp)
                .clip(
                    RoundedCornerShape(
                        topStart = 16.dp,
                        topEnd = 16.dp,
                        bottomStart = if (isUser) 16.dp else 4.dp,
                        bottomEnd = if (isUser) 4.dp else 16.dp
                    )
                )
                .background(
                    if (isUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
                )
                .combinedClickable(
                    onClick = {},
                    onLongClick = {
                        if (msg.content.isNotBlank()) {
                            clipboardManager.setText(AnnotatedString(msg.content))
                            showCopiedToast = true
                        }
                    }
                )
                .padding(14.dp)
        ) {
            Column {
                val previews = msg.imagePreviews
                if (previews.isNotEmpty()) {
                    val columns = minOf(previews.size, 3)
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        previews.chunked(columns).forEachIndexed { row, group ->
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                group.forEachIndexed { col, bitmap ->
                                    Image(
                                        bitmap = bitmap.asImageBitmap(),
                                        contentDescription = imageLabel("Attached image", row * columns + col, previews.size),
                                        modifier = (if (columns == 1) Modifier.fillMaxWidth().heightIn(max = 200.dp)
                                            else Modifier.weight(1f).aspectRatio(1f))
                                            .clip(RoundedCornerShape(10.dp)),
                                        contentScale = ContentScale.Fit
                                    )
                                }
                                repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                    if (displayText.isNotBlank()) Spacer(Modifier.height(8.dp))
                }
                if (displayText.isNotBlank()) {
                    Text(
                        text = displayText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
fun LoadingBubble() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(14.dp)
        ) {
            Text(
                text = "Thinking...",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
fun StreamingBubble(text: String) {
    val displayText = if (text.isBlank()) "Thinking..." else text.stripMarkdown()
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Start
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(14.dp)
        ) {
            Text(
                text = displayText,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatInputBar(
    text: String,
    onTextChange: (String) -> Unit,
    onSend: () -> Unit,
    enabled: Boolean,
    isLoading: Boolean = false,
    onStop: () -> Unit = {},
    imagePreviews: List<Bitmap> = emptyList(),
    checkingAttachment: Boolean = false,
    onPickAttachment: () -> Unit = {},
    onClearImage: (Int) -> Unit = {},
    mdFileName: String? = null,
    onClearMdFile: () -> Unit = {},
    isRecording: Boolean = false,
    isTranscribing: Boolean = false,
    onToggleRecording: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        if (imagePreviews.isNotEmpty()) {
            val scroll = rememberScrollState()
            LaunchedEffect(scroll.maxValue) {
                if (scroll.maxValue != Int.MAX_VALUE) scroll.scrollTo(scroll.maxValue)
            }
            Row(Modifier.horizontalScroll(scroll).padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                imagePreviews.forEachIndexed { index, bitmap ->
                    Box(
                        Modifier.size(88.dp).clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                    ) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = imageLabel("Selected image", index, imagePreviews.size),
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                        IconButton(
                            onClick = { onClearImage(index) },
                            modifier = Modifier.align(Alignment.TopEnd).size(40.dp)
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = imageLabel("Remove image", index, imagePreviews.size),
                                modifier = Modifier.size(26.dp).background(MaterialTheme.colorScheme.surface, CircleShape)
                                    .padding(4.dp)
                            )
                        }
                    }
                }
            }
        }

        if (mdFileName != null) {
            Row(
                modifier = Modifier
                    .padding(bottom = 8.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    Icons.Default.Description,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = mdFileName,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                IconButton(
                    onClick = onClearMdFile,
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Remove file",
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(25.dp))
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(25.dp))
                .padding(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onPickAttachment, enabled = !isLoading && !checkingAttachment) {
                if (checkingAttachment) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                } else Icon(Icons.Default.Add, "Attach", tint = MaterialTheme.colorScheme.onSurface)
            }
            BasicTextField(
                value = text,
                onValueChange = onTextChange,
                modifier = Modifier.weight(1f),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                maxLines = 4,
                decorationBox = { editor ->
                    Box(Modifier.heightIn(min = 48.dp).padding(vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart) {
                        if (text.isEmpty()) Text(
                            when {
                                isRecording -> "Recording…"
                                isTranscribing -> "Transcribing…"
                                else -> "Message…"
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        editor()
                    }
                }
            )
            IconButton(
                onClick = onToggleRecording,
                enabled = !isLoading && !isTranscribing
            ) {
                Icon(
                    Icons.Default.Mic,
                    contentDescription = if (isRecording) "Stop recording" else "Voice input",
                    tint = when {
                        isRecording -> MaterialTheme.colorScheme.error
                        isTranscribing || isLoading -> MaterialTheme.colorScheme.outline
                        else -> MaterialTheme.colorScheme.onSurface
                    }
                )
            }

            if (isLoading) {
                FilledIconButton(
                    onClick = onStop,
                    modifier = Modifier.size(48.dp),
                    shape = RoundedCornerShape(50),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "Stop",
                        modifier = Modifier.size(20.dp)
                    )
                }
            } else {
                FilledIconButton(
                    onClick = onSend,
                    enabled = enabled,
                    modifier = Modifier.size(48.dp),
                    shape = RoundedCornerShape(50),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.onSurface,
                        contentColor = MaterialTheme.colorScheme.surface,
                        disabledContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                        disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                ) {
                    Icon(
                        Icons.Default.ArrowUpward,
                        contentDescription = "Send",
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}
