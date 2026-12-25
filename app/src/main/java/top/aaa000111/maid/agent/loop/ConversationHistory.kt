package top.aaa000111.maid.agent.loop

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import top.aaa000111.maid.agent.loop.guard.ChatToolDeclaration
import top.aaa000111.maid.agent.loop.guard.ToolApprovalDecision
import top.aaa000111.maid.agent.loop.guard.ToolApprovalId
import top.aaa000111.maid.agent.loop.guard.ToolApprovalRequest
import top.aaa000111.maid.agent.loop.guard.UserToolApproval
import top.aaa000111.maid.rag.ChatRagEngine
import top.aaa000111.maid.rag.ChatRagScope

/** The model chooses only a query. Both the session and the visible-history cutoff come from Maid. */
internal class ConversationHistory(engine: ChatRagEngine, sessionId: String, hotStart: Int) {
    val descriptor = ToolDescriptor(
        name = "chat_search_history",
        description = "Request a one-time search of earlier messages in this conversation with user confirmation.",
        requiredParameters = listOf(ToolParameterDescriptor("query", "Search words", ToolParameterType.String)),
        optionalParameters = emptyList(),
    )
    val declaration = ChatToolDeclaration(descriptor) { args ->
        val hits = engine.search(
            query = args.getValue("query"),
            scope = ChatRagScope.CURRENT_SESSION,
            currentSessionId = sessionId,
            currentSessionHotStartTurn = hotStart,
            limit = 3,
        )
        JsonArray(hits.filter { it.turn.sessionId == sessionId && it.turn.turnIndex in 0 until hotStart }
            .take(3).map { JsonPrimitive(it.snippet) }).toString()
    }
}

/** Plain text for the in-memory confirmation dialog. No decision survives the turn. */
internal data class HistoryRequest(val id: ToolApprovalId, val query: String)

internal class HistoryApproval(
    private val request: MutableStateFlow<HistoryRequest?>,
    private val whileOwned: (action: () -> Unit) -> Boolean,
) : UserToolApproval {
    private val decision = CompletableDeferred<Boolean>()
    private var asked = false

    override suspend fun confirm(request: ToolApprovalRequest): ToolApprovalDecision? {
        val query = request.arguments["query"] ?: return null
        if (query.isBlank() || query.length > 256) return null
        // Reject control and directional formatting that could hide part of the query in the dialog.
        if (query.any { it.isISOControl() || it.category == CharCategory.FORMAT }) return null
        var displayed = false
        whileOwned {
            // At most one prompt per user message, even if the model emits a batch of calls.
            if (!asked) {
                asked = true
                this.request.value = HistoryRequest(request.id, query)
                displayed = true
            }
        }
        if (!displayed) return null
        return try {
            ToolApprovalDecision(request.id, decision.await())
        } finally {
            whileOwned { clear() }
        }
    }

    fun decide(id: ToolApprovalId, approved: Boolean): Boolean {
        if (request.value?.id != id) return false
        request.value = null
        return decision.complete(approved)
    }

    fun clear() {
        request.value = null
        decision.cancel()
    }
}
