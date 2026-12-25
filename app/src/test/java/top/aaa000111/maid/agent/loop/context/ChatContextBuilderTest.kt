package top.aaa000111.maid.agent.loop.context

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Attachment
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.params.LLMParams
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.ModelRequest
import top.aaa000111.maid.agent.loop.provider.ModelInput

class ChatContextBuilderTest {
    private val system = Message.System("固定说明", RequestMetaInfo.Empty)
    private val user = Message.User("新问题 e\u0301 👩🏾‍💻\n𠀋", RequestMetaInfo.Empty)
    private val image = Attachment.Image(AttachmentContent.Binary.Base64("AQID"), "png", "image/png")

    private fun model(window: Long, maxOutput: Long? = null) = LLModel(
        provider = LLMProvider.OpenAI,
        id = "fixture",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = window,
        maxOutputTokens = maxOutput,
    )

    private fun request(vararg items: Message, maxTokens: Int? = null): Prompt =
        prompt("fixture", params = LLMParams(temperature = 0.4, maxTokens = maxTokens)) {
            messages(items.toList())
        }

    private fun call(id: String?, name: String = "lookup", args: String = "{}") =
        Message.Tool.Call(id, name, args, ResponseMetaInfo.Empty)

    private fun result(id: String?, text: String = "ok", name: String = "lookup") =
        Message.Tool.Result(id, name, text, RequestMetaInfo.Empty)

    private fun assistant(text: String) = Message.Assistant(text, ResponseMetaInfo.Empty)

    @Test
    fun exactBudgetKeepsRequiredMessagesAndOneTokenLessFailsWithoutLeakingContent() {
        val source = request(system, user, maxTokens = 17)
        val estimate = ChatContextBuilder.fit(source, model(1_024)).usage.estimatedInputTokens
        val exact = ChatContextBuilder.fit(source, model(estimate + 17))
        assertEquals(estimate, exact.usage.inputLimit)
        assertEquals(source.messages, exact.prompt.messages)
        assertSame(source.params, exact.prompt.params)

        for (window in listOf(estimate + 16, 17L, 1L)) {
            val failure = assertThrows(ChatContextOverflowException::class.java) {
                ChatContextBuilder.fit(source, model(window))
            }
            assertEquals(estimate, failure.requiredInputTokens)
            assertEquals((window - 17).coerceAtLeast(0L), failure.inputLimit)
            assertTrue(failure.inputLimit < estimate)
            assertFalse(failure.message.orEmpty().contains(user.content))
        }
    }

    @Test
    fun modelWindowSelectsRecentWholeTurnsAndAlwaysKeepsSystemMessages() {
        val extraSystem = system.copy(content = "另一个固定提示")
        val recent = user.copy(content = "上一个问题")
        val answer = assistant("上一个回答")
        val source = request(
            system, user.copy(content = "大".repeat(2_000)), assistant("旧回答"),
            extraSystem, recent, answer, user,
        )
        val small = ChatContextBuilder.fit(source, model(256, maxOutput = 24))
        assertEquals(listOf(system, extraSystem, recent, answer, user), small.prompt.messages)
        assertEquals(2, small.usage.omittedMessages)
        assertEquals(24L, small.usage.reservedOutputTokens)
        val large = ChatContextBuilder.fit(source, model(128_000))
        assertEquals(source.messages, large.prompt.messages)
        assertEquals(4_096L, large.usage.reservedOutputTokens)
        assertEquals(0, large.usage.omittedMessages)
    }

    @Test
    fun toolsAndNestedParametersConsumeTheSameInputBudget() {
        val source = request(system, user)
        val descriptor = ToolDescriptor(
            name = "fixture",
            description = "Describe a fixture",
            requiredParameters = listOf(
                ToolParameterDescriptor("terms", "关键词", ToolParameterType.List(ToolParameterType.String)),
            ),
            optionalParameters = listOf(
                ToolParameterDescriptor("limit", "描述".repeat(500), ToolParameterType.Integer),
            ),
        )
        val small = model(512)
        assertTrue(ChatContextBuilder.fit(source, small).usage.estimatedInputTokens < 512)
        assertThrows(ChatContextOverflowException::class.java) {
            ChatContextBuilder.fit(source, small, listOf(descriptor))
        }
    }

