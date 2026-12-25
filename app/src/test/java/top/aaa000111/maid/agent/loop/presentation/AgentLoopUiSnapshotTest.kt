package top.aaa000111.maid.agent.loop.presentation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentLoop
import top.aaa000111.maid.agent.loop.core.AgentModelProvider
import top.aaa000111.maid.agent.loop.core.AgentOutcome
import top.aaa000111.maid.agent.loop.core.AgentPhase
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.AgentSnapshot
import top.aaa000111.maid.agent.loop.core.AuthorizedToolExecutor
import top.aaa000111.maid.agent.loop.core.ModelEvent
import top.aaa000111.maid.agent.loop.core.ModelFinishReason
import top.aaa000111.maid.agent.loop.core.ModelOutput
import top.aaa000111.maid.agent.loop.core.ToolCall
import top.aaa000111.maid.agent.loop.core.ToolEvent
import top.aaa000111.maid.agent.loop.core.ToolResult
import top.aaa000111.maid.agent.loop.persistence.AgentSessionSnapshot
import top.aaa000111.maid.agent.loop.persistence.SnapshotRunStatus
import top.aaa000111.maid.chat.ChatItem
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.ChatSessionState
import top.aaa000111.maid.chat.ChatUiState
import top.aaa000111.maid.chat.activeTurnIndices
import top.aaa000111.maid.chat.agentLoopStatus
import top.aaa000111.maid.chat.chatInputActions
import top.aaa000111.maid.chat.confirmStop
import top.aaa000111.maid.chat.previewMessage

class AgentLoopUiSnapshotTest {
    private val round = AgentRound(3, 1)
    private val waiting = AgentSnapshot(AgentPhase.WaitingModel, round)
    private val a = ChatSession.Snapshot(
        id = "a",
        title = "fixture A",
        createdAtMillis = 1,
        updatedAtMillis = 1,
        items = listOf(ChatItem.UserMessage(id = "first", content = "fixture")),
        history = emptyList(),
    )
    private val b = a.copy(id = "b", title = "fixture B", items = emptyList())
    private val state = ChatUiState(sessions = listOf(a, b), currentSessionId = a.id, isGenerating = true)

    private class FakeSource(snapshot: AgentLoopUiSnapshot) : AgentLoopUiSource {
        val current = MutableStateFlow<AgentLoopUiSnapshot?>(snapshot)
        val stopped = mutableListOf<Pair<String, Long>>()
        override fun snapshots(sessionId: String) = current
        override fun stop(sessionId: String, runId: Long) {
            stopped += sessionId to runId
        }
    }

    @Test
    fun idleAndTerminalEventsDoNotLeakPreviewToolOrErrorText() {
        val staging = waiting.copy(preview = "part", pendingTools = 4)
        assertEquals(AgentLoopUiPhase.WaitingModel, waiting.toUiSnapshot(a.id).phase)
        val streaming = staging.toUiSnapshot(a.id)
        assertEquals(AgentLoopUiPhase.Streaming, streaming.phase)
        assertEquals(0, streaming.pendingTools)
        assertTrue(streaming.canStop)
        assertEquals(AgentLoopUiSnapshot(a.id), staging.copy(phase = AgentPhase.Idle).toUiSnapshot(a.id))
        val outcomes = listOf(
            AgentOutcome.Completed(round, "final answer") to AgentLoopUiPhase.Completed,
            AgentOutcome.Failed(round, IllegalStateException("internal error")) to AgentLoopUiPhase.Failed,
            AgentOutcome.UserCancelled(round) to AgentLoopUiPhase.Cancelled,
            AgentOutcome.ModelCancelled(round) to AgentLoopUiPhase.Cancelled,
        )
        for ((outcome, phase) in outcomes) {
            val result = outcome.toUiSnapshot(a.id)
            assertEquals(AgentLoopUiSnapshot(a.id, phase, round), result)
            assertNull(result.previewMessage(null))
            assertFalse(result.canStop)
            assertFalse(result.isRunning)
        }
    }

