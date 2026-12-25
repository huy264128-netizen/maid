package top.aaa000111.maid.rag

import ai.koog.prompt.message.Message
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.chat.ChatItem
import top.aaa000111.maid.chat.PersistedChatSession

class ChatRagEngineTest {

    private fun makeSession(
        id: String,
        title: String,
        exchanges: List<Pair<String, String>>,
        baseTs: Long = 1_700_000_000_000L,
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
    fun tokenizer_stripsBoilerplateAndBuildsSafeFtsMatchQuery() {
        val raw = """
            帮我排查 PRoot 的挂载参数

            [当前会话公用 URI 池（信息来源：当前会话历次输入累计暂存的文件与图片 URI）]
            - [文件] id=file_1 | 文件名: log.txt | uri=content://foo/bar
        """.trimIndent()

        assertEquals("帮我排查 PRoot 的挂载参数", RagTokenizer.stripPromptBoilerplate(raw))

        val ftsQuery = RagTokenizer.toFtsMatchQuery("""PRoot "bind-mount" /root/app_config.yaml""")
        assertTrue(ftsQuery.contains("\"proot\""))
        assertTrue(ftsQuery.contains("\"bind\""))
        assertTrue(ftsQuery.contains("\"mount\""))
        assertFalse(ftsQuery.contains("bind-mount\"\""))
    }

    @Test
    fun windowPolicy_slicesAlongTurnBoundariesAndAlignsWithExtractor() {
        val exchanges = (0 until 10).map { i -> "问题 $i 关于模块 alpha_$i" to "回答 $i 内容 beta_$i" }
        val session = makeSession("s-long", "长会话", exchanges)

        val policy = ChatHistoryWindowPolicy(maxHotTurns = 4, maxHotChars = 50_000, minHotTurns = 2)
        val slice = policy.sliceHistory(session.history)

        assertEquals(10, slice.totalTurnCount)
        assertEquals(6, slice.archivedTurnCount)
        assertEquals(6, slice.hotStartTurnIndex)
        assertEquals(8, slice.visibleHistory.size) // 4 turns * 2 messages
        assertTrue(slice.visibleHistory.first() is Message.User)
        assertTrue(slice.visibleHistory.first().content.contains("问题 6"))

        val extracted = ChatTurnExtractor.extract(session)
        assertEquals(10, extracted.size)
        assertEquals((0 until 10).toList(), extracted.map { it.turnIndex })
        assertTrue(extracted[slice.hotStartTurnIndex].userText.contains("问题 6"))
    }

    @Test
    fun search_defaultsToGlobalScopeAndExcludesCurrentSessionHotWindow() = runBlocking {
        val store = InMemoryChatRagStore()
        val now = 1_750_000_000_000L
        val engine = ChatRagEngine(store = store, nowProvider = { now })

        val otherSession = makeSession(
            id = "session-kotlin",
            title = "Kotlin 协程优化",
            exchanges = listOf(
                "我们用 Dispatchers.IO 处理 SQLite WAL 写入" to "对，配合单写 Mutex 避免数据库锁竞争。",
                "定时清理策略怎么定？" to "每周日凌晨保留最近 30 天记录。",
            ),
            baseTs = now - 86_400_000L * 3,
        )
        val currentSession = makeSession(
            id = "session-current",
            title = "当前讨论",
            exchanges = listOf(
                "早期需求：SQLite WAL 模式开启方式" to "在 SQLiteOpenHelper 初始化里调用 setWriteAheadLoggingEnabled(true)。",
                "中间聊聊天气" to "今天多云。",
                "热窗口里刚提过的 SQLite WAL 问题" to "刚确认完，不需要再从冷历史重复召回。",
            ),
            baseTs = now - 3_600_000L,
        )

        engine.syncAllSessions(listOf(otherSession, currentSession))

        // 当前会话热窗口从 turnIndex=2 开始；默认 GLOBAL 应命中 otherSession(turn 0) 与 currentSession(turn 0)，且排除 currentSession(turn 2)
        val globalHits = engine.search(
            query = "SQLite WAL",
            currentSessionId = "session-current",
            currentSessionHotStartTurn = 2,
            limit = 5,
        )
        val hitRefs = globalHits.map { it.turn.sessionId to it.turn.turnIndex }
        assertTrue(hitRefs.contains("session-kotlin" to 0))
        assertTrue(hitRefs.contains("session-current" to 0))
        assertFalse(hitRefs.contains("session-current" to 2))

        // 限定 CURRENT_SESSION 时只返回当前会话冷历史
        val currentOnlyHits = engine.search(
            query = "SQLite WAL",
            scope = ChatRagScope.CURRENT_SESSION,
            currentSessionId = "session-current",
            currentSessionHotStartTurn = 2,
        )
        assertEquals(listOf("session-current" to 0), currentOnlyHits.map { it.turn.sessionId to it.turn.turnIndex })

        // 限定 SPECIFIC_SESSION 时只返回目标会话
        val specificHits = engine.search(
            query = "SQLite WAL",
            scope = ChatRagScope.SPECIFIC_SESSION,
            currentSessionId = "session-current",
            targetSessionId = "session-kotlin",
            currentSessionHotStartTurn = 2,
        )
        assertEquals(listOf("session-kotlin" to 0), specificHits.map { it.turn.sessionId to it.turn.turnIndex })
    }

    @Test
    fun readTurns_expandsNeighboringTurnsByDefault() = runBlocking {
        val store = InMemoryChatRagStore()
        val engine = ChatRagEngine(store = store)
        val session = makeSession(
            id = "s-neighbors",
            title = "上下文扩窗",
            exchanges = (0..5).map { i -> "第 $i 轮提问" to "第 $i 轮回复" },
        )
        engine.indexSession(session)

        val expanded = engine.readTurns(sessionId = "s-neighbors", startTurnIndex = 3)
        assertEquals(listOf(2, 3, 4), expanded.map { it.turnIndex })

        val bounded = engine.readTurns(sessionId = "s-neighbors", startTurnIndex = 0, endTurnIndex = 10)
        assertEquals(ChatRagEngine.MAX_READ_TURNS_PER_CALL, bounded.size)
    }

    @Test
    fun hybridSearch_supportsLocalInt8VectorBackfillAndSemanticRecall() = runBlocking {
        val store = InMemoryChatRagStore()
        val fakeEmbedder = object : LocalTextEmbedder {
            override val modelId: String = "fake-local-emb-v1"
            override val dimension: Int = 4

            override suspend fun embed(text: String): FloatArray {
                return when {
                    text.contains("续航") || text.contains("省电") || text.contains("电池") ->
                        floatArrayOf(0.95f, 0.10f, 0.05f, 0.0f)

                    text.contains("菜谱") || text.contains("红烧肉") ->
                        floatArrayOf(0.05f, 0.95f, 0.05f, 0.0f)

                    else -> floatArrayOf(0.0f, 0.0f, 0.1f, 0.98f)
                }
            }
        }

        // 先在无向量模式下建索引（模拟 Phase 1）
        var activeEmbedder: LocalTextEmbedder = DisabledLocalTextEmbedder
        val engine = ChatRagEngine(
            store = store,
            embedderProvider = { activeEmbedder },
        )
        val batterySession = makeSession(
            id = "s-power",
            title = "手机设置",
            exchanges = listOf(
                "后台省电策略怎么开？" to "关闭高耗电应用的自启动并限制后台唤醒可显著提升续航。",
            ),
        )
        val cookingSession = makeSession(
            id = "s-cook",
            title = "做饭笔记",
            exchanges = listOf(
                "红烧肉菜谱比例" to "五花肉配冰糖生抽老抽小火慢炖 50 分钟。",
            ),
        )
        engine.syncAllSessions(listOf(batterySession, cookingSession))

        // Phase 2 启用本地 Embedding 模型并补算向量
        activeEmbedder = fakeEmbedder
        val backfilled = engine.backfillMissingEmbeddings(batchSize = 10)
        assertEquals(2, backfilled)

        // 用词法零重叠的同义查询（“电池”）仍能通过本地 Int8 向量命中“省电/续航”会话
        val hits = engine.search(query = "电池", limit = 3)
        assertTrue(hits.isNotEmpty())
        assertEquals("s-power", hits.first().turn.sessionId)
        assertTrue((hits.first().vectorScore ?: 0.0) > 0.9)
    }

    @Test
    fun precheck_returnsNoneForChitchatHintForHighMatchAndInlineForExplicitRecall() = runBlocking {
        val store = InMemoryChatRagStore()
        val now = 1_750_000_000_000L
        val engine = ChatRagEngine(store = store, nowProvider = { now })

        val pastSession = makeSession(
            id = "s-deploy",
            title = "服务器部署方案",
            exchanges = listOf(
                "Nginx 反向代理 WebSocket 超时配置怎么写？" to "配置 proxy_read_timeout 3600s 并设置 Upgrade 和 Connection 请求头。",
            ),
            baseTs = now - 86_400_000L,
        )
        engine.indexSession(pastSession)

        // 闲聊 -> NONE
        val chitchat = engine.precheckForPrompt(
            userQuery = "好的谢谢",
            currentSessionId = "s-new",
            currentSessionHotStartTurn = 0,
        )
        assertEquals(ChatRagPrecheckMode.NONE, chitchat.mode)
        assertTrue(chitchat.promptAddition.isEmpty())

        // 高相关提问（无显式回忆词）-> HINT_ONLY
        val hint = engine.precheckForPrompt(
            userQuery = "Nginx 反向代理 WebSocket 超时怎么配",
            currentSessionId = "s-new",
            currentSessionHotStartTurn = 0,
        )
        assertEquals(ChatRagPrecheckMode.HINT_ONLY, hint.mode)
        assertTrue(hint.promptAddition.contains("sessionId=s-deploy"))
        assertTrue(hint.promptAddition.contains("turnIndex=0"))

        // 显式回忆词 -> EXPLICIT_INLINE
        val explicit = engine.precheckForPrompt(
            userQuery = "回忆一下上次聊的 Nginx WebSocket 方案",
            currentSessionId = "s-new",
            currentSessionHotStartTurn = 0,
        )
        assertEquals(ChatRagPrecheckMode.EXPLICIT_INLINE, explicit.mode)
        assertTrue(explicit.promptAddition.contains("proxy_read_timeout 3600s"))
    }

    @Test
    fun lifecycle_deleteSessionAndClearAllRemoveIndexedData() = runBlocking {
        val store = InMemoryChatRagStore()
        val engine = ChatRagEngine(store = store)

        val s1 = makeSession("s1", "会话一", listOf("Rust 所有权模型" to "借用检查器保证内存安全"))
        val s2 = makeSession("s2", "会话二", listOf("Compose 状态提升" to "单向数据流让 UI 更易测试"))
        engine.syncAllSessions(listOf(s1, s2))
        assertEquals(2, engine.listSessions().size)

        engine.deleteSession("s1")
        assertEquals(listOf("s2"), engine.listSessions().map { it.sessionId })
        assertTrue(engine.search("Rust 所有权").isEmpty())

        engine.clearAll()
        assertTrue(engine.listSessions().isEmpty())
    }
}
