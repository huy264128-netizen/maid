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
 * Optional [memoryContext] is injected ephemerally (as LyraLab's `<memory_context>` block)
 * right after leading system messages without mutating persisted history.
 */
class ModelInput(
    initialPrompt: Prompt = Prompt.Empty,
    tools: List<ToolDescriptor> = emptyList(),
    attachments: List<Attachment> = emptyList(),
    val options: GenerationOptions = GenerationOptions(),
    val memoryContext: String? = null,
) {
    private val initialPrompt = initialPrompt.withMessages { it.toList() }
    private val attachments = attachments.toList()
    val tools = tools.toList()

    internal fun effectiveTools(request: ModelRequest): List<ToolDescriptor> =
        if (request.tools.isNotEmpty()) request.tools else tools

    internal fun promptFor(request: ModelRequest): Prompt =
        promptWithUserIndex(request).first

    internal fun promptWithUserIndex(request: ModelRequest): Pair<Prompt, Int> {
        val activeTools = effectiveTools(request)
        val params = initialPrompt.params
        val choice = options.toolChoice ?: params.toolChoice
        // A forced first call must not force another call on every continuation.
        val forced = choice is LLMParams.ToolChoice.Named || choice == LLMParams.ToolChoice.Required
        val effectiveChoice = if (forced && request.exchanges.isNotEmpty()) LLMParams.ToolChoice.Auto else choice
        if (effectiveChoice == LLMParams.ToolChoice.Required) require(activeTools.isNotEmpty())
        if (effectiveChoice is LLMParams.ToolChoice.Named) require(activeTools.any { it.name == effectiveChoice.name })

        var currentUserIndex = -1
        val messages = buildList {
            val baseMessages = initialPrompt.messages
            val injectedMemory = formatMemoryContext(memoryContext)
            if (injectedMemory != null) {
                var insertAt = 0
                while (insertAt < baseMessages.size && baseMessages[insertAt] is Message.System) {
                    add(baseMessages[insertAt])
                    insertAt++
                }
                add(Message.System(injectedMemory, RequestMetaInfo.Empty))
                for (i in insertAt until baseMessages.size) {
                    add(baseMessages[i])
                }
            } else {
                addAll(baseMessages)
            }

            val userAttachments = if (request.input.attachments.isNotEmpty()) request.input.attachments else attachments
            currentUserIndex = size
            add(Message.User(request.input.text, RequestMetaInfo.Empty, userAttachments))

            var previousRound: Long? = null
            for (exchange in request.exchanges) {
                require(exchange.round.runId == request.round.runId && exchange.round.roundId < request.round.roundId)
                require(previousRound == null || previousRound < exchange.round.roundId)
                val wakeIndex = appendExchange(exchange)
                if (wakeIndex >= 0) currentUserIndex = wakeIndex
                previousRound = exchange.round.roundId
            }
        }
        val prompt = initialPrompt.withMessages { messages }.withParams(
            params.copy(
                temperature = options.temperature ?: params.temperature,
                maxTokens = options.maxOutputTokens ?: params.maxTokens,
                thinkingBudget = options.thinkingBudget ?: params.thinkingBudget,
                toolChoice = effectiveChoice,
            ),
        )
        return prompt to currentUserIndex
    }

    /** Returns the index of appended wakeInput User message, or -1 if none. */
    private fun MutableList<Message>.appendExchange(exchange: ToolExchange): Int {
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
        val pendingImages = mutableListOf<Pair<String, List<Attachment.Image>>>()
        var customCaption: String? = null
        for (call in calls) {
            val result = requireNotNull(results[call.callId])
            add(Message.Tool.Result(call.callId, call.name, result.text, RequestMetaInfo.Empty))
            if (result.attachments.isNotEmpty()) {
                pendingImages.add(call.name to result.attachments)
                if (customCaption == null && !result.imageCaption.isNullOrBlank()) {
                    customCaption = result.imageCaption
                }
            }
        }
        // Emit multimodal direct-vision feedback right after the tool results so native multimodal
        // models can inspect tool-returned images directly without a secondary vision model call.
        if (pendingImages.isNotEmpty()) {
            val allImages = pendingImages.flatMap { it.second }
            val caption = customCaption ?: buildString {
                append(TOOL_IMAGE_FEEDBACK_PREFIX)
                append(" Tool(s) attached ${allImages.size} image(s) for direct visual inspection.")
            }
            add(Message.User(caption, RequestMetaInfo.Empty, allImages))
        }
        val wake = exchange.wakeInput ?: return -1
        val wakeIndex = size
        add(Message.User(wake.text, RequestMetaInfo.Empty, wake.attachments))
        return wakeIndex
    }

    companion object {
        const val TOOL_IMAGE_FEEDBACK_PREFIX = "[tool_image_feedback]"

        private fun formatMemoryContext(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return if (trimmed.startsWith("<memory_context>") && trimmed.endsWith("</memory_context>")) {
                trimmed
            } else {
                "<memory_context>\n$trimmed\n</memory_context>"
            }
        }
    }
}
