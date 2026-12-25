package top.aaa000111.maid.agent.loop.core

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.message.Attachment
import kotlinx.coroutines.flow.Flow

/** Only identifies a request in the current process. Never use this as an authorization token. */
data class AgentRound(val runId: Long, val roundId: Long)

enum class AgentPhase { Idle, WaitingModel, WaitingTools, Yielding, Cancelling }

data class AgentSnapshot(
    val phase: AgentPhase = AgentPhase.Idle,
    val round: AgentRound? = null,
    val preview: String = "",
    val pendingTools: Int = 0,
    val canRetry: Boolean = false,
    val resumePending: Boolean = false,
    val activeAsyncTasks: Int = 0,
    val readyAsyncTasks: Int = 0,
)

data class AgentInput(
    val sessionId: String,
    val text: String,
    val attachments: List<Attachment> = emptyList(),
)

/** Context, provider configuration and any provider-specific messages stay in the adapter. */
data class ModelRequest(
    val round: AgentRound,
    val input: AgentInput,
    val exchanges: List<ToolExchange> = emptyList(),
    val tools: List<ToolDescriptor> = emptyList(),
)

enum class ModelFinishReason { Stop, ToolCalls, Incomplete }

data class ModelOutput(
    val finishReason: ModelFinishReason,
    val text: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
    val reasoningSummary: String? = null,
)

data class ToolCall(val callId: String, val name: String, val argumentsJson: String)

data class ToolRequest(val round: AgentRound, val sessionId: String, val call: ToolCall)

/** Text is untrusted tool data. Keep its role and call ID when building model context. */
data class ToolResult(
    val callId: String,
    val text: String,
    val isError: Boolean = false,
    val attachments: List<Attachment.Image> = emptyList(),
    val imageCaption: String? = null,
)

data class ToolExchange(
    val round: AgentRound,
    val output: ModelOutput,
    val results: List<ToolResult>,
    val wakeInput: AgentInput? = null,
)

data class AgentLoopConfig(
    val maxToolRounds: Int = DEFAULT_MAX_TOOL_ROUNDS,
    val maxModelRetries: Int = DEFAULT_MAX_MODEL_RETRIES,
    val retryInitialDelayMs: Long = DEFAULT_RETRY_INITIAL_DELAY_MS,
    val retryMaxDelayMs: Long = DEFAULT_RETRY_MAX_DELAY_MS,
    val defaultForegroundToolTimeoutMs: Long = DEFAULT_FOREGROUND_TOOL_TIMEOUT_MS,
    val defaultAsyncToolTimeoutMs: Long = DEFAULT_ASYNC_TOOL_TIMEOUT_MS,
    val toolTimeoutOverrideMs: Long? = null,
) {
    init {
        require(maxToolRounds >= 0) { "maxToolRounds must be >= 0" }
        require(maxModelRetries in 0..MAX_MODEL_RETRIES_CAP) {
            "maxModelRetries must be in 0..$MAX_MODEL_RETRIES_CAP"
        }
        require(retryInitialDelayMs >= 0L) { "retryInitialDelayMs must be >= 0" }
        require(retryMaxDelayMs >= retryInitialDelayMs) { "retryMaxDelayMs must be >= retryInitialDelayMs" }
        require(defaultForegroundToolTimeoutMs >= 0L) { "defaultForegroundToolTimeoutMs must be >= 0" }
        require(defaultAsyncToolTimeoutMs >= 0L) { "defaultAsyncToolTimeoutMs must be >= 0" }
        require(toolTimeoutOverrideMs == null || toolTimeoutOverrideMs >= 0L) {
            "toolTimeoutOverrideMs must be null or >= 0"
        }
    }

    companion object {
        const val DEFAULT_MAX_TOOL_ROUNDS = 64
        const val DEFAULT_MAX_MODEL_RETRIES = 2
        const val MAX_MODEL_RETRIES_CAP = 8
        const val DEFAULT_RETRY_INITIAL_DELAY_MS = 500L
        const val DEFAULT_RETRY_MAX_DELAY_MS = 10_000L
        const val DEFAULT_FOREGROUND_TOOL_TIMEOUT_MS = 5 * 60_000L
        const val DEFAULT_ASYNC_TOOL_TIMEOUT_MS = 30 * 60_000L
    }
}

sealed interface AgentEvent {
    val round: AgentRound
}

sealed interface ModelEvent : AgentEvent {
    data class TextDelta(override val round: AgentRound, val text: String) : ModelEvent
    data class ReasoningDelta(override val round: AgentRound, val text: String) : ModelEvent
    data class Finished(override val round: AgentRound, val output: ModelOutput) : ModelEvent
    data class Failed(
        override val round: AgentRound,
        val cause: Throwable,
        val retryable: Boolean = false,
    ) : ModelEvent
    data class Cancelled(override val round: AgentRound) : ModelEvent
}

sealed interface ToolEvent : AgentEvent {
    val callId: String

    data class Yielding(override val round: AgentRound, override val callId: String) : ToolEvent

    data class Finished(override val round: AgentRound, val result: ToolResult) : ToolEvent {
        override val callId: String get() = result.callId
    }
}

/** Emit one terminal event. An exhausted stream without a terminal event is incomplete. */
fun interface AgentModelProvider {
    fun generate(request: ModelRequest): Flow<ModelEvent>
}

/** Inject only an executor that checks its allowlist, arguments and authorization at execution time. */
fun interface AuthorizedToolExecutor {
    fun execute(request: ToolRequest): Flow<ToolEvent>
}

sealed interface AgentOutcome {
    val round: AgentRound

    data class Completed(
        override val round: AgentRound,
        val text: String,
        val exchanges: List<ToolExchange> = emptyList(),
        val reasoningSummary: String? = null,
    ) : AgentOutcome

    data class Failed(
        override val round: AgentRound,
        val cause: Throwable,
        val exchanges: List<ToolExchange> = emptyList(),
        val canRetry: Boolean = false,
    ) : AgentOutcome

    data class UserCancelled(
        override val round: AgentRound,
        val exchanges: List<ToolExchange> = emptyList(),
    ) : AgentOutcome

    data class ModelCancelled(
        override val round: AgentRound,
        val exchanges: List<ToolExchange> = emptyList(),
    ) : AgentOutcome
}
