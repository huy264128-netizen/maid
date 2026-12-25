package top.aaa000111.maid.agent.loop.core

import kotlinx.coroutines.flow.Flow

/** Only identifies a request in the current process. Never use this as an authorization token. */
data class AgentRound(val runId: Long, val roundId: Long)

enum class AgentPhase { Idle, WaitingModel, WaitingTools, Yielding, Cancelling }

data class AgentSnapshot(
    val phase: AgentPhase = AgentPhase.Idle,
    val round: AgentRound? = null,
    val preview: String = "",
    val pendingTools: Int = 0,
)

data class AgentInput(val sessionId: String, val text: String)

/** Context, provider configuration and any provider-specific messages stay in the adapter. */
data class ModelRequest(
    val round: AgentRound,
    val input: AgentInput,
    val exchanges: List<ToolExchange> = emptyList(),
)

enum class ModelFinishReason { Stop, ToolCalls, Incomplete }

data class ModelOutput(
    val finishReason: ModelFinishReason,
    val text: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
)

data class ToolCall(val callId: String, val name: String, val argumentsJson: String)

data class ToolRequest(val round: AgentRound, val sessionId: String, val call: ToolCall)

/** Text is untrusted tool data. Keep its role and call ID when building model context. */
data class ToolResult(val callId: String, val text: String, val isError: Boolean = false)

data class ToolExchange(
    val round: AgentRound,
    val output: ModelOutput,
    val results: List<ToolResult>,
)

sealed interface AgentEvent {
    val round: AgentRound
}

sealed interface ModelEvent : AgentEvent {
    data class TextDelta(override val round: AgentRound, val text: String) : ModelEvent
    data class Finished(override val round: AgentRound, val output: ModelOutput) : ModelEvent
    data class Failed(override val round: AgentRound, val cause: Throwable) : ModelEvent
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

    data class Completed(override val round: AgentRound, val text: String) : AgentOutcome
    data class Failed(override val round: AgentRound, val cause: Throwable) : AgentOutcome
    data class UserCancelled(override val round: AgentRound) : AgentOutcome
    data class ModelCancelled(override val round: AgentRound) : AgentOutcome
}
