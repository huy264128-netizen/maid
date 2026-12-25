package top.aaa000111.maid.rag

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.ln

data class LexicalCandidate(
    val turn: ChatRagTurn,
    val bm25Score: Double,
)

data class VectorCandidate(
    val turn: ChatRagTurn,
    val cosineSimilarity: Double,
)

/**
 * 本地历史对话检索存储抽象：
 * - Android 运行时使用 [SqliteChatRagStore]（原生 SQLite FTS5 + Int8 向量表）；
 * - JVM 单元测试使用 [InMemoryChatRagStore]（纯 Kotlin BM25 + Int8 余弦扫描）。
 */
interface ChatRagStore : AutoCloseable {

    suspend fun upsertSessionTurns(
        sessionId: String,
        sessionTitle: String,
        turns: List<ChatRagTurn>,
        embeddings: Map<String, QuantizedEmbedding> = emptyMap(),
    )

    suspend fun deleteSession(sessionId: String)

    suspend fun pruneMissingSessions(activeSessionIds: Set<String>)

    suspend fun clearAll()

    suspend fun searchLexical(
        query: String,
        scope: ChatRagScope = ChatRagScope.GLOBAL,
        currentSessionId: String? = null,
        targetSessionId: String? = null,
        excludeSessionId: String? = null,
        excludeMinTurnIndex: Int? = null,
        limit: Int = 20,
    ): List<LexicalCandidate>

    suspend fun searchVector(
        queryVector: FloatArray,
        modelId: String,
        scope: ChatRagScope = ChatRagScope.GLOBAL,
        currentSessionId: String? = null,
        targetSessionId: String? = null,
        excludeSessionId: String? = null,
        excludeMinTurnIndex: Int? = null,
        limit: Int = 20,
    ): List<VectorCandidate>

    suspend fun readTurns(
        sessionId: String,
        startTurnIndex: Int,
        endTurnIndex: Int,
    ): List<ChatRagTurn>

    suspend fun listIndexedSessions(limit: Int = 50): List<IndexedSessionSummary>

    suspend fun getTurnsMissingEmbedding(
        modelId: String,
        limit: Int = 64,
    ): List<ChatRagTurn>

    suspend fun upsertEmbeddings(embeddings: Map<String, QuantizedEmbedding>)

    override fun close() {}
}

/**
 * 纯 JVM 内存实现：完整支持 Okapi BM25 词法打分、Int8 向量扫描与热窗口过滤，供单元测试和离线验证使用。
 */
class InMemoryChatRagStore : ChatRagStore {

    private data class IndexedEntry(
        val turn: ChatRagTurn,
        val titleFreq: Map<String, Int>,
        val userFreq: Map<String, Int>,
        val assistantFreq: Map<String, Int>,
        val weightedLength: Double,
    )

    private val mutex = Mutex()
    private val entries = LinkedHashMap<String, IndexedEntry>()
    private val embeddings = LinkedHashMap<String, QuantizedEmbedding>()

    override suspend fun upsertSessionTurns(
        sessionId: String,
        sessionTitle: String,
        turns: List<ChatRagTurn>,
        embeddings: Map<String, QuantizedEmbedding>,
    ) {
        mutex.withLock {
            val newUids = turns.mapTo(HashSet()) { it.turnUid }
            val existingForSession = entries.values
                .filter { it.turn.sessionId == sessionId }
                .map { it.turn.turnUid }
            for (uid in existingForSession) {
                if (uid !in newUids) {
                    entries.remove(uid)
                    this.embeddings.remove(uid)
                }
            }

            for (turn in turns) {
                val previous = entries[turn.turnUid]
                if (previous != null && previous.turn.contentHash == turn.contentHash && previous.turn.sessionTitle == turn.sessionTitle) {
                    embeddings[turn.turnUid]?.let { this.embeddings[turn.turnUid] = it }
                    continue
                }
                val titleFreq = frequencyMap(RagTokenizer.extractTokens(turn.sessionTitle))
                val userFreq = frequencyMap(RagTokenizer.extractTokens(turn.userText))
                val assistantFreq = frequencyMap(RagTokenizer.extractTokens(turn.assistantText))
                val weightedLength = titleFreq.values.sum() * TITLE_WEIGHT +
                    userFreq.values.sum() * USER_WEIGHT +
                    assistantFreq.values.sum() * ASSISTANT_WEIGHT
                entries[turn.turnUid] = IndexedEntry(
                    turn = turn,
                    titleFreq = titleFreq,
                    userFreq = userFreq,
                    assistantFreq = assistantFreq,
                    weightedLength = weightedLength.coerceAtLeast(1.0),
                )
                val providedEmbedding = embeddings[turn.turnUid]
                if (providedEmbedding != null) {
                    this.embeddings[turn.turnUid] = providedEmbedding
                } else {
                    this.embeddings.remove(turn.turnUid)
                }
            }
        }
    }

