package top.aaa000111.maid.agent.loop.acceptance

import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Attachment
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import top.aaa000111.maid.agent.ChatAgent
import top.aaa000111.maid.agent.loop.persistence.SnapshotRunStatus
import top.aaa000111.maid.agent.loop.persistence.restoreAgentSnapshot
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.chat.ChatItem
import top.aaa000111.maid.chat.ChatModelAvailability
import top.aaa000111.maid.chat.ChatSessionJsonCodec
import top.aaa000111.maid.chat.ChatTaskDispatcher
import top.aaa000111.maid.chat.Question
import top.aaa000111.maid.chat.FileChatSessionStore
import top.aaa000111.maid.chat.UserInput
import top.aaa000111.maid.memory.LyraMemoryRuntime
import top.aaa000111.maid.memory.MemoryAccess
import top.aaa000111.maid.provider.LlmProvider
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** Goes through the application dispatcher, ChatSession, ChatAgentManager, ChatAgent and real store. */
class ConversationEntryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun interruptedSaveDoesNotContainPreviewAndReopeningNeverRestartsTheRun() = acceptanceTest {
        val root = temp.newFolder().toPath()
        val store = FileChatSessionStore(root)
        val finish = CompletableDeferred<Unit>()
        val model = ScriptedChatProvider(stream = {
            flow {
                emit(StreamFrame.Append("ephemeral"))
                finish.await()
                emit(StreamFrame.Append(" final"))
                emit(StreamFrame.End("stop", ResponseMetaInfo.Empty))
            }
        })
        try {
            withChat(model, store = store) {
                val session = preferredInitialSession("chat")
                val observed = snapshots(session.id)
                assertTrue(submitMessage(session, UserInput(text = "message")))
                val preview = checkNotNull(observed.first { it?.preview == "ephemeral" })
                assertEquals(AgentLoopUiPhase.Streaming, preview.phase)
                assertTrue(session.historySnapshot().isEmpty())
                assertTrue(session.replies().isEmpty())
                val saved = store.loadAllSessions().single()
                assertEquals(SnapshotRunStatus.INTERRUPTED, saved.agentSnapshot?.status)
                val projected = checkNotNull(saved.restoreAgentSnapshot(session.id))
                assertEquals(SnapshotRunStatus.INTERRUPTED, projected.status)
                assertEquals(listOf("message"), projected.messages.map { it.text })
                assertEquals(FIXTURE_MODEL, saved.agentSnapshot?.model?.modelId)
                assertEquals(LlmProvider.OPENAI.id, saved.agentSnapshot?.model?.providerId)
                val file = root.resolve("sessions/${session.id}.json")
                val raw = Files.readString(file)
                assertFalse(raw.contains("ephemeral"))
                assertTrue(raw.contains("agentSnapshot"))
                val freshModel = ScriptedChatProvider { answer("never") }
                withChat(freshModel, store = store) {
                    val restored = preferredInitialSession("chat")
                    assertEquals(session.id, restored.id)
                    assertEquals(AgentLoopUiPhase.Interrupted, snapshots(restored.id).value?.phase)
                    assertFalse(isAnyGenerating())
                    assertTrue(freshModel.prompts.isEmpty())
                    assertTrue(restored.replies().isEmpty())
                }
                finish.complete(Unit)
                awaitActiveTurn(session.id)
                val done = store.loadAllSessions().single()
                assertEquals(SnapshotRunStatus.IDLE, done.agentSnapshot?.status)
                val final = checkNotNull(done.restoreAgentSnapshot(session.id))
                assertEquals(listOf("message", "ephemeral final"), final.messages.map { it.text })
                assertEquals(FIXTURE_MODEL, final.model?.modelId)
                assertEquals(listOf("message", "ephemeral final"), done.history.dialogue())
                assertEquals(1, done.items.filterIsInstance<ChatItem.AssistantMessage>().size)
                assertEquals(AgentLoopUiPhase.Completed, observed.value?.phase)

                // Malformed or misbound metadata cannot hide a complete original conversation.
                val json = Json.parseToJsonElement(Files.readString(file)).jsonObject
                for (bad in listOf(JsonPrimitive("bad"), JsonObject(json.getValue("agentSnapshot").jsonObject +
                    ("sessionId" to JsonPrimitive("other"))))) {
                    val damaged = JsonObject(json + ("agentSnapshot" to bad))
                    val decoded = checkNotNull(ChatSessionJsonCodec.decodeSession(damaged.toString()))
                    assertNull(decoded.agentSnapshot)
                    assertEquals(done.items, decoded.items)
                    assertEquals(done.history.dialogue(), decoded.history.dialogue())
                }
            }
        } finally {
            finish.complete(Unit)
            store.close()
        }
    }

    @Test
    fun expiredQuestionCannotTurnAnAnswerIntoANewTask() = acceptanceTest {
        val queue = ArrayDeque<Runnable>()
        val worker = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queue.addLast(block)
            }
        }
        val provider = ScriptedChatProvider { answer("unexpected") }
        val dispatcher = ChatTaskDispatcher(
            chatAgent = ChatAgent(provider, fixtureModel, enableMemory = false),
            workerDispatcher = worker,
            ownsWorkerDispatcher = false,
            availabilityChecker = { ChatModelAvailability.Ready },
        )
        try {
            val session = dispatcher.ensureInitialSession("chat")
            val answers = mutableListOf<String>()
            val question = Question("question", onInputAnswer = { answers.add(it.text) })
            session.askQuestion(question, displayInGui = false)
            assertTrue(dispatcher.submitMessage(session, UserInput(text = "expired")))
            session.clearPendingQuestions()
            while (queue.isNotEmpty()) queue.removeFirst().run()
            assertTrue(answers.isEmpty())
            assertTrue(provider.prompts.isEmpty())
            session.askQuestion(question, displayInGui = false)
            assertTrue(dispatcher.submitMessage(session, UserInput(text = "valid")))
            while (queue.isNotEmpty()) queue.removeFirst().run()
            assertEquals(listOf("valid"), answers)
            assertTrue(provider.prompts.isEmpty())
        } finally {
            dispatcher.shutdown()
        }
    }

    @Test
    fun staleAvailabilityFailureCannotWriteIntoTheReplacement() = acceptanceTest {
        val provider = ScriptedChatProvider { answer("fresh") }
        val firstCheck = CompletableDeferred<Job>()
        val release = CompletableDeferred<Unit>()
        val count = AtomicInteger()
        val dispatcher = ChatTaskDispatcher(
            chatAgent = ChatAgent(provider, fixtureModel, enableMemory = false),
            availabilityChecker = {
                if (count.incrementAndGet() == 1) {
                    firstCheck.complete(currentCoroutineContext().job)
                    withContext(NonCancellable) { release.await() }
                    ChatModelAvailability.Unavailable("stale")
                } else ChatModelAvailability.Ready
            },
        )
        try {
            val session = dispatcher.ensureInitialSession("chat")
            assertTrue(dispatcher.submitMessage(session, UserInput(text = "old")))
            val old = firstCheck.await()
            val beforeProvider = checkNotNull(dispatcher.snapshots(session.id).value)
            assertEquals(AgentLoopUiPhase.WaitingModel, beforeProvider.phase)
            val run = checkNotNull(beforeProvider.round).runId
            dispatcher.stop(session.id, run + 1)
            assertTrue(dispatcher.isSessionGenerating(session.id))
            dispatcher.stop(session.id, run)
            dispatcher.sendConversationAndWait(session, "new")
            assertTrue(run != dispatcher.snapshots(session.id).value?.round?.runId)
            release.complete(Unit)
            old.join()
            assertEquals(listOf("new", "fresh"), session.historySnapshot().dialogue())
            assertEquals(2, session.items.size)
            assertEquals(AgentLoopUiPhase.Completed, dispatcher.snapshots(session.id).value?.phase)
            assertEquals(1, provider.prompts.size)
        } finally {
            release.complete(Unit)
            dispatcher.shutdown()
        }
    }

    @Test
    fun cancellationAndUnterminatedStreamsDoNotCommitOrRetry() = acceptanceTest {
        val provider = ScriptedChatProvider(stream = { prompt ->
            flow {
                emit(StreamFrame.Append("temporary"))
                when (prompt.last().content) {
                    "cancel" -> emit(StreamFrame.End("cancelled", ResponseMetaInfo.Empty))
                    "eof" -> Unit
                    "truncated" -> emit(StreamFrame.End("length", ResponseMetaInfo.Empty))
                    "error" -> error("secret transport fixture")
                    else -> emit(StreamFrame.End("stop", ResponseMetaInfo.Empty))
                }
            }
        })
        withChat(provider) {
            val session = ensureInitialSession("chat")
            sendConversationAndWait(session, "cancel")
            assertEquals(AgentLoopUiPhase.Cancelled, snapshots(session.id).value?.phase)
            assertTrue(session.items.none { it is ChatItem.SystemNoticeItem })
            for (request in listOf("eof", "truncated", "error")) {
                sendConversationAndWait(session, request)
                assertEquals(AgentLoopUiPhase.Failed, snapshots(session.id).value?.phase)
                assertTrue(session.historySnapshot().isEmpty())
                assertTrue(session.replies().isEmpty())
                assertFalse(session.items.toString().contains("secret transport fixture"))
            }
            sendConversationAndWait(session, "recovery")
            assertEquals(listOf("recovery"), provider.prompts.last().dialogue())
            assertEquals(5, provider.prompts.size)
            assertEquals(listOf("temporary"), session.replies())
        }
    }

    @Test
    fun unifiedMainAgentExecutesMountedToolsAndNeverAdvertisesPlanner() = acceptanceTest {
        val fixture = TextFixture { "synthetic" }
        val model = ScriptedChatProvider { messages ->
            if (messages.last() is Message.Tool.Result) answer("tool result") else listOf(readTextCall())
        }
        withChat(model, fixture) {
            val session = ensureInitialSession("chat")
            sendConversationAndWait(session, "readFixtureText")
            assertEquals(1, fixture.invocations.get())
            assertEquals(AgentLoopUiPhase.Completed, snapshots(session.id).value?.phase)
            assertTrue("readFixtureText" in model.advertised.first())
            assertFalse("planAndExecuteTask" in model.advertised.first())
            assertTrue(model.prompts.first().none { it.content.contains("planAndExecuteTask") })
            assertEquals(listOf("tool result"), session.replies())
        }
    }

    @Test
    fun modelBudgetIsAppliedWithoutRewritingTheSavedConversation() = acceptanceTest {
        val model = ScriptedChatProvider { answer("answer") }
        val small = LLModel(
            provider = LLMProvider.OpenAI,
            id = FIXTURE_MODEL,
            capabilities = listOf(LLMCapability.Completion),
            contextLength = 4096L,
        )
        withDispatcher(
            ChatAgent(
                promptExecutor = model,
                model = small,
                systemPrompt = "Fixture system prompt",
                enableMemory = false,
                enableSubagents = false,
                personaProvider = { "Fixture persona" },
            ),
        ) {
            val session = ensureInitialSession("chat")
            val huge = "older ".repeat(9_000)
            session.recordExchange(huge, "old")
            session.recordExchange("recent", "reply")
            sendConversationAndWait(session, "new")
            assertEquals(listOf("recent", "reply", "new"), model.prompts.single().dialogue())
            assertTrue(model.prompts.single().first().content.contains("Fixture persona"))
            assertEquals(listOf(huge, "old", "recent", "reply", "new", "answer"), session.historySnapshot().dialogue())
            sendConversationAndWait(session, "oversized ".repeat(12_000))
            assertEquals(AgentLoopUiPhase.Failed, snapshots(session.id).value?.phase)
            assertEquals(1, model.prompts.size)
            assertEquals(6, session.historySize)
        }
    }

    @Test
    fun onlyCurrentAttachmentsAndTheConfiguredDirectImageReachTheModel() = acceptanceTest {
        val model = ScriptedChatProvider { answer("answer") }
        val image = Attachment.Image(AttachmentContent.Binary.Base64("AQID"), "png", "image/png")
        val resolved = mutableListOf<String>()
        val agent = ChatAgent(
            model, fixtureModel, enableMemory = false, directImageInputProvider = { true },
            imageAttachmentResolver = { resolved += it; image },
        )
        withDispatcher(agent) {
            val session = ensureInitialSession("chat")
            session.appendUserItem("old", fileUris = listOf("fixture://older/previous.txt"))
            val input = UserInput(
                text = "look", imageUris = listOf("fixture://image/attached.png"),
                fileUris = listOf("fixture://text/current.txt"),
            )
            assertTrue(submitMessage(session, input))
            awaitActiveTurn(session.id)
            val user = model.prompts.single().last() as Message.User
            assertEquals(listOf(image), user.attachments)
            assertEquals(1, resolved.size)
            assertTrue(user.content.contains("current.txt"))
            assertEquals(3, session.attachments.size)
            assertEquals(listOf(image), (session.historySnapshot().first() as Message.User).attachments)
        }
    }

    @Test
    fun enabledMemoryLoadsMemoryToolsAndInjectsSavedMemoryInNewSession() = acceptanceTest {
        val runtime = LyraMemoryRuntime.create(
            rootDir = temp.newFolder("maid_memory"),
        ).apply {
            setPolicy(recording = true, useMemory = true, dreaming = false)
        }
        try {
            var calls = 0
            val model = ScriptedChatProvider { _ ->
                calls += 1
                if (calls == 1) {
                    listOf(
                        Message.Tool.Call(
                            id = "mem-1",
                            tool = "memory_remember",
                            content = """{"title":"Short replies","content":"likes short replies","kind":"preference","scope":"global"}""",
                            metaInfo = ResponseMetaInfo.Empty,
                        ),
                    )
                } else {
                    answer("answer")
                }
            }
            val agent = ChatAgent(
                promptExecutor = model,
                model = fixtureModel,
                memoryRuntimeProvider = { runtime },
                crossChatMemoryEnabledProvider = { true },
                enableSubagents = false,
            )
            withDispatcher(agent) {
                val session = ensureInitialSession("chat")
                sendConversationAndWait(session, "question")
                assertTrue("memory_remember" in model.advertised.first())
                assertTrue("memory_search" in model.advertised.first())
                assertEquals(listOf("answer"), session.replies())
                val notes = runtime.listPendingNotes(MemoryAccess(agentId = ChatAgent.AGENT_NAME, workspace = session.id))
                assertTrue(notes.any { it.title == "Short replies" })

                sendConversationAndWait(createNewSession("chat"), "question")
                assertTrue(model.prompts.last().any { it.content.contains("Short replies") })
            }
        } finally {
            runtime.close()
        }
    }
}
