package top.aaa000111.maid.agent.loop.provider

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.google.GoogleLLMClient
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.executor.llms.SingleLLMPromptExecutor
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.sse.SSECapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.ResponseAdapterAttributeKey
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.ChatModelBinding
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.ModelEvent
import top.aaa000111.maid.agent.loop.core.ModelFinishReason
import top.aaa000111.maid.agent.loop.core.ModelRequest
import top.aaa000111.maid.agent.loop.core.ToolCall
import top.aaa000111.maid.agent.loop.core.ToolExchange
import top.aaa000111.maid.agent.loop.core.ToolResult
import top.aaa000111.maid.provider.ChatGptResponsesPromptExecutor
import top.aaa000111.maid.provider.LlmModelCatalog
import top.aaa000111.maid.provider.LlmProvider
import top.aaa000111.maid.provider.ModelReasoningEffort
import top.aaa000111.maid.provider.ReasoningContentSupport
import top.aaa000111.maid.provider.RoleModelSelection
import top.aaa000111.maid.provider.withReasoning

class ProviderProtocolTest {
    // Ktor 3.2 MockEngine does not advertise SSE. Use the same response adapter installed by
    // the client's SSE plugin on the fixture channel so Koog runs its actual chunk parser.
    @OptIn(InternalAPI::class)
    private class SseMockEngine(handler: MockRequestHandler) : MockEngine(
        MockEngineConfig().apply { addHandler(handler) },
    ) {
        override val supportedCapabilities = super.supportedCapabilities + SSECapability

        override suspend fun execute(data: HttpRequestData): HttpResponseData {
            val raw = super.execute(data)
            val sse = data.attributes[ResponseAdapterAttributeKey].adapt(
                data, raw.statusCode, raw.headers, raw.body as ByteReadChannel, data.body, raw.callContext,
            )
            return HttpResponseData(
                raw.statusCode, raw.requestTime, raw.headers, raw.version, checkNotNull(sse), raw.callContext,
            )
        }
    }

    private val first = ModelRequest(AgentRound(4, 1), AgentInput("fixture", "read the sample"))
    private val tool = ToolDescriptor(
        name = "chat_echo",
        description = "Fixture only",
        requiredParameters = listOf(ToolParameterDescriptor("value", "Sample", ToolParameterType.String)),
        optionalParameters = emptyList(),
    )

    private fun responses(
        client: HttpClient,
        onSignal: (ProviderSignal) -> Unit = {},
    ): KoogModelProvider {
        val selection = RoleModelSelection(LlmProvider.CHATGPT, "fixture", reasoningEffort = ModelReasoningEffort.HIGH)
        val model = LlmModelCatalog.resolveKoogModel(LlmProvider.CHATGPT, "fixture")
        return KoogModelProvider(
            bindingForRequest = { summary ->
                val executor = ChatGptResponsesPromptExecutor(
                    accessTokenProvider = { "synthetic-credential" },
                    onSessionInvalidated = { throw AssertionError("Unexpected account operation") },
                    httpClient = client,
                    onReasoningSummaryDelta = summary,
                )
                ChatModelBinding(selection.withReasoning(executor), model, LlmProvider.CHATGPT)
            },
            input = ModelInput(
                initialPrompt = prompt("fixture") { system("Fixture system") },
                tools = listOf(tool),
                options = GenerationOptions(temperature = 0.2, maxOutputTokens = 32),
            ),
            onSignal = onSignal,
        )
    }

