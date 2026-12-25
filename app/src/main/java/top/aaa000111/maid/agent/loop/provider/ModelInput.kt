package top.aaa000111.maid.agent.loop.provider

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.message.Attachment
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.params.LLMParams
import top.aaa000111.maid.agent.loop.core.ModelFinishReason
import top.aaa000111.maid.agent.loop.core.ModelRequest
import top.aaa000111.maid.agent.loop.core.ToolExchange

/**
 * Null overrides keep the existing prompt settings. Role-specific effort stays on the bound executor.
 * Streaming is preferred when compatible with the selected provider, role and tools.
 */
class GenerationOptions(
    val streaming: Boolean = true,
    val temperature: Double? = null,
    val maxOutputTokens: Int? = null,
    val thinkingBudget: Int? = null,
    val toolChoice: LLMParams.ToolChoice? = null,
    val timeoutMillis: Long? = null,
) {
    init {
        require(temperature == null || (temperature.isFinite() && temperature >= 0))
        require(maxOutputTokens == null || maxOutputTokens > 0)
        require(thinkingBudget == null || thinkingBudget >= 0)
        require(timeoutMillis == null || timeoutMillis > 0)
    }
}

/**
 * Turn-local context before the current user message, e.g. ChatSession.buildPrompt(...).
 * Tool descriptors advertise schemas only. The loop owns execution and authorization.
 */
class ModelInput(
    initialPrompt: Prompt = Prompt.Empty,
    tools: List<ToolDescriptor> = emptyList(),
    attachments: List<Attachment> = emptyList(),
    val options: GenerationOptions = GenerationOptions(),
) {
    private val initialPrompt = initialPrompt.withMessages { it.toList() }
    private val attachments = attachments.toList()
    val tools = tools.toList()

    internal fun promptFor(request: ModelRequest): Prompt {
        val params = initialPrompt.params
        val choice = options.toolChoice ?: params.toolChoice
        // A forced first call must not force another call on every continuation.
        val forced = choice is LLMParams.ToolChoice.Named || choice == LLMParams.ToolChoice.Required
        val effectiveChoice = if (forced && request.exchanges.isNotEmpty()) LLMParams.ToolChoice.Auto else choice
        if (effectiveChoice == LLMParams.ToolChoice.Required) require(tools.isNotEmpty())
        if (effectiveChoice is LLMParams.ToolChoice.Named) require(tools.any { it.name == effectiveChoice.name })

        val messages = buildList {
            addAll(initialPrompt.messages)
            add(Message.User(request.input.text, RequestMetaInfo.Empty, attachments))
            var previousRound: Long? = null
            for (exchange in request.exchanges) {
                require(exchange.round.runId == request.round.runId && exchange.round.roundId < request.round.roundId)
                require(previousRound == null || previousRound < exchange.round.roundId)
                appendExchange(exchange)
                previousRound = exchange.round.roundId
            }
        }
        return initialPrompt.withMessages { messages }.withParams(
            params.copy(
                temperature = options.temperature ?: params.temperature,
                maxTokens = options.maxOutputTokens ?: params.maxTokens,
                thinkingBudget = options.thinkingBudget ?: params.thinkingBudget,
                toolChoice = effectiveChoice,
            ),
        )
    }

    private fun MutableList<Message>.appendExchange(exchange: ToolExchange) {
        require(exchange.output.finishReason == ModelFinishReason.ToolCalls)
        val calls = exchange.output.toolCalls
        val results = exchange.results.associateBy { it.callId }
        require(calls.isNotEmpty() && results.size == calls.size && results.size == exchange.results.size)
        require(calls.distinctBy { it.callId }.size == calls.size)
        if (exchange.output.text.isNotEmpty()) {
            add(Message.Assistant(exchange.output.text, ResponseMetaInfo.Empty))
        }
        for (call in calls) {
            require(call.callId.isNotBlank() && call.name.isNotBlank())
            add(Message.Tool.Call(call.callId, call.name, call.argumentsJson, ResponseMetaInfo.Empty))
        }
        // Preserve the untrusted tool role and match by ID even when results arrive out of order.
        for (call in calls) {
            val result = requireNotNull(results[call.callId])
            add(Message.Tool.Result(call.callId, call.name, result.text, RequestMetaInfo.Empty))
        }
    }
}
