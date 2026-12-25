package top.aaa000111.maid.agent.loop.acceptance

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentLoop
import top.aaa000111.maid.agent.loop.core.AgentModelProvider
import top.aaa000111.maid.agent.loop.core.AgentOutcome
import top.aaa000111.maid.agent.loop.core.AgentPhase
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.ModelEvent
import top.aaa000111.maid.agent.loop.core.ModelFinishReason
import top.aaa000111.maid.agent.loop.core.ModelOutput
import top.aaa000111.maid.agent.loop.core.ModelRequest
import top.aaa000111.maid.agent.loop.core.ToolCall
import top.aaa000111.maid.agent.loop.core.ToolEvent
import top.aaa000111.maid.agent.loop.core.ToolRequest
import top.aaa000111.maid.agent.loop.core.ToolResult
import top.aaa000111.maid.agent.loop.guard.ChatToolDeclaration
import top.aaa000111.maid.agent.loop.guard.GuardedToolExecutor
import top.aaa000111.maid.agent.loop.guard.ToolApprovalDecision
import top.aaa000111.maid.agent.loop.persistence.AgentSessionSnapshot
import top.aaa000111.maid.agent.loop.persistence.FileAgentSnapshotStore
import top.aaa000111.maid.agent.loop.persistence.SnapshotCall
import top.aaa000111.maid.agent.loop.persistence.SnapshotRunStatus
import top.aaa000111.maid.agent.loop.persistence.SnapshotTask
import top.aaa000111.maid.agent.loop.persistence.SnapshotTaskStatus
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.agent.loop.presentation.restoredUiSnapshot
import top.aaa000111.maid.agent.loop.tasks.RunTaskResultStore
import top.aaa000111.maid.agent.loop.tasks.TaskClaim

/** 只投递合成完成事件，没有后台执行器。测试宿主显式把三个任务的归属和运行状态交给存储。 */
class YieldRecoveryAcceptanceTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private class TextBatch(private val owner: String, private val round: AgentRound) {
        val store = RunTaskResultStore(owner, round.runId)
        val handles = listOf("A", "B", "C").associateWith { id ->
            checkNotNull(store.register(ToolRequest(round, owner, ToolCall(id, "chat_text", "{}"))))
        }

        fun complete(id: String) = store.complete(
            handles.getValue(id),
            ToolEvent.Finished(round, ToolResult(id, "text-$id")),
        )

        fun runningSnapshot() = AgentSessionSnapshot(
            sessionId = owner,
            status = SnapshotRunStatus.RUNNING,
            tasks = handles.values.map {
                val call = SnapshotCall(round.runId, round.roundId, it.callId, it.toolName)
                SnapshotTask(owner, it.taskId, call, SnapshotTaskStatus.RUNNING)
            },
        )
    }

    @Test
    fun yieldCollectsReadyTextsOnceWhileRestoredCopyStaysInterrupted() = acceptanceTest {
        val owner = "fixture"
        val path = temporaryFolder.newFolder().toPath()
        val waiting = CompletableDeferred<TextBatch>()
        val collect = CompletableDeferred<Unit>()
        val requests = mutableListOf<ModelRequest>()
        val call = ToolCall("collect", "chat_collect", "{}")
        var reads = 0
        val guard = GuardedToolExecutor(owner, approval = {
            ToolApprovalDecision(it.id, approved = it.id.toolName == call.name && it.id.callId == call.callId)
        })
        val provider = AgentModelProvider { request ->
            requests.add(request)
            val tool = ChatToolDeclaration(call.name) {
                reads++
                val batch = TextBatch(owner, request.round)
                val pending = batch.store.yield() as TaskClaim.Pending
                waiting.complete(batch)
                pending.awaitChange()
                collect.await()
                val ready = batch.store.yield() as TaskClaim.Ready
                ready.results.joinToString("|") { it.result.text }
            }
            guard.advertise(request, listOf(tool))
            val output = if (request.exchanges.isEmpty()) {
                ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(call))
            } else {
                ModelOutput(ModelFinishReason.Stop, "done")
            }
            flowOf(ModelEvent.Finished(request.round, output))
        }
        val loop = AgentLoop(provider, guard, maxToolRounds = 1)
        coroutineScope {
            val outcome = async { loop.run(AgentInput(owner, "collect")) }
            val batch = waiting.await()
            try {
                val live = loop.snapshot.first { it.phase == AgentPhase.Yielding }
                val snapshot = batch.runningSnapshot()
                FileAgentSnapshotStore(path).save(owner, snapshot)
                val restored = checkNotNull(FileAgentSnapshotStore(path).restore(owner))
                assertEquals(SnapshotRunStatus.INTERRUPTED, restored.status)
                assertEquals(snapshot.tasks.map { it.taskId }, restored.tasks.map { it.taskId })
                assertTrue(restored.tasks.all { it.status == SnapshotTaskStatus.INTERRUPTED })
                assertEquals(AgentLoopUiPhase.Interrupted, restored.restoredUiSnapshot().phase)
                assertFalse(restored.restoredUiSnapshot().canStop)
                assertEquals(live, loop.snapshot.value)
                assertEquals(1, requests.size)
                assertEquals(1, reads)

                assertTrue(batch.complete("B"))
                assertTrue(batch.complete("A"))
                assertFalse(batch.complete("B"))
                collect.complete(Unit)
                assertTrue(outcome.await() is AgentOutcome.Completed)
                assertEquals(2, requests.size)
                val result = requests.last().exchanges.single().results.single()
                assertEquals(ToolResult("collect", "text-B|text-A"), result)
                assertEquals(TaskClaim.UnknownTask, batch.store.wait(batch.handles.getValue("B").taskId))
                assertTrue(batch.store.yield() is TaskClaim.Pending)
                assertEquals(restored, FileAgentSnapshotStore(path).restore(owner))
                assertEquals(1, reads)
            } finally {
                batch.store.cancel()
                guard.revoke(requests.last().round)
            }
            assertFalse(batch.complete("C"))
        }
    }
}
