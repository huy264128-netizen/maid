package top.aaa000111.maid.agent.loop.persistence

import kotlinx.serialization.json.JsonElement
import top.aaa000111.maid.chat.ChatItem
import top.aaa000111.maid.chat.PersistedChatSession

/**
 * 从已解码的原会话读取可选的 agentSnapshot。字段损坏时返回 null，原会话仍由原仓库保留。
 * 缺字段时仅投影已有对话和附件 ID，绝不从显示卡片猜测调用 ID、模型绑定或授权结果。
 * 原 Koog 历史、URI 和权限卡片不变；这个投影不能用于重建模型请求或恢复任务队列。
 */
fun PersistedChatSession.restoreAgentSnapshot(
    expectedSessionId: String,
    agentSnapshot: JsonElement? = null,
): AgentSessionSnapshot? {
    if (id != expectedSessionId) return null
    if (agentSnapshot != null) return AgentSnapshotCodec.restore(expectedSessionId, agentSnapshot)
    val saved = try {
        this.agentSnapshot?.forRestore(expectedSessionId)
    } catch (_: IllegalArgumentException) {
        return null
    }
    // Production stores only status and model selection. Project full messages from the original cards.
    if (saved != null && (saved.messages.isNotEmpty() || saved.tasks.isNotEmpty())) return saved

    val ids = attachments.map { it.normalizedId }
    val registered = ids.toSet()
    val idsByUri = buildMap {
        for (attachment in attachments) {
            putIfAbsent(attachment.normalizedUri, attachment.normalizedId)
            putIfAbsent(attachment.normalizedOriginalUri, attachment.normalizedId)
        }
    }
    fun references(known: List<String>, files: List<String>, images: List<String>): List<String> {
        if (known.isNotEmpty()) return known.filter { it in registered }.distinct()
        return (files + images).mapNotNull { idsByUri[it.trim()] }.distinct()
    }

    // 旧卡片没有运行编号。早期未完成的卡片不能改变后续对话的状态。
    val interrupted = when (val last = items.lastOrNull()) {
        is ChatItem.AssistantMessage -> last.isStreaming
        is ChatItem.ToolStatusItem -> !last.isCompleted
        is ChatItem.PermissionRequestItem -> !last.isCompleted
        else -> false
    }
    val messages = items.mapNotNull { item ->
        when (item) {
            is ChatItem.UserMessage -> SnapshotMessage(
                id, item.id, SnapshotRole.USER, item.content,
                references(item.attachmentIds, item.fileUris, item.imageUris),
                createdAtMillis = item.createdAtMillis,
            )
            is ChatItem.AssistantMessage -> {
                if (item.isStreaming) return@mapNotNull null
                SnapshotMessage(
                    id, item.id, SnapshotRole.ASSISTANT, item.markdown,
                    references(item.attachmentIds, item.fileUris, item.imageUris),
                    createdAtMillis = item.createdAtMillis,
                )
            }
            else -> null
        }
    }
    return try {
        AgentSessionSnapshot(
            sessionId = id,
            messages = messages,
            attachmentIds = ids,
            model = saved?.model,
            status = saved?.status ?: if (interrupted) SnapshotRunStatus.INTERRUPTED else SnapshotRunStatus.IDLE,
        ).forRestore(expectedSessionId)
    } catch (_: IllegalArgumentException) {
        null
    }
}
