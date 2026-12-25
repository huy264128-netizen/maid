package top.aaa000111.maid.agent.loop.guard

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.ModelRequest
import top.aaa000111.maid.agent.loop.core.ToolCall
import top.aaa000111.maid.agent.loop.core.ToolEvent
import top.aaa000111.maid.agent.loop.core.ToolRequest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class ApprovalQueueTest {
    private val round = AgentRound(1, 1)

    private fun req(callId: String, sessionId: String = "s1", kind: ApprovalKind = ApprovalKind.Shell) =
        ApprovalRequest(
            sessionId = sessionId,
            round = round,
            callId = callId,
            kind = kind,
            toolName = "tool_$callId",
            title = "Approve $callId",
            details = "details",
        )

    @Test
    fun fifoOrderOnlyAllowsHeadDecisionAndAdvancesQueue() = runBlocking {
        withTimeout(5_000) {
            val queue = ApprovalQueue()
            val firstReq = req("c1")
            val secondReq = req("c2")

            val first = async { queue.enqueueAndAwait(firstReq) }
            queue.pendingRequest.first { it?.id == firstReq.id }
            val second = async { queue.enqueueAndAwait(secondReq) }
            queue.pendingCount.first { it == 2 }

            // Non-head cannot be decided
            assertFalse(queue.respond(secondReq.id, approved = true))
            assertEquals(firstReq.id, queue.pendingRequest.value?.id)

            // Decide head -> advances to second
            assertTrue(queue.respond(firstReq.id, approved = true))
            assertTrue(first.await())
            assertEquals(secondReq.id, queue.pendingRequest.value?.id)

            // Deny second
            assertTrue(queue.respond(secondReq.id, approved = false))
            assertFalse(second.await())
            assertNull(queue.pendingRequest.value)
            assertEquals(0, queue.pendingCount.value)
        }
    }

    @Test
    fun policySupportsAllowDenyAskAndFailsClosedOnException() = runBlocking {
        val queue = ApprovalQueue()
        queue.setPolicy { ApprovalDecision.Allow }
        assertTrue(queue.enqueueAndAwait(req("a")))

        queue.setPolicy { ApprovalDecision.Deny }
        assertFalse(queue.enqueueAndAwait(req("b")))

        queue.setPolicy { error("policy crash") }
        assertFalse(queue.enqueueAndAwait(req("c")))
        assertNull(queue.pendingRequest.value)
    }

    @Test
    fun revalidationRejectsInvalidRequestAndCancelRemovesQueuedEntry() = runBlocking {
        withTimeout(5_000) {
            val queue = ApprovalQueue()
            val stillValid = AtomicBoolean(true)
            val r1 = req("c1")
            val r2 = req("c2")

            val d1 = async { queue.enqueueAndAwait(r1, valid = { stillValid.get() }) }
            queue.pendingRequest.first { it?.id == r1.id }
            val d2 = async { queue.enqueueAndAwait(r2) }
            queue.pendingCount.first { it == 2 }

            // Cancel non-head r2 directly
            assertTrue(queue.cancel(r2.id))
            assertFalse(d2.await())
            assertEquals(1, queue.pendingCount.value)

            // Invalidate r1 before approving -> pruned as invalid, respond returns false and await returns false
            stillValid.set(false)
            assertFalse(queue.respond(r1.id, approved = true))
            assertFalse(d1.await())
        }
    }

    @Test
    fun timeoutAndCancelAllFailClosed() = runBlocking {
        withTimeout(5_000) {
            val clock = TestTimeSource()
            val queue = ApprovalQueue(defaultTimeout = 50.milliseconds, timeSource = clock)
            assertFalse(queue.enqueueAndAwait(req("t1")))
            assertNull(queue.pendingRequest.value)

            val longQueue = ApprovalQueue(defaultTimeout = 30.seconds)
            val d1 = async { longQueue.enqueueAndAwait(req("x1", sessionId = "s1")) }
            val d2 = async { longQueue.enqueueAndAwait(req("x2", sessionId = "s2")) }
            longQueue.pendingCount.first { it == 2 }
            assertEquals(1, longQueue.cancelForSession("s2"))
            assertFalse(d2.await())
            longQueue.cancelAll()
            assertFalse(d1.await())
            assertEquals(0, longQueue.pendingCount.value)
        }
    }

    @Test
    fun integratesCleanlyWithGuardedToolExecutor() = runBlocking {
        withTimeout(5_000) {
            val queue = ApprovalQueue()
            val guard = GuardedToolExecutor("s1", approval = queue.asUserToolApproval(ApprovalKind.History))
            val decl = ChatToolDeclaration("chat_lookup", required = setOf("q")) { "hit:${it.getValue("q")}" }
            val modelReq = ModelRequest(round, AgentInput("s1", "hi"))
            guard.advertise(modelReq, listOf(decl))

            val exec = async {
                guard.execute(ToolRequest(round, "s1", ToolCall("c1", "chat_lookup", """{"q":"abc"}"""))).last()
            }
            val pending = queue.pendingRequest.first { it != null }!!
            assertEquals("chat_lookup", pending.toolName)
            assertEquals(ApprovalKind.History, pending.kind)
            assertTrue(queue.respond(pending.id, approved = true))

            val finished = exec.await() as ToolEvent.Finished
            assertFalse(finished.result.isError)
            assertEquals("hit:abc", finished.result.text)
        }
    }
}
