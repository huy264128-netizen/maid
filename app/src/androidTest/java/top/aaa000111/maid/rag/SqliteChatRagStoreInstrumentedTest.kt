package top.aaa000111.maid.rag

import ai.koog.prompt.message.Message
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import top.aaa000111.maid.chat.ChatItem
import top.aaa000111.maid.chat.PersistedChatSession
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SqliteChatRagStoreInstrumentedTest {

    private lateinit var testDir: File
    private lateinit var dbFile: File

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        testDir = File(context.cacheDir, "rag_instr_${UUID.randomUUID()}").apply { mkdirs() }
        dbFile = File(testDir, "chat_rag.db")
    }

    @After
    fun tearDown() {
        testDir.deleteRecursively()
    }

    private fun makeSession(
        id: String,
        title: String,
        exchanges: List<Pair<String, String>>,
        baseTs: Long = 1_750_000_000_000L,
    ): PersistedChatSession {
        val items = mutableListOf<ChatItem>()
        val history = mutableListOf<Message>()
        exchanges.forEachIndexed { idx, (user, assistant) ->
            val ts = baseTs + idx * 60_000L
            items += ChatItem.UserMessage(content = user, createdAtMillis = ts)
            items += ChatItem.AssistantMessage(markdown = assistant, createdAtMillis = ts + 1_000L)
            history += Message.User(content = user, metaInfo = RequestMetaInfo.Empty)
            history += Message.Assistant(content = assistant, metaInfo = ResponseMetaInfo.Empty)
        }
        return PersistedChatSession(
            id = id,
            title = title,
            createdAtMillis = baseTs,
            updatedAtMillis = baseTs + exchanges.size * 60_000L,
            items = items,
            history = history,
        )
    }

    @Test
    fun sqliteFts5_globalSearchHotWindowExclusionAndPersistenceAcrossReopen() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val now = 1_760_000_000_000L

        val store1 = SqliteChatRagStore(context = context, dbFile = dbFile)
        val engine1 = ChatRagEngine(store = store1, nowProvider = { now })

        val archiveSession = makeSession(
            id = "emu-archive-1",
            title = "PRoot 容器网络调试",
            exchanges = listOf(
                "本地 SearXNG 端口冲突怎么排查？" to "检查 127.0.0.1:8888 监听状态并调整 safeLocalProotPort 配置。",
                "怎么导出日志文件？" to "使用 exportFileFromSession 导出到会话附件。",
            ),
            baseTs = now - 86_400_000L * 2,
        )
        val currentSession = makeSession(
            id = "emu-current-1",
            title = "日常开发",
            exchanges = listOf(
                "很早之前记过 SearXNG 端口是 8888" to "对，本机默认回环端口 8888。",
                "中间聊聊午饭" to "可以吃牛肉面。",
                "刚在热窗口里提到的 SearXNG 端口" to "当前热窗口刚讨论过，不应重复召回。",
            ),
            baseTs = now - 600_000L,
        )

        engine1.syncAllSessions(listOf(archiveSession, currentSession))
        assertTrue("Database file should be created on disk", dbFile.isFile && dbFile.length() > 0)
        store1.close()

        // 重新打开 SQLite 数据库验证持久化与真实 Android FTS5 BM25 检索
        val store2 = SqliteChatRagStore(context = context, dbFile = dbFile)
        try {
            val engine2 = ChatRagEngine(store = store2, nowProvider = { now })

            val globalHits = engine2.search(
                query = "SearXNG 端口 8888",
                currentSessionId = "emu-current-1",
                currentSessionHotStartTurn = 2,
                limit = 5,
            )
            val refs = globalHits.map { it.turn.sessionId to it.turn.turnIndex }
            assertTrue("Expected cross-session hit in emu-archive-1", refs.contains("emu-archive-1" to 0))
            assertTrue("Expected archived hit in emu-current-1", refs.contains("emu-current-1" to 0))
            assertFalse("Hot-window turn must be excluded", refs.contains("emu-current-1" to 2))

            // 验证前后扩窗读取原文
            val expanded = engine2.readTurns(sessionId = "emu-archive-1", startTurnIndex = 0)
            assertEquals(listOf(0, 1), expanded.map { it.turnIndex })
            assertTrue(expanded[0].assistantText.contains("safeLocalProotPort"))

            // 验证显式回忆预检
            val precheck = engine2.precheckForPrompt(
                userQuery = "回忆一下上次聊的 SearXNG 端口排查",
                currentSessionId = "emu-current-1",
                currentSessionHotStartTurn = 2,
            )
            assertEquals(ChatRagPrecheckMode.EXPLICIT_INLINE, precheck.mode)
            assertTrue(precheck.promptAddition.contains("emu-archive-1"))

            // 验证删除单个会话与全量清理
            engine2.deleteSession("emu-archive-1")
            assertEquals(listOf("emu-current-1"), engine2.listSessions().map { it.sessionId })
            engine2.clearAll()
            assertTrue(engine2.listSessions().isEmpty())
        } finally {
            store2.close()
        }
    }

    @Test
    fun sqliteInt8VectorBackfillAndHybridSearch_workOnRealAndroidSqlite() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val fakeEmbedder = object : LocalTextEmbedder {
            override val modelId: String = "emu-local-emb-v1"
            override val dimension: Int = 8

            override suspend fun embed(text: String): FloatArray {
                return when {
                    text.contains("续航") || text.contains("电池") || text.contains("省电") ->
                        floatArrayOf(0.95f, 0.1f, 0f, 0f, 0f, 0f, 0f, 0f)

                    text.contains("数据库") || text.contains("索引") ->
                        floatArrayOf(0f, 0f, 0.95f, 0.1f, 0f, 0f, 0f, 0f)

                    else -> floatArrayOf(0f, 0f, 0f, 0f, 0.95f, 0.1f, 0f, 0f)
                }
            }
        }

        val store = SqliteChatRagStore(context = context, dbFile = dbFile)
        try {
            var embedder: LocalTextEmbedder = DisabledLocalTextEmbedder
            val engine = ChatRagEngine(store = store, embedderProvider = { embedder })

            val sessions = (0 until 20).map { sIdx ->
                makeSession(
                    id = "s-batch-$sIdx",
                    title = "综合会话 $sIdx",
                    exchanges = (0 until 10).map { tIdx ->
                        if (sIdx == 7 && tIdx == 3) {
                            "如何减少后台唤醒实现省电？" to "合并 WorkManager 周期任务并限制唤醒锁可提升续航。"
                        } else {
                            "普通问题 $sIdx-$tIdx 关于模块 mod_$sIdx" to "普通回复内容 $sIdx-$tIdx"
                        }
                    },
                )
            }
            engine.syncAllSessions(sessions)

            // 启用端侧向量并分批补算全部 200 轮
            embedder = fakeEmbedder
            var totalBackfilled = 0
            while (true) {
                val batch = engine.backfillMissingEmbeddings(batchSize = 64)
                if (batch == 0) break
                totalBackfilled += batch
            }
            assertEquals(200, totalBackfilled)

            // 验证无词法重叠的同义查询“电池”通过 SQLite BLOB Int8 向量扫描毫秒级命中
            val startNanos = System.nanoTime()
            val hits = engine.search(query = "电池", limit = 3)
            val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000.0

            assertTrue("Expected semantic vector hit on SQLite store", hits.isNotEmpty())
            assertEquals("s-batch-7", hits.first().turn.sessionId)
            assertEquals(3, hits.first().turn.turnIndex)
            assertTrue("Expected cosine > 0.9, got ${hits.first().vectorScore}", (hits.first().vectorScore ?: 0.0) > 0.9)
            assertTrue("200-turn local hybrid search should be fast, took ${elapsedMs}ms", elapsedMs < 500.0)
        } finally {
            store.close()
        }
    }

    @Test
    fun appRuntimeDefaultChatRagManager_isInitializedOnEmulator() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val defaultDb = SqliteChatRagStore.defaultDatabaseFile(context)
        assertTrue(ChatRagManager.isReady)
        assertEquals(File(context.filesDir, "rag/chat_rag.db").absolutePath, defaultDb.absolutePath)
    }
}
