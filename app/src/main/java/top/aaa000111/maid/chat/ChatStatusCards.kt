package top.aaa000111.maid.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import top.aaa000111.maid.R
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiSnapshot
import top.aaa000111.maid.agent.loop.subagent.SubagentStatus
import top.aaa000111.maid.agent.loop.subagent.SubagentUiState
import top.aaa000111.maid.androidtool.AndroidPrivilege
import top.aaa000111.maid.androidtool.ToolsetPermissionCatalog
import top.aaa000111.maid.ui.theme.MaidTheme

@Composable
internal fun ToolStatusCard(item: ChatItem.ToolStatusItem, isActive: Boolean) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (item.isCompleted || !isActive) {
                Icon(
                    painter = painterResource(R.drawable.ic_build),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
            } else {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    text = item.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = stringResource(
                    when {
                        item.isCompleted -> R.string.chat_loop_tool_ended
                        isActive -> R.string.chat_tool_running
                        else -> R.string.chat_loop_tool_interrupted
                    },
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PermissionRequestCard(
    item: ChatItem.PermissionRequestItem,
    isActive: Boolean,
    onConfirm: () -> Unit,
    onRequestPrivilege: (AndroidPrivilege) -> Unit,
) {
    val awaitingConfirmation = isActive && !item.isCompleted
    val badgeText = when {
        !item.isCompleted && !isActive -> stringResource(R.string.chat_loop_permission_inactive)
        !item.isCompleted -> stringResource(R.string.chat_permission_request_badge_pending)
        item.isGranted -> stringResource(R.string.chat_permission_request_badge_granted)
        else -> stringResource(R.string.chat_permission_request_badge_denied)
    }
    val badgeColor = when {
        !item.isCompleted -> MaterialTheme.colorScheme.secondaryContainer
        item.isGranted -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.errorContainer
    }
    val badgeContentColor = when {
        !item.isCompleted -> MaterialTheme.colorScheme.onSecondaryContainer
        item.isGranted -> MaterialTheme.colorScheme.onPrimaryContainer
        else -> MaterialTheme.colorScheme.onErrorContainer
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_build),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = stringResource(R.string.chat_permission_request_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = badgeColor,
                    contentColor = badgeContentColor,
                ) {
                    Text(
                        text = badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Text(
                text = stringResource(
                    R.string.chat_permission_request_body,
                    item.toolsetTitle.ifBlank { item.toolsetId },
                    item.toolsetId,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )

            if (item.toolsetDescription.isNotBlank()) {
                Text(
                    text = item.toolsetDescription,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (awaitingConfirmation) {
                Text(
                    text = stringResource(R.string.chat_permission_request_quick_grant_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item.requiredPrivileges.forEach { privilege ->
                    val isMatched = privilege in item.matchedPrivileges
                    AssistChip(
                        onClick = {
                            if (awaitingConfirmation) {
                                onRequestPrivilege(privilege)
                            }
                        },
                        enabled = awaitingConfirmation,
                        label = {
                            Text(
                                text = ToolsetPermissionCatalog.privilegeDisplayName(privilege),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        },
                        leadingIcon = if (isMatched) {
                            {
                                Icon(
                                    painter = painterResource(R.drawable.ic_check),
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        } else {
                            null
                        },
                    )
                }
            }

            if (item.isCompleted && item.resultSummary.isNotBlank()) {
                val resultContainerColor = if (item.isGranted) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
                } else {
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
                }
                val resultContentColor = if (item.isGranted) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onErrorContainer
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = resultContainerColor,
                    contentColor = resultContentColor,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = item.resultSummary,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }

            if (awaitingConfirmation) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Button(onClick = onConfirm) {
                        Text(text = stringResource(R.string.chat_permission_request_confirm))
                    }
                }
            }
        }
    }
}

@Composable
internal fun SystemNoticeCard(item: ChatItem.SystemNoticeItem) {
    val containerColor = if (item.isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest
    }
    val contentColor = if (item.isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = containerColor,
        contentColor = contentColor,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = item.message,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        )
    }
}

@Composable
internal fun AgentLoopStatus(
    status: AgentLoopUiSnapshot,
    sessionState: ChatSessionState = ChatSessionState.Idle,
    activeToolName: String? = null,
    waitingForApproval: Boolean = false,
    onRetry: (() -> Unit)? = null,
    onResume: (() -> Unit)? = null,
    onDismissResume: (() -> Unit)? = null,
) {
    if (status.phase == AgentLoopUiPhase.Idle && !status.canRetry && !status.resumePending) return
    val interactive = status.canStop && (waitingForApproval || sessionState is ChatSessionState.WaitingAnswer)
    val message = when {
        status.canStop && sessionState is ChatSessionState.WaitingAnswer ->
            stringResource(R.string.chat_waiting_answer_status)
        status.canStop && waitingForApproval -> stringResource(R.string.chat_loop_waiting_approval)
        else -> loopStatusText(status, activeToolName)
    }
    val tint = when {
        status.phase == AgentLoopUiPhase.Failed -> MaterialTheme.colorScheme.error
        status.isRunning -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (status.isRunning && !interactive) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    painter = painterResource(
                        when {
                            interactive -> R.drawable.ic_chat_session
                            status.phase == AgentLoopUiPhase.Completed -> R.drawable.ic_check
                            status.phase == AgentLoopUiPhase.Failed -> R.drawable.ic_close
                            else -> R.drawable.ic_stop
                        },
                    ),
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(16.dp),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                if (message.isNotBlank()) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = tint,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (status.phase == AgentLoopUiPhase.WaitingModel && status.summary.isNotBlank()) {
                    Text(
                        text = stringResource(R.string.chat_loop_summary, status.summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (status.phase == AgentLoopUiPhase.Interrupted) {
                    Text(
                        text = stringResource(R.string.chat_loop_interrupted_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (!status.isRunning && (status.canRetry || status.resumePending)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (status.canRetry && onRetry != null) {
                    OutlinedButton(onClick = onRetry) {
                        Text(stringResource(R.string.chat_loop_retry))
                    }
                }
                if (status.resumePending && onResume != null) {
                    OutlinedButton(onClick = onResume) {
                        Text(stringResource(R.string.chat_loop_resume))
                    }
                }
                if (status.resumePending && onDismissResume != null) {
                    TextButton(onClick = onDismissResume) {
                        Text(stringResource(R.string.chat_loop_dismiss_resume))
                    }
                }
            }
        }
    }
}

@Composable
internal fun SubagentPanel(
    subagents: List<SubagentUiState>,
    onCancelSubagent: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (subagents.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    val activeCount = subagents.count { it.isActive }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 1.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (activeCount > 0) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(
                            painter = painterResource(R.drawable.ic_build),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Text(
                        text = stringResource(R.string.chat_subagents_header, activeCount, subagents.size),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Icon(
                    painter = painterResource(R.drawable.ic_expand_more),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    subagents.forEach { sub ->
                        SubagentRow(subagent = sub, onCancel = { onCancelSubagent(sub.taskId) })
                    }
                }
            }
        }
    }
}

@Composable
private fun SubagentRow(
    subagent: SubagentUiState,
    onCancel: () -> Unit,
) {
    var showDetail by rememberSaveable(subagent.taskId) { mutableStateOf(false) }
    val statusText = when (subagent.status) {
        SubagentStatus.QUEUED -> stringResource(R.string.chat_subagent_status_queued)
        SubagentStatus.RUNNING -> stringResource(R.string.chat_subagent_status_running, subagent.currentRound.coerceAtLeast(1))
        SubagentStatus.COMPLETED -> stringResource(R.string.chat_subagent_status_completed)
        SubagentStatus.PARTIAL -> stringResource(R.string.chat_subagent_status_partial)
        SubagentStatus.FAILED -> stringResource(R.string.chat_subagent_status_failed)
        SubagentStatus.CANCELLED -> stringResource(R.string.chat_subagent_status_cancelled)
        SubagentStatus.TIMEOUT -> stringResource(R.string.chat_subagent_status_timeout)
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { showDetail = !showDetail },
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = subagent.title,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (subagent.status == SubagentStatus.FAILED || subagent.status == SubagentStatus.TIMEOUT) {
                            MaterialTheme.colorScheme.error
                        } else if (subagent.isActive) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
                if (subagent.isStoppable) {
                    TextButton(onClick = onCancel) {
                        Text(
                            text = stringResource(R.string.chat_subagent_stop),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
            if (subagent.isActive && subagent.outputPreview.isNotBlank()) {
                Text(
                    text = subagent.outputPreview,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            AnimatedVisibility(visible = showDetail) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = subagent.task,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val body = subagent.resultText ?: subagent.errorMessage
                    if (!body.isNullOrBlank()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        Text(
                            text = body.take(1_000),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun loopStatusText(status: AgentLoopUiSnapshot, activeToolName: String?): String = when (status.phase) {
    AgentLoopUiPhase.Idle -> ""
    AgentLoopUiPhase.WaitingModel -> stringResource(R.string.chat_loop_waiting_model)
    AgentLoopUiPhase.Streaming -> stringResource(R.string.chat_loop_streaming)
    AgentLoopUiPhase.WaitingTools -> {
        val waiting = if (status.pendingTools > 1) {
            stringResource(R.string.chat_loop_waiting_tools_count, status.pendingTools)
        } else {
            stringResource(R.string.chat_loop_waiting_tools)
        }
        when {
            activeToolName.isNullOrBlank() -> waiting
            status.round == null -> stringResource(R.string.chat_calling_tool_status, activeToolName)
            else -> stringResource(R.string.chat_loop_tool_name, waiting, activeToolName)
        }
    }
    AgentLoopUiPhase.Yielding -> stringResource(R.string.chat_loop_yielding)
    AgentLoopUiPhase.Cancelling -> stringResource(R.string.chat_loop_cancelling)
    AgentLoopUiPhase.Completed -> stringResource(R.string.chat_loop_completed)
    AgentLoopUiPhase.Failed -> stringResource(R.string.chat_loop_failed)
    AgentLoopUiPhase.Cancelled -> stringResource(R.string.chat_loop_cancelled)
    AgentLoopUiPhase.Interrupted -> stringResource(R.string.chat_loop_interrupted)
}

@Preview(showBackground = true, widthDp = 320, name = "Agent - Status")
@Composable
private fun AgentLoopStatusPreview() {
    MaidTheme(dynamicColor = false) {
        Surface {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AgentLoopUiPhase.entries.forEach { phase ->
                    AgentLoopStatus(AgentLoopUiSnapshot("sample", phase, pendingTools = 2))
                }
            }
        }
    }
}
