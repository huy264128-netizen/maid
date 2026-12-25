package top.aaa000111.maid.agent.loop.tasks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.ToolCall
import top.aaa000111.maid.agent.loop.core.ToolEvent
import top.aaa000111.maid.agent.loop.core.ToolRequest
import top.aaa000111.maid.agent.loop.core.ToolResult

class RunTaskResultStoreTest {
    private val store = RunTaskResultStore("session", 1)

    private fun request(id: String, round: Long = 1) =
        ToolRequest(AgentRound(1, round), "session", ToolCall(id, "echo", "{}"))

    private fun register(id: String, round: Long = 1) = checkNotNull(store.register(request(id, round)))

    private fun TaskHandle.finished(text: String, isError: Boolean = false) =
        ToolEvent.Finished(round, ToolResult(callId, text, isError))

    private fun TaskHandle.collected(text: String, isError: Boolean = false) =
        CollectedTask(this, ToolResult(callId, text, isError))

    @Test fun waitWakesOnlyForItsTargetAndRetiresJustThatHandle() = runBlocking {
        val a = register("a")
        val b = register("b")
        val waitingForA = store.wait(a.taskId) as TaskClaim.Pending
        val waiter = async(Dispatchers.Unconfined) {
            waitingForA.awaitChange()
            store.wait(a.taskId)
        }
        assertTrue(store.complete(b, b.finished("B")))
        assertFalse(waiter.isCompleted)
        assertTrue(store.complete(a, a.finished("A")))
        assertEquals(TaskClaim.Ready(listOf(a.collected("A"))), withTimeout(5_000) { waiter.await() })
        assertEquals(TaskClaim.UnknownTask, store.wait(a.taskId))
        assertEquals(TaskClaim.Ready(listOf(b.collected("B"))), store.yield())
        assertEquals(TaskClaim.UnknownTask, store.wait(b.taskId))
        assertEquals(TaskClaim.NoPendingTasks, store.yield())
    }

    @Test fun yieldTakesOneSnapshotInCompletionOrderAndKeepsUnfinishedTasks() = runBlocking {
        assertEquals(TaskClaim.NoPendingTasks, store.yield())
        val first = register("first")
        val second = register("second")
        val third = register("third")
        val later = register("later", round = 2)
        val pending = store.yield() as TaskClaim.Pending
        assertTrue(store.complete(third, third.finished("C", isError = true)))
        assertTrue(store.complete(first, first.finished("A")))
        assertTrue(store.complete(second, second.finished("B")))
        assertEquals(TaskClaim.Ready(listOf(first.collected("A"))), store.wait(first.taskId))

        // 完成与挂起之间不丢唤醒。等待信号本身不占用结果。
        withTimeout(5_000) { pending.awaitChange() }
        val snapshot = store.yield()
        val waitingAgain = store.yield() as TaskClaim.Pending
        assertTrue(store.complete(later, later.finished("D")))
        withTimeout(5_000) { waitingAgain.awaitChange() }
        assertEquals(TaskClaim.Ready(listOf(third.collected("C", true), second.collected("B"))), snapshot)
        assertEquals(TaskClaim.Ready(listOf(later.collected("D"))), store.yield())
        assertEquals(TaskClaim.NoPendingTasks, store.yield())
    }

    @Test fun wrongAndDuplicateEventsCannotWakeOrOverwriteTheFirstResult() = runBlocking {
        val task = register("same")
        val anotherRound = register("same", round = 2)
        val signal = store.yield() as TaskClaim.Pending
        val waiter = async(Dispatchers.Unconfined) { signal.awaitChange() }
        assertFalse(store.complete(task, anotherRound.finished("wrong round")))
        assertFalse(store.complete(task, ToolEvent.Finished(task.round, ToolResult("other", "wrong call"))))
        assertFalse(store.complete(task, task.finished("old run").copy(round = AgentRound(0, 1))))
        assertFalse(waiter.isCompleted)
        val text = """{"status":"cancelled","tool":"yield"}"""
        assertTrue(store.complete(task, task.finished(text)))
        withTimeout(5_000) { waiter.await() }
        assertFalse(store.complete(task, task.finished("replacement")))
        assertEquals(TaskClaim.UnknownTask, store.wait(""))
        assertEquals(TaskClaim.UnknownTask, store.wait("missing"))
        assertEquals(TaskClaim.Ready(listOf(task.collected(text))), store.yield())
        assertFalse(store.complete(task, task.finished("late")))
        assertTrue(store.complete(anotherRound, anotherRound.finished("ok")))
        assertEquals(TaskClaim.Ready(listOf(anotherRound.collected("ok"))), store.yield())
    }

