package top.aaa000111.maid.agent.loop.acceptance

import ai.koog.prompt.message.Message
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import top.aaa000111.maid.agent.loop.persistence.SnapshotRunStatus
import top.aaa000111.maid.agent.loop.persistence.restoreAgentSnapshot
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.agent.loop.presentation.restoredUiSnapshot
import top.aaa000111.maid.chat.ChatItem
import top.aaa000111.maid.chat.ChatSessionState
import top.aaa000111.maid.chat.FileChatSessionStore
import top.aaa000111.maid.chat.UserInput
import top.aaa000111.maid.chat.agentLoopStatus
import top.aaa000111.maid.provider.ChatGptResponsesPromptExecutor
import top.aaa000111.maid.provider.LlmProvider
import top.aaa000111.maid.provider.ModelReasoningEffort
import top.aaa000111.maid.provider.RoleModelSelection
import top.aaa000111.maid.provider.withReasoning
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

class ChatRecoveryAcceptanceTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun visibleSummaryIsScopedToWaitingModelAndOnlyTheFinalTextIsSaved() = acceptanceTest {
        val store = FileChatSessionStore(temporaryFolder.newFolder().toPath())
        val channel = ByteChannel(autoFlush = true)
        val client = HttpClient(MockEngine {
            respond(channel, headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()))
        })
        try {
            val executor = ChatGptResponsesPromptExecutor(
                accessTokenProvider = { "mock-only" },
                onSessionInvalidated = { throw AssertionError("Unexpected account operation") },
                httpClient = client,
                responsesUrl = "https://fixture.invalid/responses",
            )
            val selection = RoleModelSelection(LlmProvider.CHATGPT, FIXTURE_MODEL, reasoningEffort = ModelReasoningEffort.HIGH)
            withChat(selection.withReasoning(executor), store = store, provider = LlmProvider.CHATGPT) {
                val session = ensureInitialSession("chat")
                val observed = snapshots(session.id)
                assertTrue(submitMessage(session, UserInput(text = "question")))
                suspend fun send(json: String) = channel.writeString("data: $json\n\n")
                send("""{"type":"response.reasoning_text.delta","delta":"opaque"}""")
                send("""{"type":"response.reasoning_summary_text.delta","delta":"public summary"}""")
                val waiting = checkNotNull(observed.first { it?.summary == "public summary" })
                assertEquals(AgentLoopUiPhase.WaitingModel, waiting.phase)
                assertTrue(waiting.preview.isEmpty())
                val inFlight = store.loadAllSessions().single()
                assertEquals("high", inFlight.agentSnapshot?.model?.reasoningEffort)
                assertFalse(inFlight.toString().contains("public summary"))
                assertFalse(inFlight.toString().contains("opaque"))
                send("""{"type":"response.output_text.delta","delta":"answer"}""")
                val streaming = checkNotNull(observed.first { it?.preview == "answer" })
                assertEquals(waiting.round, streaming.round)
                assertTrue(streaming.summary.isEmpty())
                send("""{"type":"response.completed","response":{"status":"completed"}}""")
                // The first terminal is sufficient even while the transport is still open.
                awaitActiveTurn(session.id)
                assertEquals(AgentLoopUiPhase.Completed, observed.value?.phase)
                assertTrue(checkNotNull(observed.value).summary.isEmpty())
                val saved = store.loadAllSessions().single()
                assertEquals(listOf("question", "answer"), saved.history.dialogue())
                assertFalse(saved.toString().contains("public summary"))
                assertFalse(saved.toString().contains("opaque"))
            }
        } finally {
            channel.cancel(null)
            client.close()
            store.close()
        }
    }

    @Test
    fun failedStreamCannotCommitPreviewAndNextStreamCommitsOnlyOnce() = acceptanceTest {
        val failed = """
            data: {"type":"response.output_text.delta","delta":"partial"}

            data: {"type":"response.failed","response":{"error":{"code":"fixture_error","message":"interrupted"}}}

        """.trimIndent()
        val completed = """
            data: {"type":"response.output_text.delta","delta":"已"}

            data: {"type":"response.output_text.delta","delta":"完成"}

            data: {"type":"response.completed","response":{"output":[{"type":"message","content":[{"type":"output_text","text":"已完成"}]}]}}

            data: [DONE]

        """.trimIndent()
        val requests = CopyOnWriteArrayList<JsonObject>()
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    requests.add(Json.parseToJsonElement((request.body as TextContent).text).jsonObject)
                    respond(
                        content = if (requests.size == 1) failed else completed,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
                    )
                }
            }
        }
        try {
            val executor = ChatGptResponsesPromptExecutor(
                httpClient = client,
                responsesUrl = "https://fixture.invalid/responses",
                accessTokenProvider = { "fixture-only" },
                onSessionInvalidated = { error("No accounts in this test") },
            )
            val selection = RoleModelSelection(
                provider = LlmProvider.CHATGPT,
                modelId = FIXTURE_MODEL,
                reasoningEffort = ModelReasoningEffort.HIGH,
            )
            withChat(selection.withReasoning(executor), provider = LlmProvider.CHATGPT) {
                val session = ensureInitialSession("对话")
                sendConversationAndWait(session, "失败的流")
                assertEquals(AgentLoopUiPhase.Failed, snapshots(session.id).value?.phase)
                assertTrue(session.replies().isEmpty())
                assertTrue(session.historySnapshot().isEmpty())
                assertTrue(session.items.filterIsInstance<ChatItem.SystemNoticeItem>().any { it.isError })
                sendConversationAndWait(session, "重新提问")
                assertEquals(AgentLoopUiPhase.Completed, snapshots(session.id).value?.phase)
                assertEquals(2, requests.size)
                for (request in requests) {
                    assertEquals(JsonPrimitive(FIXTURE_MODEL), request["model"])
                    assertEquals(JsonPrimitive("high"), request["reasoning"]?.jsonObject?.get("effort"))
                }
                assertFalse(requests.last().getValue("input").toString().contains("partial"))
                assertEquals(listOf("已完成"), session.replies())
                val reply = session.items.filterIsInstance<ChatItem.AssistantMessage>().single()
                assertEquals(LlmProvider.CHATGPT, reply.provider)
                assertFalse(reply.isStreaming)
                assertEquals(listOf("重新提问", "已完成"), session.historySnapshot().dialogue())
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun openingDiskSnapshotTakenDuringToolDoesNotReplayOrResumeIt() = acceptanceTest {
        val path = temporaryFolder.newFolder().toPath()
        val store = FileChatSessionStore(path)
        val reading = CompletableDeferred<Unit>()
        val finishRead = CompletableDeferred<Unit>()
        val fixture = TextFixture {
            reading.complete(Unit)
            finishRead.await()
            "live-result"
        }
        val original = ScriptedChatProvider { messages ->
            when {
                messages.last() is Message.Tool.Result -> answer("live-reply")
                messages.last().content == "read" -> listOf(readTextCall())
                else -> answer("prior-reply")
            }
        }
        try {
            withChat(original, fixture, store) {
                val session = preferredInitialSession("对话")
                sendAndWait(session, "prior")
                assertTrue(submitInput(session, UserInput(text = "read")))
                reading.await()
                assertFalse(session.items.filterIsInstance<ChatItem.ToolStatusItem>().single().isCompleted)
                assertEquals(AgentLoopUiPhase.WaitingTools, uiAt(session).agentLoopStatus(null).phase)
                // 固定工具运行时的磁盘副本，再允许原协程正常结束。恢复时绝不复用原调度器。
                store.close()
                finishRead.complete(Unit)
                awaitActiveTurn(session.id)
                assertEquals(listOf("prior-reply", "live-reply"), session.replies())
            }
        } finally {
            finishRead.complete(Unit)
            store.close()
        }

        val reopened = FileChatSessionStore(path)
        val restored = ScriptedChatProvider { answer("new-reply") }
        try {
            withChat(restored, fixture, reopened) {
                val session = preferredInitialSession("对话")
                assertFalse(isAnyGenerating())
                assertEquals(ChatSessionState.Idle, session.snapshot().sessionState)
                assertTrue(session.snapshot().activeToolCalls.isEmpty())
                assertTrue(restored.prompts.isEmpty())
                val disk = reopened.loadAllSessions().single()
                val projection = checkNotNull(disk.restoreAgentSnapshot(session.id))
                assertEquals(SnapshotRunStatus.INTERRUPTED, projection.status)
                assertTrue(projection.tasks.isEmpty())
                assertEquals(listOf("prior", "prior-reply", "read"), projection.messages.map { it.text })
                val status = uiAt(session).agentLoopStatus(null)
                assertEquals(projection.restoredUiSnapshot(), status)
                assertEquals(AgentLoopUiPhase.Interrupted, status.phase)
                assertFalse(status.canStop)
                val inputs = session.items.filterIsInstance<ChatItem.UserMessage>()
                assertEquals(listOf("prior", "read"), inputs.map { it.content })
                assertEquals(listOf("prior-reply"), session.replies())
                assertEquals(1, fixture.invocations.get())

                sendAndWait(session, "new")
                assertEquals(listOf("prior", "prior-reply", "new"), restored.prompts.single().dialogue())
                assertEquals(listOf("prior-reply", "new-reply"), session.replies())
                assertEquals(1, fixture.invocations.get())
            }
        } finally {
            reopened.close()
        }
    }

    @Test
    fun legacySessionOpensWithoutLoopMetadataOrLiveStream() = acceptanceTest {
        val path = temporaryFolder.newFolder().toPath()
        val sessions = Files.createDirectories(path.resolve("sessions"))
        Files.writeString(
            sessions.resolve("legacy.json"),
            """
                {"version":2,"id":"legacy","title":"旧对话","createdAtMillis":10,"updatedAtMillis":20,
                 "items":[{"type":"user","id":"u","content":"旧问题"},
                          {"type":"assistant","id":"a","markdown":"部分文字","isStreaming":true}],
                 "history":[]}
            """.trimIndent(),
        )
        val store = FileChatSessionStore(path)
        val provider = ScriptedChatProvider { answer("新回复") }
        try {
            withChat(provider, store = store) {
                val session = preferredInitialSession("对话")
                assertEquals("legacy", session.id)
                assertEquals(listOf("u", "a"), session.items.map { it.id })
                assertFalse(session.items.filterIsInstance<ChatItem.AssistantMessage>().single().isStreaming)
                assertTrue(provider.prompts.isEmpty())
                sendConversationAndWait(session, "新问题")
                assertEquals(listOf("新问题"), provider.prompts.single().dialogue())
                assertEquals(listOf("部分文字", "新回复"), session.replies())
            }
        } finally {
            store.close()
        }
    }
}
