package top.aaa000111.maid.rag

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.PersistedChatSession
import top.aaa000111.maid.prompt.PromptResources
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.exp

/**
 * 本地长聊天 RAG 引擎：
 * - 统一管理热冷窗口策略、会话增量建索引、混合检索（BM25 + 可选本地向量 RRF）、时间衰减；
 * - 默认检索范围为 [ChatRagScope.GLOBAL]（全局跨会话 + 当前会话冷历史），并自动排除当前会话热窗口内轮次；
 * - 提供每轮轻量预检：高置信度仅附极简元数据线索，显式回忆意图附 Top-2 片段预览，不污染系统提示词与持久历史。
 */
class ChatRagEngine(
    val store: ChatRagStore,
    private val embedderProvider: () -> LocalTextEmbedder = { DisabledLocalTextEmbedder },
    val windowPolicy: ChatHistoryWindowPolicy = ChatHistoryWindowPolicy(),
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {

    suspend fun indexSession(session: PersistedChatSession) {
        val turns = ChatTurnExtractor.extract(session)
        if (turns.isEmpty()) {
            store.deleteSession(session.id)
            return
        }
        val embedder = embedderProvider()
        val vectors = if (embedder.isAvailable) {
            buildEmbeddingsForTurns(turns, embedder)
        } else {
            emptyMap()
        }
        store.upsertSessionTurns(
            sessionId = session.id,
            sessionTitle = session.title,
            turns = turns,
            embeddings = vectors,
        )
    }

    suspend fun indexSession(session: ChatSession) {
        indexSession(session.toPersistedSnapshot())
    }

    suspend fun syncAllSessions(sessions: List<PersistedChatSession>) {
        val activeIds = sessions.mapTo(HashSet()) { it.id }
        store.pruneMissingSessions(activeIds)
        for (session in sessions) {
            indexSession(session)
        }
    }

    suspend fun deleteSession(sessionId: String) {
        store.deleteSession(sessionId)
    }

    suspend fun clearAll() {
        store.clearAll()
    }

    /**
     * 为缺失本地向量的历史轮次增量补算 Embedding（供 Phase 2 端侧模型启用后后台执行）。
     */
    suspend fun backfillMissingEmbeddings(batchSize: Int = 32): Int {
        val embedder = embedderProvider()
        if (!embedder.isAvailable) return 0
        val missing = store.getTurnsMissingEmbedding(embedder.modelId, limit = batchSize)
        if (missing.isEmpty()) return 0
        val computed = buildEmbeddingsForTurns(missing, embedder)
        if (computed.isNotEmpty()) {
            store.upsertEmbeddings(computed)
        }
        return computed.size
    }

    suspend fun search(
        query: String,
        scope: ChatRagScope = ChatRagScope.GLOBAL,
        currentSessionId: String? = null,
        targetSessionId: String? = null,
        currentSessionHotStartTurn: Int? = null,
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): List<ChatRagHit> {
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty() || limit <= 0) return emptyList()

        val safeLimit = limit.coerceIn(1, MAX_SEARCH_LIMIT)
        val candidateLimit = (safeLimit * 4).coerceAtLeast(16)
        val excludeSessionId = if (currentSessionHotStartTurn != null) currentSessionId else null

        val lexicalCandidates = store.searchLexical(
            query = trimmedQuery,
            scope = scope,
            currentSessionId = currentSessionId,
            targetSessionId = targetSessionId,
            excludeSessionId = excludeSessionId,
            excludeMinTurnIndex = currentSessionHotStartTurn,
            limit = candidateLimit,
        )

        val embedder = embedderProvider()
        val vectorCandidates = if (embedder.isAvailable) {
            val queryVec = runCatching { embedder.embed(trimmedQuery) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
            if (queryVec != null && queryVec.size == embedder.dimension) {
                store.searchVector(
                    queryVector = queryVec,
                    modelId = embedder.modelId,
                    scope = scope,
                    currentSessionId = currentSessionId,
                    targetSessionId = targetSessionId,
                    excludeSessionId = excludeSessionId,
                    excludeMinTurnIndex = currentSessionHotStartTurn,
                    limit = candidateLimit,
                )
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }

        if (lexicalCandidates.isEmpty() && vectorCandidates.isEmpty()) {
            return emptyList()
        }

        return rankCandidates(
            rawQuery = trimmedQuery,
            lexicalCandidates = lexicalCandidates,
            vectorCandidates = vectorCandidates,
            currentSessionId = currentSessionId,
            limit = safeLimit,
        )
    }

    suspend fun readTurns(
        sessionId: String,
        startTurnIndex: Int,
        endTurnIndex: Int = -1,
    ): List<ChatRagTurn> {
        val normalizedId = sessionId.trim()
        if (normalizedId.isEmpty()) return emptyList()
        val resolvedStart: Int
        val resolvedEnd: Int
        if (endTurnIndex < startTurnIndex) {
            // 默认以目标轮次为中心前后各扩 1 轮，便于消除指代不清
            resolvedStart = (startTurnIndex - 1).coerceAtLeast(0)
            resolvedEnd = startTurnIndex + 1
        } else {
            resolvedStart = startTurnIndex.coerceAtLeast(0)
            resolvedEnd = endTurnIndex.coerceAtMost(resolvedStart + MAX_READ_TURNS_PER_CALL - 1)
        }
        return store.readTurns(
            sessionId = normalizedId,
            startTurnIndex = resolvedStart,
            endTurnIndex = resolvedEnd,
        )
    }

    suspend fun listSessions(limit: Int = 20): List<IndexedSessionSummary> {
        return store.listIndexedSessions(limit.coerceIn(1, 50))
    }

    /**
     * 每轮构建发给模型的用户消息前执行的本地毫秒级预检：
     * - 默认全局范围（[ChatRagScope.GLOBAL]），自动排除当前会话热窗口内的近期轮次；
     * - 显式回忆意图 -> 附带 Top-2 片段预览（[ChatRagPrecheckMode.EXPLICIT_INLINE]）；
     * - 高置信度命中 -> 仅附带轻量元数据线索（[ChatRagPrecheckMode.HINT_ONLY]），不塞正文；
     * - 闲聊或低置信度 -> 返回 [ChatRagPrecheckResult.Empty]，零额外 Token。
     */
    suspend fun precheckForPrompt(
        userQuery: String,
        currentSessionId: String,
        currentSessionHotStartTurn: Int,
        scope: ChatRagScope = ChatRagScope.GLOBAL,
        limit: Int = DEFAULT_PRECHECK_LIMIT,
    ): ChatRagPrecheckResult {
        val trimmed = userQuery.trim()
        if (trimmed.isEmpty()) return ChatRagPrecheckResult.Empty

        val explicitRecall = RagTokenizer.isExplicitRecallQuery(trimmed)
        val queryTerms = RagTokenizer.extractUniqueQueryTerms(trimmed)
        if (!explicitRecall && queryTerms.size < MIN_HINT_QUERY_TERMS) {
            return ChatRagPrecheckResult.Empty
        }

        val hits = search(
            query = trimmed,
            scope = scope,
            currentSessionId = currentSessionId,
            currentSessionHotStartTurn = currentSessionHotStartTurn,
            limit = limit.coerceIn(1, 5),
        )
        if (hits.isEmpty()) return ChatRagPrecheckResult.Empty

        if (explicitRecall) {
            val inlineHits = hits.filter { it.score >= EXPLICIT_INLINE_MIN_SCORE }.take(MAX_EXPLICIT_INLINE_HITS)
            if (inlineHits.isNotEmpty()) {
                return ChatRagPrecheckResult(
                    mode = ChatRagPrecheckMode.EXPLICIT_INLINE,
                    hits = inlineHits,
                    promptAddition = formatExplicitInlinePrompt(inlineHits, currentSessionId),
                )
            }
        }

        val hintHits = hits.filter { hit ->
            val strongLexical = hit.score >= HINT_MIN_SCORE && hit.matchedTerms.size >= MIN_HINT_MATCHED_TERMS
            val strongVector = (hit.vectorScore ?: 0.0) >= HINT_MIN_VECTOR_SIM
            strongLexical || strongVector
        }.take(limit.coerceIn(1, DEFAULT_PRECHECK_LIMIT))

        if (hintHits.isEmpty()) return ChatRagPrecheckResult.Empty

        return ChatRagPrecheckResult(
            mode = ChatRagPrecheckMode.HINT_ONLY,
            hits = hintHits,
            promptAddition = formatHintOnlyPrompt(hintHits, currentSessionId),
        )
    }

    private fun rankCandidates(
        rawQuery: String,
        lexicalCandidates: List<LexicalCandidate>,
        vectorCandidates: List<VectorCandidate>,
        currentSessionId: String?,
        limit: Int,
    ): List<ChatRagHit> {
        val queryTerms = RagTokenizer.extractUniqueQueryTerms(rawQuery)
        val queryTermSet = queryTerms.toSet()
        val normalizedQuery = rawQuery.lowercase()

        val turnByUid = LinkedHashMap<String, ChatRagTurn>()
        val lexicalByUid = HashMap<String, Double>()
        val vectorByUid = HashMap<String, Double>()

        lexicalCandidates.forEach { cand ->
            turnByUid[cand.turn.turnUid] = cand.turn
            lexicalByUid[cand.turn.turnUid] = cand.bm25Score
        }
        vectorCandidates.forEach { cand ->
            turnByUid[cand.turn.turnUid] = cand.turn
            vectorByUid[cand.turn.turnUid] = cand.cosineSimilarity
        }

        val hasBothSignals = lexicalCandidates.isNotEmpty() && vectorCandidates.isNotEmpty()
        val rrfScores = if (hasBothSignals) {
            RagVectorMath.fuseRrf(
                lexicalRankedIds = lexicalCandidates.map { it.turn.turnUid },
                vectorRankedIds = vectorCandidates.map { it.turn.turnUid },
            )
        } else {
            emptyMap()
        }
        val maxRrf = rrfScores.values.maxOrNull()?.coerceAtLeast(1e-9) ?: 1.0
        val now = nowProvider()

        return turnByUid.values.map { turn ->
            val lexicalRaw = lexicalByUid[turn.turnUid] ?: 0.0
            val vectorSim = vectorByUid[turn.turnUid]
            val docTokens = RagTokenizer.extractTokens(
                "${turn.sessionTitle} ${turn.userText} ${turn.assistantText}",
            ).toSet()
            val matchedTerms = queryTerms.filter { it in docTokens }
            val termCoverage = if (queryTermSet.isEmpty()) {
                0.0
            } else {
                matchedTerms.size.toDouble() / queryTermSet.size.toDouble()
            }

            val normalizedLexical = if (lexicalRaw > 0.0) {
                lexicalRaw / (lexicalRaw + LEXICAL_SATURATION_K)
            } else {
                0.0
            }
            val phraseBonus = if (normalizedQuery.length >= 4 &&
                (turn.userText.lowercase().contains(normalizedQuery) ||
                    turn.assistantText.lowercase().contains(normalizedQuery) ||
                    turn.sessionTitle.lowercase().contains(normalizedQuery))
            ) {
                0.15
            } else {
                0.0
            }
            val lexicalSignal = (0.55 * termCoverage + 0.45 * normalizedLexical + phraseBonus).coerceIn(0.0, 1.0)

            val baseScore = when {
                hasBothSignals -> {
                    val rrfNorm = ((rrfScores[turn.turnUid] ?: 0.0) / maxRrf).coerceIn(0.0, 1.0)
                    val vecSignal = (vectorSim ?: 0.0).coerceIn(0.0, 1.0)
                    (0.45 * rrfNorm + 0.25 * lexicalSignal + 0.30 * vecSignal).coerceIn(0.0, 1.0)
                }

                vectorSim != null && lexicalRaw <= 0.0 -> {
                    vectorSim.coerceIn(0.0, 1.0)
                }

                else -> lexicalSignal
            }

            val ageDays = ((now - turn.timestampMillis).coerceAtLeast(0L)).toDouble() / MILLIS_PER_DAY
            val recencyFactor = 0.92 + 0.08 * exp(-ageDays / RECENCY_HALF_LIFE_DAYS)
            val sameSessionBonus = if (currentSessionId != null && turn.sessionId == currentSessionId) 1.03 else 1.0
            val finalScore = (baseScore * recencyFactor * sameSessionBonus).coerceIn(0.0, 1.0)

            ChatRagHit(
                turn = turn,
                score = finalScore,
                lexicalScore = lexicalRaw,
                vectorScore = vectorSim,
                snippet = RagTokenizer.buildSnippet(turn, matchedTerms.ifEmpty { queryTerms }),
                matchedTerms = matchedTerms,
            )
        }.sortedWith(
            compareByDescending<ChatRagHit> { it.score }
                .thenByDescending { it.turn.timestampMillis },
        ).take(limit)
    }

    private suspend fun buildEmbeddingsForTurns(
        turns: List<ChatRagTurn>,
        embedder: LocalTextEmbedder,
    ): Map<String, QuantizedEmbedding> {
        val result = LinkedHashMap<String, QuantizedEmbedding>(turns.size)
        for (turn in turns) {
            val text = "${turn.sessionTitle}\n${turn.combinedText}".trim()
            if (text.isEmpty()) continue
            val raw = runCatching { embedder.embed(text) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull() ?: continue
            if (raw.size == embedder.dimension) {
                result[turn.turnUid] = RagVectorMath.quantizeInt8(raw, embedder.modelId)
            }
        }
        return result
    }

    private fun formatHintOnlyPrompt(hits: List<ChatRagHit>, currentSessionId: String): String {
        val header = PromptResources.read("rag/hint_intro.md").trim()
        return buildString {
            appendLine(header)
            hits.forEach { hit ->
                val scopeTag = if (hit.turn.sessionId == currentSessionId) "当前会话早期" else "其他会话"
                val preview = hit.snippet.take(100)
                appendLine(
                    "- [$scopeTag] sessionId=${hit.turn.sessionId} | 标题=${hit.turn.sessionTitle} | turnIndex=${hit.turn.turnIndex} | 时间=${formatTimestamp(hit.turn.timestampMillis)} | 线索: $preview",
                )
            }
        }.trimEnd()
    }

    private fun formatExplicitInlinePrompt(hits: List<ChatRagHit>, currentSessionId: String): String {
        val header = PromptResources.read("rag/explicit_intro.md").trim()
        return buildString {
            appendLine(header)
            hits.forEach { hit ->
                val scopeTag = if (hit.turn.sessionId == currentSessionId) "当前会话早期" else "其他会话"
                appendLine(
                    "- [$scopeTag] sessionId=${hit.turn.sessionId} | 标题=${hit.turn.sessionTitle} | turnIndex=${hit.turn.turnIndex} | 时间=${formatTimestamp(hit.turn.timestampMillis)}",
                )
                appendLine("  摘要: ${hit.snippet}")
            }
        }.trimEnd()
    }

    companion object {
        const val DEFAULT_SEARCH_LIMIT = 5
        const val MAX_SEARCH_LIMIT = 20
        const val MAX_READ_TURNS_PER_CALL = 6
        const val DEFAULT_PRECHECK_LIMIT = 3
        private const val MAX_EXPLICIT_INLINE_HITS = 2
        private const val MIN_HINT_QUERY_TERMS = 2
        private const val MIN_HINT_MATCHED_TERMS = 2
        private const val HINT_MIN_SCORE = 0.52
        private const val HINT_MIN_VECTOR_SIM = 0.72
        private const val EXPLICIT_INLINE_MIN_SCORE = 0.25
        private const val LEXICAL_SATURATION_K = 2.5
        private const val MILLIS_PER_DAY = 86_400_000.0
        private const val RECENCY_HALF_LIFE_DAYS = 30.0

        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault())

        internal fun formatTimestamp(timestampMillis: Long): String {
            if (timestampMillis <= 0L) return "unknown"
            return runCatching {
                TIME_FORMATTER.format(Instant.ofEpochMilli(timestampMillis))
            }.getOrDefault(timestampMillis.toString())
        }
    }
}

/**
 * 应用级本地长聊天 RAG 管理器单例：
 * - 在 `AppRuntime.init(context)` 中初始化，持久化于 `filesDir/rag/chat_rag.db`；
 * - 所有建索引/删索引/启动回填均在独立 IO 后台作用域异步执行，不阻塞主线程或聊天返回；
 * - 单元测试可通过 [initForTest] / [resetForTest] 注入内存存储与自定义窗口策略。
 */
object ChatRagManager {

    @Volatile
    private var engine: ChatRagEngine? = null

    @Volatile
    private var ioScope: CoroutineScope? = null

    @Volatile
    private var embedder: LocalTextEmbedder = DisabledLocalTextEmbedder

    val isReady: Boolean
        get() = engine != null

    val engineOrNull: ChatRagEngine?
        get() = engine

    fun init(context: Context) {
        val appContext = context.applicationContext
        synchronized(this) {
            if (engine != null) return
            val store = SqliteChatRagStore(appContext)
            engine = ChatRagEngine(
                store = store,
                embedderProvider = { embedder },
            )
            ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
    }

    /**
     * Phase 2 扩展入口：注册端侧本地 Embedding 模型后，自动触发后台增量向量补算。
     */
    fun setLocalEmbedder(localEmbedder: LocalTextEmbedder) {
        embedder = localEmbedder
        val currentEngine = engine ?: return
        val scope = ioScope ?: return
        if (!localEmbedder.isAvailable) return
        scope.launch {
            while (true) {
                val count = runCatching { currentEngine.backfillMissingEmbeddings(batchSize = 32) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(0)
                if (count <= 0) break
            }
        }
    }

    fun enqueueIndexSession(session: PersistedChatSession) {
        val currentEngine = engine ?: return
        val scope = ioScope ?: return
        scope.launch {
            runCatching { currentEngine.indexSession(session) }
                .onFailure { if (it is CancellationException) throw it }
        }
    }

    fun enqueueBackfill(sessions: List<PersistedChatSession>) {
        val currentEngine = engine ?: return
        val scope = ioScope ?: return
        val snapshot = sessions.toList()
        scope.launch {
            runCatching { currentEngine.syncAllSessions(snapshot) }
                .onFailure { if (it is CancellationException) throw it }
        }
    }

    fun enqueueDeleteSession(sessionId: String) {
        val currentEngine = engine ?: return
        val scope = ioScope ?: return
        scope.launch {
            runCatching { currentEngine.deleteSession(sessionId) }
                .onFailure { if (it is CancellationException) throw it }
        }
    }

    fun enqueueClearAll() {
        val currentEngine = engine ?: return
        val scope = ioScope ?: return
        scope.launch {
            runCatching { currentEngine.clearAll() }
                .onFailure { if (it is CancellationException) throw it }
        }
    }

    fun close() {
        synchronized(this) {
            ioScope?.cancel()
            ioScope = null
            runCatching { engine?.store?.close() }
            engine = null
            embedder = DisabledLocalTextEmbedder
        }
    }

    internal fun initForTest(testEngine: ChatRagEngine) {
        synchronized(this) {
            ioScope?.cancel()
            runCatching { engine?.store?.close() }
            engine = testEngine
            ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
    }

    internal fun resetForTest() {
        close()
    }
}