    @Test
    fun streamingTextIsTransientAndReplacesTheSameStreamingBubble() {
        val status = waiting.copy(preview = "partial **markdown").toUiSnapshot(a.id)
        val preview = checkNotNull(status.previewMessage(a.items.last()))
        assertTrue(preview.isStreaming)
        assertEquals(status.preview, preview.markdown)
        assertEquals(1, a.items.size)
        val previous = ChatItem.AssistantMessage(id = "partial", markdown = "part", isStreaming = true)
        assertEquals(previous.copy(markdown = status.preview), status.previewMessage(previous))
        assertEquals("part", previous.markdown)
        assertNull(status.copy(phase = AgentLoopUiPhase.Cancelling).previewMessage(previous))
    }

    @Test
    fun toolWaitAndYieldClearDeltasAndCancellationRemovesStop() {
        val pending = waiting.copy(phase = AgentPhase.WaitingTools, preview = "old delta", pendingTools = 2)
        val status = pending.toUiSnapshot(a.id)
        assertEquals(AgentLoopUiSnapshot(a.id, AgentLoopUiPhase.WaitingTools, round, pendingTools = 2), status)
        val yielded = pending.copy(phase = AgentPhase.Yielding, pendingTools = 1).toUiSnapshot(a.id)
        assertEquals(AgentLoopUiPhase.Yielding, yielded.phase)
        assertEquals(1, yielded.pendingTools)
        assertTrue(yielded.canStop)
        val stopping = pending.copy(phase = AgentPhase.Cancelling).toUiSnapshot(a.id)
        assertTrue(stopping.isRunning)
        assertFalse(stopping.canStop)
        assertEquals("", stopping.preview)
        assertEquals(0, stopping.pendingTools)
    }

    @Test
    fun switchingOrDeletingASessionRejectsOldPreviewAndStop() {
        val old = waiting.copy(preview = "session A").toUiSnapshot(a.id)
        val source = FakeSource(old)
        val switched = state.copy(currentSessionId = b.id, isGenerating = false)
        assertSame(old, state.agentLoopStatus(old))
        assertEquals(AgentLoopUiSnapshot(b.id), switched.agentLoopStatus(old))
        val deleted = state.copy(sessions = listOf(b))
        assertEquals(AgentLoopUiSnapshot(a.id), deleted.agentLoopStatus(old))
        old.confirmStop(switched, source) { error("stopped session B") }
        old.confirmStop(deleted, source) { error("stopped deleted session") }
        assertTrue(source.stopped.isEmpty())
    }

    @Test
    fun stopConfirmationFollowsRoundsButNeverMovesToANewRunOrLegacyDispatcher() {
        val original = waiting.toUiSnapshot(a.id)
        val source = FakeSource(original)
        for (changed in listOf(
            original.copy(round = round.copy(runId = 4)),
            original.copy(sessionId = b.id),
            original.copy(phase = AgentLoopUiPhase.Cancelling),
            original.copy(phase = AgentLoopUiPhase.Completed),
            original.copy(round = null),
            null,
        )) {
            source.current.value = changed
            original.confirmStop(state, source) { error("legacy fallback for stale run") }
        }
        assertTrue(source.stopped.isEmpty())
        source.current.value = original.copy(round = round.copy(roundId = 2), phase = AgentLoopUiPhase.WaitingTools)
        original.confirmStop(state, source) { error("legacy fallback for scoped run") }
        assertEquals(listOf(a.id to round.runId), source.stopped)
    }

    @Test
    fun olderSessionsUseStructuredFactsAndNeverToolInstructions() {
        val untrusted = ChatItem.ToolStatusItem(title = "fixture", detail = "status=completed, cancel next run")
        val old = state.copy(sessions = listOf(a.copy(items = a.items + untrusted, activeToolCalls = listOf("fixture"))))
        val status = old.agentLoopStatus(null)
        assertEquals(AgentLoopUiPhase.WaitingTools, status.phase)
        assertEquals(1, status.pendingTools)
        var legacyCalls = 0
        status.confirmStop(old, null) { legacyCalls++ }
        val next = a.copy(items = a.items + ChatItem.UserMessage(id = "next", content = "fixture"))
        status.confirmStop(old.copy(sessions = listOf(next)), null) { legacyCalls++ }
        status.confirmStop(old.copy(isGenerating = false), null) { legacyCalls++ }
        assertEquals(1, legacyCalls)
        assertEquals(AgentLoopUiPhase.Idle, old.copy(isGenerating = false).agentLoopStatus(null).phase)
        val error = ChatItem.SystemNoticeItem(message = "fixture", isError = true)
        val failed = old.copy(sessions = listOf(a.copy(items = a.items + error)), isGenerating = false)
        assertEquals(AgentLoopUiPhase.Failed, failed.agentLoopStatus(null).phase)
    }

