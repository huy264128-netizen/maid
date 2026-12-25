package top.aaa000111.maid.rag

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.aaa000111.maid.prompt.PromptResources
import kotlin.math.roundToInt

/**
 * 面向 [top.aaa000111.maid.agent.ChatAgent] 的本地历史对话检索只读工具集（Agentic RAG）：
 * - 默认全局范围（[ChatRagScope.GLOBAL]）检索跨会话记录与当前会话归档轮次；
 * - 自动排除当前会话热窗口中已展示的近期轮次，避免重复上下文；
 * - 支持按 `sessionId` 和 `turnIndex` 读取前后相邻轮次的完整原文。
 */
class ChatRagToolSet(
    private val engine: ChatRagEngine,
    private val currentSessionId: String,
    private val currentSessionHotStartTurn: Int,
) : ToolSet {

    @Tool
    @LLMDescription(
        "Search local indexed chat history across all sessions and earlier archived turns of the current session. " +
            "Defaults to global scope and automatically excludes recent turns already visible in the active chat window. " +
            "Returns ranked snippets with sessionId and turnIndex; call readChatTurns to inspect full surrounding turns.",
    )
    suspend fun searchChatHistory(
        @LLMDescription("Keywords or natural-language search query describing what to recall from past chats")
        query: String,
        @LLMDescription("Search scope: 'global' (default, all sessions + archived current session), 'current_session' (archived current session only), or 'session' (specific sessionId)")
        scope: String = "global",
        @LLMDescription("Target sessionId when scope is 'session'; ignored otherwise")
        sessionId: String = "",
        @LLMDescription("Maximum number of hits to return (1-15, default 5)")
        limit: Int = ChatRagEngine.DEFAULT_SEARCH_LIMIT,
    ): String {
        val resolvedScope = parseScope(scope)
        if (resolvedScope == ChatRagScope.SPECIFIC_SESSION && sessionId.isBlank()) {
            return buildJsonObject {
                put("error", "sessionId is required when scope='session'")
            }.toString()
        }

        val hits = engine.search(
            query = query,
            scope = resolvedScope,
            currentSessionId = currentSessionId,
            targetSessionId = sessionId.trim().takeIf { it.isNotEmpty() },
            currentSessionHotStartTurn = currentSessionHotStartTurn,
            limit = limit.coerceIn(1, 15),
        )

        return buildJsonObject {
            put("scope", resolvedScope.name.lowercase())
            put("currentSessionId", currentSessionId)
            put("totalHits", hits.size)
            put(
                "hits",
                buildJsonArray {
                    hits.forEach { hit ->
                        add(
                            buildJsonObject {
                                put("sessionId", hit.turn.sessionId)
                                put("sessionTitle", hit.turn.sessionTitle)
                                put("isCurrentSession", hit.turn.sessionId == currentSessionId)
                                put("turnIndex", hit.turn.turnIndex)
                                put("time", ChatRagEngine.formatTimestamp(hit.turn.timestampMillis))
                                put("score", (hit.score * 100.0).roundToInt() / 100.0)
                                put("snippet", hit.snippet)
                                if (hit.matchedTerms.isNotEmpty()) {
                                    put(
                                        "matchedTerms",
                                        JsonArray(hit.matchedTerms.take(6).map { JsonPrimitive(it) }),
                                    )
                                }
                            },
                        )
                    }
                },
            )
        }.toString()
    }

    @Tool
    @LLMDescription(
        "Read full original user/assistant exchanges from an indexed chat session by sessionId and turnIndex range. " +
            "If endTurnIndex is omitted or smaller than startTurnIndex, automatically expands +-1 neighboring turns around startTurnIndex for full context (max 6 turns per call).",
    )
    suspend fun readChatTurns(
        @LLMDescription("Exact sessionId returned by searchChatHistory or listIndexedChatSessions")
        sessionId: String,
        @LLMDescription("Starting 0-based turnIndex (or center turnIndex when endTurnIndex is omitted)")
        startTurnIndex: Int,
        @LLMDescription("Optional inclusive ending turnIndex; leave -1 to expand +-1 neighboring turns around startTurnIndex")
        endTurnIndex: Int = -1,
    ): String {
        val turns = engine.readTurns(
            sessionId = sessionId,
            startTurnIndex = startTurnIndex,
            endTurnIndex = endTurnIndex,
        )
        return buildJsonObject {
            put("sessionId", sessionId.trim())
            put("sessionTitle", turns.firstOrNull()?.sessionTitle.orEmpty())
            put("turnCount", turns.size)
            put(
                "turns",
                buildJsonArray {
                    turns.forEach { turn ->
                        add(
                            buildJsonObject {
                                put("turnIndex", turn.turnIndex)
                                put("time", ChatRagEngine.formatTimestamp(turn.timestampMillis))
                                put("user", truncateForToolOutput(turn.userText))
                                put("assistant", truncateForToolOutput(turn.assistantText))
                            },
                        )
                    }
                },
            )
        }.toString()
    }

    @Tool
    @LLMDescription(
        "List locally indexed chat sessions with their sessionId, title, indexed turn count, and last updated time. " +
            "Useful when browsing past conversations or locating a session before searching inside it.",
    )
    suspend fun listIndexedChatSessions(
        @LLMDescription("Maximum number of sessions to list (1-50, default 20)")
        limit: Int = 20,
    ): String {
        val sessions = engine.listSessions(limit = limit.coerceIn(1, 50))
        return buildJsonObject {
            put("currentSessionId", currentSessionId)
            put("totalSessions", sessions.size)
            put(
                "sessions",
                buildJsonArray {
                    sessions.forEach { item ->
                        add(
                            buildJsonObject {
                                put("sessionId", item.sessionId)
                                put("title", item.sessionTitle)
                                put("isCurrentSession", item.sessionId == currentSessionId)
                                put("turnCount", item.turnCount)
                                put("lastUpdated", ChatRagEngine.formatTimestamp(item.lastTimestampMillis))
                            },
                        )
                    }
                },
            )
        }.toString()
    }

    companion object {
        private const val MAX_TURN_FIELD_CHARS = 3_000

        val PROMPT_GUIDANCE: String
            get() = PromptResources.read("rag/usage.md")

        internal fun parseScope(raw: String): ChatRagScope {
            return when (raw.trim().lowercase()) {
                "current_session", "current", "local" -> ChatRagScope.CURRENT_SESSION
                "session", "specific", "specific_session" -> ChatRagScope.SPECIFIC_SESSION
                else -> ChatRagScope.GLOBAL
            }
        }

        private fun truncateForToolOutput(text: String): String {
            if (text.length <= MAX_TURN_FIELD_CHARS) return text
            return text.take(MAX_TURN_FIELD_CHARS).trimEnd() + "…(truncated)"
        }
    }
}
