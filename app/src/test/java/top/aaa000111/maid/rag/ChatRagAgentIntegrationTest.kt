package top.aaa000111.maid.rag

import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.ChatAgent
import top.aaa000111.maid.chat.ChatSession

class ChatRagAgentIntegrationTest {

    private val testModel = LLModel(
        provider = LLMProvider.OpenAI,
        id = "gpt-4o-mini",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 128_000L,
    )

    private class ScriptedPromptExecutor(
        private val responder: (prompt: Prompt, tools: List<ai.koog.agents.core.tools.ToolDescriptor>) -> List<Message.Response>,
    ) : PromptExecutor {
        val capturedPrompts = mutableListOf<Prompt>()

        override suspend fun execute(
            prompt: Prompt,
            model: LLModel,
            tools: List<ai.koog.agents.core.tools.ToolDescriptor>,
        ): List<Message.Response> {
            capturedPrompts += prompt
            return responder(prompt, tools)
        }

        override fun executeStreaming(
            prompt: Prompt,
            model: LLModel,
            tools: List<ai.koog.agents.core.tools.ToolDescriptor>,
        ): Flow<StreamFrame> = emptyFlow()

        override suspend fun moderate(
            prompt: Prompt,
            model: LLModel,
        ): ModerationResult = throw UnsupportedOperationException()
    }

    @Test
    fun chatAgent_usesHotWindowSlicingGlobalRagToolsAndDoesNotPersistTransientHints() = runBlocking {
        val store = InMemoryChatRagStore()
        val windowPolicy = ChatHistoryWindowPolicy(maxHotTurns = 2, maxHotChars = 50_000, minHotTurns = 2)
        val engine = ChatRagEngine(store = store, windowPolicy = windowPolicy)

        // 先建立另一个历史会话并索引（验证默认全局检索）
        val archiveSession = ChatSession(id = "session-archive", title = "API 网关约定")
        archiveSession.recordExchange(
            userMessage = "我们网关鉴权头部和限流阈值怎么定的？",
            assistantReply = "请求头固定为 X-Maid-Token，限流阈值是每分钟 120 次。",
        )
        engine.indexSession(archiveSession)

        // 当前长会话已有 5 轮对话（热窗口仅保留最近 2 轮，前 3 轮滑入冷历史）
        val currentSession = ChatSession(id = "session-long-active", title = "持续开发")
        currentSession.recordExchange("第一轮讨论：老代号是 Project-Orion", "好的，记住老代号 Project-Orion。")
        currentSession.recordExchange("第二轮聊点别的", "收到。")
        currentSession.recordExchange("第三轮聊天气", "今天晴天。")
        currentSession.recordExchange("第四轮聊 UI 配色", "使用 Material 3 动态主题。")
        currentSession.recordExchange("第五轮聊构建命令", "用 ./gradlew :app:assembleDebug。")
        engine.indexSession(currentSession)

        var step = 0
        val executor = ScriptedPromptExecutor { prompt, tools ->
            assertTrue(tools.any { it.name == "searchChatHistory" })
            assertTrue(tools.any { it.name == "readChatTurns" })
            assertTrue(tools.any { it.name == "listIndexedChatSessions" })
            step += 1
            when (step) {
                1 -> {
                    // 验证热窗口生效：老的第 1 轮不在初始历史消息中，而最近 2 轮在
                    val systemAndHistory = prompt.messages.dropLast(1).joinToString("\n") { it.content }
                    assertFalse(systemAndHistory.contains("Project-Orion"))
                    assertTrue(systemAndHistory.contains("第四轮聊 UI 配色"))
                    assertTrue(systemAndHistory.contains("第五轮聊构建命令"))
                    // 验证预检线索附在当前 User 消息而不是 System Prompt
                    val systemPromptText = prompt.messages.first { it is Message.System }.content
                    assertFalse(systemPromptText.contains("sessionId=session-archive"))
                    val currentUserText = prompt.messages.last { it is Message.User }.content
                    assertTrue(currentUserText.contains("sessionId=session-archive"))

                    listOf(
                        Message.Tool.Call(
                            id = "rag-1",
                            tool = "searchChatHistory",
                            content = """{"query":"网关鉴权 限流阈值"}""",
                            metaInfo = ResponseMetaInfo.Empty,
                        ),
                    )
                }

                2 -> listOf(
                    Message.Tool.Call(
                        id = "rag-2",
                        tool = "readChatTurns",
                        content = """{"sessionId":"session-archive","startTurnIndex":0}""",
                        metaInfo = ResponseMetaInfo.Empty,
                    ),
                )

                else -> {
                    // 确认工具结果中已包含跨会话原文
                    val allToolOutputs = prompt.messages.joinToString("\n") { it.content }
                    assertTrue(allToolOutputs.contains("X-Maid-Token"))
                    assertTrue(allToolOutputs.contains("每分钟 120 次"))
                    listOf(
                        Message.Assistant(
                            content = "之前在「API 网关约定」会话中定的是 X-Maid-Token，限流每分钟 120 次。",
                            metaInfo = ResponseMetaInfo.Empty,
                        ),
                    )
                }
            }
        }

        val agent = ChatAgent(
            promptExecutor = executor,
            model = testModel,
            enableMemory = false,
            autoSaveMemory = false,
            plannerLifecycleManager = null,
            researchAgent = null,
            visionToolSet = null,
            chatRagEngineProvider = { engine },
        )

        val reply = agent.chat("帮我确认下网关鉴权头部和限流阈值", session = currentSession)
        assertTrue(reply.contains("X-Maid-Token"))
        assertEquals(3, step)

        // 确认持久化到 session.history 的用户消息干净无瞬态 RAG 预检线索
        val persistedUserMessage = currentSession.historySnapshot()
            .last { it is Message.User }
            .content
        assertEquals("帮我确认下网关鉴权头部和限流阈值", persistedUserMessage)

        // 确认本轮新对话已自动写入索引，可被另一个新会话全局检索到
        val recalledFromThirdSession = engine.search(
            query = "X-Maid-Token 限流",
            currentSessionId = "session-brand-new",
            currentSessionHotStartTurn = 0,
        )
        assertTrue(recalledFromThirdSession.any { it.turn.sessionId == "session-long-active" })
    }
}
