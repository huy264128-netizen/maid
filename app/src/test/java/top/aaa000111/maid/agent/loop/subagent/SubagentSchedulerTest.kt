package top.aaa000111.maid.agent.loop.subagent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentLoop
import top.aaa000111.maid.agent.loop.core.AgentLoopConfig
import top.aaa000111.maid.agent.loop.core.AgentModelProvider
import top.aaa000111.maid.agent.loop.core.AgentOutcome
import top.aaa000111.maid.agent.loop.core.AgentPhase
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.AgentSnapshot
import top.aaa000111.maid.agent.loop.core.LoopToolCatalog
import top.aaa000111.maid.agent.loop.core.ModelEvent
import top.aaa000111.maid.agent.loop.core.ModelFinishReason
import top.aaa000111.maid.agent.loop.core.ModelOutput
import top.aaa000111.maid.agent.loop.core.ToolCall
import java.util.concurrent.atomic.AtomicInteger

class SubagentSchedulerTest {
    private val sessionId = "subagent-session"

    private fun checkRun(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(10_000, block)
    }

    @Test
    fun selfSimilarNestedSubagentsRespectMaxDepthAndTruncateLongOutput() = checkRun {
        val config = SubagentConfig(
            maxDepth = 2,
            maxConcurrent = 3,
            maxResultChars = 30,
        )
        val closedCount = AtomicInteger(0)

        fun buildScheduler(depth: Int): SubagentScheduler {
            return SubagentScheduler(depth = depth, config = config) { spec ->
                val nested = if (spec.depth < config.maxDepth) buildScheduler(spec.depth) else null
                val childTools = LoopToolCatalog(nested?.createTools().orEmpty())
                val childLoop = AgentLoop(
                    provider = AgentModelProvider { req ->
                        if (spec.depth == 1) {
                            // Depth 1 MUST see subagent_run and spawns depth 2
                            assertTrue(req.tools.any { it.name == SubagentScheduler.TOOL_SUBAGENT_RUN })
                            when (req.exchanges.size) {
                                0 -> flowOf(
                                    ModelEvent.Finished(
                                        req.round,
                                        ModelOutput(
                                            ModelFinishReason.ToolCalls,
                                            toolCalls = listOf(ToolCall("sc1", "subagent_run", """{"task":"leaf work"}""")),
                                        ),
                                    ),
                                )
                                1 -> flowOf(
                                    ModelEvent.Finished(
                                        req.round,
                                        ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("sc2", "yield", "{}"))),
                                    ),
                                )
                                else -> {
                                    val leafText = req.exchanges.last().results.single().text
                                    flowOf(
                                        ModelEvent.Finished(
                                            req.round,
                                            ModelOutput(ModelFinishReason.Stop, "D1-got:$leafText-extra-padding-for-truncation"),
                                        ),
                                    )
                                }
                            }
                        } else {
                            // Depth 2 == maxDepth MUST NOT see subagent_run
                            assertFalse(req.tools.any { it.name == SubagentScheduler.TOOL_SUBAGENT_RUN })
                            flowOf(ModelEvent.Finished(req.round, ModelOutput(ModelFinishReason.Stop, "leaf-ok")))
                        }
                    },
                    toolCatalog = childTools,
                    config = AgentLoopConfig(maxToolRounds = spec.maxToolRounds, maxModelRetries = 0),
                )
                val delegate = AgentLoopSubagentRuntime("${spec.parentSessionId}:sub:${spec.taskId}", childLoop, nested)
                object : SubagentRuntime by delegate {
                    override fun close() {
                        closedCount.incrementAndGet()
                        delegate.close()
                    }
                }
            }
        }

        val rootScheduler = buildScheduler(depth = 0)
        val rootCatalog = LoopToolCatalog(rootScheduler.createTools())
        val rootLoop = AgentLoop(
            provider = AgentModelProvider { req ->
                when (req.exchanges.size) {
                    0 -> flowOf(
                        ModelEvent.Finished(
                            req.round,
                            ModelOutput(
                                ModelFinishReason.ToolCalls,
                                toolCalls = listOf(
                                    ToolCall("r1", "subagent_run", """{"task":"delegate to leaf","title":"D1"}"""),
                                ),
                            ),
                        ),
                    )
                    1 -> flowOf(
                        ModelEvent.Finished(
                            req.round,
                            ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("r2", "yield", "{}"))),
                        ),
                    )
                    else -> {
                        val payload = req.exchanges.last().results.single().text.substringAfter('\n')
                        val json = Json.parseToJsonElement(payload).jsonObject
                        assertEquals("partial", json.getValue("status").jsonPrimitive.content)
                        assertEquals(30, json.getValue("text").jsonPrimitive.content.length)
                        flowOf(ModelEvent.Finished(req.round, ModelOutput(ModelFinishReason.Stop, "root-done")))
                    }
                }
            },
            toolCatalog = rootCatalog,
        )

        try {
            val outcome = rootLoop.run(AgentInput(sessionId, "go")) as AgentOutcome.Completed
            assertEquals("root-done", outcome.text)
            assertEquals(2, closedCount.get())
            val ui = rootScheduler.subagents.value.single()
            assertEquals(SubagentStatus.PARTIAL, ui.status)
            assertEquals("D1", ui.title)
        } finally {
            rootLoop.close()
            rootScheduler.cancelAll()
        }
    }

    @Test
    fun enforcesConcurrencyQuotaTimeoutCancelAndParentCancelCascade() = checkRun {
        val gate = CompletableDeferred<Unit>()
        val running = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val cancelledCount = AtomicInteger(0)
        val closedCount = AtomicInteger(0)

        val scheduler = SubagentScheduler(
            depth = 0,
            config = SubagentConfig(
                maxDepth = 2,
                maxConcurrent = 2,
                maxRequestsPerRun = 3,
                executionTimeoutMs = 5_000L,
            ),
        ) { spec ->
            object : SubagentRuntime {
                override val snapshot: StateFlow<AgentSnapshot> = MutableStateFlow(AgentSnapshot())
                override suspend fun execute(task: String): AgentOutcome {
                    val now = running.incrementAndGet()
                    peak.updateAndGet { maxOf(it, now) }
                    try {
                        gate.await()
                        return AgentOutcome.Completed(AgentRound(1, 1), "ok:${spec.title}")
                    } finally {
                        running.decrementAndGet()
                    }
                }

                override fun cancel() {
                    cancelledCount.incrementAndGet()
                }

                override fun close() {
                    closedCount.incrementAndGet()
                }
            }
        }

        val catalog = LoopToolCatalog(scheduler.createTools())
        lateinit var taskIds: List<String>

        val loop = AgentLoop(
            provider = AgentModelProvider { req ->
                when (req.exchanges.size) {
                    0 -> flowOf(
                        ModelEvent.Finished(
                            req.round,
                            ModelOutput(
                                ModelFinishReason.ToolCalls,
                                // 4 requests against maxRequestsPerRun = 3 -> 4th must fail with limit_reached
                                toolCalls = (1..4).map { i ->
                                    ToolCall("c$i", "subagent_run", """{"task":"work $i","title":"T$i"}""")
                                },
                            ),
                        ),
                    )
                    1 -> {
                        taskIds = req.exchanges.single().results.map {
                            Json.parseToJsonElement(it.text).jsonObject.getValue("task_id").jsonPrimitive.content
                        }
                        // Cancel the 3rd (queued) subtask via subagent_cancel
                        flowOf(
                            ModelEvent.Finished(
                                req.round,
                                ModelOutput(
                                    ModelFinishReason.ToolCalls,
                                    toolCalls = listOf(ToolCall("cancel3", "subagent_cancel", """{"id":"${taskIds[2]}"}""")),
                                ),
                            ),
                        )
                    }
                    else -> flowOf(
                        ModelEvent.Finished(
                            req.round,
                            ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("y", "yield", "{}"))),
                        ),
                    )
                }
            },
            toolCatalog = catalog,
        )

        try {
            val runJob = async { loop.run(AgentInput(sessionId, "fan out")) }
            // Wait until 2 are running concurrently
            scheduler.subagents.first { list -> list.count { it.status == SubagentStatus.RUNNING } == 2 }
            assertEquals(2, peak.get())

            // Parent cancel cascades to remaining running subagents and closes all runtimes
            val round = checkNotNull(loop.snapshot.first { it.round != null }.round)
            assertTrue(loop.cancel(round.runId))
            assertTrue(runJob.await() is AgentOutcome.UserCancelled)
            scheduler.subagents.first { list -> list.none { it.isActive } }
            assertTrue(cancelledCount.get() >= 2)
            assertEquals(2, closedCount.get())
        } finally {
            loop.close()
            scheduler.cancelAll()
        }
    }

    @Test
    fun executionTimeoutStopsRuntimeAndReportsTimeoutStatus() = checkRun {
        val closed = CompletableDeferred<Unit>()
        val scheduler = SubagentScheduler(
            depth = 0,
            config = SubagentConfig(executionTimeoutMs = 50L),
        ) {
            object : SubagentRuntime {
                override val snapshot: StateFlow<AgentSnapshot> = MutableStateFlow(AgentSnapshot())
                override suspend fun execute(task: String): AgentOutcome = awaitCancellation()
                override fun cancel() {}
                override fun close() {
                    closed.complete(Unit)
                }
            }
        }

        val loop = AgentLoop(
            provider = AgentModelProvider { req ->
                when (req.exchanges.size) {
                    0 -> flowOf(
                        ModelEvent.Finished(
                            req.round,
                            ModelOutput(
                                ModelFinishReason.ToolCalls,
                                toolCalls = listOf(ToolCall("c1", "subagent_run", """{"task":"hang forever"}""")),
                            ),
                        ),
                    )
                    1 -> flowOf(
                        ModelEvent.Finished(
                            req.round,
                            ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("y1", "yield", "{}"))),
                        ),
                    )
                    else -> {
                        val payload = req.exchanges.last().results.single().text.substringAfter('\n')
                        val json = Json.parseToJsonElement(payload).jsonObject
                        assertEquals("timeout", json.getValue("status").jsonPrimitive.content)
                        assertFalse("text" in json)
                        flowOf(ModelEvent.Finished(req.round, ModelOutput(ModelFinishReason.Stop, "handled-timeout")))
                    }
                }
            },
            toolCatalog = LoopToolCatalog(scheduler.createTools()),
        )

        try {
            val outcome = loop.run(AgentInput(sessionId, "run")) as AgentOutcome.Completed
            assertEquals("handled-timeout", outcome.text)
            closed.await()
            assertEquals(SubagentStatus.TIMEOUT, scheduler.subagents.value.single().status)
        } finally {
            loop.close()
            scheduler.cancelAll()
        }
    }
}
