package top.aaa000111.maid.rag

import ai.koog.prompt.message.Message
import top.aaa000111.maid.chat.ChatItem
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.PersistedChatSession
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 逻辑轮次与 `history: List<Message>` 下标的映射结构，
 * 保证 [ChatHistoryWindowPolicy] 的热窗口边界与检索库的 `turnIndex` 严格一一对应。
 */
internal data class GroupedHistoryTurn(
    val turnIndex: Int,
    val startMessageIndex: Int,
    val endMessageIndexExclusive: Int,
    val userMessage: Message.User?,
    val assistantMessage: Message.Assistant?,
    val charCount: Int,
)

/**
 * 将会话历史确定性地拆分为可索引的 [ChatRagTurn] 列表。
 */
object ChatTurnExtractor {

    internal fun groupHistoryTurns(history: List<Message>): List<GroupedHistoryTurn> {
        if (history.isEmpty()) return emptyList()
        val turns = mutableListOf<GroupedHistoryTurn>()
        var index = 0
        var turnIndex = 0
        while (index < history.size) {
            val current = history[index]
            when (current) {
                is Message.User -> {
                    val next = history.getOrNull(index + 1) as? Message.Assistant
                    if (next != null) {
                        turns += GroupedHistoryTurn(
                            turnIndex = turnIndex++,
                            startMessageIndex = index,
                            endMessageIndexExclusive = index + 2,
                            userMessage = current,
                            assistantMessage = next,
                            charCount = current.content.length + next.content.length,
                        )
                        index += 2
                    } else {
                        turns += GroupedHistoryTurn(
                            turnIndex = turnIndex++,
                            startMessageIndex = index,
                            endMessageIndexExclusive = index + 1,
                            userMessage = current,
                            assistantMessage = null,
                            charCount = current.content.length,
                        )
                        index += 1
                    }
                }

                is Message.Assistant -> {
                    turns += GroupedHistoryTurn(
                        turnIndex = turnIndex++,
                        startMessageIndex = index,
                        endMessageIndexExclusive = index + 1,
                        userMessage = null,
                        assistantMessage = current,
                        charCount = current.content.length,
                    )
                    index += 1
                }

                else -> {
                    turns += GroupedHistoryTurn(
                        turnIndex = turnIndex++,
                        startMessageIndex = index,
                        endMessageIndexExclusive = index + 1,
                        userMessage = null,
                        assistantMessage = null,
                        charCount = current.content.length,
                    )
                    index += 1
                }
            }
        }
        return turns
    }

    fun extract(session: PersistedChatSession): List<ChatRagTurn> = extract(
        sessionId = session.id,
        sessionTitle = session.title,
        createdAtMillis = session.createdAtMillis,
        updatedAtMillis = session.updatedAtMillis,
        items = session.items,
        history = session.history,
    )

    fun extract(session: ChatSession): List<ChatRagTurn> = extract(session.toPersistedSnapshot())

    fun extract(
        sessionId: String,
        sessionTitle: String,
        createdAtMillis: Long,
        updatedAtMillis: Long,
        items: List<ChatItem>,
        history: List<Message>,
    ): List<ChatRagTurn> {
        val grouped = groupHistoryTurns(history)
        if (grouped.isEmpty()) return emptyList()

        val userItemTimestamps = items
            .filterIsInstance<ChatItem.UserMessage>()
            .map { it.createdAtMillis }
        val assistantItemTimestamps = items
            .filterIsInstance<ChatItem.AssistantMessage>()
            .map { it.createdAtMillis }

        val safeStartTs = createdAtMillis.coerceAtMost(updatedAtMillis)
        val safeEndTs = updatedAtMillis.coerceAtLeast(safeStartTs)
        val span = (safeEndTs - safeStartTs).coerceAtLeast(0L)
        val normalizedTitle = sessionTitle.trim().ifEmpty { ChatSession.DEFAULT_TITLE }

        var userCursor = 0
        var assistantCursor = 0

        return grouped.mapNotNull { group ->
            val userText = group.userMessage?.let { RagTokenizer.stripPromptBoilerplate(it.content) }.orEmpty()
            val assistantText = group.assistantMessage?.content?.trim().orEmpty()

            val userTs = if (group.userMessage != null && userCursor < userItemTimestamps.size) {
                userItemTimestamps[userCursor++]
            } else {
                null
            }
            val assistantTs = if (group.assistantMessage != null && assistantCursor < assistantItemTimestamps.size) {
                assistantItemTimestamps[assistantCursor++]
            } else {
                null
            }

            if (userText.isBlank() && assistantText.isBlank()) {
                return@mapNotNull null
            }

            val fallbackTs = if (grouped.size <= 1) {
                safeEndTs
            } else {
                safeStartTs + (span * group.turnIndex) / (grouped.size - 1)
            }
            val timestampMillis = assistantTs ?: userTs ?: fallbackTs

            ChatRagTurn(
                turnUid = ChatRagTurn.buildTurnUid(sessionId, group.turnIndex),
                sessionId = sessionId,
                sessionTitle = normalizedTitle,
                turnIndex = group.turnIndex,
                timestampMillis = timestampMillis,
                userText = userText,
                assistantText = assistantText,
                contentHash = computeContentHash(normalizedTitle, userText, assistantText),
            )
        }
    }

    internal fun computeContentHash(
        sessionTitle: String,
        userText: String,
        assistantText: String,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(sessionTitle.toByteArray(StandardCharsets.UTF_8))
        digest.update(0)
        digest.update(userText.toByteArray(StandardCharsets.UTF_8))
        digest.update(0)
        digest.update(assistantText.toByteArray(StandardCharsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