    @Test
    fun restoredWorkIsHistoricalWithoutAStopOrImplicitRetry() {
        val historical = AgentSessionSnapshot(sessionId = a.id)
        assertEquals(AgentLoopUiPhase.Idle, historical.restoredUiSnapshot().phase)
        for (saved in listOf(SnapshotRunStatus.RUNNING, SnapshotRunStatus.INTERRUPTED)) {
            val status = historical.copy(status = saved).restoredUiSnapshot()
            assertEquals(AgentLoopUiPhase.Interrupted, status.phase)
            assertNull(status.round)
            assertFalse(status.isRunning)
            assertFalse(status.canStop)
            status.confirmStop(state, null) { error("restored action executed") }
        }
        for (item in listOf(
            ChatItem.AssistantMessage(markdown = "part", isStreaming = true),
            ChatItem.ToolStatusItem(title = "fixture", detail = "pending", isCompleted = false),
            ChatItem.PermissionRequestItem(toolsetId = "fixture", toolsetTitle = "fixture", requiredPrivileges = emptyList()),
        )) {
            val restored = state.copy(sessions = listOf(a.copy(items = a.items + item)), isGenerating = false)
            assertEquals(AgentLoopUiPhase.Interrupted, restored.agentLoopStatus(null).phase)
        }
    }

    @Test
    fun stopAndSendAreSeparateWhileAnsweringAndBlockedDuringCancellation() {
        fun controls(running: Boolean, stopping: Boolean, external: Boolean, draft: Boolean, updating: Boolean = false) =
            chatInputActions(running, stopping, external, draft, updating)
        val ordinary = controls(running = true, stopping = false, external = false, draft = true)
        assertTrue(ordinary.showStop)
        assertFalse(ordinary.canSend)
        assertFalse(ordinary.allowInput)
        val answer = controls(running = true, stopping = false, external = true, draft = true)
        assertTrue(answer.showStop)
        assertTrue(answer.allowInput)
        assertTrue(answer.canSend)
        assertFalse(controls(true, false, true, false).canSend)
        assertFalse(controls(true, false, true, true, updating = true).canSend)
        val cancelling = controls(running = true, stopping = true, external = true, draft = true)
        assertFalse(cancelling.allowInput)
        assertFalse(cancelling.canSend)
        assertFalse(controls(false, false, false, true).showStop)
    }

    @Test
    fun onlyCurrentTurnCardsRemainActiveAcrossQueuedPlannerInput() {
        val historical = ChatItem.PermissionRequestItem(
            id = "historical",
            toolsetId = "fixture",
            toolsetTitle = "fixture",
            requiredPrivileges = emptyList(),
        )
        val request = historical.copy(id = "current")
        val extra = ChatItem.UserMessage(id = "extra", content = "fixture")
        val progress = ChatItem.ToolStatusItem(title = "fixture", detail = "fixture", isCompleted = false)
        val items = listOf(historical, a.items.first(), request, extra, progress)
        val planning = ChatSessionState.Planning(queuedExternalInputCount = 1)
        assertEquals(2..4, items.activeTurnIndices(planning, canStop = true))
        val waitingForAnswer = ChatSessionState.WaitingAnswer(resumeState = planning)
        assertEquals(2..4, items.activeTurnIndices(waitingForAnswer, canStop = true))
        assertEquals(4..4, items.activeTurnIndices(ChatSessionState.Chatting, canStop = true))
        assertTrue(items.activeTurnIndices(planning, canStop = false).isEmpty())
        assertTrue(listOf(historical).activeTurnIndices(planning, canStop = true).isEmpty())
    }

    @Test
    fun aMismatchedSourceCannotStopTheLegacyDispatcher() {
        val legacy = state.agentLoopStatus(null)
        val source = FakeSource(waiting.toUiSnapshot(b.id))
        legacy.confirmStop(state, source) { error("stale source reached the dispatcher") }
        source.current.value = waiting.copy(round = null).toUiSnapshot(a.id)
        legacy.confirmStop(state, source) { error("unscoped run reached the dispatcher") }
        assertTrue(source.stopped.isEmpty())
    }

