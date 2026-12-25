package top.aaa000111.maid.chat

import android.content.res.Configuration
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import top.aaa000111.maid.R
import top.aaa000111.maid.ui.theme.MaidTheme

/**
 * 底部独立的聊天输入组件，包含多行消息输入框、图片/文件附件选择与发送/停止按钮。
 */
@Composable
fun ChatInputBar(
    inputText: String,
    isGenerating: Boolean,
    onInputChanged: (String) -> Unit,
    onSendClick: () -> Unit,
    onStopClick: () -> Unit,
    modifier: Modifier = Modifier,
    hasPendingQuestion: Boolean = false,
    isPlanning: Boolean = false,
    pendingFileUris: List<String> = emptyList(),
    pendingImageUris: List<String> = emptyList(),
    onPickImagesClick: () -> Unit = {},
    onPickFilesClick: () -> Unit = {},
    onRemoveFileUri: (String) -> Unit = {},
    onRemoveImageUri: (String) -> Unit = {},
    isModelUpdating: Boolean = false,
    modelControls: @Composable () -> Unit = {},
    personaControl: @Composable () -> Unit = {},
    voiceInput: ChatVoiceInput? = null,
    isStopping: Boolean = false,
    taskSelected: Boolean = false,
    onToggleTask: (() -> Unit)? = null,
) {
    val hasAttachments = pendingFileUris.isNotEmpty() || pendingImageUris.isNotEmpty()
    val actions = chatInputActions(
        isGenerating = isGenerating,
        isStopping = isStopping,
        hasExternalInput = hasPendingQuestion || isPlanning,
        hasDraft = inputText.isNotBlank() || hasAttachments,
        isModelUpdating = isModelUpdating,
    )
    val allowEditingAndSend = actions.allowInput
    val showVoiceAction = voiceInput != null && !actions.showStop && !isModelUpdating &&
        !hasAttachments && inputText.isBlank()
    val isRecordingVoice = !actions.showStop && voiceInput?.recording == true
    val isProcessingVoice = !actions.showStop && voiceInput?.processing == true
    var previewingImageUri by rememberSaveable { mutableStateOf<String?>(null) }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (hasAttachments) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        pendingImageUris.forEach { uri ->
                            AttachmentPreviewChip(
                                label = formatAttachmentUriLabel(uri),
                                iconRes = R.drawable.ic_image,
                                enabled = allowEditingAndSend,
                                onClick = { previewingImageUri = uri },
                                onRemove = { onRemoveImageUri(uri) },
                            )
                        }
                        pendingFileUris.forEach { uri ->
                            AttachmentPreviewChip(
                                label = formatAttachmentUriLabel(uri),
                                iconRes = R.drawable.ic_attach_file,
                                enabled = allowEditingAndSend,
                                onClick = { onRemoveFileUri(uri) },
                                onRemove = { onRemoveFileUri(uri) },
                            )
                        }
                    }
                }

                // 输入框上方工具栏：左侧附件按钮，右侧人设和模型配置组选单。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        IconButton(
                            onClick = onPickImagesClick,
                            enabled = allowEditingAndSend,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_image),
                                contentDescription = stringResource(R.string.chat_attach_image),
                                modifier = Modifier.size(20.dp),
                            )
                        }

                        IconButton(
                            onClick = onPickFilesClick,
                            enabled = allowEditingAndSend,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_attach_file),
                                contentDescription = stringResource(R.string.chat_attach_file),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    if (onToggleTask != null) {
                        FilterChip(
                            selected = taskSelected,
                            enabled = allowEditingAndSend,
                            onClick = onToggleTask,
                            label = { Text(stringResource(R.string.chat_loop_task)) },
                        )
                    }
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    ) {
                        Box(modifier = Modifier.weight(1f, fill = false)) { personaControl() }
                        Box(modifier = Modifier.weight(1f, fill = false)) { modelControls() }
                    }
                }

                if (taskSelected || (onToggleTask != null && hasAttachments)) {
                    Text(
                        text = stringResource(
                            if (taskSelected) R.string.chat_loop_task_hint else R.string.chat_loop_attachments_hint,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (taskSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // 主输入区 + 发送/停止按钮
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = inputText,
                        onValueChange = onInputChanged,
                        modifier = Modifier.weight(1f),
                        trailingIcon = if (inputText.isNotEmpty() && allowEditingAndSend) {
                            {
                                IconButton(onClick = { onInputChanged("") }) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_close),
                                        contentDescription = stringResource(R.string.chat_clear_input),
                                    )
                                }
                            }
                        } else null,
                        placeholder = {
                            Text(
                                text = stringResource(
                                    when {
                                        hasPendingQuestion -> R.string.chat_input_placeholder_question
                                        isPlanning -> R.string.chat_input_placeholder_planning
                                        taskSelected -> R.string.chat_loop_task_placeholder
                                        else -> R.string.chat_input_placeholder
                                    },
                                ),
                            )
                        },
                        minLines = 1,
                        maxLines = 5,
                        shape = RoundedCornerShape(24.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surface,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                        ),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Sentences,
                        ),
                    )

                    // An answer or planner update can be sent while Stop remains available.
                    if (actions.showStop) {
                        val stopLabel = stringResource(
                            if (isStopping) R.string.chat_loop_cancelling else R.string.chat_loop_stop,
                        )
                        FilledIconButton(
                            onClick = onStopClick,
                            enabled = !isStopping,
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            ),
                            modifier = Modifier
                                .padding(bottom = 4.dp)
                                .size(48.dp)
                                .semantics { contentDescription = stopLabel },
                        ) {
                            if (isStopping) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(painterResource(R.drawable.ic_stop), contentDescription = null)
                            }
                        }
                    }
                    if (actions.allowInput) {
                        FilledIconButton(
                            onClick = {
                                if (isRecordingVoice || showVoiceAction) voiceInput.onClick() else onSendClick()
                            },
                            enabled = !isProcessingVoice && (isRecordingVoice || showVoiceAction || actions.canSend),
                            colors = if (isRecordingVoice) {
                                IconButtonDefaults.filledIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            } else {
                                IconButtonDefaults.filledIconButtonColors()
                            },
                            modifier = Modifier.padding(bottom = 4.dp).size(48.dp),
                        ) {
                            if (isProcessingVoice) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(
                                    painter = painterResource(
                                        when {
                                            isRecordingVoice -> R.drawable.ic_stop
                                            showVoiceAction -> R.drawable.ic_mic
                                            else -> R.drawable.ic_send
                                        },
                                    ),
                                    contentDescription = stringResource(
                                        when {
                                            isRecordingVoice -> R.string.chat_voice_stop
                                            showVoiceAction -> R.string.chat_voice_start
                                            taskSelected -> R.string.chat_loop_task_send
                                            else -> R.string.chat_send
                                        },
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val activePreviewUri = previewingImageUri
    if (activePreviewUri != null) {
        ZoomableImageViewerDialog(
            uri = activePreviewUri,
            title = formatAttachmentUriLabel(activePreviewUri),
            onDismiss = { previewingImageUri = null },
        )
    }
}

internal data class ChatInputActions(
    val allowInput: Boolean,
    val showStop: Boolean,
    val canSend: Boolean,
)

internal fun chatInputActions(
    isGenerating: Boolean,
    isStopping: Boolean,
    hasExternalInput: Boolean,
    hasDraft: Boolean,
    isModelUpdating: Boolean,
): ChatInputActions {
    val allowInput = !isStopping && (!isGenerating || hasExternalInput)
    return ChatInputActions(
        allowInput = allowInput,
        showStop = isGenerating || isStopping,
        canSend = allowInput && hasDraft && !isModelUpdating,
    )
}

@Composable
internal fun StopConversationDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_loop_stop_title)) },
        text = { Text(stringResource(R.string.chat_loop_stop_text)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.chat_loop_stop_confirm), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.chat_loop_stop_dismiss))
            }
        },
    )
}