    override suspend fun deleteSession(sessionId: String) {
        mutex.withLock {
            val toRemove = entries.values
                .filter { it.turn.sessionId == sessionId }
                .map { it.turn.turnUid }
            toRemove.forEach { uid ->
                entries.remove(uid)
                embeddings.remove(uid)
            }
        }
    }

    override suspend fun pruneMissingSessions(activeSessionIds: Set<String>) {
        mutex.withLock {
            val toRemove = entries.values
                .filter { it.turn.sessionId !in activeSessionIds }
                .map { it.turn.turnUid }
            toRemove.forEach { uid ->
                entries.remove(uid)
                embeddings.remove(uid)
            }
        }
    }

    override suspend fun clearAll() {
        mutex.withLock {
            entries.clear()
            embeddings.clear()
        }
    }

    override suspend fun searchLexical(
        query: String,
        scope: ChatRagScope,
        currentSessionId: String?,
        targetSessionId: String?,
        excludeSessionId: String?,
        excludeMinTurnIndex: Int?,
        limit: Int,
    ): List<LexicalCandidate> {
        val queryTerms = RagTokenizer.extractUniqueQueryTerms(query)
        if (queryTerms.isEmpty() || limit <= 0) return emptyList()

        return mutex.withLock {
            val allEntries = entries.values.toList()
            if (allEntries.isEmpty()) return@withLock emptyList()

            val totalDocs = allEntries.size
            val avgDocLen = allEntries.sumOf { it.weightedLength } / totalDocs.toDouble()
            val docFreq = HashMap<String, Int>(queryTerms.size)
            for (term in queryTerms) {
                var df = 0
                for (entry in allEntries) {
                    if (term in entry.titleFreq || term in entry.userFreq || term in entry.assistantFreq) {
                        df += 1
                    }
                }
                docFreq[term] = df
            }

            allEntries.mapNotNull { entry ->
                if (!matchesFilter(
                        turn = entry.turn,
                        scope = scope,
                        currentSessionId = currentSessionId,
                        targetSessionId = targetSessionId,
                        excludeSessionId = excludeSessionId,
                        excludeMinTurnIndex = excludeMinTurnIndex,
                    )
                ) {
                    return@mapNotNull null
                }

                var score = 0.0
                for (term in queryTerms) {
                    val tf = (entry.titleFreq[term] ?: 0) * TITLE_WEIGHT +
                        (entry.userFreq[term] ?: 0) * USER_WEIGHT +
                        (entry.assistantFreq[term] ?: 0) * ASSISTANT_WEIGHT
                    if (tf <= 0.0) continue
                    val df = docFreq[term] ?: 0
                    val idf = ln(1.0 + (totalDocs - df + 0.5) / (df + 0.5))
                    val denom = tf + BM25_K1 * (1.0 - BM25_B + BM25_B * (entry.weightedLength / avgDocLen))
                    score += idf * ((tf * (BM25_K1 + 1.0)) / denom)
                }

                if (score > 0.0) {
                    LexicalCandidate(turn = entry.turn, bm25Score = score)
                } else {
                    null
                }
            }.sortedWith(
                compareByDescending<LexicalCandidate> { it.bm25Score }
                    .thenByDescending { it.turn.timestampMillis },
            ).take(limit)
        }
    }

