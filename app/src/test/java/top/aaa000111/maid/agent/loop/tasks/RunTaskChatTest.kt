package top.aaa000111.maid.agent.loop.tasks

import ai.koog.prompt.message.Message
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.loop.acceptance.ScriptedChatProvider
import top.aaa000111.maid.agent.loop.acceptance.TextFixture
import top.aaa000111.maid.agent.loop.acceptance.acceptanceTest
import top.aaa000111.maid.agent.loop.acceptance.answer
import top.aaa000111.maid.agent.loop.acceptance.readTextCall
import top.aaa000111.maid.agent.loop.acceptance.replies
import top.aaa000111.maid.agent.loop.acceptance.withChat
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.ToolCall
import top.aaa000111.maid.agent.loop.core.ToolEvent
import top.aaa000111.maid.agent.loop.core.ToolRequest
import top.aaa000111.maid.agent.loop.core.ToolResult
import top.aaa000111.maid.chat.UserInput
import top.aaa000111.maid.chat.currentChatSession

/** 测试专用接线。两个会话故意复用相同的 runId、roundId 和 callId。 */
class RunTaskChatTest {
    private class TextTask(sessionId: String) {
        private val round = AgentRound(1, 1)
        val store = RunTaskResultStore(sessionId, round.runId)
        private val request = ToolRequest(round, sessionId, ToolCall("read-1", "readFixtureText", "{}"))
        val handle = checkNotNull(store.register(request))
        val closed = CompletableDeferred<Unit>()

        fun result(text: String) = ToolEvent.Finished(round, ToolResult(handle.callId, text))
    }

    @Test fun stoppingOneChatDropsItsLateTextAndKeepsTheOtherChatWaiting() = acceptanceTest {
        val started = Channel<TextTask>(2)
        val fixture = TextFixture {
            val task = TextTask(checkNotNull(currentChatSession()).id)
            try {
                val waiting = task.store.yield() as TaskClaim.Pending
                started.send(task)
                waiting.awaitChange()
                (task.store.yield() as TaskClaim.Ready).results.single().result.text
            } finally {
                task.store.cancel()
                task.closed.complete(Unit)
            }
        }
        val provider = ScriptedChatProvider { messages ->
            if (messages.last() is Message.User) listOf(readTextCall()) else answer("已读取")
        }

        withChat(provider, fixture) {
            val a = ensureInitialSession("对话")
            assertTrue(submitInput(a, UserInput(text = "A")))
            val first = started.receive()
            val b = createNewSession("对话")
            assertTrue(submitInput(b, UserInput(text = "B")))
            val second = started.receive()
            assertEquals(a.id, first.handle.sessionId)
            assertEquals(b.id, second.handle.sessionId)

            stopSession(a.id)
            first.closed.await()
            val late = first.result("late-A")
            assertFalse(first.store.complete(first.handle, late))
            assertFalse(second.store.complete(first.handle, late))
            assertEquals(setOf(b.id), runningSessionIds.value)
            assertTrue(second.store.complete(second.handle, second.result("fresh-B")))
            awaitActiveTurn(b.id)

            assertTrue(a.replies().isEmpty())
            assertEquals(listOf("已读取"), b.replies())
            assertEquals(2, fixture.invocations.get())
            val results = provider.prompts.flatten().filterIsInstance<Message.Tool.Result>()
            assertEquals("read-1", results.single().id)
            assertTrue(results.single().content.contains("fresh-B"))
            assertTrue(provider.prompts.flatten().none { it.content.contains("late-A") })
        }
    }
}
