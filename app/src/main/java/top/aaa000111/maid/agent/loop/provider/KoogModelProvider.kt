package top.aaa000111.maid.agent.loop.provider

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import top.aaa000111.maid.agent.ChatModelBinding
import top.aaa000111.maid.agent.loop.context.ChatContextBuilder
import top.aaa000111.maid.agent.loop.core.AgentModelProvider
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.ModelEvent
import top.aaa000111.maid.agent.loop.core.ModelRequest
import top.aaa000111.maid.agent.loop.provider.ModelProviderException.Kind
import top.aaa000111.maid.provider.LlmProvider
import top.aaa000111.maid.provider.ReasoningPromptExecutor
import top.aaa000111.maid.provider.forConversationRequest

/** Ephemeral observations. Neither summaries nor raw provider metadata enter model history. */
sealed interface ProviderSignal {
    val round: AgentRound

    class ReasoningDelta(override val round: AgentRound, val text: String) : ProviderSignal

    data class Usage(
        override val round: AgentRound,
        val inputTokens: Int?,
        val outputTokens: Int?,
        val totalTokens: Int?,
    ) : ProviderSignal
}

/**
 * One cold request per collection, using the executor and model already selected by Maid.
 * For ChatGptResponsesPromptExecutor the factory can bind its onReasoningSummaryDelta to
 * the supplied callback for this request. Never attach a turn's callback to a shared executor.
 */
class KoogModelProvider(
    private val bindingForRequest: (onReasoningSummaryDelta: (String) -> Unit) -> ChatModelBinding,
    private val input: ModelInput = ModelInput(),
    private val onSignal: (ProviderSignal) -> Unit = {},
) : AgentModelProvider {
    constructor(
        binding: ChatModelBinding,
        input: ModelInput = ModelInput(),
        onSignal: (ProviderSignal) -> Unit = {},
    ) : this({ binding }, input, onSignal)

    override fun generate(request: ModelRequest): Flow<ModelEvent> = channelFlow {
        val round = request.round
        val response = ModelResponse(round)
        var terminal: ModelEvent? = null

        suspend fun collectResponse(summaries: SummaryCallback) {
            val binding = bindingForRequest(summaries::accept)
            val executor = binding.executor.forConversationRequest(summaries::accept)
            val activeTools = input.effectiveTools(request)
            val prompt = ChatContextBuilder.build(input, request, binding.model).prompt
            currentCoroutineContext().ensureActive()

            suspend fun append(text: String) {
                if (text.isEmpty()) return
                response.append(text)
                send(ModelEvent.TextDelta(round, text))
            }

            fun end(reason: String?, meta: ResponseMetaInfo) {
                summaries.close()
                terminal = response.finish(reason)
                if (meta.inputTokensCount != null || meta.outputTokensCount != null || meta.totalTokensCount != null) {
                    onSignal(
                        ProviderSignal.Usage(round, meta.inputTokensCount, meta.outputTokensCount, meta.totalTokensCount),
                    )
                }
            }

            if (!binding.canStream(activeTools)) {
                val messages = executor.execute(prompt, binding.model, activeTools)
                currentCoroutineContext().ensureActive()
                var reason: String? = null
                for (message in messages) {
                    when (message) {
                        is Message.Assistant -> {
                            append(message.content)
                            reason = message.finishReason ?: reason
                        }
                        is Message.Tool.Call -> response.toolCall(message.id, message.tool, message.content)
                    }
                }
                end(reason, messages.lastOrNull()?.metaInfo ?: ResponseMetaInfo.Empty)
                return
            }

            executor.executeStreaming(prompt, binding.model, activeTools).firstOrNull { frame ->
                currentCoroutineContext().ensureActive()
                when (frame) {
                    is StreamFrame.Append -> append(frame.text)
                    is StreamFrame.ToolCall -> response.toolCall(frame.id, frame.name, frame.content)
                    is StreamFrame.End -> end(frame.finishReason, frame.metaInfo)
                }
                // Stop collection at the first end, even if the transport never closes.
                frame is StreamFrame.End
            }
        }

        suspend fun execute() {
            // A local timeout cancels the request before the outer channel is cancelled.
            val requestContext = currentCoroutineContext()
            val summaries = SummaryCallback(round) { signal ->
                if (requestContext.isActive) onSignal(signal)
            }
            try {
                collectResponse(summaries)
            } finally {
                summaries.close()
            }
        }

        try {
            val timeout = input.options.timeoutMillis
            if (timeout == null) {
                execute()
            } else {
                withTimeoutOrNull(timeout) { execute() }
                    ?: throw ModelProviderException(Kind.Timeout)
            }
        } catch (e: Exception) {
            // A cancelled collector must stay cancelled. A provider can also cancel independently.
            currentCoroutineContext().ensureActive()
            // The first terminal frame wins even if the transport fails while releasing its resources.
            if (terminal == null) {
                terminal = when (e) {
                    is TimeoutCancellationException -> ModelEvent.Failed(
                        round,
                        ModelProviderException(Kind.Timeout),
                        retryable = true,
                    )
                    is CancellationException -> ModelEvent.Cancelled(round)
                    else -> {
                        val kind = e.providerFailureKind()
                        ModelEvent.Failed(
                            round,
                            ModelProviderException(kind),
                            retryable = kind.isTransient,
                        )
                    }
                }
            }
        }
        send(terminal ?: ModelEvent.Failed(round, ModelProviderException(Kind.IncompleteStream), retryable = false))
    }

    /** Choose once, before transport. Retrying after a partial stream could repeat a paid request. */
    private fun ChatModelBinding.canStream(activeTools: List<ToolDescriptor>): Boolean {
        if (!input.options.streaming) return false
        if (provider == LlmProvider.CHATGPT) return true
        // Ktor wraps SSE bodies. Maid's current request plugin can only promote the role's
        // additional_properties (including reasoning_effort) on regular Koog HTTP bodies.
        if (executor is ReasoningPromptExecutor) return false
        // The pinned Koog Google streaming client builds its request with an empty tool list.
        val google = provider == LlmProvider.GEMINI || model.provider == LLMProvider.Google
        return !google || activeTools.isEmpty()
    }

    private class SummaryCallback(
        private val round: AgentRound,
        private var observer: ((ProviderSignal) -> Unit)?,
    ) {
        @Synchronized
        fun accept(delta: String) {
            if (delta.isNotEmpty()) observer?.invoke(ProviderSignal.ReasoningDelta(round, delta))
        }

        @Synchronized
        fun close() {
            observer = null
        }
    }
}
