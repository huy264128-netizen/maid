package top.aaa000111.maid.rag

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.ln

/**
 * 基于 Android 原生 SQLite（WAL 模式）的长聊天 RAG 存储实现：
 * - 数据独立存放于 `filesDir/rag/chat_rag.db`；
 * - `chat_turns` 存储结构化轮次原文、加权长度与内容哈希；
 * - `chat_turn_postings` 使用标准 B-Tree 倒排索引表（`WITHOUT ROWID`）存储中英双语词元加权词频，
 *   计算全局精确 Okapi BM25，不依赖设备系统 SQLite 是否编入 FTS5 模块，兼容全部 Android ROM 与模拟器；
 * - `chat_turn_vectors` 预留 Int8 量化向量 BLOB 槽位，支持 Phase 2 无缝接入端侧语义检索。
 */
class SqliteChatRagStore(
    context: Context,
    dbFile: File = defaultDatabaseFile(context),
) : ChatRagStore {

    private val writeMutex = Mutex()
    private val dbHelper: RagDatabaseHelper

    init {
        dbFile.parentFile?.mkdirs()
        dbHelper = RagDatabaseHelper(context.applicationContext, dbFile.absolutePath)
    }

    override suspend fun upsertSessionTurns(
        sessionId: String,
        sessionTitle: String,
        turns: List<ChatRagTurn>,
        embeddings: Map<String, QuantizedEmbedding>,
    ) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val db = dbHelper.writableDatabase
            db.beginTransaction()
            try {
                val existingHashes = HashMap<String, Pair<String, String>>()
                db.rawQuery(
                    "SELECT turn_uid, content_hash, session_title FROM $TABLE_TURNS WHERE session_id = ?",
                    arrayOf(sessionId),
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        existingHashes[cursor.getString(0)] = cursor.getString(1) to cursor.getString(2)
                    }
                }

                val newUids = turns.mapTo(HashSet()) { it.turnUid }
                for (oldUid in existingHashes.keys) {
                    if (oldUid !in newUids) {
                        deleteTurnLocked(db, oldUid)
                    }
                }

                for (turn in turns) {
                    val existing = existingHashes[turn.turnUid]
                    if (existing != null &&
                        existing.first == turn.contentHash &&
                        existing.second == turn.sessionTitle
                    ) {
                        embeddings[turn.turnUid]?.let { upsertEmbeddingLocked(db, turn, it) }
                        continue
                    }

                    val weightedPostings = buildWeightedPostings(turn)
                    val weightedLength = weightedPostings.values.sum().coerceAtLeast(1.0)

                    val turnValues = ContentValues().apply {
                        put("turn_uid", turn.turnUid)
                        put("session_id", turn.sessionId)
                        put("session_title", turn.sessionTitle)
                        put("turn_index", turn.turnIndex)
                        put("timestamp_millis", turn.timestampMillis)
                        put("user_text", turn.userText)
                        put("assistant_text", turn.assistantText)
                        put("content_hash", turn.contentHash)
                        put("doc_len", weightedLength)
                    }
                    db.insertWithOnConflict(
                        TABLE_TURNS,
                        null,
                        turnValues,
                        SQLiteDatabase.CONFLICT_REPLACE,
                    )

                    db.delete(TABLE_POSTINGS, "turn_uid = ?", arrayOf(turn.turnUid))
                    val postingStmt = db.compileStatement(
                        "INSERT OR REPLACE INTO $TABLE_POSTINGS(token, turn_uid, session_id, turn_index, weighted_tf) VALUES (?, ?, ?, ?, ?)",
                    )
                    try {
                        for ((token, weightedTf) in weightedPostings) {
                            postingStmt.clearBindings()
                            postingStmt.bindString(1, token)
                            postingStmt.bindString(2, turn.turnUid)
                            postingStmt.bindString(3, turn.sessionId)
                            postingStmt.bindLong(4, turn.turnIndex.toLong())
                            postingStmt.bindDouble(5, weightedTf)
                            postingStmt.executeInsert()
                        }
                    } finally {
                        postingStmt.close()
                    }

                    val emb = embeddings[turn.turnUid]
                    if (emb != null) {
                        upsertEmbeddingLocked(db, turn, emb)
                    } else {
                        db.delete(TABLE_VECTORS, "turn_uid = ?", arrayOf(turn.turnUid))
                    }
                }

                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    override suspend fun deleteSession(sessionId: String) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val db = dbHelper.writableDatabase
            db.beginTransaction()
            try {
                db.delete(TABLE_POSTINGS, "session_id = ?", arrayOf(sessionId))
                db.delete(TABLE_VECTORS, "session_id = ?", arrayOf(sessionId))
                db.delete(TABLE_TURNS, "session_id = ?", arrayOf(sessionId))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    override suspend fun pruneMissingSessions(activeSessionIds: Set<String>) = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val db = dbHelper.writableDatabase
            val indexedIds = mutableListOf<String>()
            db.rawQuery("SELECT DISTINCT session_id FROM $TABLE_TURNS", null).use { cursor ->
                while (cursor.moveToNext()) {
                    indexedIds += cursor.getString(0)
                }
            }
            val staleIds = indexedIds.filterNot { it in activeSessionIds }
            if (staleIds.isEmpty()) return@withLock
            db.beginTransaction()
            try {
                for (sessionId in staleIds) {
                    db.delete(TABLE_POSTINGS, "session_id = ?", arrayOf(sessionId))
                    db.delete(TABLE_VECTORS, "session_id = ?", arrayOf(sessionId))
                    db.delete(TABLE_TURNS, "session_id = ?", arrayOf(sessionId))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    override suspend fun clearAll() = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            val db = dbHelper.writableDatabase
            db.beginTransaction()
            try {
                db.delete(TABLE_POSTINGS, null, null)
                db.delete(TABLE_VECTORS, null, null)
                db.delete(TABLE_TURNS, null, null)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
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
    ): List<LexicalCandidate> = withContext(Dispatchers.IO) {
        if (limit <= 0) return@withContext emptyList()
        val queryTerms = RagTokenizer.extractUniqueQueryTerms(query)
        if (queryTerms.isEmpty()) return@withContext emptyList()

        val db = dbHelper.readableDatabase

        // 1. 语料总轮数与平均加权文档长度
        var totalDocs = 0
        var avgDocLen = 1.0
        db.rawQuery("SELECT COUNT(*), COALESCE(AVG(doc_len), 1.0) FROM $TABLE_TURNS", null).use { cursor ->
            if (cursor.moveToFirst()) {
                totalDocs = cursor.getInt(0)
                avgDocLen = cursor.getDouble(1).coerceAtLeast(1.0)
            }
        }
        if (totalDocs <= 0) return@withContext emptyList()

        // 2. 一次性获取查询词的全局文档频率 df(term)
        val placeholders = queryTerms.joinToString(",") { "?" }
        val docFreq = HashMap<String, Int>(queryTerms.size)
        db.rawQuery(
            "SELECT token, COUNT(*) FROM $TABLE_POSTINGS WHERE token IN ($placeholders) GROUP BY token",
            queryTerms.toTypedArray(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                docFreq[cursor.getString(0)] = cursor.getInt(1)
            }
        }
        if (docFreq.isEmpty()) return@withContext emptyList()

        // 3. 通过 B-Tree 倒排表查询命中候选并聚合精确 Okapi BM25
        val whereParts = mutableListOf("p.token IN ($placeholders)")
        val args = ArrayList<String>(queryTerms.size + 4)
        args.addAll(queryTerms)
        if (!appendScopeFilters(
                whereParts = whereParts,
                args = args,
                tableAlias = "p",
                scope = scope,
                currentSessionId = currentSessionId,
                targetSessionId = targetSessionId,
                excludeSessionId = excludeSessionId,
                excludeMinTurnIndex = excludeMinTurnIndex,
            )
        ) {
            return@withContext emptyList()
        }

        val scoreByUid = HashMap<String, Double>()
        val tsByUid = HashMap<String, Long>()
        val sql = """
            SELECT p.turn_uid, p.token, p.weighted_tf, t.doc_len, t.timestamp_millis
            FROM $TABLE_POSTINGS p
            JOIN $TABLE_TURNS t ON t.turn_uid = p.turn_uid
            WHERE ${whereParts.joinToString(" AND ")}
        """.trimIndent()

        db.rawQuery(sql, args.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) {
                val uid = cursor.getString(0)
                val token = cursor.getString(1)
                val tf = cursor.getDouble(2)
                val docLen = cursor.getDouble(3).coerceAtLeast(1.0)
                val ts = cursor.getLong(4)

                val df = docFreq[token] ?: 0
                val idf = ln(1.0 + (totalDocs - df + 0.5) / (df + 0.5))
                val denom = tf + BM25_K1 * (1.0 - BM25_B + BM25_B * (docLen / avgDocLen))
                val contribution = idf * ((tf * (BM25_K1 + 1.0)) / denom)
                if (contribution > 0.0) {
                    scoreByUid[uid] = (scoreByUid[uid] ?: 0.0) + contribution
                    tsByUid[uid] = ts
                }
            }
        }

        if (scoreByUid.isEmpty()) return@withContext emptyList()

        val topUids = scoreByUid.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, Double>> { it.value }
                    .thenByDescending { tsByUid[it.key] ?: 0L },
            )
            .take(limit)
            .map { it.key }

        val turnsByUid = readTurnsByUidsLocked(db, topUids)
        topUids.mapNotNull { uid ->
            val turn = turnsByUid[uid] ?: return@mapNotNull null
            val score = scoreByUid[uid] ?: return@mapNotNull null
            LexicalCandidate(turn = turn, bm25Score = score)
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
    ): List<VectorCandidate> = withContext(Dispatchers.IO) {
        if (queryVector.isEmpty() || modelId.isBlank() || limit <= 0) return@withContext emptyList()

        val whereParts = mutableListOf("v.model_id = ?", "v.dim = ?")
        val args = mutableListOf(modelId, queryVector.size.toString())
        if (!appendScopeFilters(
                whereParts = whereParts,
                args = args,
                tableAlias = "t",
                scope = scope,
                currentSessionId = currentSessionId,
                targetSessionId = targetSessionId,
                excludeSessionId = excludeSessionId,
                excludeMinTurnIndex = excludeMinTurnIndex,
            )
        ) {
            return@withContext emptyList()
        }

        val sql = """
            SELECT t.turn_uid, t.session_id, t.session_title, t.turn_index, t.timestamp_millis,
                   t.user_text, t.assistant_text, t.content_hash,
                   v.scale, v.vector
            FROM $TABLE_VECTORS v
            JOIN $TABLE_TURNS t ON t.turn_uid = v.turn_uid
            WHERE ${whereParts.joinToString(" AND ")}
        """.trimIndent()

        val candidates = mutableListOf<VectorCandidate>()
        val db = dbHelper.readableDatabase
        db.rawQuery(sql, args.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) {
                val scale = cursor.getFloat(8)
                val blob = cursor.getBlob(9) ?: continue
                val quantized = QuantizedEmbedding(
                    modelId = modelId,
                    dimension = queryVector.size,
                    scale = scale,
                    values = blob,
                )
                val sim = RagVectorMath.cosineSimilarity(queryVector, quantized)
                if (sim > 0.0) {
                    candidates += VectorCandidate(
                        turn = readTurnFromCursor(cursor),
                        cosineSimilarity = sim,
                    )
                }
            }
        }

        candidates.sortedWith(
            compareByDescending<VectorCandidate> { it.cosineSimilarity }
                .thenByDescending { it.turn.timestampMillis },
        ).take(limit)
    }

    override suspend fun readTurns(
        sessionId: String,
        startTurnIndex: Int,
        endTurnIndex: Int,
    ): List<ChatRagTurn> = withContext(Dispatchers.IO) {
        val safeStart = startTurnIndex.coerceAtLeast(0)
        val safeEnd = endTurnIndex.coerceAtLeast(safeStart)
        val results = mutableListOf<ChatRagTurn>()
        val db = dbHelper.readableDatabase
        db.rawQuery(
            """
                SELECT turn_uid, session_id, session_title, turn_index, timestamp_millis,
                       user_text, assistant_text, content_hash
                FROM $TABLE_TURNS
                WHERE session_id = ? AND turn_index >= ? AND turn_index <= ?
                ORDER BY turn_index ASC
            """.trimIndent(),
            arrayOf(sessionId, safeStart.toString(), safeEnd.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                results += readTurnFromCursor(cursor)
            }
        }
        results
    }

    override suspend fun listIndexedSessions(limit: Int): List<IndexedSessionSummary> = withContext(Dispatchers.IO) {
        if (limit <= 0) return@withContext emptyList()
        val results = mutableListOf<IndexedSessionSummary>()
        val db = dbHelper.readableDatabase
        db.rawQuery(
            """
                SELECT session_id,
                       MAX(session_title) AS session_title,
                       COUNT(*) AS turn_count,
                       MAX(timestamp_millis) AS last_ts
                FROM $TABLE_TURNS
                GROUP BY session_id
                ORDER BY last_ts DESC, session_id ASC
                LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                results += IndexedSessionSummary(
                    sessionId = cursor.getString(0),
                    sessionTitle = cursor.getString(1),
                    turnCount = cursor.getInt(2),
                    lastTimestampMillis = cursor.getLong(3),
                )
            }
        }
        results
    }

    override suspend fun getTurnsMissingEmbedding(modelId: String, limit: Int): List<ChatRagTurn> =
        withContext(Dispatchers.IO) {
            if (modelId.isBlank() || limit <= 0) return@withContext emptyList()
            val results = mutableListOf<ChatRagTurn>()
            val db = dbHelper.readableDatabase
            db.rawQuery(
                """
                    SELECT t.turn_uid, t.session_id, t.session_title, t.turn_index, t.timestamp_millis,
                           t.user_text, t.assistant_text, t.content_hash
                    FROM $TABLE_TURNS t
                    LEFT JOIN $TABLE_VECTORS v ON v.turn_uid = t.turn_uid AND v.model_id = ?
                    WHERE v.turn_uid IS NULL
                    ORDER BY t.timestamp_millis DESC
                    LIMIT ?
                """.trimIndent(),
                arrayOf(modelId, limit.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    results += readTurnFromCursor(cursor)
                }
            }
            results
        }

    override suspend fun upsertEmbeddings(embeddings: Map<String, QuantizedEmbedding>) =
        withContext(Dispatchers.IO) {
            if (embeddings.isEmpty()) return@withContext
            writeMutex.withLock {
                val db = dbHelper.writableDatabase
                db.beginTransaction()
                try {
                    for ((uid, emb) in embeddings) {
                        db.rawQuery(
                            "SELECT session_id, turn_index FROM $TABLE_TURNS WHERE turn_uid = ?",
                            arrayOf(uid),
                        ).use { cursor ->
                            if (cursor.moveToFirst()) {
                                val values = ContentValues().apply {
                                    put("turn_uid", uid)
                                    put("session_id", cursor.getString(0))
                                    put("turn_index", cursor.getInt(1))
                                    put("model_id", emb.modelId)
                                    put("dim", emb.dimension)
                                    put("scale", emb.scale)
                                    put("vector", emb.values)
                                }
                                db.insertWithOnConflict(
                                    TABLE_VECTORS,
                                    null,
                                    values,
                                    SQLiteDatabase.CONFLICT_REPLACE,
                                )
                            }
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        }

    override fun close() {
        runCatching { dbHelper.close() }
    }

    private fun buildWeightedPostings(turn: ChatRagTurn): Map<String, Double> {
        val weights = LinkedHashMap<String, Double>()
        RagTokenizer.extractTokens(turn.sessionTitle).forEach { token ->
            weights[token] = (weights[token] ?: 0.0) + TITLE_WEIGHT
        }
        RagTokenizer.extractTokens(turn.userText).forEach { token ->
            weights[token] = (weights[token] ?: 0.0) + USER_WEIGHT
        }
        RagTokenizer.extractTokens(turn.assistantText).forEach { token ->
            weights[token] = (weights[token] ?: 0.0) + ASSISTANT_WEIGHT
        }
        if (weights.size <= MAX_POSTING_TOKENS_PER_TURN) {
            return weights
        }
        return weights.entries
            .sortedByDescending { it.value }
            .take(MAX_POSTING_TOKENS_PER_TURN)
            .associate { it.key to it.value }
    }

    private fun readTurnsByUidsLocked(db: SQLiteDatabase, uids: List<String>): Map<String, ChatRagTurn> {
        if (uids.isEmpty()) return emptyMap()
        val placeholders = uids.joinToString(",") { "?" }
        val result = HashMap<String, ChatRagTurn>(uids.size)
        db.rawQuery(
            """
                SELECT turn_uid, session_id, session_title, turn_index, timestamp_millis,
                       user_text, assistant_text, content_hash
                FROM $TABLE_TURNS
                WHERE turn_uid IN ($placeholders)
            """.trimIndent(),
            uids.toTypedArray(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val turn = readTurnFromCursor(cursor)
                result[turn.turnUid] = turn
            }
        }
        return result
    }

    private fun deleteTurnLocked(db: SQLiteDatabase, turnUid: String) {
        db.delete(TABLE_POSTINGS, "turn_uid = ?", arrayOf(turnUid))
        db.delete(TABLE_VECTORS, "turn_uid = ?", arrayOf(turnUid))
        db.delete(TABLE_TURNS, "turn_uid = ?", arrayOf(turnUid))
    }

    private fun upsertEmbeddingLocked(
        db: SQLiteDatabase,
        turn: ChatRagTurn,
        emb: QuantizedEmbedding,
    ) {
        val values = ContentValues().apply {
            put("turn_uid", turn.turnUid)
            put("session_id", turn.sessionId)
            put("turn_index", turn.turnIndex)
            put("model_id", emb.modelId)
            put("dim", emb.dimension)
            put("scale", emb.scale)
            put("vector", emb.values)
        }
        db.insertWithOnConflict(
            TABLE_VECTORS,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    private fun appendScopeFilters(
        whereParts: MutableList<String>,
        args: MutableList<String>,
        tableAlias: String,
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
                whereParts += "$tableAlias.session_id = ?"
                args += current
            }

            ChatRagScope.SPECIFIC_SESSION -> {
                val target = targetSessionId?.takeIf { it.isNotBlank() } ?: return false
                whereParts += "$tableAlias.session_id = ?"
                args += target
            }
        }
        if (excludeSessionId != null && excludeMinTurnIndex != null) {
            whereParts += "NOT ($tableAlias.session_id = ? AND $tableAlias.turn_index >= ?)"
            args += excludeSessionId
            args += excludeMinTurnIndex.toString()
        }
        return true
    }

    private fun readTurnFromCursor(cursor: Cursor): ChatRagTurn {
        return ChatRagTurn(
            turnUid = cursor.getString(0),
            sessionId = cursor.getString(1),
            sessionTitle = cursor.getString(2),
            turnIndex = cursor.getInt(3),
            timestampMillis = cursor.getLong(4),
            userText = cursor.getString(5),
            assistantText = cursor.getString(6),
            contentHash = cursor.getString(7),
        )
    }

    private class RagDatabaseHelper(
        context: Context,
        dbPath: String,
    ) : SQLiteOpenHelper(context, dbPath, null, DB_VERSION) {

        init {
            setWriteAheadLoggingEnabled(true)
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                    CREATE TABLE IF NOT EXISTS $TABLE_TURNS (
                        turn_uid TEXT PRIMARY KEY,
                        session_id TEXT NOT NULL,
                        session_title TEXT NOT NULL,
                        turn_index INTEGER NOT NULL,
                        timestamp_millis INTEGER NOT NULL,
                        user_text TEXT NOT NULL,
                        assistant_text TEXT NOT NULL,
                        content_hash TEXT NOT NULL,
                        doc_len REAL NOT NULL DEFAULT 1.0,
                        UNIQUE(session_id, turn_index)
                    )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_chat_turns_session_turn ON $TABLE_TURNS(session_id, turn_index)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_chat_turns_ts ON $TABLE_TURNS(timestamp_millis DESC)",
            )
            db.execSQL(
                """
                    CREATE TABLE IF NOT EXISTS $TABLE_POSTINGS (
                        token TEXT NOT NULL,
                        turn_uid TEXT NOT NULL,
                        session_id TEXT NOT NULL,
                        turn_index INTEGER NOT NULL,
                        weighted_tf REAL NOT NULL,
                        PRIMARY KEY (token, turn_uid)
                    ) WITHOUT ROWID
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_chat_postings_turn ON $TABLE_POSTINGS(turn_uid)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_chat_postings_session ON $TABLE_POSTINGS(session_id)",
            )
            db.execSQL(
                """
                    CREATE TABLE IF NOT EXISTS $TABLE_VECTORS (
                        turn_uid TEXT PRIMARY KEY,
                        session_id TEXT NOT NULL,
                        turn_index INTEGER NOT NULL,
                        model_id TEXT NOT NULL,
                        dim INTEGER NOT NULL,
                        scale REAL NOT NULL,
                        vector BLOB NOT NULL
                    )
                """.trimIndent(),
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_chat_turn_vectors_model ON $TABLE_VECTORS(model_id, session_id)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                db.execSQL("DROP TABLE IF EXISTS chat_turns_fts")
                db.execSQL("DROP TABLE IF EXISTS $TABLE_POSTINGS")
                db.execSQL("DROP TABLE IF EXISTS $TABLE_VECTORS")
                db.execSQL("DROP TABLE IF EXISTS $TABLE_TURNS")
                onCreate(db)
            }
        }
    }

    companion object {
        const val DEFAULT_DIRECTORY_NAME = "rag"
        const val DEFAULT_DATABASE_NAME = "chat_rag.db"
        private const val DB_VERSION = 2
        private const val TABLE_TURNS = "chat_turns"
        private const val TABLE_POSTINGS = "chat_turn_postings"
        private const val TABLE_VECTORS = "chat_turn_vectors"

        private const val BM25_K1 = 1.5
        private const val BM25_B = 0.75
        private const val TITLE_WEIGHT = 1.5
        private const val USER_WEIGHT = 2.0
        private const val ASSISTANT_WEIGHT = 1.0
        private const val MAX_POSTING_TOKENS_PER_TURN = 384

        fun defaultDatabaseFile(context: Context): File {
            return File(File(context.applicationContext.filesDir, DEFAULT_DIRECTORY_NAME), DEFAULT_DATABASE_NAME)
        }
    }
}