    override suspend fun searchVector(
        queryVector: FloatArray,
        modelId: String,
        scope: ChatRagScope,
        currentSessionId: String?,
        targetSessionId: String?,
        excludeSessionId: String?,
        excludeMinTurnIndex: Int?,
        limit: Int,
    ): List<VectorCandidate> {
        if (queryVector.isEmpty() || modelId.isBlank() || limit <= 0) return emptyList()
        return mutex.withLock {
            entries.values.mapNotNull { entry ->
                if (!matchesFilter(
                        turn = entry.turn,
                        scope = scope,
                        currentSessionId = currentSessionId,
                        targetSessionId = targetSessionId,
                        excludeSessionId = excludeSessionId,
                        excludeMinTurnIndex = excludeMinTurnIndex,
                    )
                ) {
                    return@mapNotNull null
                }
                val emb = embeddings[entry.turn.turnUid] ?: return@mapNotNull null
                if (emb.modelId != modelId || emb.dimension != queryVector.size) return@mapNotNull null
                val sim = RagVectorMath.cosineSimilarity(queryVector, emb)
                if (sim > 0.0) {
                    VectorCandidate(turn = entry.turn, cosineSimilarity = sim)
                } else {
                    null
                }
            }.sortedWith(
                compareByDescending<VectorCandidate> { it.cosineSimilarity }
                    .thenByDescending { it.turn.timestampMillis },
            ).take(limit)
        }
    }

    override suspend fun readTurns(
        sessionId: String,
        startTurnIndex: Int,
        endTurnIndex: Int,
    ): List<ChatRagTurn> {
        val safeStart = startTurnIndex.coerceAtLeast(0)
        val safeEnd = endTurnIndex.coerceAtLeast(safeStart)
        return mutex.withLock {
            entries.values
                .asSequence()
                .map { it.turn }
                .filter { it.sessionId == sessionId && it.turnIndex in safeStart..safeEnd }
                .sortedBy { it.turnIndex }
                .toList()
        }
    }

    override suspend fun listIndexedSessions(limit: Int): List<IndexedSessionSummary> {
        if (limit <= 0) return emptyList()
        return mutex.withLock {
            entries.values
                .groupBy { it.turn.sessionId }
                .map { (sessionId, sessionEntries) ->
                    val latest = sessionEntries.maxBy { it.turn.timestampMillis }
                    IndexedSessionSummary(
                        sessionId = sessionId,
                        sessionTitle = latest.turn.sessionTitle,
                        turnCount = sessionEntries.size,
                        lastTimestampMillis = latest.turn.timestampMillis,
                    )
                }
                .sortedWith(
                    compareByDescending<IndexedSessionSummary> { it.lastTimestampMillis }
                        .thenBy { it.sessionId },
                )
                .take(limit)
        }
    }

    override suspend fun getTurnsMissingEmbedding(modelId: String, limit: Int): List<ChatRagTurn> {
        if (modelId.isBlank() || limit <= 0) return emptyList()
        return mutex.withLock {
            entries.values
                .asSequence()
                .map { it.turn }
                .filter { turn ->
                    val emb = embeddings[turn.turnUid]
                    emb == null || emb.modelId != modelId
                }
                .sortedByDescending { it.timestampMillis }
                .take(limit)
                .toList()
        }
    }

    override suspend fun upsertEmbeddings(embeddings: Map<String, QuantizedEmbedding>) {
        if (embeddings.isEmpty()) return
        mutex.withLock {
            for ((uid, emb) in embeddings) {
                if (uid in entries) {
                    this.embeddings[uid] = emb
                }
            }
        }
    }

    private fun frequencyMap(tokens: List<String>): Map<String, Int> {
        if (tokens.isEmpty()) return emptyMap()
        val map = HashMap<String, Int>(tokens.size)
        for (token in tokens) {
            map[token] = (map[token] ?: 0) + 1
        }
        return map
    }

    companion object {
        private const val BM25_K1 = 1.5
        private const val BM25_B = 0.75
        private const val TITLE_WEIGHT = 1.5
        private const val USER_WEIGHT = 2.0
        private const val ASSISTANT_WEIGHT = 1.0

        internal fun matchesFilter(
            turn: ChatRagTurn,
            scope: ChatRagScope,
            currentSessionId: String?,
            targetSessionId: String?,
            excludeSessionId: String?,
            excludeMinTurnIndex: Int?,
        ): Boolean {
            when (scope) {
                ChatRagScope.GLOBAL -> Unit
                ChatRagScope.CURRENT_SESSION -> {
                    val current = currentSessionId?.takeIf { it.isNotBlank() } ?: return false
                    if (turn.sessionId != current) return false
                }

                ChatRagScope.SPECIFIC_SESSION -> {
                    val target = targetSessionId?.takeIf { it.isNotBlank() } ?: return false
                    if (turn.sessionId != target) return false
                }
            }
            if (excludeSessionId != null &&
                excludeMinTurnIndex != null &&
                turn.sessionId == excludeSessionId &&
                turn.turnIndex >= excludeMinTurnIndex
            ) {
                return false
            }
            return true
        }
    }
}
