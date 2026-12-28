package top.aaa000111.maid.memory

import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.params.LLMParams
import kotlinx.coroutines.CancellationException
import top.aaa000111.maid.agent.ChatModelBinding
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentLoop
import top.aaa000111.maid.agent.loop.core.AgentLoopConfig
import top.aaa000111.maid.agent.loop.core.AgentOutcome
import top.aaa000111.maid.agent.loop.core.LoopToolCatalog
import top.aaa000111.maid.agent.loop.provider.GenerationOptions
import top.aaa000111.maid.agent.loop.provider.KoogModelProvider
import top.aaa000111.maid.agent.loop.provider.ModelInput
import top.aaa000111.maid.agent.loop.provider.ModelProviderException
import top.aaa000111.maid.agent.loop.provider.ProviderSignal
import top.aaa000111.maid.agent.loop.tools.MemoryToolBridge
import top.aaa000111.maid.provider.LlmModelCatalog
import top.aaa000111.maid.provider.ModelRole
import top.aaa000111.maid.runtime.AppRuntime
import java.util.concurrent.atomic.AtomicInteger

/**
 * [DreamLlmDriver] implementation backed by Maid's configured [ModelRole.MAIN] model and [AgentLoop].
 */
class KoogDreamLlmDriver(
    private val bindingProvider: suspend () -> ChatModelBinding = {
        AppRuntime.resolveModelBinding(listOf(ModelRole.MAIN))
    },
    private val maxToolRounds: Int = 24,
) : DreamLlmDriver {
    override val supportsTools: Boolean = true

    override val contextWindowTokens: Int
        get() = LlmModelCatalog.DEFAULT_CONTEXT_LENGTH.toInt()

    override suspend fun runDreamPage(
        developerPrompt: String,
        userPageJson: String,
        tools: List<MemoryToolSpec>,
    ): DreamLlmResponse {
        val binding = try {
            bindingProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return DreamLlmResponse(
                completed = false,
                error = DreamLlmError(
                    kind = DreamErrorKind.PERMANENT,
                    message = e.message ?: "Main model unavailable for dreaming",
                ),
            )
        }

        val allowTools = tools.isNotEmpty() && LLMCapability.Tools in binding.model.capabilities
        val catalog = if (allowTools) {
            LoopToolCatalog(MemoryToolBridge.toLoopTools(tools, recordExecution = false))
        } else {
            LoopToolCatalog.EMPTY
        }

        val inputTokens = AtomicInteger(0)
        val outputTokens = AtomicInteger(0)
        val initialPrompt = prompt(
            id = "maid_dream_consolidation",
            params = LLMParams(temperature = 0.2),
        ) {
            system(developerPrompt)
        }
        val modelInput = ModelInput(
            initialPrompt = initialPrompt,
            tools = catalog.visibleDescriptors(),
            options = GenerationOptions(streaming = false),
        )
        val provider = KoogModelProvider(
            binding = binding,
            input = modelInput,
            onSignal = { signal ->
                if (signal is ProviderSignal.Usage) {
                    signal.inputTokens?.let { inputTokens.addAndGet(it) }
                    signal.outputTokens?.let { outputTokens.addAndGet(it) }
                }
            },
        )
        val loop = AgentLoop(
            provider = provider,
            toolCatalog = catalog,
            config = AgentLoopConfig(
                maxToolRounds = if (allowTools) maxToolRounds else 0,
                maxModelRetries = 1,
            ),
        )

        return try {
            when (val outcome = loop.run(AgentInput("dream_worker", userPageJson))) {
                is AgentOutcome.Completed -> DreamLlmResponse(
                    text = outcome.text,
                    completed = true,
                    inputTokens = inputTokens.get().takeIf { it > 0 },
                    outputTokens = outputTokens.get().takeIf { it > 0 },
                )
                is AgentOutcome.Failed -> DreamLlmResponse(
                    completed = false,
                    inputTokens = inputTokens.get().takeIf { it > 0 },
                    outputTokens = outputTokens.get().takeIf { it > 0 },
                    error = classifyDreamError(outcome.cause),
                )
                is AgentOutcome.UserCancelled, is AgentOutcome.ModelCancelled -> {
                    throw CancellationException("Dreaming model run cancelled")
                }
            }
        } finally {
            loop.close()
        }
    }

    private fun classifyDreamError(cause: Throwable): DreamLlmError {
        val kind = generateSequence(cause) { it.cause }
            .take(8)
            .filterIsInstance<ModelProviderException>()
            .firstOrNull()?.kind
        val errorKind = when (kind) {
            ModelProviderException.Kind.ContextLengthExceeded -> DreamErrorKind.CONTEXT_LENGTH_EXCEEDED
            ModelProviderException.Kind.Network,
            ModelProviderException.Kind.Timeout,
            ModelProviderException.Kind.RateLimit,
            ModelProviderException.Kind.Server,
            ModelProviderException.Kind.IncompleteStream,
            -> DreamErrorKind.TRANSIENT
            else -> DreamErrorKind.PERMANENT
        }
        return DreamLlmError(
            kind = errorKind,
            message = cause.message ?: cause::class.simpleName.orEmpty(),
        )
    }
}
