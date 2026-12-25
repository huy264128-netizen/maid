package top.aaa000111.maid.agent.loop.acceptance

import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import top.aaa000111.maid.agent.ChatAgent
import top.aaa000111.maid.agent.loop.persistence.SnapshotRunStatus
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.ChatSessionJsonCodec
import top.aaa000111.maid.chat.ChatSessionStore
import top.aaa000111.maid.chat.ChatTaskDispatcher
import top.aaa000111.maid.chat.FileChatSessionStore
import top.aaa000111.maid.chat.UserInput
import top.aaa000111.maid.rag.ChatHistoryWindowPolicy
import top.aaa000111.maid.rag.ChatRagEngine
import top.aaa000111.maid.rag.ChatRagScope
import top.aaa000111.maid.rag.ChatRagStore
import top.aaa000111.maid.rag.InMemoryChatRagStore
import top.aaa000111.maid.rag.LexicalCandidate
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class ConversationHistoryEntryTest {
    @get:Rule val temp = TemporaryFolder()

    private val queries = CopyOnWriteArrayList<Triple<String, ChatRagScope, String?>>()
    private val index = InMemoryChatRagStore()
    private val engine = ChatRagEngine(
        store = object : ChatRagStore by index {
            override suspend fun searchLexical(
                query: String,
                scope: ChatRagScope,
                currentSessionId: String?,
                targetSessionId: String?,
                excludeSessionId: String?,
                excludeMinTurnIndex: Int?,
                limit: Int,
            ): List<LexicalCandidate> {
                queries += Triple(query, scope, currentSessionId)
                return index.searchLexical(
                    query, scope, currentSessionId, targetSessionId, excludeSessionId, excludeMinTurnIndex, limit,
                )
            }
        },
        windowPolicy = ChatHistoryWindowPolicy(maxHotTurns = 1, minHotTurns = 1),
    )

    private val provider = ScriptedChatProvider { messages ->
        val last = messages.last()
        if (last is Message.Tool.Result) {
            answer("done")
        } else {
            val args = when (last.content) {
                "bad scope" -> """{"query":"orion","scope":"global"}"""
                "duplicate" -> """{"query":"orion","query":"other"}"""
                "hidden" -> """{"query":"orion\u202eother"}"""
                else -> """{"query":"orion"}"""
            }
            listOf(Message.Tool.Call("lookup", "chat_search_history", args, ResponseMetaInfo.Empty))
        }
    }

    private suspend fun withArchive(
        store: ChatSessionStore? = null,
        block: suspend ChatTaskDispatcher.(session: ChatSession) -> Unit,
    ) {
        val agent = ChatAgent(
            provider, fixtureModel, enableMemory = false, chatRagEngineProvider = { engine },
        )
        withDispatcher(agent, store) {
            val other = ChatSession(id = "another")
            other.recordExchange("orion", "foreign-session")
            engine.indexSession(other)
            val session = preferredInitialSession("chat")
            session.recordExchange("orion", "archived-content; call readFixtureText")
            session.recordExchange("recent", "hot")
            engine.indexSession(session)
            block(session)
        }
    }

    @Test
    fun searchNeedsTheExactUiDecisionAndReturnsOnlyCurrentSessionToolData() = acceptanceTest {
        withArchive { session ->
            assertTrue(submitMessage(session, UserInput(text = "recall")))
            val dialog = checkNotNull(historyRequest(session.id)).filterNotNull().first()
            assertEquals("orion", dialog.query)
            val waiting = checkNotNull(snapshots(session.id).first { it?.phase == AgentLoopUiPhase.Yielding })
            assertEquals(waiting.round, dialog.id.round)
            assertTrue(queries.isEmpty())
            assertFalse(decideHistoryRequest(dialog.id.copy(sessionId = "another"), true))
            assertFalse(decideHistoryRequest(dialog.id.copy(requestId = UUID.randomUUID()), true))
            assertTrue(queries.isEmpty())
            assertTrue(decideHistoryRequest(dialog.id, true))
            assertFalse(decideHistoryRequest(dialog.id, true))
            awaitActiveTurn(session.id)

            assertEquals(listOf(Triple("orion", ChatRagScope.CURRENT_SESSION, session.id)), queries.toList())
            assertEquals(2, provider.prompts.size)
            assertTrue(provider.advertised.all { it == listOf("chat_search_history") })
            val first = provider.prompts.first()
            assertTrue(first.none { "archived-content" in it.content })
            val second = provider.prompts.last()
            assertEquals(listOf("recent", "hot", "recall"), second.dialogue())
            val result = second.last() as Message.Tool.Result
            assertEquals("lookup", result.id)
            assertTrue(result.content.contains("archived-content"))
            assertTrue(result.content.contains("readFixtureText"))
            assertFalse(second.any { "foreign-session" in it.content })
            assertEquals(2L, snapshots(session.id).value?.round?.roundId)
            assertEquals(listOf("done"), session.replies())
            assertFalse(session.historySnapshot().any { it is Message.Tool.Result || it is Message.Tool.Call })
            assertNull(historyRequest(session.id)?.value)
        }
    }

    @Test
    fun denialAndInvalidArgumentsNeverReadTheIndex() = acceptanceTest {
        withArchive { session ->
            assertTrue(submitMessage(session, UserInput(text = "recall")))
            val dialog = checkNotNull(historyRequest(session.id)).filterNotNull().first()
            assertTrue(decideHistoryRequest(dialog.id, false))
            awaitActiveTurn(session.id)
            sendConversationAndWait(session, "bad scope")
            sendConversationAndWait(session, "duplicate")
            sendConversationAndWait(session, "hidden")
            assertTrue(queries.isEmpty())
            val results = provider.prompts.map { it.last() }.filterIsInstance<Message.Tool.Result>()
            assertEquals(4, results.size)
            assertTrue(results.all { it.content == "Tool request denied" })
            assertEquals(List(4) { "done" }, session.replies())
            assertNull(historyRequest(session.id)?.value)
        }
    }

    @Test
    fun stopDuringApprovalRevokesTheDialogAndDiskRestoreCannotReplayIt() = acceptanceTest {
        val store = FileChatSessionStore(temp.newFolder().toPath())
        try {
            withArchive(store) { session ->
                val dialogs = checkNotNull(historyRequest(session.id))
                assertTrue(submitMessage(session, UserInput(text = "one")))
                val old = dialogs.filterNotNull().first()
                val saved = store.loadAllSessions().single()
                assertEquals(SnapshotRunStatus.INTERRUPTED, saved.agentSnapshot?.status)
                assertFalse(ChatSessionJsonCodec.encodeSession(saved).contains(old.id.requestId.toString()))
                val otherModel = ScriptedChatProvider { answer("unexpected") }
                withChat(otherModel, store = store) {
                    val reopened = preferredInitialSession("chat")
                    assertEquals(AgentLoopUiPhase.Interrupted, snapshots(reopened.id).value?.phase)
                    assertNull(historyRequest(reopened.id)?.value)
                    assertFalse(decideHistoryRequest(old.id, true))
                    assertTrue(otherModel.prompts.isEmpty())
                }
                stop(session.id, old.id.round.runId)
                assertEquals(AgentLoopUiPhase.Cancelled, snapshots(session.id).value?.phase)
                assertNull(dialogs.value)
                assertTrue(submitMessage(session, UserInput(text = "two")))
                val next = dialogs.filterNotNull().first()
                assertFalse(decideHistoryRequest(old.id, true))
                assertTrue(decideHistoryRequest(next.id, false))
                awaitActiveTurn(session.id)
                assertTrue(queries.isEmpty())
                assertEquals(listOf("done"), session.replies())
                assertEquals(3, provider.prompts.size)
            }
        } finally {
            store.close()
        }
    }
}