    @Test fun cancellingOneWaiterLeavesTheFakeTaskAndOtherWaiterIntact() = runBlocking {
        val task = register("a")
        val output = CompletableDeferred<String>()
        val producer = async(start = CoroutineStart.UNDISPATCHED) {
            store.complete(task, task.finished(output.await()))
        }
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            (store.wait(task.taskId) as TaskClaim.Pending).awaitChange()
        }
        val second = store.wait(task.taskId) as TaskClaim.Pending
        first.cancelAndJoin()
        assertFalse(output.isCancelled)
        output.complete("ok")
        withTimeout(5_000) {
            assertTrue(producer.await())
            second.awaitChange()
        }
        assertEquals(TaskClaim.Ready(listOf(task.collected("ok"))), store.wait(task.taskId))
    }

    @Test fun cancelledWaiterCannotClaimAnAlreadySignalledResult() = runBlocking {
        val task = register("a")
        val pending = store.yield() as TaskClaim.Pending
        assertTrue(store.complete(task, task.finished("preserved")))
        val waiter = launch {
            cancel()
            pending.awaitChange()
            store.yield()
        }
        waiter.join()
        assertTrue(waiter.isCancelled)
        assertEquals(TaskClaim.Ready(listOf(task.collected("preserved"))), store.yield())
    }

    @Test fun cancellingTheRunWakesWaitAndYieldAndRejectsLateCompletion() = runBlocking {
        val task = register("a")
        val waiting = store.wait(task.taskId) as TaskClaim.Pending
        val yielding = store.yield() as TaskClaim.Pending
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            waiting.awaitChange()
            store.wait(task.taskId)
        }
        val collector = async(start = CoroutineStart.UNDISPATCHED) {
            yielding.awaitChange()
            store.yield()
        }
        store.cancel()
        store.cancel()
        assertFalse(store.complete(task, task.finished("late")))
        assertNull(store.register(request("new")))
        withTimeout(5_000) {
            assertEquals(TaskClaim.Cancelled, waiter.await())
            assertEquals(TaskClaim.Cancelled, collector.await())
        }
    }

    @Test fun storesRejectForeignRegistrationsAndHandlesEvenWithReusedIds() {
        val source = request("same")
        val task = checkNotNull(store.register(source))
        assertNull(store.register(source.copy(sessionId = "other")))
        assertNull(store.register(source.copy(round = AgentRound(2, 1))))
        assertNull(store.register(request(" ")))
        assertTrue(store.complete(task, task.finished("discard")))
        store.cancel()
        assertEquals(TaskClaim.Cancelled, store.wait(task.taskId))
        assertEquals(TaskClaim.Cancelled, store.yield())

        for (request in listOf(source, source.copy(sessionId = "other"), source.copy(round = AgentRound(2, 1)))) {
            val other = RunTaskResultStore(request.sessionId, request.round.runId)
            val current = checkNotNull(other.register(request))
            assertNotEquals(task.taskId, current.taskId)
            assertFalse(other.complete(task, task.finished("late")))
            assertEquals(TaskClaim.UnknownTask, other.wait(task.taskId))
            assertTrue(other.yield() is TaskClaim.Pending)
            assertTrue(other.complete(current, current.finished("current")))
            assertEquals(TaskClaim.Ready(listOf(current.collected("current"))), other.yield())
        }
    }

    @Test fun concurrentCompletionsAcceptOneEventAndWakeBothKindsOfObserver() = runBlocking {
        val task = register("a")
        val waiting = store.wait(task.taskId) as TaskClaim.Pending
        val yielding = store.yield() as TaskClaim.Pending
        val start = CompletableDeferred<Unit>()
        val attempts = listOf(task.finished("ok"), task.finished("error", true)).map { event ->
            async(Dispatchers.Default) {
                start.await()
                if (store.complete(task, event)) event.result else null
            }
        }
        start.complete(Unit)
        val accepted = withTimeout(5_000) {
            waiting.awaitChange()
            yielding.awaitChange()
            attempts.awaitAll().filterNotNull().single()
        }
        assertEquals(TaskClaim.Ready(listOf(CollectedTask(task, accepted))), store.yield())
        assertEquals(TaskClaim.UnknownTask, store.wait(task.taskId))
    }

    @Test fun simultaneousWaitAndYieldCanCollectTheSameResultOnlyOnce() = runBlocking {
        val task = register("a")
        assertTrue(store.complete(task, task.finished("single")))
        val start = CompletableDeferred<Unit>()
        val claimants = List(8) { index ->
            async(Dispatchers.Default) {
                start.await()
                if (index % 2 == 0) store.wait(task.taskId) else store.yield()
            }
        }
        start.complete(Unit)
        val claims = withTimeout(5_000) { claimants.awaitAll() }
        assertEquals(listOf(task.collected("single")), claims.filterIsInstance<TaskClaim.Ready>().single().results)
        assertTrue(claims.all {
            it is TaskClaim.Ready || it == TaskClaim.NoPendingTasks || it == TaskClaim.UnknownTask
        })
        assertEquals(TaskClaim.NoPendingTasks, store.yield())
    }
}