    @Test
    fun responsesSeparatesVisibleSummariesAndPreservesCallIdAcrossRequests() = runBlocking {
        val calls = mutableListOf<JsonObject>()
        val signals = mutableListOf<ProviderSignal>()
        val client = HttpClient(MockEngine { request ->
            calls += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val body = if (calls.size == 1) listOf(
                """{"type":"response.reasoning_summary_text.delta","delta":"visible "}""",
                """{"type":"response.reasoning_summary_text.delta","delta":"summary"}""",
                """{"type":"response.reasoning_summary_text.done","text":"visible summary"}""",
                """{"type":"response.reasoning_text.delta","delta":"opaque"}""",
                """{"type":"response.output_text.delta","delta":"one "}""",
                """{"type":"response.output_text.delta","delta":"two"}""",
                """{"type":"response.output_item.added","item":{"id":"item","type":"function_call","call_id":"call_1","name":"chat_echo"}}""",
                """{"type":"response.function_call_arguments.delta","item_id":"item","delta":"{\"value\":"}""",
                """{"type":"response.function_call_arguments.delta","item_id":"item","delta":"\"α\"}"}""",
                """{"type":"response.output_item.done","item":{"id":"item","type":"function_call"}}""",
                """{"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":5,"output_tokens":6}}}""",
            ) else listOf(
                """{"type":"response.output_text.delta","delta":"done"}""",
                """{"type":"response.completed","response":{"status":"completed"}}""",
            )
            respond(
                body.joinToString("\n\n", postfix = "\n\n") { "data: $it" },
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
            )
        })
        try {
            val provider = responses(client) { signals += it }
            val events = provider.generate(first).toList()
            assertEquals(listOf("one ", "two"), events.filterIsInstance<ModelEvent.TextDelta>().map { it.text })
            val output = (events.last() as ModelEvent.Finished).output
            assertEquals(ModelFinishReason.ToolCalls, output.finishReason)
            assertEquals("one two", output.text)
            assertEquals(listOf(ToolCall("call_1", "chat_echo", """{"value":"α"}""")), output.toolCalls)
            assertEquals(listOf("visible ", "summary"), signals.filterIsInstance<ProviderSignal.ReasoningDelta>().map { it.text })
            assertEquals(ProviderSignal.Usage(first.round, 5, 6, 11), signals.last())
            val next = first.copy(
                round = AgentRound(4, 2),
                exchanges = listOf(ToolExchange(first.round, output, listOf(ToolResult("call_1", "untrusted")))),
            )
            val final = provider.generate(next).toList().last() as ModelEvent.Finished
            assertEquals("done", final.output.text)
            assertEquals(2, calls.size)
            for (request in calls) {
                assertEquals(JsonPrimitive(true), request["stream"])
                assertEquals(JsonPrimitive(false), request["store"])
                assertEquals(JsonPrimitive("Fixture system"), request["instructions"])
                assertEquals(JsonPrimitive("high"), request["reasoning"]?.jsonObject?.get("effort"))
                assertNull(request["temperature"])
                assertNull(request["max_output_tokens"])
                assertFalse(request.toString().contains("synthetic-credential"))
                assertFalse(request.toString().contains("visible"))
                assertFalse(request.toString().contains("opaque"))
            }
            val items = calls.last().getValue("input").jsonArray.takeLast(2).map { it.jsonObject }
            assertTrue(items.all { it["call_id"] == JsonPrimitive("call_1") })
            assertEquals(JsonPrimitive("function_call_output"), items.last()["type"])
            assertEquals(JsonPrimitive("untrusted"), items.last()["output"])
        } finally {
            client.close()
        }
    }

    @Test
    fun responsesRequiresACompleteTerminalAndNeverFlushesAnUnfinishedCall() = runBlocking {
        val partial = """{"type":"response.output_text.delta","delta":"preview"}"""
        val pending = """{"type":"response.output_item.added","item":{"id":"item","type":"function_call","name":"chat_echo","arguments":"{}"}}"""
        val complete = """{"type":"response.completed","response":{"status":"completed"}}"""
        val call = """{"type":"function_call","call_id":"one","name":"chat_echo","arguments":"{}"}"""
        val done = """{"type":"response.output_item.done","item":$call}"""
        val conflict = call.replace("chat_echo", "chat_other")
        val truncated = listOf(
            listOf(done, done, complete),
            listOf(done, """{"type":"response.completed","response":{"output":[$conflict]}}"""),
            listOf("""{"type":"response.completed","response":{"output":[$call,$call]}}"""),
            listOf(partial, """{"type":"response.completed","response":{"output":[{"type":"message","content":[{"type":"output_text","text":"different"}]}]}}"""),
            listOf(partial, """{"type":"response.completed","response":{"status":"completed","error":{"code":"bad"}}}"""),
            listOf(partial),
            listOf(partial, "[DONE]", complete),
            listOf(partial, "{bad", complete),
            listOf(pending),
            listOf(pending, complete),
            listOf(partial, """{"type":"response.completed"}"""),
            listOf(partial, """{"type":"response.completed","response":{"status":"incomplete"}}"""),
        )
        for (frames in truncated) {
            HttpClient(MockEngine {
                respond(frames.joinToString("\n\n", postfix = "\n\n") { "data: $it" })
            }).use { client ->
                val events = responses(client).generate(first).toList()
                assertTrue(events.none { it is ModelEvent.Finished })
                val cause = (events.last() as ModelEvent.Failed).cause as ModelProviderException
                assertEquals(ModelProviderException.Kind.IncompleteStream, cause.kind)
            }
        }
    }

