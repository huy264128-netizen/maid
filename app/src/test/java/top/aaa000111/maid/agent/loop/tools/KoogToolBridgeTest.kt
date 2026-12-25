package top.aaa000111.maid.agent.loop.tools

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Attachment
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.aaa000111.maid.agent.DirectImageReadToolSet
import top.aaa000111.maid.agent.loop.context.ChatContextBuilder
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.LoopToolContext
import top.aaa000111.maid.agent.loop.core.ModelFinishReason
import top.aaa000111.maid.agent.loop.core.ModelOutput
import top.aaa000111.maid.agent.loop.core.ModelRequest
import top.aaa000111.maid.agent.loop.core.ToolCall
import top.aaa000111.maid.agent.loop.core.ToolExchange
import top.aaa000111.maid.agent.loop.core.ToolResult
import top.aaa000111.maid.agent.loop.provider.ModelInput
import top.aaa000111.maid.chat.ChatSession
import top.aaa000111.maid.chat.ChatSessionContext
import top.aaa000111.maid.chat.currentChatSession

class KoogToolBridgeTest {
    class SampleToolSet : ToolSet {
        override val name: String = "sample"

        @Tool
        @LLMDescription("Add two integers and include session id")
        suspend fun addWithSession(
            @LLMDescription("First integer") a: Int,
            @LLMDescription("Second integer") b: Int = 10,
        ): String {
            val sid = currentChatSession()?.id ?: "none"
            return "${a + b}:$sid"
        }

        @Tool
        @LLMDescription("Always fails")
        suspend fun explode(): String {
            error("boom")
        }
    }