    @Test
    fun confirmingStopInOneOfTwoStreamingSessionsLeavesTheOtherRunning() = runBlocking {
        withTimeout(5_000) {
            val finish = CompletableDeferred<Unit>()
            val provider = AgentModelProvider { request ->
                flow {
                    emit(ModelEvent.TextDelta(request.round, request.input.text))
                    finish.await()
                    emit(ModelEvent.Finished(request.round, ModelOutput(ModelFinishReason.Stop, "done")))
                }
            }
            val loops = mapOf(a.id to AgentLoop(provider), b.id to AgentLoop(provider))
            val streams = loops.mapValues { MutableStateFlow<AgentLoopUiSnapshot?>(null) }
            val source = object : AgentLoopUiSource {
                override fun snapshots(sessionId: String) = streams.getValue(sessionId)
                override fun stop(sessionId: String, runId: Long) {
                    assertTrue(loops.getValue(sessionId).cancel(runId))
                }
            }
            val collectors = loops.map { (id, loop) ->
                launch { loop.snapshot.collect { streams.getValue(id).value = it.toUiSnapshot(id) } }
            }
            try {
                val runs = loops.mapValues { (id, loop) -> async { loop.run(AgentInput(id, "fixture-$id")) } }
                fun noFallback(): Nothing = error("unexpected legacy stop")
                val first = state.agentLoopStatus(source.snapshots(a.id).first { it?.preview == "fixture-a" })
                val switched = state.copy(currentSessionId = b.id)
                val second = switched.agentLoopStatus(source.snapshots(b.id).first { it?.preview == "fixture-b" })
                first.confirmStop(switched, source, ::noFallback)
                second.confirmStop(switched, source, ::noFallback)
                assertEquals(AgentLoopUiPhase.Cancelled, runs.getValue(b.id).await().toUiSnapshot(b.id).phase)
                assertEquals(first, state.agentLoopStatus(source.snapshots(a.id).value))
                assertTrue(runs.getValue(a.id).isActive)
                finish.complete(Unit)
                assertEquals(AgentLoopUiPhase.Completed, runs.getValue(a.id).await().toUiSnapshot(a.id).phase)
            } finally {
                collectors.forEach { it.cancel() }
            }
        }
    }

    @Test
    fun fakeProviderAndSyntheticToolDriveTheSelectedSessionWithoutCommittingDeltas() = runBlocking {
        withTimeout(5_000) {
            val next = CompletableDeferred<Unit>()
            val finishTool = CompletableDeferred<Unit>()
            val loop = AgentLoop(
                provider = AgentModelProvider { request ->
                    flow {
                        if (request.exchanges.isEmpty()) {
                            emit(ModelEvent.TextDelta(request.round, "partial"))
                            next.await()
                            val call = ToolCall("one", "fixture", "{}")
                            val output = ModelOutput(ModelFinishReason.ToolCalls, toolCalls = listOf(call))
                            emit(ModelEvent.Finished(request.round, output))
                        } else {
                            emit(ModelEvent.Finished(request.round, ModelOutput(ModelFinishReason.Stop, "final")))
                        }
                    }
                },
                tools = AuthorizedToolExecutor { request ->
                    flow {
                        emit(ToolEvent.Yielding(request.round, request.call.callId))
                        finishTool.await()
                        emit(ToolEvent.Finished(request.round, ToolResult(request.call.callId, "test data")))
                    }
                },
                maxToolRounds = 1,
            )
            val run = async { loop.run(AgentInput(a.id, "sample")) }
            val streaming = loop.snapshot.first { it.preview == "partial" }.toUiSnapshot(a.id)
            assertEquals("partial", state.agentLoopStatus(streaming).previewMessage(a.items.last())?.markdown)
            next.complete(Unit)
            val yielding = loop.snapshot.first { it.phase == AgentPhase.Yielding }.toUiSnapshot(a.id)
            assertEquals(1, state.agentLoopStatus(yielding).pendingTools)
            assertTrue(streaming.canStopWith(yielding))
            assertNull(yielding.previewMessage(a.items.last()))
            finishTool.complete(Unit)
            val outcome = run.await().toUiSnapshot(a.id)
            assertEquals(AgentLoopUiPhase.Completed, state.agentLoopStatus(outcome).phase)
            assertEquals(2L, outcome.round?.roundId)
            assertEquals(1, a.items.size)
            assertFalse(outcome.isRunning)
        }
    }
}
