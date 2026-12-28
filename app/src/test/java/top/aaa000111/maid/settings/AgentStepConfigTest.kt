package top.aaa000111.maid.settings

import ai.koog.agents.core.agent.AIAgentException
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import ai.koog.agents.core.tools.reflect.tools
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import top.aaa000111.maid.agent.ChatAgent
import top.aaa000111.maid.agent.DeviceActionAgent
import top.aaa000111.maid.agent.ProotLinuxAgent
import top.aaa000111.maid.agent.ResearchAgent
import top.aaa000111.maid.androidtool.AndroidPrivilege
import top.aaa000111.maid.androidtool.AndroidToolSet
import top.aaa000111.maid.androidtool.AndroidToolsetDispatcher

class AgentStepConfigTest {

    private val testModel = LLModel(
        provider = LLMProvider.OpenAI,
        id = "gpt-5",
        capabilities = listOf(
            LLMCapability.Completion,
            LLMCapability.Tools,
        ),
        contextLength = 128_000L,
    )

    private class ScriptedExecutor(
        private val onExecute: suspend (step: Int) -> List<Message.Response>,
    ) : PromptExecutor {
        var step = 0
        val capturedPrompts = mutableListOf<Prompt>()

        override suspend fun execute(
            prompt: Prompt,
            model: LLModel,
            tools: List<ToolDescriptor>,
        ): List<Message.Response> {
            capturedPrompts += prompt
            step += 1
            return onExecute(step)
        }

        override fun executeStreaming(
            prompt: Prompt,
            model: LLModel,
            tools: List<ToolDescriptor>,
        ): Flow<StreamFrame> = kotlinx.coroutines.flow.flow {
            val responses = execute(prompt, model, tools)
            for (msg in responses) {
                when (msg) {
                    is Message.Assistant -> emit(StreamFrame.Append(msg.content))
                    is Message.Tool.Call -> emit(StreamFrame.ToolCall(msg.id, msg.tool, msg.content))
                }
            }
            val reason = if (responses.any { it is Message.Tool.Call }) "tool_calls" else "stop"
            emit(StreamFrame.End(reason, ResponseMetaInfo.Empty))
        }

        override suspend fun moderate(
            prompt: Prompt,
            model: LLModel,
        ): ModerationResult = throw UnsupportedOperationException()
    }

    private class PingToolSet : ToolSet {
        override val name: String = "ping_tools"

        @Tool
        @LLMDescription("Ping tool")
        fun ping(value: String): String = "pong:$value"
    }

    private class FakeDeviceToolSet : AndroidToolSet() {
        override fun requiredPrivileges(): Set<AndroidPrivilege> = setOf(AndroidPrivilege.SHIZUKU)

        @Tool
        @LLMDescription("Inspect screen")
        fun inspect(): String = "ok"
    }

    @Test
    fun defaultsAndNormalization_clampLowerBoundAndAllowArbitrarilyLargeValues() {
        assertEquals(64, AgentStepConfig.DEFAULT.chatMaxIterations)
        assertEquals(96, AgentStepConfig.DEFAULT.deviceActionMaxIterations)
        assertTrue(AgentStepConfig.DEFAULT.enableCrossChatMemory)

        val clamped = AgentStepConfig(
            chatMaxIterations = 0,
            deviceActionMaxIterations = -5,
            enableCrossChatMemory = false,
        ).normalized()

        assertEquals(AgentStepConfig.MIN_AGENT_ITERATIONS, clamped.chatMaxIterations)
        assertEquals(AgentStepConfig.MIN_AGENT_ITERATIONS, clamped.deviceActionMaxIterations)
        assertEquals(false, clamped.enableCrossChatMemory)

        assertEquals(64, AgentStepConfig.estimateChatToolCalls(64))
        assertEquals(31, AgentStepConfig.estimateDeviceActionToolCalls(96))
    }

    @Test
    fun allAgents_respectDynamicStepProviders() = runBlocking {
        // 1. ChatAgent (AgentLoop): 3 次工具调用需要 maxToolRounds >= 3
        var chatLimit = 2
        val chatExecutor = ScriptedExecutor { step ->
            if (step <= 3) {
                listOf(Message.Tool.Call("c$step", "ping", """{"value":"$step"}""", ResponseMetaInfo.Empty))
            } else {
                listOf(Message.Assistant("chat done", ResponseMetaInfo.Empty))
            }
        }
        val chatAgent = ChatAgent(
            promptExecutor = chatExecutor,
            model = testModel,
            toolRegistry = ToolRegistry { tools(PingToolSet()) },
            enableMemory = false,
            enableSubagents = false,
            maxIterationsProvider = { chatLimit },
        )
        try {
            chatAgent.chat("run")
            fail("Expected tool round limit exception when chatLimit=2")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("limit", ignoreCase = true))
        }
        chatLimit = 10
        chatExecutor.step = 0
        assertEquals("chat done", chatAgent.chat("run again"))

