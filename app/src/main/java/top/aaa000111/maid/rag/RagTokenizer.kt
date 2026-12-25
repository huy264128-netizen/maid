package top.aaa000111.maid.rag

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 中英双语分词、提示词样板文本清洗、FTS5 安全查询构造与片段摘要提取工具。
 *
 * 设计要点：
 * - Android 原生 SQLite FTS5 仅内置 `unicode61`，缺乏中文分词器；
 *   因此统一在入库前和查询时使用本分词器将中文连续串切分为 2-gram（单字保留 1-gram）并保留英文/数字/标识符拆词，
 *   以空格分隔后写入 FTS5，使中英混合检索具备准确且极快的 BM25 表现。
 */
object RagTokenizer {

    private val ASCII_TOKEN_REGEX = Regex("[a-z0-9][a-z0-9_.-]*")
    private val CJK_RUN_REGEX = Regex("[\\u4E00-\\u9FFF]+")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private val BOILERPLATE_SECTION_MARKERS = listOf(
        "\n\n[当前会话公用 URI 池",
        "\n\n[用户发送的图片",
        "\n\n[用户发送的文件",
        "\n\n[未能直接读取为多模态附件的用户图片",
        "\n\n[本地历史对话线索",
        "\n\n[已按回忆意图预检到的高相关历史对话片段",
        "\n\n[信息来源：跨聊天长期记忆",
    )

    private val STOP_WORDS = setOf(
        "a", "an", "the", "is", "are", "was", "were", "be", "been", "to", "of", "in", "on", "at",
        "for", "with", "and", "or", "but", "not", "this", "that", "it", "its", "my", "me", "you",
        "your", "we", "our", "they", "them", "can", "could", "would", "should", "will", "do", "does",
        "did", "have", "has", "had", "please", "help", "just", "about", "from", "what", "how",
        "帮我", "一下", "请问", "一个", "这个", "那个", "我的", "你的", "我们", "你们", "可以",
        "怎么", "什么", "还是", "就是", "然后", "因为", "所以", "如果", "但是", "已经", "现在",
        "谢谢", "好的", "可以吗", "有没有", "能不能", "一下吧", "有点", "比较",
    )

    private val EXPLICIT_RECALL_PATTERNS = listOf(
        Regex("""(?:之前|以前|上次|上回|早些时候| earlier|previously|last time).{0,16}(?:聊|说|问|提|讨论|发|写|定|约定|决定|方案|记录|内容|talk|discuss|mention|said|chat)""", RegexOption.IGNORE_CASE),
        Regex("""(?:回忆|回想|回顾|翻一下|查一下|找一下|搜一下).{0,14}(?:之前|以前|上次|历史|聊天|对话|记录|会话)""", RegexOption.IGNORE_CASE),
        Regex("""(?:别的|其他|另一个|历史|过往)(?:会话|聊天|对话)"""),
        Regex("""remember\s+when|previous\s+(?:chat|conversation|session)|chat\s+history|earlier\s+conversation""", RegexOption.IGNORE_CASE),
        Regex("""我们之前|咱们之前|我之前跟你|你之前说"""),
    )

    /**
     * 清洗 Maid 内部附加到 `Message.User` 中的附件池/图片头/RAG 提示等样板片段，
     * 保留用户真实提问文本，防止样板字段污染 BM25 词频与片段预览。
     */
    fun stripPromptBoilerplate(rawText: String): String {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return ""

        var cutIndex = trimmed.length
        for (marker in BOILERPLATE_SECTION_MARKERS) {
            val idx = trimmed.indexOf(marker)
            if (idx in 0 until cutIndex) {
                cutIndex = idx
            }
        }
        val cleaned = trimmed.substring(0, cutIndex).trim()
        if (cleaned.isNotEmpty()) {
            return cleaned
        }
        // 若用户仅发送附件无正文，则回退保留第一行简洁描述
        return trimmed.lineSequence().firstOrNull()?.trim().orEmpty()
    }

    /**
     * 判断用户输入是否包含明确的“回溯历史聊天”意图。
     */
    fun isExplicitRecallQuery(query: String): Boolean {
        val trimmed = query.trim()
        if (trimmed.length < 3) return false
        return EXPLICIT_RECALL_PATTERNS.any { it.containsMatchIn(trimmed) }
    }

    /**
     * 提取保留词频的规范化词元序列（适合 BM25 文档索引）。
     */
    fun extractTokens(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val lower = text.lowercase()
        val tokens = ArrayList<String>(32)

        ASCII_TOKEN_REGEX.findAll(lower).forEach { match ->
            val token = match.value
            if (token.length >= 2 && token !in STOP_WORDS) {
                tokens += token
            }
            if (token.contains('-') || token.contains('_') || token.contains('.')) {
                token.split('-', '_', '.').forEach { part ->
                    if (part.length >= 2 && part !in STOP_WORDS && part != token) {
                        tokens += part
                    }
                }
            }
        }

        CJK_RUN_REGEX.findAll(lower).forEach { match ->
            val run = match.value
            if (run.length == 1) {
                tokens += run
            } else {
                for (i in 0 until run.length - 1) {
                    val bigram = run.substring(i, i + 2)
                    if (bigram !in STOP_WORDS) {
                        tokens += bigram
                    }
                }
            }
        }

        return tokens
    }

