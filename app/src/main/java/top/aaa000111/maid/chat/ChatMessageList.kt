package top.aaa000111.maid.chat

import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.jeziellago.compose.markdowntext.MarkdownText
import kotlinx.coroutines.flow.first
import top.aaa000111.maid.R
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiSnapshot
import top.aaa000111.maid.androidtool.AndroidPrivilege

/**
 * 中间可上下滚动的聊天内容区域，按消息类型渲染用户气泡、Markdown 回复、工具状态与系统提示组件，
 * 并支持点击图片放大及双指缩放、拖拽平移、双击缩放/还原等简单手势操作。
 */
@Composable
fun ChatMessageList(
    items: List<ChatItem>,
    isGenerating: Boolean,
    isModelConfigured: Boolean,
    modifier: Modifier = Modifier,
    sessionState: ChatSessionState = ChatSessionState.Idle,
    activeToolName: String? = null,
    sessionAttachments: List<SessionAttachment> = emptyList(),
    onConfirmPermissionRequest: (String) -> Unit = {},
    onRequestPrivilege: (AndroidPrivilege) -> Unit = {},
    onOpenFile: ((attachmentId: String?, fileName: String, uri: String, fallbackUri: String) -> Unit)? = null,
    onRetry: (() -> Unit)? = null,
    onResume: (() -> Unit)? = null,
    onDismissResume: (() -> Unit)? = null,
    loopStatus: AgentLoopUiSnapshot = legacyLoopStatus(
        sessionId = "",
        items = items,
        isGenerating = isGenerating,
        activeTools = if (activeToolName.isNullOrBlank()) 0 else 1,
    ),
) {
    val context = LocalContext.current
    val listState = rememberLazyListState()
    var previewingImageUri by rememberSaveable { mutableStateOf<String?>(null) }

    val effectiveOpenFile: (String?, String, String, String) -> Unit = remember(onOpenFile, context) {
        { attachmentId, fileName, uri, fallbackUri ->
            if (onOpenFile != null) {
                onOpenFile(attachmentId, fileName, uri, fallbackUri)
            } else {
                SessionFileOpener.openFile(
                    context = context,
                    uri = uri,
                    fileName = fileName,
                    fallbackUri = fallbackUri,
                )
            }
        }
    }

    val last = items.lastOrNull()
    val streamingItem = (last as? ChatItem.AssistantMessage)?.takeIf { it.isStreaming }
    val preview = loopStatus.previewMessage(last)
    val extraPreview = preview?.takeIf { streamingItem == null }
    val hasStatus = loopStatus.phase != AgentLoopUiPhase.Idle || loopStatus.canRetry || loopStatus.resumePending
    val tail = items.lastIndex + (if (hasStatus) 1 else 0) + (if (extraPreview != null) 1 else 0)
    var followTail by remember { mutableStateOf(true) }
    val dragging by listState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragging) {
        if (dragging) {
            followTail = false
        } else if (!followTail) {
            snapshotFlow { !listState.isScrollInProgress && !listState.canScrollForward }.first { it }
            followTail = true
        }
    }
    LaunchedEffect(last?.id) {
        if (last is ChatItem.UserMessage) followTail = true
    }
    LaunchedEffect(tail, last?.id, loopStatus.phase, preview?.markdown?.length, streamingItem?.markdown?.length, followTail) {
        if (tail >= 0 && followTail && !dragging) listState.scrollToItem(tail)
    }

    if (items.isEmpty() && !hasStatus) {
        ChatEmptyState(
            isModelConfigured = isModelConfigured,
            modifier = modifier,
        )
        return
    }

    val attachmentByUriOrId = remember(sessionAttachments) {
        buildMap {
            sessionAttachments.forEach { att ->
                put(att.id, att)
                put(att.uri, att)
                put(att.originalUri, att)
            }
        }
    }

    val activeTurn = remember(items, sessionState, loopStatus.canStop) {
        items.activeTurnIndices(sessionState, loopStatus.canStop)
    }
    val waitingForApproval = remember(items, activeTurn) {
        activeTurn.any { index ->
            val item = items[index]
            item is ChatItem.PermissionRequestItem && !item.isCompleted
        }
    }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        itemsIndexed(items = items, key = { _, item -> item.id }) { index, item ->
            when (item) {
                is ChatItem.UserMessage -> UserMessageCard(
                    item = item,
                    attachmentLookup = attachmentByUriOrId,
                    onImageClick = { uri -> previewingImageUri = uri },
                    onFileClick = effectiveOpenFile,
                )
                is ChatItem.AssistantMessage -> AssistantMessageCard(
                    item = if (item === streamingItem && preview != null) preview else item,
                    attachmentLookup = attachmentByUriOrId,
                    onImageClick = { uri -> previewingImageUri = uri },
                    onFileClick = effectiveOpenFile,
                )
                is ChatItem.ToolStatusItem -> ToolStatusCard(
                    item = item,
                    isActive = index in activeTurn,
                )
                is ChatItem.PermissionRequestItem -> PermissionRequestCard(
                    item = item,
                    isActive = index in activeTurn,
                    onConfirm = { onConfirmPermissionRequest(item.id) },
                    onRequestPrivilege = onRequestPrivilege,
                )
                is ChatItem.FileCardItem -> FileMessageCard(
                    item = item,
                    attachmentLookup = attachmentByUriOrId,
                    onImageClick = { uri -> previewingImageUri = uri },
                    onOpenFile = effectiveOpenFile,
                )
                is ChatItem.SystemNoticeItem -> SystemNoticeCard(item = item)
            }
        }

        if (extraPreview != null) {
            item(key = -2L) { AssistantMessageCard(item = extraPreview) }
        }
        if (hasStatus) {
            item(key = -1L) {
                AgentLoopStatus(
                    status = loopStatus,
                    sessionState = sessionState,
                    activeToolName = activeToolName,
                    waitingForApproval = waitingForApproval,
                    onRetry = onRetry,
                    onResume = onResume,
                    onDismissResume = onDismissResume,
                )
            }
        }
    }

    val activePreviewUri = previewingImageUri
    if (activePreviewUri != null) {
        val matchedAttachment = attachmentByUriOrId[activePreviewUri]
        val effectiveUri = matchedAttachment?.uri ?: activePreviewUri
        val titleText = matchedAttachment?.let { "${it.id} · ${it.normalizedFileName}" }
            ?: formatAttachmentUriLabel(activePreviewUri)
        ZoomableImageViewerDialog(
            uri = effectiveUri,
            fallbackUri = matchedAttachment?.originalUri ?: activePreviewUri,
            title = titleText,
            onDismiss = { previewingImageUri = null },
        )
    }
}

