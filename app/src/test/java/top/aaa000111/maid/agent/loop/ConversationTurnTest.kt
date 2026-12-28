package top.aaa000111.maid.agent.loop

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.ChatModelBinding
import top.aaa000111.maid.agent.loop.core.AgentOutcome
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.AgentSnapshot
import top.aaa000111.maid.agent.loop.core.LoopToolCatalog
import top.aaa000111.maid.agent.loop.persistence.AgentSessionSnapshot
import top.aaa000111.maid.agent.loop.persistence.SnapshotMessage
import top.aaa000111.maid.agent.loop.persistence.SnapshotRole
import top.aaa000111.maid.agent.loop.persistence.SnapshotRunStatus
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.agent.loop.subagent.SubagentConfig
import top.aaa000111.maid.agent.loop.subagent.SubagentRuntime
import top.aaa000111.maid.agent.loop.subagent.SubagentScheduler
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.provider.LlmProvider
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class ConversationTurnTest {
    private val testModel = LLModel(
        provider = LLMProvider.OpenAI,
        id = "gpt-4o-mini",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 128_000L,
    )

    private class StreamingExecutor(
        private val onStream: (Prompt, List<ToolDescriptor>) -> Flow<StreamFrame>,
    ) : PromptExecutor {
        override suspend fun execute(
            prompt: Prompt,
            model: LLModel,
            tools: List<ToolDescriptor>,
        ): List<Message.Response> = throw AssertionError("Unexpected non-streaming call")

        override fun executeStreaming(
            prompt: Prompt,
            model: LLModel,
            tools: List<ToolDescriptor>,
        ): Flow<StreamFrame> = onStream(prompt, tools)

        override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
            throw AssertionError("Unexpected moderation call")
    }

    @Test
    fun onDisposeResourcesRunsWhenLiveTurnIsCancelled() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val disposed = CompletableDeferred<Unit>()
        val disposeCount = AtomicInteger(0)

        val executor = StreamingExecutor { _, _ ->
            flow {
                started.complete(Unit)
                emit(StreamFrame.Append("streaming"))
                awaitCancellation()
            }
        }
        val session = ChatSession(title = "cancel-test")
        val turn = ConversationTurn(session) { action ->
            action()
            true
        }
        turn.start()

        withTimeout(5_000) {
            val job = async {
                turn.execute(
                    binding = ChatModelBinding(executor, testModel, LlmProvider.OPENAI),
                    prompt = prompt("test") { system("sys") },
                    text = "hello",
                    attachments = emptyList(),
                    toolCatalog = LoopToolCatalog.EMPTY,
                    maxToolRounds = 2,
                    onDisposeResources = {
                        disposeCount.incrementAndGet()
                        disposed.complete(Unit)
                    },
                )
            }
            started.await()
            job.cancel()
            val threw = runCatching { job.await() }.exceptionOrNull()
            assertTrue("Expected CancellationException, got $threw", threw is CancellationException)
            disposed.await()
            assertEquals(1, disposeCount.get())
        }
    }

    @Test
    fun stopCancelsRetriedRunAndSubagentsWithNewRunIdAndDisposesResources() = runBlocking {
        val retryStarted = CompletableDeferred<Unit>()
        val subagentStarted = CompletableDeferred<Unit>()
        val subagentCancelled = CompletableDeferred<Unit>()
        val disposed = CompletableDeferred<Unit>()
        val disposeCount = AtomicInteger(0)
        val attempts = AtomicInteger(0)

        val scheduler = SubagentScheduler(
            depth = 0,
            config = SubagentConfig(maxDepth = 1),
            runtimeFactory = { spec ->
                object : SubagentRuntime {
                    override val snapshot: StateFlow<AgentSnapshot> = MutableStateFlow(AgentSnapshot())
                    override suspend fun execute(task: String): AgentOutcome {
                        subagentStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            subagentCancelled.complete(Unit)
                        }
                    }

                    override fun cancel() {
                        subagentCancelled.complete(Unit)
                    }

                    override fun close() = Unit
                }
            },
        )
        val catalog = LoopToolCatalog(scheduler.createTools())

        val executor = StreamingExecutor { _, _ ->
            when (attempts.incrementAndGet()) {
                // Attempt 1: fail with retryable error after partial output so canRetry == true
                1 -> flow {
                    emit(StreamFrame.Append("partial"))
                    throw IOException("network blip")
                }
                // Attempt 2 (during retry): spawn a subagent on the NEW runId
                2 -> flowOf(
                    StreamFrame.ToolCall(
                        "sub-1",
                        SubagentScheduler.TOOL_SUBAGENT_RUN,
                        """{"task":"background job","title":"bg"}""",
                    ),
                    StreamFrame.End("tool_calls", ResponseMetaInfo.Empty),
                )
                // Attempt 3 (during retry, round 2): yield waiting on subagent
                else -> flow {
                    retryStarted.complete(Unit)
                    emit(StreamFrame.Append("waiting"))
                    awaitCancellation()
                }
            }
        }

        val session = ChatSession(title = "retry-stop-test")
        val turn = ConversationTurn(session) { action ->
            action()
            true
        }
        turn.start()
        val binding = ChatModelBinding(executor, testModel, LlmProvider.OPENAI)

        withTimeout(5_000) {
            val firstError = runCatching {
                turn.execute(
                    binding = binding,
                    prompt = prompt("test") { system("sys") },
                    text = "run subtask",
                    attachments = emptyList(),
                    toolCatalog = catalog,
                    maxToolRounds = 3,
                    subagentScheduler = scheduler,
                    onDisposeResources = {
                        disposeCount.incrementAndGet()
                        disposed.complete(Unit)
                    },
                )
            }.exceptionOrNull()
            assertTrue(firstError != null)
            assertTrue(turn.canRetry())
            // Resources must stay alive while retry is still available
            assertEquals(0, disposeCount.get())

            val retryJob = async { turn.retryLastFailure() }
            subagentStarted.await()
            retryStarted.await()

            val activeRunId = checkNotNull(session.loopStatus.first {
                it?.round != null && it.round.runId != turn.runId
            }?.round?.runId)
            assertTrue(activeRunId != turn.runId)

            // Calling stop() without cancelling retryJob directly must cancel the NEW retried runId & subagent
            turn.stop()
            subagentCancelled.await()
            val retryError = runCatching { retryJob.await() }.exceptionOrNull()
            assertTrue("Expected CancellationException, got $retryError", retryError is CancellationException)
            disposed.await()
            assertEquals(1, disposeCount.get())
        }
    }

    @Test
    fun stopCancelsResumedRunWithNewRunId() = runBlocking {
        val resumedStreaming = CompletableDeferred<Unit>()
        val disposed = CompletableDeferred<Unit>()
        val disposeCount = AtomicInteger(0)

        val executor = StreamingExecutor { _, _ ->
            flow {
                resumedStreaming.complete(Unit)
                emit(StreamFrame.Append("resumed"))
                awaitCancellation()
            }
        }
        val session = ChatSession(title = "resume-stop-test")
        val turn = ConversationTurn(session) { action ->
            action()
            true
        }
        turn.start()

        val restored = AgentSessionSnapshot(
            sessionId = session.id,
            messages = listOf(SnapshotMessage(session.id, "u1", SnapshotRole.USER, "continue")),
            status = SnapshotRunStatus.INTERRUPTED,
            resumePending = true,
        )

        withTimeout(5_000) {
            val job = async {
                turn.execute(
                    binding = ChatModelBinding(executor, testModel, LlmProvider.OPENAI),
                    prompt = prompt("test") { system("sys") },
                    text = "continue",
                    attachments = emptyList(),
                    toolCatalog = LoopToolCatalog.EMPTY,
                    maxToolRounds = 2,
                    restoredSnapshot = restored,
                    onDisposeResources = {
                        disposeCount.incrementAndGet()
                        disposed.complete(Unit)
                    },
                )
            }
            resumedStreaming.await()
            val resumedRunId = checkNotNull(session.loopStatus.first {
                it?.phase == AgentLoopUiPhase.Streaming && it.round != null && it.round.runId != turn.runId
            }?.round?.runId)
            assertTrue(resumedRunId != turn.runId)

            // stop() must cancel the resumed runId (not just stale start.round.runId)
            turn.stop()
            val err = runCatching { job.await() }.exceptionOrNull()
            assertTrue("Expected CancellationException, got $err", err is CancellationException)
            disposed.await()
            assertEquals(1, disposeCount.get())
        }
    }

    @Test
    fun disposeSyncAndDisposeReleasePendingRetryResourcesOnce() = runBlocking {
        val syncCount = AtomicInteger(0)
        val asyncCount = AtomicInteger(0)
        val executor = StreamingExecutor { _, _ ->
            flow {
                emit(StreamFrame.Append("partial"))
                throw IOException("disconnect")
            }
        }
        val session = ChatSession(title = "dispose-retry-test")
        val turn = ConversationTurn(session) { action ->
            action()
            true
        }
        turn.start()

        withTimeout(5_000) {
            runCatching {
                turn.execute(
                    binding = ChatModelBinding(executor, testModel, LlmProvider.OPENAI),
                    prompt = prompt("test") { system("sys") },
                    text = "fail once",
                    attachments = emptyList(),
                    toolCatalog = LoopToolCatalog.EMPTY,
                    maxToolRounds = 1,
                    onDisposeResources = { asyncCount.incrementAndGet() },
                    onDisposeSync = { syncCount.incrementAndGet() },
                )
            }
            assertTrue(turn.canRetry())
            assertEquals(0, syncCount.get())
            assertEquals(0, asyncCount.get())

            turn.disposeSync()
            assertFalse(turn.canRetry())
            assertEquals(1, syncCount.get())
            assertEquals(0, asyncCount.get())

            turn.dispose()
            turn.dispose()
            assertEquals(1, syncCount.get())
            assertEquals(1, asyncCount.get())
        }
    }
}