        // 2. DeviceActionAgent: 3 次工具调用需要 3 + 3*3 = 12 步
        var deviceLimit = 10
        val deviceDispatcher = AndroidToolsetDispatcher(
            toolSets = listOf(FakeDeviceToolSet()),
            privilegeChecker = { setOf(AndroidPrivilege.SHIZUKU) },
        )
        val deviceExecutor = ScriptedExecutor { step ->
            if (step <= 3) {
                listOf(Message.Tool.Call("d$step", "inspect", "{}", ResponseMetaInfo.Empty))
            } else {
                listOf(Message.Assistant("device done", ResponseMetaInfo.Empty))
            }
        }
        val deviceAgent = DeviceActionAgent(
            promptExecutor = deviceExecutor,
            model = testModel,
            dispatcher = deviceDispatcher,
            safetyConfigProvider = { ModelSafetyConfig.DEFAULT },
            directImageInputProvider = { true },
            maxIterationsProvider = { deviceLimit },
        )
        try {
            deviceAgent.execute("run device")
            fail("Expected iteration limit exception when deviceLimit=10")
        } catch (e: AIAgentException) {
            assertTrue(e.message.orEmpty().contains("iterations", ignoreCase = true))
        }
        deviceLimit = 20
        deviceExecutor.step = 0
        val deviceResult = deviceAgent.execute("run device again")
        assertTrue(deviceResult.success)
        assertEquals("device done", deviceResult.summary)
    }

    @Test
    fun allAgentsIncludeConfiguredStepLimitsInEffectiveSystemPrompt() = runBlocking {
        val chatPrompt = ChatAgent.buildEffectiveSystemPrompt(
            baseSystemPrompt = ChatAgent.DEFAULT_SYSTEM_PROMPT,
            personaText = "",
            maxIterations = 45,
        )
        assertTrue(chatPrompt.contains("[当前执行轮次限制]"))
        assertTrue(chatPrompt.contains("45 轮"))

        val devicePrompt = DeviceActionAgent.buildEffectiveSystemPrompt(
            baseSystemPrompt = DeviceActionAgent.DEFAULT_SYSTEM_PROMPT,
            safetyConfig = ModelSafetyConfig.DEFAULT,
            hasVisionTool = false,
            maxIterations = 72,
        )
        assertTrue(devicePrompt.contains("[当前执行步数限制]"))
        assertTrue(devicePrompt.contains("72 步"))
        assertTrue(devicePrompt.contains("${AgentStepConfig.estimateDeviceActionToolCalls(72)} 次工具调用"))

        val prootPrompt = ProotLinuxAgent.buildEffectiveSystemPrompt(
            baseSystemPrompt = ProotLinuxAgent.DEFAULT_SYSTEM_PROMPT,
            sessionId = "s1",
            suggestedWorkingDirDisplay = "~/s1/",
            suggestedWorkingDirPosix = "/root/s1/",
            hasVisionTool = false,
            maxIterations = 84,
        )
        assertTrue(prootPrompt.contains("[当前执行步数限制]"))
        assertTrue(prootPrompt.contains("84 步"))
        assertTrue(prootPrompt.contains("${AgentStepConfig.estimateDeviceActionToolCalls(84)} 次工具调用"))

        val researchPrompt = ResearchAgent.buildEffectiveSystemPrompt(
            baseSystemPrompt = ResearchAgent.DEFAULT_SYSTEM_PROMPT,
            maxIterations = 30,
        )
        assertTrue(researchPrompt.contains("[当前执行步数限制]"))
        assertTrue(researchPrompt.contains("30 步"))
        assertTrue(researchPrompt.contains("${AgentStepConfig.estimateResearchToolCalls(30)} 次工具调用"))

        var dynamicChatSteps = 33
        val chatExecutor = ScriptedExecutor {
            listOf(Message.Assistant("ok", ResponseMetaInfo.Empty))
        }
        val chatAgent = ChatAgent(
            promptExecutor = chatExecutor,
            model = testModel,
            enableMemory = false,
            visionToolSet = null,
            personaProvider = { "" },
            maxIterationsProvider = { dynamicChatSteps },
        )
        chatAgent.chat("first")
        val firstChatSystem = chatExecutor.capturedPrompts.last().messages
            .filterIsInstance<Message.System>()
            .first()
            .content
        assertTrue(firstChatSystem.contains("33 轮"))

        dynamicChatSteps = 77
        chatAgent.chat("second")
        val secondChatSystem = chatExecutor.capturedPrompts.last().messages
            .filterIsInstance<Message.System>()
            .first()
            .content
        assertTrue(secondChatSystem.contains("77 轮"))
    }
}