@Composable
private fun ChatEmptyState(
    isModelConfigured: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_chat_session),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier
                        .padding(16.dp)
                        .size(28.dp),
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.chat_empty_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(R.string.chat_empty_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (!isModelConfigured) {
                Spacer(modifier = Modifier.height(4.dp))
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        text = stringResource(R.string.chat_empty_missing_key_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun UserMessageCard(
    item: ChatItem.UserMessage,
    attachmentLookup: Map<String, SessionAttachment> = emptyMap(),
    onImageClick: (String) -> Unit = {},
    onFileClick: (attachmentId: String?, fileName: String, uri: String, fallbackUri: String) -> Unit = { _, _, _, _ -> },
) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.CenterEnd,
    ) {
        Surface(
            shape = RoundedCornerShape(
                topStart = 20.dp,
                topEnd = 20.dp,
                bottomStart = 20.dp,
                bottomEnd = 6.dp,
            ),
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.widthIn(max = 310.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (item.imageUris.isNotEmpty() || item.fileUris.isNotEmpty()) {
                    MessageAttachmentsSection(
                        imageUris = item.imageUris,
                        fileUris = item.fileUris,
                        attachmentLookup = attachmentLookup,
                        onImageClick = onImageClick,
                        onFileClick = onFileClick,
                    )
                }
                if (item.content.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = item.content,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantMessageCard(
    item: ChatItem.AssistantMessage,
    attachmentLookup: Map<String, SessionAttachment> = emptyMap(),
    onImageClick: (String) -> Unit = {},
    onFileClick: (attachmentId: String?, fileName: String, uri: String, fallbackUri: String) -> Unit = { _, _, _, _ -> },
) {
    Surface(
        shape = RoundedCornerShape(
            topStart = 6.dp,
            topEnd = 20.dp,
            bottomStart = 20.dp,
            bottomEnd = 20.dp,
        ),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val headerText = when {
                item.provider != null -> {
                    val providerName = stringResource(item.provider.displayNameRes)
                    if (item.modelId.isNullOrBlank()) {
                        providerName
                    } else {
                        "$providerName · ${item.modelId}"
                    }
                }
                !item.senderLabel.isNullOrBlank() -> item.senderLabel
                !item.modelId.isNullOrBlank() -> item.modelId
                else -> stringResource(R.string.app_name)
            }
            Text(
                text = headerText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            if (item.isStreaming && item.markdown.isNotBlank()) {
                // Deltas can contain unfinished links and code fences. Render Markdown only after commit.
                SelectionContainer {
                    Text(
                        text = item.markdown,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else if (item.markdown.isNotBlank()) {
                MarkdownText(
                    markdown = item.markdown,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    linkColor = MaterialTheme.colorScheme.primary,
                    syntaxHighlightColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    syntaxHighlightTextColor = MaterialTheme.colorScheme.onSurface,
                    headingBreakColor = MaterialTheme.colorScheme.outlineVariant,
                    isTextSelectable = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (item.imageUris.isNotEmpty() || item.fileUris.isNotEmpty()) {
                MessageAttachmentsSection(
                    imageUris = item.imageUris,
                    fileUris = item.fileUris,
                    attachmentLookup = attachmentLookup,
                    onImageClick = onImageClick,
                    onFileClick = onFileClick,
                )
            }
        }
    }
}
