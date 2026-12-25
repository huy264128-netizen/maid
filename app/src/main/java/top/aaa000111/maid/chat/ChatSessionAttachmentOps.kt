package top.aaa000111.maid.chat

import top.aaa000111.maid.agent.ChatAgentReply

/**
 * 保存其他模型或后台任务向用户发起的提问。
 *
 * @property content 向用户展示的提问文本（支持 Markdown）。
 * @property fileUris 提问附带的文件 URI 列表。
 * @property imageUris 提问附带的图片 URI 列表。
 * @property onInputAnswer 接收完整用户输入（文本、文件 URI、图片 URI）的可选回调函数。
 * @property onAnswer 接收用户回答文本的回调函数。
 */
data class Question(
    val content: String,
    val fileUris: List<String> = emptyList(),
    val imageUris: List<String> = emptyList(),
    val onInputAnswer: ((UserInput) -> Unit)? = null,
    val onAnswer: (String) -> Unit = {},
) {
    val normalizedFileUris: List<String>
        get() = fileUris.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    val normalizedImageUris: List<String>
        get() = imageUris.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    val hasAttachments: Boolean
        get() = normalizedFileUris.isNotEmpty() || normalizedImageUris.isNotEmpty()

    internal fun dispatchAnswer(userInput: UserInput) {
        val normalized = userInput.normalized()
        onInputAnswer?.invoke(normalized)
        onAnswer(normalized.text)
    }
}

/**
 * [ChatSession.input] 的处理结果。
 */
sealed interface ChatInputResult {
    data class QuestionAnswered(
        val question: Question,
        val answer: String,
        val input: UserInput = UserInput(text = answer),
    ) : ChatInputResult

    data class QueuedForPlanner(
        val input: UserInput,
        val checkpointIndex: Int,
        val queuedCount: Int,
    ) : ChatInputResult

    data class ModelReplied(
        val reply: ChatAgentReply,
    ) : ChatInputResult
}

/**
 * 将外部文件移入 [ChatSession] 内部目录后的返回结果，同时包含已注册的 [SessionAttachment] 与底层文件转移详情。
 */
data class SessionFileMoveResult(
    val attachment: SessionAttachment,
    val transfer: SessionFileTransferResult,
)

internal object ChatAttachmentListOps {

    fun mergeNormalizedUris(
        existing: Iterable<String>,
        incoming: Iterable<String>,
    ): List<String> {
        val result = LinkedHashSet<String>()
        existing.forEach { raw ->
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) result.add(trimmed)
        }
        incoming.forEach { raw ->
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) result.add(trimmed)
        }
        return result.toList()
    }

    fun mergeAttachmentsWithUris(
        existing: Iterable<SessionAttachment>,
        fileUris: Iterable<String> = emptyList(),
        imageUris: Iterable<String> = emptyList(),
        fileDescriptions: Map<String, String> = emptyMap(),
        imageDescriptions: Map<String, String> = emptyMap(),
        fileNames: Map<String, String> = emptyMap(),
        imageNames: Map<String, String> = emptyMap(),
    ): List<SessionAttachment> {
        var currentList = existing.map { it.normalized() }.filter { it.id.isNotEmpty() && it.uri.isNotEmpty() }
        imageUris.forEach { rawUri ->
            val trimmed = rawUri.trim()
            if (trimmed.isNotEmpty()) {
                currentList = upsertAttachmentInList(
                    existing = currentList,
                    uri = trimmed,
                    isImage = true,
                    description = imageDescriptions[trimmed].orEmpty(),
                    fileName = imageNames[trimmed].orEmpty(),
                ).first
            }
        }
        fileUris.forEach { rawUri ->
            val trimmed = rawUri.trim()
            if (trimmed.isNotEmpty()) {
                currentList = upsertAttachmentInList(
                    existing = currentList,
                    uri = trimmed,
                    isImage = false,
                    description = fileDescriptions[trimmed].orEmpty(),
                    fileName = fileNames[trimmed].orEmpty(),
                ).first
            }
        }
        return currentList
    }

    fun upsertAttachmentInList(
        existing: List<SessionAttachment>,
        uri: String,
        isImage: Boolean,
        description: String = "",
        preferredId: String? = null,
        fileName: String = "",
        originalUri: String = uri,
        replaceExistingUri: Boolean = false,
    ): Pair<List<SessionAttachment>, SessionAttachment> {
        val trimmedUri = uri.trim()
        val trimmedOriginal = originalUri.trim().ifEmpty { trimmedUri }
        val trimmedDesc = description.trim()
        val trimmedName = fileName.trim()
        val matchedIndex = existing.indexOfFirst {
            it.uri == trimmedUri ||
                it.originalUri == trimmedUri ||
                it.uri == trimmedOriginal ||
                it.originalUri == trimmedOriginal ||
                (preferredId != null && it.id == preferredId)
        }
        if (matchedIndex >= 0) {
            val current = existing[matchedIndex]
            val nextUri = if (replaceExistingUri && trimmedUri != current.originalUri) {
                trimmedUri
            } else {
                current.uri
            }
            val updated = current.copy(
                uri = nextUri,
                originalUri = current.originalUri.ifBlank { trimmedOriginal },
                description = trimmedDesc.ifEmpty { current.description },
                fileName = trimmedName.ifEmpty { current.normalizedFileName },
            )
            return if (updated == current) {
                existing to current
            } else {
                val mutable = existing.toMutableList()
                mutable[matchedIndex] = updated
                mutable to updated
            }
        }

        val nextId = preferredId?.trim()?.takeIf { it.isNotEmpty() }
            ?: generateNextAttachmentId(existing = existing, isImage = isImage)
        val resolvedFileName = trimmedName.ifEmpty {
            SessionAttachmentStorage.inferDisplayName(trimmedOriginal).ifEmpty {
                SessionAttachment.defaultFileNameFor(
                    uri = trimmedOriginal,
                    fallbackId = nextId,
                    isImage = isImage,
                )
            }
        }
        val resolvedDesc = trimmedDesc.ifEmpty {
            SessionAttachment.defaultDescriptionFor(
                uri = trimmedOriginal,
                isImage = isImage,
                fileName = resolvedFileName,
            )
        }
        val created = SessionAttachment(
            id = nextId,
            description = resolvedDesc,
            uri = trimmedUri,
            originalUri = trimmedOriginal,
            isImage = isImage,
            fileName = resolvedFileName,
        )
        return (existing + created) to created
    }

    fun generateNextAttachmentId(
        existing: List<SessionAttachment>,
        isImage: Boolean,
    ): String {
        val prefix = if (isImage) "img_" else "file_"
        val usedIds = existing.mapTo(HashSet()) { it.id }
        var index = existing.count { it.isImage == isImage } + 1
        while ("$prefix$index" in usedIds) {
            index++
        }
        return "$prefix$index"
    }

    fun extractFileUrisFromItem(item: ChatItem): List<String> = when (item) {
        is ChatItem.UserMessage -> item.fileUris
        is ChatItem.AssistantMessage -> item.fileUris
        is ChatItem.FileCardItem -> if (!item.isImage && item.uri.isNotBlank()) listOf(item.uri) else emptyList()
        else -> emptyList()
    }

    fun extractImageUrisFromItem(item: ChatItem): List<String> = when (item) {
        is ChatItem.UserMessage -> item.imageUris
        is ChatItem.AssistantMessage -> item.imageUris
        is ChatItem.FileCardItem -> if (item.isImage && item.uri.isNotBlank()) listOf(item.uri) else emptyList()
        else -> emptyList()
    }
}
