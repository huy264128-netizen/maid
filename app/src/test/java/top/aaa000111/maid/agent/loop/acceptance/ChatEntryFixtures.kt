package top.aaa000111.maid.agent.loop.acceptance

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import ai.koog.agents.core.tools.reflect.tools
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
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import top.aaa000111.maid.agent.ChatAgent
import top.aaa000111.maid.chat.ChatItem
import top.aaa000111.maid.chat.ChatModelAvailability
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.ChatSessionState
import top.aaa000111.maid.chat.ChatSessionStore
import top.aaa000111.maid.chat.ChatTaskDispatcher
import top.aaa000111.maid.chat.ChatUiState
import top.aaa000111.maid.chat.UserInput
import top.aaa000111.maid.provider.LlmProvider
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal const val FIXTURE_MODEL = "maid-local-fixture"
internal val fixtureModel = LLModel(
    provider = LLMProvider.OpenAI,
    id = FIXTURE_MODEL,
    capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
    contextLength = 128_000L,
)

internal fun acceptanceTest(block: suspend () -> Unit) = runBlocking {
    withTimeout(15_000L) { block() }
}

/** 仅在测试内返回脚本消息。保留每次真实模型请求的消息顺序，断言放在调度器外。 */
internal class ScriptedChatProvider(
    private val stream: ((List<Message>) -> Flow<StreamFrame>)? = null,
    private val respond: suspend (List<Message>) -> List<Message.Response> = {
        error("Unexpected non-streaming request")
    },
) : PromptExecutor {
    val prompts = CopyOnWriteArrayList<List<Message>>()
    val advertised = CopyOnWriteArrayList<List<String>>()

    override suspend fun execute(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>,
    ): List<Message.Response> {
        val messages = prompt.messages.toList()
        prompts.add(messages)
        advertised.add(tools.map { it.name })
        return respond(messages)
    }

    override fun executeStreaming(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>,
    ): Flow<StreamFrame> = flow {
        if (stream != null) {
            val messages = prompt.messages.toList()
            prompts.add(messages)
            advertised.add(tools.map { it.name })
            emitAll(stream.invoke(messages))
            return@flow
        }
        // 相同的脚本可用于旧入口的完整响应和新适配器的流式请求。
        val response = execute(prompt, model, tools)
        for (message in response) {
            when (message) {
                is Message.Assistant -> emit(StreamFrame.Append(message.content))
                is Message.Tool.Call -> emit(StreamFrame.ToolCall(message.id, message.tool, message.content))
            }
        }
        val reason = if (response.any { it is Message.Tool.Call }) "tool_calls" else "stop"
        emit(StreamFrame.End(reason, ResponseMetaInfo.Empty))
    }

    override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
        error("Unexpected moderation request")
}

internal fun answer(text: String) = listOf(Message.Assistant(content = text, metaInfo = ResponseMetaInfo.Empty))

internal fun readTextCall(id: String = "read-1") = Message.Tool.Call(
    id = id,
    tool = "readFixtureText",
    content = "{}",
    metaInfo = ResponseMetaInfo.Empty,
)

internal class TextFixture(private val read: suspend () -> String) : ToolSet {
    val invocations = AtomicInteger()

    @Tool
    @LLMDescription("Read a fixed piece of synthetic text")
    suspend fun readFixtureText(): String {
        invocations.incrementAndGet()
        return read()
    }
}

internal suspend fun withChat(
    executor: PromptExecutor,
    fixture: TextFixture? = null,
    store: ChatSessionStore? = null,
    provider: LlmProvider = LlmProvider.OPENAI,
    block: suspend ChatTaskDispatcher.() -> Unit,
) {
    val agent = ChatAgent(
        promptExecutor = executor,
        model = fixtureModel,
        provider = provider,
        toolRegistry = if (fixture == null) ToolRegistry.EMPTY else ToolRegistry { tools(fixture) },
        plannerLifecycleManager = null,
        researchAgent = null,
        visionToolSet = null,
        directImageInputProvider = { false },
        personaProvider = { "" },
        enableMemory = false,
        maxIterations = 12,
    )
    withDispatcher(agent, store, block)
}

internal suspend fun withDispatcher(
    agent: ChatAgent,
    store: ChatSessionStore? = null,
    block: suspend ChatTaskDispatcher.() -> Unit,
) {
    val dispatcher = ChatTaskDispatcher(
        chatAgent = agent,
        availabilityChecker = { ChatModelAvailability.Ready },
        sessionStore = store,
    )
    try {
        dispatcher.block()
    } finally {
        dispatcher.shutdown()
    }
}

internal suspend fun ChatTaskDispatcher.sendConversationAndWait(session: ChatSession, text: String) {
    assertTrue(submitMessage(session, UserInput(text = text)))
    awaitActiveTurn(session.id)
    assertFalse(isSessionGenerating(session.id))
    assertEquals(ChatSessionState.Idle, session.snapshot().sessionState)
    val terminal = checkNotNull(snapshots(session.id).value)
    assertFalse(terminal.isRunning)
    assertTrue(terminal.preview.isEmpty())
    assertTrue(terminal.summary.isEmpty())
}

internal suspend fun ChatTaskDispatcher.sendAndWait(session: ChatSession, text: String) {
    assertTrue(submitInput(session, UserInput(text = text)))
    awaitActiveTurn(session.id)
    assertFalse(isSessionGenerating(session.id))
    assertEquals(ChatSessionState.Idle, session.snapshot().sessionState)
}

internal fun ChatTaskDispatcher.uiAt(session: ChatSession) = ChatUiState(
    sessions = sessions.value.map { it.snapshot() },
    currentSessionId = session.id,
    isGenerating = isSessionGenerating(session.id),
)

internal fun ChatSession.replies() = items.filterIsInstance<ChatItem.AssistantMessage>().map { it.markdown }

internal fun List<Message>.dialogue() = filter { it is Message.User || it is Message.Assistant }.map { it.content }
