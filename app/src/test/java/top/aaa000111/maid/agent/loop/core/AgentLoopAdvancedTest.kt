package top.aaa000111.maid.agent.loop.core

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.prompt.message.Attachment
import ai.koog.prompt.message.AttachmentContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.loop.persistence.SnapshotRunStatus
import top.aaa000111.maid.agent.loop.provider.ModelProviderException
import top.aaa000111.maid.agent.loop.tasks.RunTaskResultStore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AgentLoopAdvancedTest {
    private val sessionId = "adv-session"
    private val input = AgentInput(sessionId, "start")

    private fun checkRun(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(10_000, block)
    }

    private fun descriptor(name: String, required: List<String> = emptyList()) = ToolDescriptor(
        name = name,
        description = "Tool $name",
        requiredParameters = required.map { ToolParameterDescriptor(it, it, ToolParameterType.String) },
        optionalParameters = emptyList(),
    )

    @Test
    fun asyncToolSupportsMonitorProgressWaitYieldAndAutoAdvertisesControls() = checkRun {
        val gateA = CompletableDeferred<Unit>()
        val gateB = CompletableDeferred<Unit>()
        val progressReported = CompletableDeferred<Unit>()
        val image = Attachment.Image(AttachmentContent.Binary.Base64("AQID"), "png", "image/png")

        val catalog = LoopToolCatalog(
            listOf(
                LoopToolDefinition(
                    descriptor = descriptor("bg_job", listOf("name")),
                    executionMode = ToolExecutionMode.ASYNC,
                ) { ctx ->
                    val name = Json.parseToJsonElement(ctx.call.argumentsJson)
                        .jsonObject.getValue("name").jsonPrimitive.content
                    if (name == "A") {
                        assertTrue(ctx.reportProgress("""{"phase":"working","done":1,"total":2}"""))
                        assertFalse(ctx.reportProgress("x".repeat(9_000))) // > 8 KiB rejected
                        progressReported.complete(Unit)
                        gateA.await()
                        ToolResult(ctx.call.callId, "result-A", attachments = listOf(image))
                    } else {
                        gateB.await()
                        ToolResult(ctx.call.callId, "result-B")
                    }
                },
            ),
        )

        val requests = mutableListOf<ModelRequest>()
        lateinit var taskA: String
        lateinit var taskB: String

        val provider = AgentModelProvider { req ->
            requests.add(req)
            val output = when (req.exchanges.size) {
                0 -> {
                    val names = req.tools.map { it.name }.toSet()
                    assertTrue(setOf("bg_job", "monitor", "wait", "yield").all { it in names })
                    ModelOutput(
                        ModelFinishReason.ToolCalls,
                        toolCalls = listOf(
                            ToolCall("c1", "bg_job", """{"name":"A"}"""),
                            ToolCall("c2", "bg_job", """{"name":"B"}"""),
                        ),
                    )
                }
                1 -> {
                    val results = req.exchanges.last().results
                    val ack1 = Json.parseToJsonElement(results[0].text).jsonObject
                    val ack2 = Json.parseToJsonElement(results[1].text).jsonObject
                    assertEquals("started", ack1.getValue("status").jsonPrimitive.content)
                    taskA = ack1.getValue("task_id").jsonPrimitive.content
                    taskB = ack2.getValue("task_id").jsonPrimitive.content
                    ModelOutput(
                        ModelFinishReason.ToolCalls,
                        toolCalls = listOf(ToolCall("c3", "monitor", """{"id":"$taskA"}""")),
                    )
                }
                2 -> {
                    val mon = Json.parseToJsonElement(req.exchanges.last().results.single().text).jsonObject
                    assertEquals(taskA, mon.getValue("task_id").jsonPrimitive.content)
                    // Wait specifically for B while A is still running
                    ModelOutput(
                        ModelFinishReason.ToolCalls,
                        toolCalls = listOf(ToolCall("c4", "wait", """{"id":"$taskB"}""")),
                    )
                }
                3 -> {
                    assertTrue(req.exchanges.last().results.single().text.contains("result-B"))
                    // Now yield to collect A
                    ModelOutput(
                        ModelFinishReason.ToolCalls,
                        toolCalls = listOf(ToolCall("c5", "yield", "{}")),
                    )
                }
                else -> {
                    val yielded = req.exchanges.last().results.single()
                    assertTrue(yielded.text.contains("result-A"))
                    assertEquals(listOf(image), yielded.attachments)
                    ModelOutput(ModelFinishReason.Stop, "all done")
                }
            }
            flowOf(ModelEvent.Finished(req.round, output))
        }

        val loop = AgentLoop(provider, catalog)
        try {
            val run = async { loop.run(input) }
            progressReported.await()
            loop.snapshot.first { it.phase == AgentPhase.Yielding }
            gateB.complete(Unit)
            loop.snapshot.first { it.phase == AgentPhase.Yielding && (it.round?.roundId ?: 0L) >= 4L }
            gateA.complete(Unit)

            val outcome = run.await() as AgentOutcome.Completed
            assertEquals("all done", outcome.text)
            assertEquals(4, outcome.exchanges.size)
            assertEquals(0, loop.snapshot.value.activeAsyncTasks)
            assertEquals(0, loop.snapshot.value.readyAsyncTasks)
        } finally {
            loop.close()
        }
    }

    @Test
    fun yieldingUserInputInterruptsWaitWhileKeepingBackgroundTaskAlive() = checkRun {
        val bgGate = CompletableDeferred<Unit>()
        val catalog = LoopToolCatalog(
            listOf(
                LoopToolDefinition(descriptor("slow_bg"), ToolExecutionMode.ASYNC) { ctx ->
                    bgGate.await()
                    ToolResult(ctx.call.callId, "bg-complete")
                },
            ),
        )

        val requests = mutableListOf<ModelRequest>()
        lateinit var taskId: String

        val provider = AgentModelProvider { req ->
            requests.add(req)
            val output = when (req.exchanges.size) {
                0 -> ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("c1", "slow_bg", "{}")))
                1 -> {
                    taskId = Json.parseToJsonElement(req.exchanges.last().results.single().text)
                        .jsonObject.getValue("task_id").jsonPrimitive.content
                    ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("c2", "wait", """{"id":"$taskId"}""")))
                }
                2 -> {
                    val waitExchange = req.exchanges.last()
                    assertEquals("""{"status":"user_input"}""", waitExchange.results.single().text)
                    assertEquals("interrupt now", waitExchange.wakeInput?.text)
                    // Background task is STILL alive; collect it now!
                    bgGate.complete(Unit)
                    ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("c3", "wait", """{"id":"$taskId"}""")))
                }
                else -> {
                    assertTrue(req.exchanges.last().results.single().text.contains("bg-complete"))
                    ModelOutput(ModelFinishReason.Stop, "resumed and collected")
                }
            }
            flowOf(ModelEvent.Finished(req.round, output))
        }

        val loop = AgentLoop(provider, catalog)
        try {
            val run = async { loop.run(input) }
            loop.snapshot.first { it.phase == AgentPhase.Yielding }
            assertTrue(loop.wakeWithInput(sessionId, "interrupt now"))
            val outcome = run.await() as AgentOutcome.Completed
            assertEquals("resumed and collected", outcome.text)
            assertEquals("interrupt now", outcome.exchanges[1].wakeInput?.text)
        } finally {
            loop.close()
        }
    }

    @Test
    fun transientModelFailureAutoRetriesOnlyWithoutOutputAndManualRetryReusesCommittedExchanges() = checkRun {
        val toolRuns = AtomicInteger(0)
        val catalog = LoopToolCatalog(
            listOf(
                LoopToolDefinition(descriptor("step_one")) { ctx ->
                    toolRuns.incrementAndGet()
                    ToolResult(ctx.call.callId, "step1-ok")
                },
            ),
        )

        val round2Attempts = AtomicInteger(0)
        val provider = AgentModelProvider { req ->
            when {
                req.exchanges.isEmpty() -> flowOf(
                    ModelEvent.Finished(
                        req.round,
                        ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("c1", "step_one", "{}"))),
                    ),
                )
                else -> {
                    val attempt = round2Attempts.incrementAndGet()
                    when (attempt) {
                        1, 2 -> flowOf(
                            ModelEvent.Failed(
                                req.round,
                                ModelProviderException(ModelProviderException.Kind.Network),
                                retryable = true,
                            ),
                        )
                        3 -> flow {
                            // Emit partial text then fail -> must NOT auto-retry, should save RetryPoint
                            emit(ModelEvent.TextDelta(req.round, "partial"))
                            emit(
                                ModelEvent.Failed(
                                    req.round,
                                    ModelProviderException(ModelProviderException.Kind.Network),
                                    retryable = true,
                                ),
                            )
                        }
                        else -> flowOf(ModelEvent.Finished(req.round, ModelOutput(ModelFinishReason.Stop, "recovered")))
                    }
                }
            }
        }

        val loop = AgentLoop(
            provider = provider,
            toolCatalog = catalog,
            config = AgentLoopConfig(
                maxToolRounds = 4,
                maxModelRetries = 2,
                retryInitialDelayMs = 1L,
                retryMaxDelayMs = 5L,
            ),
        )
        try {
            val failed = loop.run(input) as AgentOutcome.Failed
            assertTrue(failed.canRetry)
            assertTrue(loop.canRetry)
            assertTrue(loop.snapshot.value.canRetry)
            // 1 initial attempt + 2 auto-retries = 3 attempts; 3rd emitted text so stopped auto-retry
            assertEquals(3, round2Attempts.get())
            assertEquals(1, toolRuns.get())

            // Manual retry must reuse committed exchange without re-running step_one
            val retried = loop.retry() as AgentOutcome.Completed
            assertEquals("recovered", retried.text)
            assertEquals(1, toolRuns.get())
            assertEquals(4, round2Attempts.get())
            assertFalse(loop.canRetry)
        } finally {
            loop.close()
        }
    }

    @Test
    fun orphanSafeClosureCoversToolRoundLimitAndIncompleteOutputs() = checkRun {
        val catalog = LoopToolCatalog(
            listOf(
                LoopToolDefinition(descriptor("ping")) { ToolResult(it.call.callId, "pong") },
            ),
        )

        // 1. Hit maxToolRounds = 1
        val limitLoop = AgentLoop(
            provider = AgentModelProvider { req ->
                flowOf(
                    ModelEvent.Finished(
                        req.round,
                        ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("c-${req.round.roundId}", "ping", "{}"))),
                    ),
                )
            },
            toolCatalog = catalog,
            config = AgentLoopConfig(maxToolRounds = 1, maxModelRetries = 0),
        )
        try {
            val failed = limitLoop.run(input) as AgentOutcome.Failed
            assertFalse(failed.canRetry)
            assertEquals(2, failed.exchanges.size)
            val synthetic = failed.exchanges.last().results.single()
            assertEquals("c-2", synthetic.callId)
            assertTrue(synthetic.isError)
            assertTrue(synthetic.text.contains("limit"))
        } finally {
            limitLoop.close()
        }

        // 2. Incomplete output containing toolCalls synthesizes paired error results
        val incompleteLoop = AgentLoop(
            provider = AgentModelProvider { req ->
                flowOf(
                    ModelEvent.Finished(
                        req.round,
                        ModelOutput(ModelFinishReason.Incomplete, toolCalls = listOf(ToolCall("inc-1", "ping", "{}"))),
                    ),
                )
            },
            toolCatalog = catalog,
            config = AgentLoopConfig(maxToolRounds = 2, maxModelRetries = 0),
        )
        try {
            val failed = incompleteLoop.run(input) as AgentOutcome.Failed
            assertEquals(1, failed.exchanges.size)
            val synthetic = failed.exchanges.single().results.single()
            assertEquals("inc-1", synthetic.callId)
            assertTrue(synthetic.isError)
        } finally {
            incompleteLoop.close()
        }
    }

    @Test
    fun dynamicVisibilityToolTimeoutAndCancelCascadeRespectRunOwnership() = checkRun {
        val showSecret = AtomicBoolean(false)
        val timeoutCancelled = AtomicBoolean(false)
        val bgRun1Gate = CompletableDeferred<Unit>()
        val bgRun2Cancelled = CompletableDeferred<Unit>()

        val catalog = LoopToolCatalog(
            listOf(
                LoopToolDefinition(descriptor("secret"), isVisible = { showSecret.get() }) {
                    ToolResult(it.call.callId, "top-secret")
                },
                LoopToolDefinition(descriptor("hang_fg")) { ctx ->
                    ctx.onCancel { timeoutCancelled.set(true) }
                    awaitCancellation()
                },
                LoopToolDefinition(descriptor("bg_one"), ToolExecutionMode.ASYNC) { ctx ->
                    bgRun1Gate.await()
                    ToolResult(ctx.call.callId, "from-run-1")
                },
                LoopToolDefinition(descriptor("bg_two"), ToolExecutionMode.ASYNC) { ctx ->
                    ctx.onCancel { bgRun2Cancelled.complete(Unit) }
                    awaitCancellation()
                },
            ),
        )

        val store = RunTaskResultStore(sessionId)
        val seenToolNames = mutableListOf<List<String>>()
        val provider = AgentModelProvider { req ->
            seenToolNames.add(req.tools.map { it.name })
            when (req.input.text) {
                "run1" -> if (req.exchanges.isEmpty()) {
                    flowOf(
                        ModelEvent.Finished(
                            req.round,
                            ModelOutput(
                                ModelFinishReason.ToolCalls,
                                toolCalls = listOf(
                                    ToolCall("t1", "hang_fg", "{}"),
                                    ToolCall("t2", "bg_one", "{}"),
                                ),
                            ),
                        ),
                    )
                } else {
                    val timeoutRes = req.exchanges.single().results.first()
                    assertTrue(timeoutRes.isError)
                    assertTrue(timeoutRes.text.contains("timed out"))
                    flowOf(ModelEvent.Finished(req.round, ModelOutput(ModelFinishReason.Stop, "run1-done")))
                }
                "run2" -> if (req.exchanges.isEmpty()) {
                    flowOf(
                        ModelEvent.Finished(
                            req.round,
                            ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("t3", "bg_two", "{}"))),
                        ),
                    )
                } else {
                    flowOf(
                        ModelEvent.Finished(
                            req.round,
                            ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("t4", "yield", "{}"))),
                        ),
                    )
                }
                else -> flowOf(ModelEvent.Finished(req.round, ModelOutput(ModelFinishReason.Stop, "ok")))
            }
        }

        val loop = AgentLoop(
            provider = provider,
            toolCatalog = catalog,
            config = AgentLoopConfig(
                maxToolRounds = 4,
                maxModelRetries = 0,
                defaultForegroundToolTimeoutMs = 40L,
            ),
            taskStore = store,
        )
        try {
            // Run 1: secret hidden, hang_fg times out & fires onCancel, bg_one stays running after run1 finishes
            val r1 = loop.run(AgentInput(sessionId, "run1")) as AgentOutcome.Completed
            assertEquals("run1-done", r1.text)
            assertTrue(timeoutCancelled.get())
            assertFalse("secret" in seenToolNames.first())
            assertEquals(1, store.activeCount)

            // Flip visibility
            showSecret.set(true)

            // Run 2: spawns bg_two then yields -> cancel run2 -> bg_two cancelled & retired, bg_one SURVIVES!
            val r2Job = async { loop.run(AgentInput(sessionId, "run2")) }
            val yieldingSnap = loop.snapshot.first { it.phase == AgentPhase.Yielding }
            assertTrue("secret" in seenToolNames.last())
            assertTrue(loop.cancel(checkNotNull(yieldingSnap.round).runId))
            assertTrue(r2Job.await() is AgentOutcome.UserCancelled)
            bgRun2Cancelled.await()

            // bg_one from run 1 is still intact in the store!
            assertEquals(1, store.activeCount)
            bgRun1Gate.complete(Unit)
            store.tasks.first { list -> list.any { it.toolName == "bg_one" && it.status == top.aaa000111.maid.agent.loop.tasks.AsyncTaskStatus.COMPLETED } }
            val claim = store.yield()
            assertTrue(claim is top.aaa000111.maid.agent.loop.tasks.TaskClaim.Ready)
        } finally {
            loop.close()
        }
    }

    @Test
    fun snapshotCaptureAndRestorePreserveReadyTasksAndResumePending() = checkRun {
        val gate = CompletableDeferred<Unit>()
        val catalog = LoopToolCatalog(
            listOf(
                LoopToolDefinition(descriptor("bg"), ToolExecutionMode.ASYNC) { ctx ->
                    gate.await()
                    ToolResult(ctx.call.callId, "done")
                },
            ),
        )

        val loop1 = AgentLoop(
            provider = AgentModelProvider { req ->
                if (req.exchanges.isEmpty()) {
                    flowOf(ModelEvent.Finished(req.round, ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("c1", "bg", "{}")))))
                } else {
                    flowOf(ModelEvent.Finished(req.round, ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("c2", "yield", "{}")))))
                }
            },
            toolCatalog = catalog,
        )

        val snapshot = try {
            val run = async { loop1.run(input) }
            loop1.snapshot.first { it.phase == AgentPhase.Yielding }
            val captured = loop1.captureSnapshot(sessionId)
            assertEquals(SnapshotRunStatus.INTERRUPTED, captured.status)
            assertTrue(captured.resumePending)
            assertEquals(1, captured.readyTasks.size)
            assertTrue(captured.readyTasks.single().interrupted)
            assertTrue(captured.readyTasks.single().isError)
            loop1.cancel(checkNotNull(loop1.snapshot.value.round).runId)
            run.await()
            captured
        } finally {
            loop1.close()
        }

        val restoredStore = RunTaskResultStore(sessionId)
        val loop2 = AgentLoop(
            provider = AgentModelProvider { req ->
                if (req.exchanges.isEmpty()) {
                    assertTrue(req.tools.any { it.name == "yield" })
                    flowOf(ModelEvent.Finished(req.round, ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(ToolCall("r1", "yield", "{}")))))
                } else {
                    val yielded = req.exchanges.single().results.single()
                    assertTrue(yielded.text.contains("interrupted"))
                    flowOf(ModelEvent.Finished(req.round, ModelOutput(ModelFinishReason.Stop, "recovered-after-restart")))
                }
            },
            toolCatalog = catalog,
            taskStore = restoredStore,
        )
        try {
            loop2.restoreSnapshot(snapshot)
            assertTrue(loop2.resumePending)
            assertTrue(loop2.snapshot.value.resumePending)
            assertEquals(1, loop2.snapshot.value.readyAsyncTasks)
            assertNotNull(restoredStore.monitor(snapshot.readyTasks.single().taskId))

            val resumed = loop2.resume() as AgentOutcome.Completed
            assertEquals("recovered-after-restart", resumed.text)
            assertFalse(loop2.resumePending)
            assertEquals(0, restoredStore.totalCount)

            // Test dismissResume
            loop2.restoreSnapshot(snapshot.copy(readyTasks = emptyList()))
            assertTrue(loop2.resumePending)
            assertTrue(loop2.dismissResume())
            assertFalse(loop2.resumePending)
        } finally {
            loop2.close()
        }
    }
}