@Composable
private fun AttachmentPreviewChip(
    label: String,
    iconRes: Int,
    enabled: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
) {
    InputChip(
        selected = true,
        enabled = enabled,
        onClick = onClick,
        label = {
            Text(
                text = label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 160.dp),
            )
        },
        leadingIcon = {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
        },
        trailingIcon = {
            Spacer(modifier = Modifier.width(2.dp))
            IconButton(
                onClick = onRemove,
                enabled = enabled,
                modifier = Modifier.size(18.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_close),
                    contentDescription = stringResource(R.string.chat_remove_attachment),
                    modifier = Modifier.size(14.dp),
                )
            }
        },
    )
}

internal fun formatAttachmentUriLabel(uri: String): String {
    val trimmed = uri.trim()
    val displayName = SessionAttachmentStorage.inferDisplayName(trimmed)
    return displayName.ifEmpty { trimmed }
}

@Preview(showBackground = true, name = "ChatInputBar - Light")
@Preview(showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES, name = "ChatInputBar - Dark")
@Composable
private fun ChatInputBarPreview() {
    MaidTheme(dynamicColor = false) {
        ChatInputBar(
            inputText = "帮我看看这张图和日志",
            pendingImageUris = listOf("content://media/external/images/media/1024"),
            pendingFileUris = listOf("content://com.android.providers.downloads/document/crash_log.txt"),
            isGenerating = false,
            onInputChanged = {},
            onSendClick = {},
            onStopClick = {},
        )
    }
}