    @Test
    fun convertsKoogDescriptorToJsonSchema() {
        val descriptor = ToolDescriptor(
            name = "complex",
            description = "Complex schema",
            requiredParameters = listOf(
                ToolParameterDescriptor("query", "Search query", ToolParameterType.String),
                ToolParameterDescriptor("mode", "Mode", ToolParameterType.Enum(arrayOf("fast", "deep"))),
            ),
            optionalParameters = listOf(
                ToolParameterDescriptor("tags", "Tag list", ToolParameterType.List(ToolParameterType.String)),
                ToolParameterDescriptor(
                    "opts",
                    "Options",
                    ToolParameterType.Object(
                        properties = listOf(ToolParameterDescriptor("limit", "Max", ToolParameterType.Integer)),
                        requiredProperties = listOf("limit"),
                    ),
                ),
            ),
        )
        val schema = KoogToolBridge.toJsonSchema(descriptor)
        assertEquals("object", schema.getValue("type").jsonPrimitive.content)
        val props = schema.getValue("properties").jsonObject
        assertEquals("string", props.getValue("query").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(
            listOf("fast", "deep"),
            props.getValue("mode").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("array", props.getValue("tags").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals("object", props.getValue("opts").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(
            listOf("query", "mode"),
            schema.getValue("required").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun bridgesToolSetPreservesChatSessionContextInvokesLifecycleAndAttachesDirectImages() = runBlocking {
        val sampleImage = Attachment.Image(
            content = AttachmentContent.Binary.Base64("AQID"),
            format = "png",
            mimeType = "image/png",
            fileName = "shot.png",
        )
        val directImageToolSet = DirectImageReadToolSet(imageAttachmentResolver = { sampleImage })
        val events = mutableListOf<String>()
        val listener = object : ToolLifecycleListener {
            override suspend fun onToolStart(context: LoopToolContext, toolName: String, argsJson: String): String {
                events += "start:$toolName"
                return "item-$toolName"
            }

            override suspend fun onToolEnd(
                context: LoopToolContext,
                toolName: String,
                statusItemId: String?,
                result: ToolResult,
            ) {
                events += "end:$toolName:$statusItemId:${result.attachments.size}"
            }

            override suspend fun onToolError(
                context: LoopToolContext,
                toolName: String,
                statusItemId: String?,
                error: Throwable,
            ) {
                events += "err:$toolName:$statusItemId"
            }
        }

        val catalog = KoogToolBridge.fromToolSets(
            SampleToolSet(),
            directImageToolSet,
            directImageToolSet = directImageToolSet,
            lifecycleListener = listener,
        )

        val session = ChatSession(id = "session-ctx-1", title = "T")
        val round = AgentRound(1, 1)

        // 1. Regular tool preserves ChatSessionContext
        val addTool = checkNotNull(catalog.find("addWithSession"))
        val addResult = withContext(ChatSessionContext(session)) {
            addTool.execute(
                LoopToolContext(round, session.id, ToolCall("c1", "addWithSession", """{"a":7}""")),
            )
        }
        assertFalse(addResult.isError)
        assertEquals("17:session-ctx-1", addResult.text)

        // 2. DirectImageReadToolSet attaches image directly onto ToolResult.attachments
        val readImgTool = checkNotNull(catalog.find(DirectImageReadToolSet.TOOL_NAME))
        val imgResult = readImgTool.execute(
            LoopToolContext(
                round,
                session.id,
                ToolCall("c2", DirectImageReadToolSet.TOOL_NAME, """{"imageUri":"img_1","focus":"button"}"""),
            ),
        )
        assertFalse(imgResult.isError)
        assertEquals(listOf(sampleImage), imgResult.attachments)
        assertTrue(imgResult.imageCaption.orEmpty().contains("img_1"))

        // 3. ModelInput emits follow-up multimodal User message + ephemeral <memory_context> without mutating initialPrompt
        val basePrompt = prompt("base") {
            system("Base system prompt")
            user("Earlier question")
            assistant("Earlier answer")
        }
        val modelInput = ModelInput(
            initialPrompt = basePrompt,
            memoryContext = "## Core Memory\nUser prefers concise Chinese.",
        )
        val exchange = ToolExchange(
            round = round,
            output = ModelOutput(
                ModelFinishReason.ToolCalls,
                toolCalls = listOf(ToolCall("c2", DirectImageReadToolSet.TOOL_NAME, """{"imageUri":"img_1"}""")),
            ),
            results = listOf(imgResult),
        )
        val built = modelInput.promptFor(
            ModelRequest(AgentRound(1, 2), AgentInput(session.id, "Look at this"), exchanges = listOf(exchange)),
        )
        assertEquals(3, basePrompt.messages.size) // Original prompt untouched!
        assertEquals("Base system prompt", built.messages[0].content)
        assertTrue(built.messages[1] is Message.System)
        assertTrue(built.messages[1].content.startsWith("<memory_context>"))
        assertTrue(built.messages[1].content.contains("concise Chinese"))
        val lastMsg = built.messages.last() as Message.User
        assertEquals(listOf(sampleImage), lastMsg.attachments)

        // 4. Error tool returns isError = true and triggers onToolError
        val errTool = checkNotNull(catalog.find("explode"))
        val errResult = errTool.execute(LoopToolContext(round, session.id, ToolCall("c3", "explode", "{}")))
        assertTrue(errResult.isError)
        assertTrue(errResult.text.contains("boom"))
        assertTrue(events.any { it == "err:explode:item-explode" })
    }

    @Test
    fun contextBudgetPreservesTaskHeadersWhenTruncatingYieldOutput() {
        val header = """{"status":"completed","task_id":"task-123","tool":"subagent_run","call_id":"c1","content_count":1,"attachment_count":0}"""
        val hugeYield = header + "\n" + "payload-data-".repeat(2_000)
        val src = prompt("p") {
            messages(
                listOf(
                    Message.System("sys", RequestMetaInfo.Empty),
                    Message.User("question", RequestMetaInfo.Empty),
                    Message.Tool.Call("y1", "yield", "{}", ResponseMetaInfo.Empty),
                    Message.Tool.Result("y1", "yield", hugeYield, RequestMetaInfo.Empty),
                ),
            )
        }
        val model = LLModel(
            provider = LLMProvider.OpenAI,
            id = "small",
            capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
            contextLength = 512,
            maxOutputTokens = 64,
        )
        val fitted = ChatContextBuilder.fit(src, model)
        val resultContent = fitted.prompt.messages.filterIsInstance<Message.Tool.Result>().single().content
        val parsed = Json.parseToJsonElement(resultContent).jsonObject
        assertEquals("task-123", parsed.getValue("task_id").jsonPrimitive.content)
        assertEquals("completed", parsed.getValue("status").jsonPrimitive.content)
        assertEquals("true", parsed.getValue("truncated").jsonPrimitive.content)
        assertTrue(fitted.usage.estimatedInputTokens <= fitted.usage.inputLimit)
    }
}
