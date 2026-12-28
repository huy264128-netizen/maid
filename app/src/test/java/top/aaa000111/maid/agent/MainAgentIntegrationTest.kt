package top.aaa000111.maid.agent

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
import ai.koog.prompt.dsl.prompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import top.aaa000111.maid.agent.loop.ConversationTurn
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.LoopToolCatalog
import top.aaa000111.maid.agent.loop.guard.ApprovalKind
import top.aaa000111.maid.agent.loop.guard.ApprovalRequest
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.agent.loop.subagent.SubagentConfig
import top.aaa000111.maid.agent.loop.subagent.SubagentStatus
import top.aaa000111.maid.chat.ChatModelAvailability
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.ChatTaskDispatcher
import top.aaa000111.maid.chat.UserInput
import top.aaa000111.maid.memory.LyraMemoryRuntime
import top.aaa000111.maid.memory.MemoryAccess
import top.aaa000111.maid.provider.LlmProvider
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class MainAgentIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var memoryRuntime: LyraMemoryRuntime

    private val testModel = LLModel(
        provider = LLMProvider.OpenAI,
        id = "gpt-5",
        capabilities = listOf(
            LLMCapability.Completion,
            LLMCapability.Tools,
            LLMCapability.Vision.Image,
        ),
        contextLength = 128_000L,
    )

    internal class CapabilityProbeToolSet : ToolSet {
        val calls = CopyOnWriteArrayList<String>()

        @Tool
        @LLMDescription("Probe capability attached to the main AI and its self-similar subagents")
        fun probeCapability(
            @LLMDescription("Tag to echo back") tag: String,
        ): String {
            calls += tag
            return "probe-ok:$tag"
        }
    }

    private class ScriptedStreamingExecutor(
        private val responder: suspend (prompt: Prompt, tools: List<ToolDescriptor>) -> List<Message.Response>,
    ) : PromptExecutor {
        val prompts = CopyOnWriteArrayList<Prompt>()
        val toolNames = CopyOnWriteArrayList<List<String>>()

        override suspend fun execute(
            prompt: Prompt,
            model: LLModel,
            tools: List<ToolDescriptor>,
        ): List<Message.Response> {
            prompts += prompt
            toolNames += tools.map { it.name }
            return responder(prompt, tools)
        }

        override fun executeStreaming(
            prompt: Prompt,
            model: LLModel,
            tools: List<ToolDescriptor>,
        ): Flow<StreamFrame> = flow {
            val responses = execute(prompt, model, tools)
            var finishReason = "stop"
            for (resp in responses) {
                when (resp) {
                    is Message.Assistant -> if (resp.content.isNotEmpty()) emit(StreamFrame.Append(resp.content))
                    is Message.Tool.Call -> {
                        finishReason = "tool_calls"
                        emit(StreamFrame.ToolCall(resp.id, resp.tool, resp.content))
                    }
                }
            }
            emit(StreamFrame.End(finishReason, ResponseMetaInfo.Empty))
        }

        override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
            throw UnsupportedOperationException()
    }

    @Before
    fun setUp() {
        memoryRuntime = LyraMemoryRuntime.create(
            rootDir = tempFolder.newFolder("maid_memory"),
        ).apply {
            setPolicy(recording = true, useMemory = true, dreaming = false)
        }
    }

    @After
    fun tearDown() {
        memoryRuntime.close()
    }

    @Test
    fun mainAgent_directlyInvokesCapabilitiesAndLyraMemoryWithoutPlanner() = runBlocking {
        val probe = CapabilityProbeToolSet()
        var step = 0
        val executor = ScriptedStreamingExecutor { _, _ ->
            step += 1
            when (step) {
                1 -> listOf(
                    Message.Tool.Call(
                        id = "c_probe",
                        tool = "probeCapability",
                        content = """{"tag":"main-root"}""",
                        metaInfo = ResponseMetaInfo.Empty,
                    ),
                    Message.Tool.Call(
                        id = "c_mem",
                        tool = "memory_remember",
                        content = """{"title":"Preferred build tool","content":"Always use ./gradlew wrapper","kind":"preference","scope":"global"}""",
                        metaInfo = ResponseMetaInfo.Empty,
                    ),
                )
                else -> listOf(
                    Message.Assistant(
                        content = "已直接调用能力并记录长期记忆。",
                        metaInfo = ResponseMetaInfo.Empty,
                    ),
                )
            }
        }

        val agent = ChatAgent(
            promptExecutor = executor,
            model = testModel,
            provider = LlmProvider.OPENAI,
            toolRegistry = ToolRegistry { tools(probe) },
            memoryRuntimeProvider = { memoryRuntime },
            crossChatMemoryEnabledProvider = { true },
            directImageInputProvider = { true },
            enableSubagents = true,
        )
        val session = ChatSession(id = "wave2-main-direct")
        val reply = agent.chat("帮我探测能力并记住我偏好 gradlew", session = session)

        assertEquals("已直接调用能力并记录长期记忆。", reply)
        assertEquals(listOf("main-root"), probe.calls.toList())

        val advertised = executor.toolNames.first().toSet()
        assertTrue("probeCapability" in advertised)
        assertTrue("memory_remember" in advertised)
        assertTrue("memory_search" in advertised)
        assertTrue("memory_read" in advertised)
        assertTrue("memory_forget" in advertised)
        assertTrue("subagent_run" in advertised)
        assertTrue("subagent_cancel" in advertised)
        assertTrue("readImage" in advertised)
        assertTrue("output" in advertised)
        assertTrue("requestToolsetPermission" in advertised)
        assertFalse("planAndExecuteTask" in advertised)
        assertFalse("waitPlannerTask" in advertised)
        assertFalse("searchChatHistory" in advertised)

        // 验证 L1 笔记和 L0 完成轮次均已落盘
        val notes = memoryRuntime.listPendingNotes(MemoryAccess(agentId = ChatAgent.AGENT_NAME, workspace = session.id))
        assertTrue(notes.any { it.title == "Preferred build tool" })
        assertEquals(1, memoryRuntime.recordQueue.pendingCount())
    }

    @Test
    fun mainAgent_spawnsSelfSimilarSubagent_withClonedCapabilitiesAndNoMemoryWrites() = runBlocking {
        val probe = CapabilityProbeToolSet()
        val subagentObservedTools = CopyOnWriteArrayList<List<String>>()
        val mainStep = AtomicInteger(0)
        val subStep = AtomicInteger(0)

        val executor = ScriptedStreamingExecutor { prompt, tools ->
            val system = prompt.messages.firstOrNull { it is Message.System }?.content.orEmpty()
            val isSubagent = system.contains("[子代理运行说明]")
            if (isSubagent) {
                subagentObservedTools += tools.map { it.name }
                when (subStep.incrementAndGet()) {
                    1 -> listOf(
                        Message.Tool.Call(
                            id = "sub_probe_1",
                            tool = "probeCapability",
                            content = """{"tag":"from-subagent"}""",
                            metaInfo = ResponseMetaInfo.Empty,
                        ),
                    )
                    else -> listOf(
                        Message.Assistant(
                            content = "子代理探测成功：probe-ok:from-subagent",
                            metaInfo = ResponseMetaInfo.Empty,
                        ),
                    )
                }
            } else {
                when (mainStep.incrementAndGet()) {
                    1 -> listOf(
                        Message.Tool.Call(
                            id = "main_spawn_1",
                            tool = "subagent_run",
                            content = """{"title":"探测子任务","task":"调用 probeCapability 传入 from-subagent 并回报结果"}""",
                            metaInfo = ResponseMetaInfo.Empty,
                        ),
                    )
                    2 -> {
                        val spawnResult = prompt.messages.last { it is Message.Tool.Result }.content
                        val taskId = Json.parseToJsonElement(spawnResult).jsonObject["task_id"]?.jsonPrimitive?.content
                        assertNotNull("Expected task_id in subagent_run acknowledgement: $spawnResult", taskId)
                        listOf(
                            Message.Tool.Call(
                                id = "main_wait_1",
                                tool = "wait",
                                content = """{"id":"$taskId"}""",
                                metaInfo = ResponseMetaInfo.Empty,
                            ),
                        )
                    }
                    else -> {
                        val waitResult = prompt.messages.last { it is Message.Tool.Result }.content
                        assertTrue("Expected subagent output in wait result: $waitResult", waitResult.contains("probe-ok:from-subagent"))
                        listOf(
                            Message.Assistant(
                                content = "主 AI 已汇总子代理结果：probe-ok:from-subagent",
                                metaInfo = ResponseMetaInfo.Empty,
                            ),
                        )
                    }
                }
            }
        }

        val agent = ChatAgent(
            promptExecutor = executor,
            model = testModel,
            provider = LlmProvider.OPENAI,
            toolRegistry = ToolRegistry { tools(probe) },
            memoryRuntimeProvider = { memoryRuntime },
            crossChatMemoryEnabledProvider = { true },
            directImageInputProvider = { true },
            subagentConfig = SubagentConfig(maxDepth = 2),
            enableSubagents = true,
        )
        val dispatcher = ChatTaskDispatcher(
            chatAgent = agent,
            availabilityChecker = { ChatModelAvailability.Ready },
        )
        try {
            val session = dispatcher.ensureInitialSession("子代理验证")
            assertTrue(dispatcher.submitMessage(session, UserInput(text = "派一个子代理去探测能力")))
            withTimeout(5_000L) { dispatcher.awaitActiveTurn(session.id) }

            assertEquals(listOf("from-subagent"), probe.calls.toList())
            val replies = session.items.filterIsInstance<top.aaa000111.maid.chat.ChatItem.AssistantMessage>()
            assertTrue(replies.any { it.markdown.contains("probe-ok:from-subagent") })

            // 验证子代理继承了主 AI 完整能力且只拥有只读记忆工具（无 memory_remember / memory_forget）
            val subTools = subagentObservedTools.first().toSet()
            assertTrue("probeCapability" in subTools)
            assertTrue("readImage" in subTools)
            assertTrue("requestToolsetPermission" in subTools)
            assertTrue("subagent_run" in subTools) // maxDepth=2 允许继续递归派生
            assertTrue("memory_search" in subTools)
            assertTrue("memory_read" in subTools)
            assertFalse("memory_remember" in subTools)
            assertFalse("memory_forget" in subTools)

            // 仅主 AI 的完成轮次写入 L0 记录队列，子代理不写入
            assertEquals(1, memoryRuntime.recordQueue.pendingCount())

            // 验证 Compose UI 子代理面板状态已更新并标记为 Completed
            val subagentCards = session.subagents.value
            assertEquals(1, subagentCards.size)
            assertEquals("探测子任务", subagentCards.single().title)
            assertEquals(SubagentStatus.COMPLETED, subagentCards.single().status)
        } finally {
            dispatcher.shutdown()
        }
    }

    @Test
    fun yieldingWake_manualRetry_andUnifiedApprovalQueueWorkEndToEnd() = runBlocking {
        // 1. 验证 Yielding 状态下用户输入唤醒循环且不中断后台子代理
        val subagentGate = CompletableDeferred<Unit>()
        val mainStep = AtomicInteger(0)
        val wakeObserved = CompletableDeferred<String>()

        val yieldExecutor = ScriptedStreamingExecutor { prompt, _ ->
            val system = prompt.messages.firstOrNull { it is Message.System }?.content.orEmpty()
            if (system.contains("[子代理运行说明]")) {
                subagentGate.await()
                listOf(Message.Assistant("后台子代理完成", ResponseMetaInfo.Empty))
            } else {
                when (mainStep.incrementAndGet()) {
                    1 -> listOf(
                        Message.Tool.Call(
                            id = "spawn_yield",
                            tool = "subagent_run",
                            content = """{"title":"后台长任务","task":"等待放行后完成"}""",
                            metaInfo = ResponseMetaInfo.Empty,
                        ),
                    )
                    2 -> listOf(
                        Message.Tool.Call(
                            id = "yield_1",
                            tool = "yield",
                            content = "{}",
                            metaInfo = ResponseMetaInfo.Empty,
                        ),
                    )
                    3 -> {
                        val yieldResult = prompt.messages.last { it is Message.Tool.Result }.content
                        wakeObserved.complete(yieldResult)
                        // 放行后台子代理并收集结果
                        subagentGate.complete(Unit)
                        listOf(
                            Message.Tool.Call(
                                id = "yield_after_wake",
                                tool = "yield",
                                content = "{}",
                                metaInfo = ResponseMetaInfo.Empty,
                            ),
                        )
                    }
                    else -> listOf(
                        Message.Assistant("收到你的补充信息，后台子代理也已顺利完成。", ResponseMetaInfo.Empty),
                    )
                }
            }
        }

        val yieldAgent = ChatAgent(
            promptExecutor = yieldExecutor,
            model = testModel,
            provider = LlmProvider.OPENAI,
            enableMemory = false,
            enableSubagents = true,
        )
        val yieldDispatcher = ChatTaskDispatcher(
            chatAgent = yieldAgent,
            availabilityChecker = { ChatModelAvailability.Ready },
        )
        try {
            val session = yieldDispatcher.ensureInitialSession("Yielding 唤醒")
            assertTrue(yieldDispatcher.submitMessage(session, UserInput(text = "先跑一个后台子任务")))
            withTimeout(5_000L) {
                yieldDispatcher.snapshots(session.id).first { it?.phase == AgentLoopUiPhase.Yielding }
            }
            assertTrue(yieldDispatcher.isSessionYielding(session.id))

            // 在 Yielding 状态下发送补充消息，应直接唤醒循环而非被拒绝
            assertTrue(yieldDispatcher.submitMessage(session, UserInput(text = "补充条件：顺便汇总结果")))
            val wakePayload = withTimeout(5_000L) { wakeObserved.await() }
            assertTrue(wakePayload.contains("user_input"))

            withTimeout(5_000L) { yieldDispatcher.awaitActiveTurn(session.id) }
            val assistantTexts = session.items
                .filterIsInstance<top.aaa000111.maid.chat.ChatItem.AssistantMessage>()
                .map { it.markdown }
            assertTrue(assistantTexts.any { it.contains("后台子代理也已顺利完成") })
        } finally {
            subagentGate.complete(Unit)
            yieldDispatcher.shutdown()
        }

        // 2. 验证失败后手动 retrySession 成功恢复（前 4 次连续瞬态失败耗尽自动重试后进入 Failed + canRetry=true）
        val retryCalls = AtomicInteger(0)
        val retryExecutor = ScriptedStreamingExecutor { _, _ ->
            if (retryCalls.incrementAndGet() <= 4) {
                throw IOException("transient network glitch")
            }
            listOf(Message.Assistant("重试后成功完成", ResponseMetaInfo.Empty))
        }
        val retryDispatcher = ChatTaskDispatcher(
            chatAgent = ChatAgent(
                promptExecutor = retryExecutor,
                model = testModel,
                provider = LlmProvider.OPENAI,
                enableMemory = false,
                enableSubagents = false,
            ),
            availabilityChecker = { ChatModelAvailability.Ready },
        )
        try {
            val session = retryDispatcher.ensureInitialSession("手动重试")
            assertTrue(retryDispatcher.submitMessage(session, UserInput(text = "触发一次网络波动")))
            withTimeout(5_000L) { retryDispatcher.awaitActiveTurn(session.id) }
            assertEquals(AgentLoopUiPhase.Failed, retryDispatcher.snapshots(session.id).value?.phase)
            assertTrue(retryDispatcher.snapshots(session.id).value?.canRetry == true)

            assertTrue(retryDispatcher.retrySession(session.id))
            withTimeout(5_000L) { retryDispatcher.awaitActiveTurn(session.id) }
            assertEquals(AgentLoopUiPhase.Completed, retryDispatcher.snapshots(session.id).value?.phase)
            assertTrue(
                session.items.filterIsInstance<top.aaa000111.maid.chat.ChatItem.AssistantMessage>()
                    .any { it.markdown == "重试后成功完成" },
            )
        } finally {
            retryDispatcher.shutdown()
        }

        // 3. 验证统一 ApprovalQueue 在 ChatTaskDispatcher 上的暴露与响应
        val approvalDispatcher = ChatTaskDispatcher(
            chatAgent = ChatAgent(
                promptExecutor = ScriptedStreamingExecutor { _, _ ->
                    listOf(Message.Assistant("unused", ResponseMetaInfo.Empty))
                },
                model = testModel,
                enableMemory = false,
                enableSubagents = false,
            ),
            availabilityChecker = { ChatModelAvailability.Ready },
        )
        try {
            val session = approvalDispatcher.ensureInitialSession("统一审批")
            val req = ApprovalRequest(
                sessionId = session.id,
                round = AgentRound(1L, 1L),
                callId = "call_approve_1",
                kind = ApprovalKind.Shell,
                toolName = "executeShell",
                title = "允许执行 Shell 命令？",
                details = "ls -la",
            )
            val decisionDeferred = async {
                session.approvalQueue.enqueueAndAwait(req)
            }
            val pending = withTimeout(3_000L) {
                approvalDispatcher.pendingApproval(session.id).first { it != null }
            }
            assertEquals(req.id, pending?.id)
            assertTrue(approvalDispatcher.respondApproval(session.id, req.id, approved = true))
            assertTrue(withTimeout(3_000L) { decisionDeferred.await() })
            assertNull(approvalDispatcher.pendingApproval(session.id).value)
        } finally {
            approvalDispatcher.shutdown()
        }
    }

    @Test
    fun retryAfterCommittedToolRound_succeedsWithoutRunIdMismatch() = runBlocking {
        val probe = CapabilityProbeToolSet()
        val calls = AtomicInteger(0)
        val executor = ScriptedStreamingExecutor { _, _ ->
            when (calls.incrementAndGet()) {
                1 -> listOf(
                    Message.Tool.Call(
                        id = "call_probe_retry",
                        tool = "probeCapability",
                        content = """{"tag":"once-only"}""",
                        metaInfo = ResponseMetaInfo.Empty,
                    ),
                )
                2, 3, 4, 5 -> throw IOException("transient failure after tool round")
                else -> listOf(
                    Message.Assistant("重试后沿用已提交工具结果并完成。", ResponseMetaInfo.Empty),
                )
            }
        }

        val dispatcher = ChatTaskDispatcher(
            chatAgent = ChatAgent(
                promptExecutor = executor,
                model = testModel,
                provider = LlmProvider.OPENAI,
                toolRegistry = ToolRegistry { tools(probe) },
                enableMemory = false,
                enableSubagents = false,
            ),
            availabilityChecker = { ChatModelAvailability.Ready },
        )
        try {
            val session = dispatcher.ensureInitialSession("工具后重试")
            assertTrue(dispatcher.submitMessage(session, UserInput(text = "先调用工具再遇到网络中断")))
            withTimeout(5_000L) { dispatcher.awaitActiveTurn(session.id) }

            assertEquals(AgentLoopUiPhase.Failed, dispatcher.snapshots(session.id).value?.phase)
            assertTrue(dispatcher.snapshots(session.id).value?.canRetry == true)
            assertEquals(listOf("once-only"), probe.calls.toList())

            // 手动重试不应因 runId 不一致抛出 IllegalArgumentException，也不应重复执行已提交的工具
            assertTrue(dispatcher.retrySession(session.id))
            withTimeout(5_000L) { dispatcher.awaitActiveTurn(session.id) }

            assertEquals(AgentLoopUiPhase.Completed, dispatcher.snapshots(session.id).value?.phase)
            assertEquals(listOf("once-only"), probe.calls.toList())
            val replies = session.items
                .filterIsInstance<top.aaa000111.maid.chat.ChatItem.AssistantMessage>()
                .map { it.markdown }
            assertTrue(replies.any { it.contains("重试后沿用已提交工具结果并完成") })
        } finally {
            dispatcher.shutdown()
        }
    }

    @Test
    fun cancellingLiveConversationTurn_invokesResourceDisposal() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val disposed = CompletableDeferred<Unit>()
        val blockingExecutor = ScriptedStreamingExecutor { _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        }

        val session = ChatSession(id = "turn-dispose-cancel")
        val turn = ConversationTurn(session) { action ->
            action()
            true
        }
        turn.start()

        val job = launch {
            try {
                turn.execute(
                    binding = ChatModelBinding(blockingExecutor, testModel, LlmProvider.OPENAI),
                    prompt = prompt("test") { system("sys") },
                    text = "hello",
                    attachments = emptyList(),
                    toolCatalog = LoopToolCatalog.EMPTY,
                    maxToolRounds = 4,
                    onDisposeResources = { disposed.complete(Unit) },
                )
            } catch (_: CancellationException) {
                // Expected cancellation
            }
        }

        withTimeout(3_000L) { entered.await() }
        turn.stop()
        job.cancel()
        job.join()

        withTimeout(3_000L) { disposed.await() }
        assertTrue(disposed.isCompleted)
    }

    @Test
    fun stopAfterRetry_cancelsRetriedRunAndItsSubagents() = runBlocking {
        val subagentEntered = CompletableDeferred<Unit>()
        val subagentCancelled = CompletableDeferred<Unit>()
        val mainCalls = AtomicInteger(0)

        val executor = ScriptedStreamingExecutor { prompt, _ ->
            val system = prompt.messages.firstOrNull { it is Message.System }?.content.orEmpty()
            if (system.contains("[子代理运行说明]")) {
                subagentEntered.complete(Unit)
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    subagentCancelled.complete(Unit)
                    throw e
                }
            } else {
                when (mainCalls.incrementAndGet()) {
                    1, 2, 3, 4 -> throw IOException("fail initial run")
                    5 -> listOf(
                        Message.Tool.Call(
                            id = "retry_spawn_1",
                            tool = "subagent_run",
                            content = """{"title":"重试后的子代理","task":"一直等待直到被取消"}""",
                            metaInfo = ResponseMetaInfo.Empty,
                        ),
                    )
                    else -> listOf(
                        Message.Tool.Call(
                            id = "retry_yield_1",
                            tool = "yield",
                            content = "{}",
                            metaInfo = ResponseMetaInfo.Empty,
                        ),
                    )
                }
            }
        }

        val dispatcher = ChatTaskDispatcher(
            chatAgent = ChatAgent(
                promptExecutor = executor,
                model = testModel,
                provider = LlmProvider.OPENAI,
                enableMemory = false,
                enableSubagents = true,
            ),
            availabilityChecker = { ChatModelAvailability.Ready },
        )
        try {
            val session = dispatcher.ensureInitialSession("重试后取消")
            assertTrue(dispatcher.submitMessage(session, UserInput(text = "先失败再重试并派生子代理")))
            withTimeout(5_000L) { dispatcher.awaitActiveTurn(session.id) }
            assertEquals(AgentLoopUiPhase.Failed, dispatcher.snapshots(session.id).value?.phase)

            assertTrue(dispatcher.retrySession(session.id))
            withTimeout(5_000L) { subagentEntered.await() }

            dispatcher.stopSession(session.id)
            withTimeout(5_000L) { subagentCancelled.await() }
            withTimeout(5_000L) { dispatcher.awaitActiveTurn(session.id) }

            assertEquals(AgentLoopUiPhase.Cancelled, dispatcher.snapshots(session.id).value?.phase)
            assertTrue(subagentCancelled.isCompleted)
        } finally {
            dispatcher.shutdown()
        }
    }
}
