package top.aaa000111.maid.agent.loop.provider

import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ResponseException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import top.aaa000111.maid.agent.loop.context.ChatContextOverflowException
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.ModelEvent
import top.aaa000111.maid.agent.loop.core.ModelFinishReason
import top.aaa000111.maid.agent.loop.core.ModelOutput
import top.aaa000111.maid.agent.loop.core.ToolCall
import top.aaa000111.maid.provider.ChatGptApiException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID

/** Provider exceptions may include a URL, credentials, response body or prompt. Retain only a category. */
class ModelProviderException internal constructor(val kind: Kind) : IllegalStateException(kind.name) {
    enum class Kind {
        InvalidRequest, ContextLengthExceeded, InvalidResponse, IncompleteStream, Timeout, Network,
        Authentication, PermissionDenied, RateLimit, Server, Provider;

        val isTransient: Boolean
            get() = when (this) {
                Network, Timeout, RateLimit, Server -> true
                else -> false
            }
    }
}

internal fun Exception.providerFailureKind(): ModelProviderException.Kind = when (this) {
    is ModelProviderException -> kind
    is ChatContextOverflowException -> ModelProviderException.Kind.ContextLengthExceeded
    is ChatGptApiException -> when (errorCode) {
        "incomplete_stream" -> ModelProviderException.Kind.IncompleteStream
        "context_length_exceeded" -> ModelProviderException.Kind.ContextLengthExceeded
        "subscription_sharing_usage_limit_exceeded" -> ModelProviderException.Kind.RateLimit
        "subscription_sharing_user_not_eligible" -> ModelProviderException.Kind.PermissionDenied
        "subscription_sharing_invalid_user", "invalid_grant" -> ModelProviderException.Kind.Authentication
        else -> httpFailure(statusCode)
    }
    is ResponseException -> httpFailure(response.status.value)
    is SocketTimeoutException, is HttpRequestTimeoutException -> ModelProviderException.Kind.Timeout
    is IOException -> ModelProviderException.Kind.Network
    is SerializationException -> ModelProviderException.Kind.InvalidResponse
    is IllegalArgumentException -> ModelProviderException.Kind.InvalidRequest
    else -> ModelProviderException.Kind.Provider
}

private fun httpFailure(status: Int?) = when (status) {
    400, 422 -> ModelProviderException.Kind.InvalidRequest
    401 -> ModelProviderException.Kind.Authentication
    403 -> ModelProviderException.Kind.PermissionDenied
    408, 504 -> ModelProviderException.Kind.Timeout
    429 -> ModelProviderException.Kind.RateLimit
    in 500..599 -> ModelProviderException.Kind.Server
    else -> ModelProviderException.Kind.Provider
}

/** Collect complete Koog call frames. No calls are published until a successful terminal frame. */
internal class ModelResponse(private val round: AgentRound) {
    private val text = StringBuilder()
    private val calls = linkedMapOf<String, ToolCall>()

    fun append(delta: String) {
        text.append(delta)
    }

    fun toolCall(id: String?, name: String, arguments: String) {
        if (name.isBlank() || Json.parseToJsonElement(arguments) !is JsonObject) invalidResponse()
        // Some Koog clients omit IDs. Allocate once, then reuse this exact ID in calls and results.
        val callId = id?.takeIf { it.isNotBlank() } ?: "call_${UUID.randomUUID()}"
        val call = ToolCall(callId, name, arguments)
        if (calls.putIfAbsent(callId, call) != null) invalidResponse()
    }

    fun finish(reason: String?): ModelEvent {
        val finish = when (reason?.trim()?.lowercase()) {
            "cancelled", "canceled" -> return ModelEvent.Cancelled(round)
            "error", "failed" -> throw ModelProviderException(ModelProviderException.Kind.Provider)
            "tool_calls", "tool_use", "function_call" -> {
                if (calls.isEmpty()) invalidResponse()
                ModelFinishReason.ToolCalls
            }
            null, "", "stop", "end_turn", "stop_sequence", "completed" -> when {
                calls.isNotEmpty() -> ModelFinishReason.ToolCalls
                text.isNotBlank() -> ModelFinishReason.Stop
                else -> invalidResponse()
            }
            // Truncated, filtered or unrecognized completions cannot authorize pending tool calls.
            else -> ModelFinishReason.Incomplete
        }
        val completedCalls = if (finish == ModelFinishReason.ToolCalls) calls.values.toList() else emptyList()
        return ModelEvent.Finished(round, ModelOutput(finish, text.toString(), completedCalls))
    }

    private fun invalidResponse(): Nothing =
        throw ModelProviderException(ModelProviderException.Kind.InvalidResponse)
}