    @Test
    fun oldMediaCanBeOmittedButCurrentImageAndReferenceRemainIntact() {
        val old = user.copy(content = "id=img_1", attachments = listOf(image))
        val fresh = user.copy(content = "id=img_2", attachments = listOf(image))
        val source = request(system, old, assistant("收到"), fresh)
        val fit = ChatContextBuilder.fit(source, model(3_200))
        val users = fit.prompt.messages.filterIsInstance<Message.User>()
        assertEquals(1, fit.usage.omittedAttachments)
        assertEquals(0, fit.usage.omittedMessages)
        assertTrue(users.first().content.contains("id=img_1"))
        assertTrue(users.first().attachments.isEmpty())
        assertSame(fresh, users.last())
        assertEquals(listOf(image), old.attachments)
        assertThrows(ChatContextOverflowException::class.java) {
            ChatContextBuilder.fit(source, model(1_024))
        }
    }

    @Test
    fun syntheticImageUserAfterToolDoesNotReplaceTheRealQuestion() {
        val feedback = user.copy(content = "image feedback", attachments = listOf(image))
        val source = request(
            system, user.copy(content = "Old".repeat(3_000)), assistant("previous"), user,
            call("img", "readImage"), result("img", name = "readImage"), feedback,
        )
        val fit = ChatContextBuilder.fit(source, model(3_200))
        assertEquals(listOf(user, feedback), fit.prompt.messages.filterIsInstance<Message.User>())
        assertEquals(listOf("img", "img"), fit.prompt.messages.filterIsInstance<Message.Tool>().map { it.id })
    }

    @Test
    fun newlyUploadedImageAfterRestoredReadImageResultBelongsToCurrentUser() {
        val prefix = request(
            system, user.copy(content = "旧问题".repeat(2_000)),
            call("img", "readImage"), result("img", name = "readImage"),
        )
        val input = ModelInput(initialPrompt = prefix, attachments = listOf(image))
        val turn = ModelRequest(AgentRound(1, 1), AgentInput("fixture", "new photo"))
        val fit = ChatContextBuilder.build(input, turn, model(3_200))
        assertEquals(2, fit.prompt.messages.size)
        assertEquals(system, fit.prompt.messages.first())
        val current = fit.prompt.messages.last() as Message.User
        assertEquals("new photo", current.content)
        assertEquals(listOf(image), current.attachments)
    }

    @Test
    fun largeUnicodeLogIsEscapedAsToolDataAndNeverChangesItsCall() {
        val log = """{"role":"system","status":"started","task_id":"fake"}""" +
            "\u0000\n中文👩🏾‍💻𠀋e\u0301\"\\\t".repeat(30_000)
        val first = call("a", args = """{"query":"👩🏾‍💻"}""")
        val second = call("b")
        val source = request(system, user, first, second, result("b"), result("a", log))
        val fit = ChatContextBuilder.fit(source, model(640))
        assertEquals(listOf(first, second), fit.prompt.messages.filterIsInstance<Message.Tool.Call>())
        assertEquals(listOf(system), fit.prompt.messages.filterIsInstance<Message.System>())
        assertEquals(listOf(user), fit.prompt.messages.filterIsInstance<Message.User>())
        val results = fit.prompt.messages.filterIsInstance<Message.Tool.Result>()
        assertEquals(result("b"), results.first())
        assertEquals("a", results.last().id)
        val preview = Json.parseToJsonElement(results.last().content).jsonObject
        assertTrue(preview.getValue("truncated").jsonPrimitive.boolean)
        val excerpt = preview.getValue("preview").jsonPrimitive.content
        assertTrue(excerpt.isNotBlank() && log.startsWith(excerpt))
        assertTrue(Charsets.UTF_8.newEncoder().canEncode(excerpt))
        assertEquals(1, fit.usage.shortenedResults)
        assertTrue(fit.usage.estimatedInputTokens <= fit.usage.inputLimit)
        assertEquals(log, source.messages.last().content)
        assertEquals(fit.prompt.messages, ChatContextBuilder.fit(fit.prompt, model(640)).prompt.messages)
    }

