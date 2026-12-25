package top.aaa000111.maid.rag

import ai.koog.prompt.message.Message

/**
 * 历史对话检索范围：
 * - [GLOBAL]：默认全局检索，覆盖所有历史会话及当前会话滑出热窗口的早期轮次；
 * - [CURRENT_SESSION]：仅检索当前会话的归档历史轮次；
 * - [SPECIFIC_SESSION]：限定检索指定 `sessionId` 的历史轮次。
 */
enum class ChatRagScope {
    GLOBAL,
    CURRENT_SESSION,
    SPECIFIC_SESSION,
}

/**
 * 索引库中单轮对话记录（逻辑上对应一问一答或单条孤立消息）。
 */
data class ChatRagTurn(
    val turnUid: String,
    val sessionId: String,
    val sessionTitle: String,
    val turnIndex: Int,
    val timestampMillis: Long,
    val userText: String,
    val assistantText: String,
    val contentHash: String,
) {
    val combinedText: String
        get() = buildString {
            if (userText.isNotBlank()) {
                append(userText.trim())
            }
            if (assistantText.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append(assistantText.trim())
            }
        }

    companion object {
        fun buildTurnUid(sessionId: String, turnIndex: Int): String = "$sessionId#$turnIndex"
    }
}

/**
 * Int8 对称标量量化后的本地语义向量（为 Phase 2 端侧 LiteRT/ONNX Embedding 模型预留统一存储格式）。
 * 384 维向量每轮仅占用 384 字节，单设备万轮规模全量扫描仅需数毫秒。
 */
data class QuantizedEmbedding(
    val modelId: String,
    val dimension: Int,
    val scale: Float,
    val values: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QuantizedEmbedding) return false
        return modelId == other.modelId &&
            dimension == other.dimension &&
            scale == other.scale &&
            values.contentEquals(other.values)
    }

    override fun hashCode(): Int {
        var result = modelId.hashCode()
        result = 31 * result + dimension
        result = 31 * result + scale.hashCode()
        result = 31 * result + values.contentHashCode()
        return result
    }
}

/**
 * 端侧本地文本向量化抽象接口：
 * Phase 1 默认为 [DisabledLocalTextEmbedder]（平滑退化为纯本地 BM25/FTS5 检索）；
 * Phase 2 接入端侧 `.tflite` / ONNX Embedding 模型时只需实现该接口即可启用混合 RRF 检索。
 */
interface LocalTextEmbedder {
    val modelId: String
    val dimension: Int
    val isAvailable: Boolean
        get() = modelId.isNotBlank() && dimension > 0

    suspend fun embed(text: String): FloatArray?
}

object DisabledLocalTextEmbedder : LocalTextEmbedder {
    override val modelId: String = ""
    override val dimension: Int = 0
    override val isAvailable: Boolean = false

    override suspend fun embed(text: String): FloatArray? = null
}

/**
 * 已索引会话的元信息摘要（供 `listIndexedChatSessions` 工具展示）。
 */
data class IndexedSessionSummary(
    val sessionId: String,
    val sessionTitle: String,
    val turnCount: Int,
    val lastTimestampMillis: Long,
)

/**
 * 单条检索命中结果。
 */
data class ChatRagHit(
    val turn: ChatRagTurn,
    val score: Double,
    val lexicalScore: Double,
    val vectorScore: Double?,
    val snippet: String,
    val matchedTerms: List<String>,
)

enum class ChatRagPrecheckMode {
    NONE,
    HINT_ONLY,
    EXPLICIT_INLINE,
}

/**
 * 发送当轮用户消息前的本地轻量预检结果。
 */
data class ChatRagPrecheckResult(
    val mode: ChatRagPrecheckMode,
    val hits: List<ChatRagHit>,
    val promptAddition: String,
) {
    companion object {
        val Empty = ChatRagPrecheckResult(
            mode = ChatRagPrecheckMode.NONE,
            hits = emptyList(),
            promptAddition = "",
        )
    }
}

/**
 * 对话热窗口切片结果：
 * - [visibleHistory]：保留在当轮 Prompt 中的近期消息列表；
 * - [archivedTurnCount]：已滑出热窗口、归档到冷历史的早期轮次数；
 * - [hotStartTurnIndex]：热窗口起始的逻辑轮次索引，当前会话 `turnIndex >= hotStartTurnIndex` 的轮次会在检索时自动排除。
 */
data class HotWindowSlice(
    val visibleHistory: List<Message>,
    val archivedTurnCount: Int,
    val hotStartTurnIndex: Int,
    val totalTurnCount: Int,
) {
    val hasArchivedHistory: Boolean
        get() = archivedTurnCount > 0
}

/**
 * 长对话热冷分层窗口策略。
 */
data class ChatHistoryWindowPolicy(
    val maxHotTurns: Int = DEFAULT_MAX_HOT_TURNS,
    val maxHotChars: Int = DEFAULT_MAX_HOT_CHARS,
    val minHotTurns: Int = DEFAULT_MIN_HOT_TURNS,
) {
    init {
        require(maxHotTurns >= 1) { "maxHotTurns must be >= 1" }
        require(maxHotChars >= 500) { "maxHotChars must be >= 500" }
        require(minHotTurns in 1..maxHotTurns) { "minHotTurns must be within 1..maxHotTurns" }
    }

    fun sliceHistory(history: List<Message>): HotWindowSlice {
        if (history.isEmpty()) {
            return HotWindowSlice(
                visibleHistory = emptyList(),
                archivedTurnCount = 0,
                hotStartTurnIndex = 0,
                totalTurnCount = 0,
            )
        }
        val groupedTurns = ChatTurnExtractor.groupHistoryTurns(history)
        if (groupedTurns.size <= minHotTurns) {
            return HotWindowSlice(
                visibleHistory = history,
                archivedTurnCount = 0,
                hotStartTurnIndex = 0,
                totalTurnCount = groupedTurns.size,
            )
        }

        var keptTurns = 0
        var accumulatedChars = 0
        var hotStartTurn = groupedTurns.size

        for (index in groupedTurns.lastIndex downTo 0) {
            val group = groupedTurns[index]
            val turnChars = group.charCount
            val withinMin = keptTurns < minHotTurns
            val withinLimit = keptTurns < maxHotTurns && (accumulatedChars + turnChars <= maxHotChars)
            if (withinMin || withinLimit) {
                keptTurns += 1
                accumulatedChars += turnChars
                hotStartTurn = index
            } else {
                break
            }
        }

        val startMessageIndex = groupedTurns[hotStartTurn].startMessageIndex
        return HotWindowSlice(
            visibleHistory = history.subList(startMessageIndex, history.size).toList(),
            archivedTurnCount = hotStartTurn,
            hotStartTurnIndex = hotStartTurn,
            totalTurnCount = groupedTurns.size,
        )
    }

    companion object {
        const val DEFAULT_MAX_HOT_TURNS = 16
        const val DEFAULT_MAX_HOT_CHARS = 24_000
        const val DEFAULT_MIN_HOT_TURNS = 4
    }
}
