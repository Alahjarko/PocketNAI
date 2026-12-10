package net.pocketnai.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import net.pocketnai.domain.chat.SkillProposal
import net.pocketnai.ui.common.AnimatedDisclosure
import net.pocketnai.ui.settings.SettingsCard
import net.pocketnai.ui.settings.SettingsEditorSheet

private data class SkillProposalCardState(
    val busy: Boolean,
    val canUndo: Boolean,
    val pinned: Boolean,
    val existsInLibrary: Boolean,
    val enabledInLibrary: Boolean,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatSkillProposalCard(
    entryId: String,
    proposal: SkillProposal,
    vm: ChatViewModel,
) {
    val savedId = proposal.savedSkillId
    val cardStateFlow = remember(vm, entryId, proposal.proposalId, savedId) {
        vm.state.map { s ->
            val libraryMatch = savedId?.let { id -> s.skills.firstOrNull { it.id == id } }
            SkillProposalCardState(
                busy = s.busy || s.switchingConversation,
                canUndo = s.lastAppliedSkill?.let { it.entryId == entryId && it.proposalId == proposal.proposalId } == true,
                pinned = savedId != null && savedId in s.pinnedSkillIds,
                existsInLibrary = libraryMatch != null,
                enabledInLibrary = libraryMatch?.enabled == true,
            )
        }.distinctUntilChanged()
    }
    val initialState = remember(vm, entryId, proposal.proposalId, savedId) {
        val s = vm.state.value
        val libraryMatch = savedId?.let { id -> s.skills.firstOrNull { it.id == id } }
        SkillProposalCardState(
            busy = s.busy || s.switchingConversation,
            canUndo = s.lastAppliedSkill?.let { it.entryId == entryId && it.proposalId == proposal.proposalId } == true,
            pinned = savedId != null && savedId in s.pinnedSkillIds,
            existsInLibrary = libraryMatch != null,
            enabledInLibrary = libraryMatch?.enabled == true,
        )
    }
    val cardState by cardStateFlow.collectAsStateWithLifecycle(initialValue = initialState)
    var expanded by remember(proposal.proposalId) { mutableStateOf(false) }
    var editing by remember(proposal.proposalId) { mutableStateOf(false) }
    val isCollapsible = remember(proposal.body) {
        proposal.body.length > 200 || proposal.body.lineSequence().take(5).count() > 4
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("chat-skill-proposal"),
    ) {
        Column(
            modifier = Modifier
                .padding(16.dp)
                .animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Extension,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = proposal.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val (badgeLabel, badgeContainer, badgeContent) = when {
                    savedId != null -> Triple(
                        "已保存",
                        MaterialTheme.colorScheme.primaryContainer,
                        MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    proposal.updatingBuiltIn -> Triple(
                        "覆盖内置",
                        MaterialTheme.colorScheme.tertiaryContainer,
                        MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                    proposal.updatingExisting -> Triple(
                        "更新技能",
                        MaterialTheme.colorScheme.secondaryContainer,
                        MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    else -> Triple(
                        "新建技能",
                        MaterialTheme.colorScheme.surfaceContainerHighest,
                        MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Surface(shape = CircleShape, color = badgeContainer) {
                    Text(
                        text = badgeLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeContent,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }

            Text(
                text = proposal.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )

            val displayId = savedId ?: proposal.skillId
            if (displayId != null) {
                Text(
                    text = "技能 ID：$displayId",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (proposal.updatingBuiltIn && savedId == null) {
                Text(
                    text = "保存后会覆盖内置默认内容，可随时在技能管理中恢复默认",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (expanded || !isCollapsible) {
                        SelectionContainer {
                            Text(
                                text = proposal.body,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    } else {
                        Text(
                            text = proposal.body,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (isCollapsible) {
                        TextButton(
                            onClick = { expanded = !expanded },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.testTag("chat-skill-proposal-toggle"),
                        ) {
                            Text(if (expanded) "收起指南正文" else "展开完整指南（${proposal.body.length} 字）")
                        }
                    }
                }
            }

            if (savedId == null) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = { vm.applySkillProposal(entryId, proposal, pinToConversation = false) },
                        enabled = !cardState.busy,
                        modifier = Modifier.testTag("chat-skill-proposal-save"),
                    ) {
                        Text(
                            when {
                                proposal.updatingBuiltIn -> "覆盖内置技能"
                                proposal.updatingExisting -> "更新技能"
                                else -> "保存到技能库"
                            },
                        )
                    }
                    FilledTonalButton(
                        onClick = { vm.applySkillProposal(entryId, proposal, pinToConversation = true) },
                        enabled = !cardState.busy,
                        modifier = Modifier.testTag("chat-skill-proposal-save-pin"),
                    ) {
                        Text("保存并挂载")
                    }
                    TextButton(
                        onClick = { editing = true },
                        enabled = !cardState.busy,
                        modifier = Modifier.testTag("chat-skill-proposal-edit"),
                    ) {
                        Text("编辑")
                    }
                }
            }

            AnimatedDisclosure(savedId != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = if (cardState.pinned) "已保存并挂载到本轮" else "已保存到技能库",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (cardState.existsInLibrary) {
                            TextButton(
                                onClick = {
                                    val idNow = savedId ?: return@TextButton
                                    if (!cardState.enabledInLibrary) vm.setSkillEnabled(idNow, true)
                                    vm.togglePinnedSkill(idNow)
                                },
                                enabled = !cardState.busy && savedId != null,
                                modifier = Modifier.testTag("chat-skill-proposal-pin-toggle"),
                            ) {
                                Text(if (cardState.pinned) "取消本轮挂载" else "挂载到本轮")
                            }
                        }
                        TextButton(
                            onClick = { editing = true },
                            enabled = !cardState.busy && savedId != null,
                        ) {
                            Text("编辑")
                        }
                        if (cardState.canUndo) {
                            TextButton(
                                onClick = { vm.undoSkillProposal(entryId, proposal.proposalId) },
                                enabled = !cardState.busy,
                                modifier = Modifier.testTag("chat-skill-proposal-undo"),
                            ) {
                                Text("撤销保存")
                            }
                        }
                    }
                }
            }
        }
    }

    if (editing) {
        var name by remember(proposal.proposalId, proposal.name) { mutableStateOf(proposal.name) }
        var description by remember(proposal.proposalId, proposal.description) { mutableStateOf(proposal.description) }
        var body by remember(proposal.proposalId, proposal.body) { mutableStateOf(proposal.body) }
        var pinAfterSave by remember(proposal.proposalId) { mutableStateOf(cardState.pinned) }
        var localError by remember { mutableStateOf<String?>(null) }
        val canSave = !cardState.busy && name.isNotBlank() && description.isNotBlank() && body.isNotBlank()

        SettingsEditorSheet(
            title = when {
                proposal.updatingBuiltIn -> "编辑内置技能建议"
                proposal.updatingExisting || savedId != null -> "编辑技能修改建议"
                else -> "编辑新技能建议"
            },
            icon = Icons.Outlined.Extension,
            onDismiss = { editing = false },
            saveLabel = if (pinAfterSave) "保存并挂载" else "保存到技能库",
            saveEnabled = canSave,
            onSave = {
                val saved = vm.applySkillProposal(
                    entryId = entryId,
                    proposal = proposal,
                    editedName = name,
                    editedDescription = description,
                    editedBody = body,
                    pinToConversation = pinAfterSave,
                )
                if (saved == null) {
                    localError = vm.state.value.error ?: "保存失败，请检查技能内容"
                    false
                } else {
                    true
                }
            },
        ) {
            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val targetId = savedId ?: proposal.skillId
                    if (targetId != null) {
                        Text(
                            text = if (proposal.updatingBuiltIn) {
                                "技能 ID：$targetId（保存后将覆盖内置默认内容，可随时在技能管理中恢复默认）"
                            } else {
                                "技能 ID：$targetId"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(48); localError = null },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("技能名称") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it.take(200); localError = null },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("一句话触发说明") },
                        minLines = 2,
                        maxLines = 3,
                    )
                    OutlinedTextField(
                        value = body,
                        onValueChange = { body = it; localError = null },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp),
                        label = { Text("技能指南正文（Markdown）") },
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Checkbox(
                            checked = pinAfterSave,
                            onCheckedChange = { pinAfterSave = it },
                        )
                        Text(
                            text = "保存后立即挂载到当前对话",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
            localError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