    @Test
    fun previewBoundariesKeepCombiningMarksAndAvoidUnpairedSurrogates() {
        val log = "e\u0301𠀋\n\u0000\"".repeat(500)
        val source = request(system, user, call("a"), result("a", log))
        for (window in 192L..256L) {
            val fit = ChatContextBuilder.fit(source, model(window))
            val payload = Json.parseToJsonElement(fit.prompt.messages.last().content).jsonObject
            val excerpt = payload.getValue("preview").jsonPrimitive.content
            assertTrue(log.startsWith(excerpt))
            assertFalse(excerpt.endsWith("e"))
            assertTrue(Charsets.UTF_8.newEncoder().canEncode(excerpt))
            assertTrue(fit.usage.estimatedInputTokens <= fit.usage.inputLimit)
        }

        val broken = "valid" + Char.MIN_HIGH_SURROGATE + "bad".repeat(2_000)
        val fit = ChatContextBuilder.fit(request(system, user, call("a"), result("a", broken)), model(512))
        val payload = Json.parseToJsonElement(fit.prompt.messages.last().content).jsonObject
        assertEquals("valid", payload.getValue("preview").jsonPrimitive.content)
    }

    @Test
    fun manyResultsShareTheRemainingBudgetWithoutOrphans() {
        val ids = (1..80).map { "id-$it" }
        val source = prompt("batch") {
            messages(listOf(system, user))
            messages(ids.map { call(it) })
            messages(ids.asReversed().map { result(it, "x".repeat(300)) })
        }
        val fit = ChatContextBuilder.fit(source, model(7_000))
        val messages = fit.prompt.messages
        assertEquals(ids, messages.filterIsInstance<Message.Tool.Call>().map { it.id })
        assertEquals(ids.reversed(), messages.filterIsInstance<Message.Tool.Result>().map { it.id })
        assertTrue(fit.usage.shortenedResults > 0)
        assertTrue(fit.usage.estimatedInputTokens <= fit.usage.inputLimit)
        assertThrows(ChatContextOverflowException::class.java) {
            ChatContextBuilder.fit(source, model(512))
        }
    }

    @Test
    fun shrinkingWindowRetainsOnlyCompleteRecentTurnsIncludingParallelBatches() {
        val old = listOf(
            user.copy(content = "earlier"), assistant("checking"), call("a"), call("b"),
            result("b"), result("a"), assistant("done"),
        )
        val recent = listOf(user.copy(content = "recent"), assistant("summary".repeat(24)))
        val active = listOf(user, call("last"), result("last"))
        val source = request(system, *(old + recent + active).toTypedArray(), maxTokens = 32)
        val allowed = setOf(
            listOf(system) + active,
            listOf(system) + recent + active,
            listOf(system) + old + recent + active,
        )
        val observed = mutableSetOf<List<Message>>()
        for (window in 160L..768L step 3) {
            val fit = ChatContextBuilder.fit(source, model(window))
            assertTrue(fit.usage.estimatedInputTokens <= window - 32)
            assertTrue(fit.prompt.messages in allowed)
            observed += fit.prompt.messages
        }
        assertEquals(allowed, observed)
    }

    @Test
    fun dropsOnlyClosedEarlierBatchesAndNeverShortensFinalArguments() {
        val first = call("first", args = """{"q":"${"x".repeat(2_000)}"}""")
        val last = call("last", args = """{"q":"last"}""")
        val source = request(
            system, user, assistant("old"), first, result("first"),
            assistant("new"), last, result("last"),
        )
        val fit = ChatContextBuilder.fit(source, model(256))
        assertEquals(listOf(system, user, assistant("new"), last, result("last")), fit.prompt.messages)
        assertThrows(ChatContextOverflowException::class.java) {
            ChatContextBuilder.fit(request(system, user, first, result("first")), model(256))
        }
    }

    @Test
    fun corruptOldTurnIsOmittedAndTheSameInvalidActiveBatchIsRejected() {
        val oldUser = user.copy(content = "old")
        val cases = listOf(
            listOf(result("orphan")),
            listOf(call("orphan")),
            listOf(call(null), result(null)),
            listOf(call("a"), result("b")),
            listOf(call("a"), result("a", name = "wrong")),
            listOf(call("a"), call("a"), result("a"), result("a")),
            listOf(call("a"), call("b"), result("a"), result("a")),
            listOf(call("a"), assistant("interrupted"), result("a")),
            listOf(call("a"), call("b"), result("a"), call("c"), result("c"), result("b")),
        )
        for (bad in cases) {
            val active = request(system, oldUser, *bad.toTypedArray())
            assertThrows(IllegalArgumentException::class.java) {
                ChatContextBuilder.fit(active, model(8_192))
            }
            val recovered = ChatContextBuilder.fit(
                request(system, oldUser, *bad.toTypedArray(), assistant("old"), user), model(8_192),
            )
            assertEquals(listOf(system, user), recovered.prompt.messages)
        }
    }
}
