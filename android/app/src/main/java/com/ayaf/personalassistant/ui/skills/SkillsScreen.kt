package com.ayaf.personalassistant.ui.skills

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import com.ayaf.personalassistant.ui.theme.paper
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.ayaf.personalassistant.data.skills.AssistantSkill
import com.ayaf.personalassistant.data.skills.SkillManager
import com.ayaf.personalassistant.data.skills.SkillProposal
import com.ayaf.personalassistant.ui.SectionHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class ProposalReviewState(
    val proposal: SkillProposal,
    val currentSkill: AssistantSkill?,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkillsScreen(modifier: Modifier = Modifier) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableStateOf(0) }
    var skills by remember { mutableStateOf(emptyList<AssistantSkill>()) }
    var proposals by remember { mutableStateOf(emptyList<SkillProposal>()) }
    var loading by remember { mutableStateOf(false) }
    var creatingSkill by remember { mutableStateOf(false) }
    var editingSkill by remember { mutableStateOf<AssistantSkill?>(null) }
    var deletingSkill by remember { mutableStateOf<AssistantSkill?>(null) }
    var reviewingProposal by remember { mutableStateOf<ProposalReviewState?>(null) }

    fun refresh() {
        scope.launch {
            loading = true
            val result = withContext(Dispatchers.IO) {
                SkillManager.listSkills(context) to SkillManager.listProposals(context, "pending")
            }
            skills = result.first
            proposals = result.second
            loading = false
        }
    }

    fun showError(message: String) {
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(Unit) { refresh() }

    Scaffold(
        modifier = modifier,
        floatingActionButton = {
            if (selectedTab == 0) {
                FloatingActionButton(onClick = { creatingSkill = true }) {
                    Icon(Icons.Default.Add, contentDescription = "Create skill")
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .paper(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().paper(MaterialTheme.colorScheme.primaryContainer).padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionHeader(
                    title = "Skills",
                    subtitle = if (loading) "Refreshing skills" else "${skills.size} saved skill${if (skills.size == 1) "" else "s"}",
                )
                IconButton(onClick = { refresh() }) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh skills")
                }
            }

            TabRow(selectedTabIndex = selectedTab, containerColor = MaterialTheme.colorScheme.background) {
                Tab(
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("My Skills") },
                )
                Tab(
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text("Proposals (${proposals.size})") },
                )
            }

            Spacer(Modifier.height(12.dp))

            if (selectedTab == 0) {
                if (skills.isEmpty() && !loading) {
                    SkillsEmptyState(
                        title = "No skills yet",
                        message = "Create reusable instructions for the assistant to load when relevant.",
                    )
                } else {
                    LazyColumn(Modifier.padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(skills, key = { it.id }) { skill ->
                            SkillCard(
                                skill = skill,
                                onToggle = { enabled ->
                                    scope.launch {
                                        val updated = withContext(Dispatchers.IO) {
                                            SkillManager.updateSkill(context, skill.id, enabled = enabled)
                                        }
                                        if (updated == null) showError("Could not update the skill")
                                        refresh()
                                    }
                                },
                                onEdit = {
                                    scope.launch {
                                        val fullSkill = withContext(Dispatchers.IO) {
                                            SkillManager.getSkill(context, skill.id)
                                        }
                                        if (fullSkill == null) showError("Could not load the skill") else editingSkill = fullSkill
                                    }
                                },
                                onDelete = { deletingSkill = skill },
                            )
                        }
                    }
                }
            } else {
                if (proposals.isEmpty() && !loading) {
                    SkillsEmptyState(
                        title = "No pending proposals",
                        message = "AI suggestions for new or improved skills will appear here for your review.",
                    )
                } else {
                    LazyColumn(Modifier.padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(proposals, key = { it.id }) { proposal ->
                            ProposalCard(
                                proposal = proposal,
                                targetSkill = skills.firstOrNull { it.id == proposal.targetSkillId },
                                onReview = {
                                    scope.launch {
                                        val targetId = proposal.targetSkillId
                                        val current = if (proposal.proposalType == "edit" && targetId != null) {
                                            withContext(Dispatchers.IO) {
                                                SkillManager.getSkill(context, targetId)
                                            }
                                        } else null
                                        reviewingProposal = ProposalReviewState(proposal, current)
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (creatingSkill) {
        SkillEditorDialog(
            title = "Create skill",
            initial = null,
            onDismiss = { creatingSkill = false },
            onSave = { title, description, instructions, enabled ->
                scope.launch {
                    val created = withContext(Dispatchers.IO) {
                        SkillManager.createSkill(context, title, description, instructions, enabled)
                    }
                    if (created == null) showError("Could not create the skill") else creatingSkill = false
                    refresh()
                }
            },
        )
    }

    editingSkill?.let { skill ->
        SkillEditorDialog(
            title = "Edit skill",
            initial = skill,
            onDismiss = { editingSkill = null },
            onSave = { title, description, instructions, enabled ->
                scope.launch {
                    val updated = withContext(Dispatchers.IO) {
                        SkillManager.updateSkill(context, skill.id, title, description, instructions, enabled)
                    }
                    if (updated == null) showError("Could not save the skill") else editingSkill = null
                    refresh()
                }
            },
        )
    }

    deletingSkill?.let { skill ->
        AlertDialog(
            onDismissRequest = { deletingSkill = null },
            title = { Text("Delete ${skill.title}?") },
            text = { Text("This removes the active skill. Pending proposals are retained for review history.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        val deleted = withContext(Dispatchers.IO) {
                            SkillManager.deleteSkill(context, skill.id)
                        }
                        if (!deleted) showError("Could not delete the skill")
                        deletingSkill = null
                        refresh()
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deletingSkill = null }) { Text("Cancel") } },
        )
    }

    reviewingProposal?.let { review ->
        ProposalReviewDialog(
            review = review,
            onDismiss = { reviewingProposal = null },
            onApprove = { title, description, instructions, reason, proposalWasEdited ->
                scope.launch {
                    val updated = if (proposalWasEdited) {
                        withContext(Dispatchers.IO) {
                            SkillManager.updateProposal(
                                context,
                                review.proposal.id,
                                title,
                                description,
                                instructions,
                                reason,
                                review.currentSkill?.updatedAt,
                            )
                        }
                    } else review.proposal
                    val approved = if (updated != null) {
                        withContext(Dispatchers.IO) {
                            SkillManager.approveProposal(context, review.proposal.id)
                        }
                    } else null
                    if (approved == null) showError("Could not approve the proposal. It may be stale.") else reviewingProposal = null
                    refresh()
                }
            },
            onReject = {
                scope.launch {
                    val rejected = withContext(Dispatchers.IO) {
                        SkillManager.rejectProposal(context, review.proposal.id)
                    }
                    if (!rejected) showError("Could not reject the proposal") else reviewingProposal = null
                    refresh()
                }
            },
        )
    }
}

@Composable
private fun SkillsEmptyState(title: String, message: String) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 40.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(Modifier.size(72.dp).clip(CircleShape).paper(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.AutoStories, null, Modifier.size(34.dp))
        }
        Spacer(Modifier.height(18.dp))
        Text(title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(message, style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
private fun SkillCard(
    skill: AssistantSkill,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(skill.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        skill.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Switch(checked = skill.enabled, onCheckedChange = onToggle)
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Edit")
                }
                TextButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Delete")
                }
            }
        }
    }
}

@Composable
private fun ProposalCard(
    proposal: SkillProposal,
    targetSkill: AssistantSkill?,
    onReview: () -> Unit,
) {
    val typeLabel = if (proposal.proposalType == "create") "New skill" else "Skill edit"
    val targetLabel = targetSkill?.title ?: proposal.proposedTitle
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(typeLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(4.dp))
            Text(targetLabel, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(proposal.reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            Text(
                "Created ${java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(proposal.createdAt))}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline,
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onReview) { Text("Review") }
        }
    }
}

@Composable
private fun SkillEditorDialog(
    title: String,
    initial: AssistantSkill?,
    onDismiss: () -> Unit,
    onSave: (String, String, String, Boolean) -> Unit,
) {
    var skillTitle by remember(initial?.id) { mutableStateOf(initial?.title.orEmpty()) }
    var description by remember(initial?.id) { mutableStateOf(initial?.description.orEmpty()) }
    var instructions by remember(initial?.id) { mutableStateOf(initial?.instructions.orEmpty()) }
    var enabled by remember(initial?.id) { mutableStateOf(initial?.enabled ?: true) }
    val valid = skillTitle.isNotBlank() && description.isNotBlank() && instructions.isNotBlank()

    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.9f),
            shape = RoundedCornerShape(20.dp),
        ) {
            Column(Modifier.fillMaxSize().padding(20.dp)) {
                Text(title, style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(14.dp))
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                ) {
                    OutlinedTextField(
                        value = skillTitle,
                        onValueChange = { skillTitle = it },
                        label = { Text("Title") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = { Text("Description / when to use") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = instructions,
                        onValueChange = { instructions = it },
                        label = { Text("Instructions") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                        minLines = 6,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(checked = enabled, onCheckedChange = { enabled = it })
                        Spacer(Modifier.width(8.dp))
                        Text("Enabled and visible to the AI")
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Button(
                        onClick = { onSave(skillTitle.trim(), description.trim(), instructions.trim(), enabled) },
                        enabled = valid,
                    ) { Text("Save") }
                }
            }
        }
    }
}

@Composable
private fun ProposalReviewDialog(
    review: ProposalReviewState,
    onDismiss: () -> Unit,
    onApprove: (String, String, String, String, Boolean) -> Unit,
    onReject: () -> Unit,
) {
    var title by remember(review.proposal.id) { mutableStateOf(review.proposal.proposedTitle) }
    var description by remember(review.proposal.id) { mutableStateOf(review.proposal.proposedDescription) }
    var instructions by remember(review.proposal.id) { mutableStateOf(review.proposal.proposedInstructions) }
    var reason by remember(review.proposal.id) { mutableStateOf(review.proposal.reason) }
    val valid = title.isNotBlank() && description.isNotBlank() && instructions.isNotBlank() && reason.isNotBlank()
    val proposalWasEdited = title != review.proposal.proposedTitle ||
        description != review.proposal.proposedDescription ||
        instructions != review.proposal.proposedInstructions ||
        reason != review.proposal.reason

    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier.fillMaxWidth().fillMaxHeight(0.92f),
            shape = RoundedCornerShape(20.dp),
        ) {
            Column(Modifier.fillMaxSize().padding(20.dp)) {
                val typeLabel = if (review.proposal.proposalType == "create") "New skill proposal" else "Skill edit proposal"
                Text(typeLabel, style = MaterialTheme.typography.headlineSmall)
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                ) {
                    if (review.currentSkill != null && review.proposal.baseUpdatedAt != null && review.proposal.baseUpdatedAt != review.currentSkill.updatedAt) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Info,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.tertiary,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                "This skill changed after the AI made its proposal. Review the current version before approving.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    if (review.currentSkill != null) {
                        Text("Current approved skill", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        Text(review.currentSkill.title, fontWeight = FontWeight.SemiBold)
                        Text(review.currentSkill.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(4.dp))
                        Text("Current instructions", style = MaterialTheme.typography.labelMedium)
                        Text(
                            review.currentSkill.instructions,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(8.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(8.dp))
                    }
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text("Proposed title") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = { Text("Proposed description / when to use") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = instructions,
                        onValueChange = { instructions = it },
                        label = { Text("Proposed instructions") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp),
                        minLines = 5,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = reason,
                        onValueChange = { reason = it },
                        label = { Text("AI reason") },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 2,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(onClick = onReject) { Text("Reject") }
                    Row {
                        TextButton(onClick = onDismiss) { Text("Cancel") }
                        Button(
                            onClick = {
                                onApprove(
                                    title.trim(),
                                    description.trim(),
                                    instructions.trim(),
                                    reason.trim(),
                                    proposalWasEdited,
                                )
                            },
                            enabled = valid,
                        ) { Text("Approve") }
                    }
                }
            }
        }
    }
}