    /**
     * 提取去重后的查询词元集合（适合查询匹配、覆盖率计算与片段定位）。
     */
    fun extractUniqueQueryTerms(query: String, maxTerms: Int = 24): List<String> {
        val all = extractTokens(query)
        if (all.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        for (token in all) {
            if (seen.add(token) && seen.size >= maxTerms) {
                break
            }
        }
        return seen.toList()
    }

    /**
     * 转为写入 SQLite FTS5 `unicode61` 表的空格分隔词元文档。
     */
    fun toFtsDocument(text: String): String {
        val tokens = extractTokens(text)
        if (tokens.isEmpty()) return ""
        return tokens.joinToString(" ")
    }

    /**
     * 将查询词元转为安全的 SQLite FTS5 `MATCH` 表达式（双引号转义 + `OR` 组合），避免特殊字符导致语法异常。
     */
    fun toFtsMatchQuery(query: String, maxTerms: Int = 20): String {
        val terms = extractUniqueQueryTerms(query, maxTerms = maxTerms)
        if (terms.isEmpty()) return ""
        return terms.joinToString(" OR ") { term ->
            val escaped = term.replace("\"", "\"\"")
            "\"$escaped\""
        }
    }

    /**
     * 围绕命中的关键词从对话轮次中截取最紧凑的预览片段。
     */
    fun buildSnippet(
        turn: ChatRagTurn,
        queryTerms: Collection<String>,
        maxChars: Int = 220,
    ): String {
        val userClean = turn.userText.replace(WHITESPACE_REGEX, " ").trim()
        val assistantClean = turn.assistantText.replace(WHITESPACE_REGEX, " ").trim()
        val full = buildString {
            if (userClean.isNotEmpty()) {
                append("用户: ")
                append(userClean)
            }
            if (assistantClean.isNotEmpty()) {
                if (isNotEmpty()) append(" | ")
                append("助手: ")
                append(assistantClean)
            }
        }
        if (full.length <= maxChars) return full

        val lowerFull = full.lowercase()
        var bestPos = -1
        for (term in queryTerms) {
            if (term.isBlank()) continue
            val pos = lowerFull.indexOf(term.lowercase())
            if (pos >= 0 && (bestPos < 0 || pos < bestPos)) {
                bestPos = pos
            }
        }

        if (bestPos < 0 || bestPos < maxChars / 2) {
            return full.take(maxChars).trimEnd() + "…"
        }

        val half = maxChars / 2
        val start = (bestPos - half / 2).coerceAtLeast(0)
        val end = (start + maxChars).coerceAtMost(full.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < full.length) "…" else ""
        return prefix + full.substring(start, end).trim() + suffix
    }
}

/**
 * 端侧向量量化、零分配 Int8 余弦相似度计算与 RRF 融合工具。
 */
object RagVectorMath {

    fun l2Normalize(vector: FloatArray): FloatArray {
        var sumSq = 0.0
        for (v in vector) {
            sumSq += v.toDouble() * v.toDouble()
        }
        val norm = sqrt(sumSq)
        if (norm <= 1e-12) return vector.copyOf()
        val inv = (1.0 / norm).toFloat()
        return FloatArray(vector.size) { i -> vector[i] * inv }
    }

    fun quantizeInt8(vector: FloatArray, modelId: String): QuantizedEmbedding {
        require(vector.isNotEmpty()) { "Embedding vector must not be empty" }
        val normalized = l2Normalize(vector)
        var maxAbs = 0f
        for (v in normalized) {
            val a = abs(v)
            if (a > maxAbs) maxAbs = a
        }
        val scale = if (maxAbs > 1e-12f) maxAbs / 127f else 1f
        val bytes = ByteArray(normalized.size) { idx ->
            val q = (normalized[idx] / scale).roundToInt().coerceIn(-127, 127)
            q.toByte()
        }
        return QuantizedEmbedding(
            modelId = modelId,
            dimension = normalized.size,
            scale = scale,
            values = bytes,
        )
    }

    fun cosineSimilarity(queryVector: FloatArray, quantized: QuantizedEmbedding): Double {
        val dim = quantized.dimension
        if (dim <= 0 || queryVector.size != dim || quantized.values.size != dim) return 0.0

        var dot = 0.0
        var queryNormSq = 0.0
        var quantNormSq = 0.0
        val values = quantized.values
        for (i in 0 until dim) {
            val q = queryVector[i].toDouble()
            val v = values[i].toDouble()
            dot += q * v
            queryNormSq += q * q
            quantNormSq += v * v
        }
        val denom = sqrt(queryNormSq) * sqrt(quantNormSq)
        if (denom <= 1e-12) return 0.0
        return (dot / denom).coerceIn(-1.0, 1.0)
    }

    /**
     * Reciprocal Rank Fusion (RRF)：将词法排序与向量排序融合为单一可比分数。
     */
    fun fuseRrf(
        lexicalRankedIds: List<String>,
        vectorRankedIds: List<String>,
        lexicalWeight: Double = 1.0,
        vectorWeight: Double = 1.0,
        k: Int = 60,
    ): Map<String, Double> {
        val scores = LinkedHashMap<String, Double>()
        lexicalRankedIds.forEachIndexed { rank, id ->
            scores[id] = (scores[id] ?: 0.0) + lexicalWeight / (k + rank + 1)
        }
        vectorRankedIds.forEachIndexed { rank, id ->
            scores[id] = (scores[id] ?: 0.0) + vectorWeight / (k + rank + 1)
        }
        return scores
    }
}