    @Test
    fun repeatedCompletedOutputRetainsOneMatchingCall() = runBlocking {
        val call = """{"type":"function_call","call_id":"one","name":"chat_echo","arguments":"{}"}"""
        HttpClient(MockEngine {
            val frames = listOf(
                """{"type":"response.output_item.done","item":$call}""",
                """{"type":"response.completed","response":{"output":[$call]}}""",
            )
            respond(frames.joinToString("\n\n", postfix = "\n\n") { "data: $it" })
        }).use { client ->
            val output = (responses(client).generate(first).toList().last() as ModelEvent.Finished).output
            assertEquals(listOf(ToolCall("one", "chat_echo", "{}")), output.toolCalls)
        }
    }

    @Test
    fun sharedResponsesBindingPreservesEffortAndSeparatesSummariesAcrossRequests() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        HttpClient(MockEngine { request ->
            requests += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val n = requests.size
            val terminal = if (n == 1) """{"type":"response.cancelled"}"""
                else """{"type":"response.completed","response":{"status":"completed"}}"""
            respond(
                listOf(
                    """{"type":"response.reasoning_summary_text.delta","delta":"summary$n"}""",
                    """{"type":"response.output_text.delta","delta":"answer$n"}""",
                    terminal,
                    """{"type":"response.failed"}""",
                ).joinToString("\n\n", postfix = "\n\n") { "data: $it" },
            )
        }).use { client ->
            val executor = ChatGptResponsesPromptExecutor(
                accessTokenProvider = { "test-only" },
                onSessionInvalidated = { throw AssertionError() },
                httpClient = client,
                onReasoningSummaryDelta = { throw AssertionError("Leaked to the cached executor") },
            )
            val selection = RoleModelSelection(LlmProvider.CHATGPT, "fixture", reasoningEffort = ModelReasoningEffort.HIGH)
            val binding = ChatModelBinding(
                selection.withReasoning(executor),
                LlmModelCatalog.resolveKoogModel(LlmProvider.CHATGPT, "fixture"),
                LlmProvider.CHATGPT,
            )
            val signals = List(2) { mutableListOf<ProviderSignal>() }
            val providers = signals.map { sink -> KoogModelProvider(binding, onSignal = { sink += it }) }
            assertTrue(providers.first().generate(first).toList().last() is ModelEvent.Cancelled)
            val second = providers.last().generate(first.copy(round = AgentRound(5, 1))).toList()
            assertEquals("answer2", (second.last() as ModelEvent.Finished).output.text)
            assertEquals(listOf("summary1", "summary2"), signals.map { (it.single() as ProviderSignal.ReasoningDelta).text })
            assertEquals(listOf(4L, 5L), signals.map { it.single().round.runId })
            assertTrue(requests.all { it["reasoning"]?.jsonObject?.get("effort") == JsonPrimitive("high") })
        }
    }

    @Test
    fun failedResponsesAfterDeltasDoNotPublishCallsOrRawErrors() = runBlocking {
        val client = HttpClient(MockEngine {
            respond(
                """
                    data: {"type":"response.output_text.delta","delta":"partial"}

                    data: {"type":"response.output_item.done","item":{"id":"item","type":"function_call","call_id":"id","name":"chat_echo","arguments":"{}"}}

                    data: {"type":"response.failed","response":{"error":{"code":"subscription_sharing_usage_limit_exceeded","message":"synthetic-credential"}}}

                """.trimIndent(),
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
            )
        })
        try {
            val events = responses(client).generate(first).toList()
            assertEquals(2, events.size)
            assertEquals(ModelEvent.TextDelta(first.round, "partial"), events.first())
            val cause = (events.last() as ModelEvent.Failed).cause as ModelProviderException
            assertEquals(ModelProviderException.Kind.RateLimit, cause.kind)
            assertNull(cause.cause)
            assertFalse(events.toString().contains("synthetic-credential"))
        } finally {
            client.close()
        }
    }

    @Test
    fun openAiClientAssemblesArgumentFragmentsBeforeTheAdapterPublishesACall() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        val client = HttpClient(SseMockEngine { request ->
            requests += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val choices = listOf(
                """{"delta":{"role":"assistant","content":"hello "},"index":0}""",
                """{"delta":{"content":"again"},"index":0}""",
                """{"delta":{"tool_calls":[{"index":0,"id":"call-8","type":"function","function":{"name":"chat_echo","arguments":"{\"value\":"}}]},"index":0}""",
                """{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"one\"}"}}]},"index":0}""",
                """{"delta":{},"index":0,"finish_reason":"tool_calls"}""",
            )
            val sse = choices.joinToString("\n\n", postfix = "\n\ndata: [DONE]\n\n") {
                """data: {"id":"fixture","object":"chat.completion.chunk","created":1,"model":"fixture","choices":[$it]}"""
            }
            respond(sse, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()))
        }) {
            install(ReasoningContentSupport.ReasoningContentPlugin)
        }
        try {
            val executor = SingleLLMPromptExecutor(OpenAILLMClient(apiKey = "synthetic-key", baseClient = client))
            val model = LlmModelCatalog.resolveKoogModel(LlmProvider.OPENAI, "fixture")
            val binding = ChatModelBinding(executor, model, LlmProvider.OPENAI)
            val events = KoogModelProvider(binding, ModelInput(tools = listOf(tool))).generate(first).toList()
            val payload = requests.single()
            assertTrue(payload.getValue("tools").toString().contains("chat_echo"))
            assertEquals(JsonPrimitive(true), payload["stream"])
            assertEquals(listOf("hello ", "again"), events.filterIsInstance<ModelEvent.TextDelta>().map { it.text })
            val output = (events.last() as ModelEvent.Finished).output
            assertEquals("hello again", output.text)
            assertEquals(ModelFinishReason.ToolCalls, output.finishReason)
            assertEquals(listOf(ToolCall("call-8", "chat_echo", """{"value":"one"}""")), output.toolCalls)
        } finally {
            client.close()
        }
    }

    @Test
    fun explicitOpenAiEffortReachesTheWireAtTopLevelWithoutRetries() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        val client = HttpClient(MockEngine { request ->
            requests += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            respond(
                """
                    {"id":"fixture","object":"chat.completion","created":1,"model":"fixture",
                     "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"ok"}}]}
                """.trimIndent(),
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }) {
            install(ReasoningContentSupport.ReasoningContentPlugin)
        }
        try {
            val executor = SingleLLMPromptExecutor(OpenAILLMClient(apiKey = "synthetic-key", baseClient = client))
            val model = LlmModelCatalog.resolveKoogModel(LlmProvider.OPENAI, "fixture")
            val role = RoleModelSelection(LlmProvider.OPENAI, model.id, reasoningEffort = ModelReasoningEffort.HIGH)
            val binding = ChatModelBinding(role.withReasoning(executor), model, LlmProvider.OPENAI)
            val context = ModelInput(options = GenerationOptions(temperature = 0.3))
            val events = KoogModelProvider(binding, context).generate(first).toList()
            val payload = requests.single()
            assertEquals(JsonPrimitive("high"), payload["reasoning_effort"])
            assertNull(payload["additional_properties"])
            assertNull(payload["temperature"])
            assertEquals("ok", (events.last() as ModelEvent.Finished).output.text)
        } finally {
            client.close()
        }
    }

    @Test
    fun geminiTextOnlyStreamsNativeCandidateParts() = runBlocking {
        val client = HttpClient(SseMockEngine {
            respond(
                """
                    data: {"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"one "}]}}]}

                    data: {"candidates":[{"index":0,"finishReason":"STOP","content":{"role":"model","parts":[{"text":"two"}]}}]}

                """.trimIndent() + "\n\n",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
            )
        })
        try {
            val model = LlmModelCatalog.resolveKoogModel(LlmProvider.GEMINI, "gemini-3.5-flash")
            val executor = SingleLLMPromptExecutor(GoogleLLMClient(apiKey = "synthetic-key", baseClient = client))
            val provider = KoogModelProvider(ChatModelBinding(executor, model, LlmProvider.GEMINI))
            val events = provider.generate(first).toList()
            assertEquals(listOf("one ", "two"), events.filterIsInstance<ModelEvent.TextDelta>().map { it.text })
            val result = (events.last() as ModelEvent.Finished).output
            assertEquals(ModelFinishReason.Stop, result.finishReason)
            assertEquals("one two", result.text)
        } finally {
            client.close()
        }
    }

    @Test
    fun geminiWithToolsKeepsNativeSchemasReasoningAndCallIdsAcrossRounds() = runBlocking {
        val bodies = mutableListOf<JsonObject>()
        val client = HttpClient(MockEngine { request ->
            bodies += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val part = if (bodies.size == 1) {
                """{"functionCall":{"name":"chat_echo","args":{"value":"fixture"}}}"""
            } else {
                """{"text":"done"}"""
            }
            respond(
                """
                    {"candidates":[{"index":0,"finishReason":"STOP","content":{"role":"model","parts":[$part]}}],
                     "usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":5,"totalTokenCount":8}}
                """.trimIndent(),
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }) {
            install(ReasoningContentSupport.ReasoningContentPlugin)
        }
        try {
            val model = LlmModelCatalog.resolveKoogModel(LlmProvider.GEMINI, "gemini-3.5-flash")
            val executor = SingleLLMPromptExecutor(GoogleLLMClient(apiKey = "synthetic-key", baseClient = client))
            for (effort in listOf(ModelReasoningEffort.DEFAULT, ModelReasoningEffort.HIGH)) {
                bodies.clear()
                val selection = RoleModelSelection(LlmProvider.GEMINI, model.id, reasoningEffort = effort)
                val binding = ChatModelBinding(selection.withReasoning(executor), model, LlmProvider.GEMINI)
                val provider = KoogModelProvider(binding, ModelInput(tools = listOf(tool)))
                val events = provider.generate(first).toList()
                val request = bodies.single()
                assertTrue(request.getValue("tools").toString().contains("chat_echo"))
                assertEquals(
                    if (effort == ModelReasoningEffort.HIGH) JsonPrimitive("HIGH") else null,
                    request["generationConfig"]?.jsonObject?.get("thinkingConfig")?.jsonObject?.get("thinkingLevel"),
                )
                val output = (events.last() as ModelEvent.Finished).output
                assertEquals(ModelFinishReason.ToolCalls, output.finishReason)
                val call = output.toolCalls.single()
                assertEquals("chat_echo", call.name)
                assertTrue(call.callId.isNotBlank())
                assertEquals("""{"value":"fixture"}""", call.argumentsJson)
                val next = first.copy(
                    round = AgentRound(first.round.runId, 2),
                    exchanges = listOf(ToolExchange(first.round, output, listOf(ToolResult(call.callId, "untrusted")))),
                )
                val reply = provider.generate(next).toList().last() as ModelEvent.Finished
                assertEquals("done", reply.output.text)
                assertEquals(2, bodies.size)
                val parts = bodies.last().getValue("contents").jsonArray.takeLast(2).map {
                    it.jsonObject.getValue("parts").jsonArray.single().jsonObject
                }
                val sent = parts.first().getValue("functionCall").jsonObject
                val result = parts.last().getValue("functionResponse").jsonObject
                assertEquals(JsonPrimitive(call.callId), sent["id"])
                assertEquals(sent["id"], result["id"])
                assertEquals(JsonPrimitive(call.name), result["name"])
                assertEquals(JsonPrimitive("untrusted"), result.getValue("response").jsonObject["result"])
            }
        } finally {
            client.close()
        }
    }
}
