package top.aaa000111.maid.chat

import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiPhase
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiSnapshot
import top.aaa000111.maid.agent.loop.presentation.AgentLoopUiSource

/** Resolve against the same selected session as the messages, including on the first frame after a switch. */
internal fun ChatUiState.agentLoopStatus(observed: AgentLoopUiSnapshot?): AgentLoopUiSnapshot {
    val session = currentSession ?: return AgentLoopUiSnapshot(currentSessionId)
    if (observed?.sessionId == session.id && observed.phase != AgentLoopUiPhase.Idle &&
        (!observed.isRunning || observed.round != null)
    ) {
        return observed
    }
    return legacyLoopStatus(session.id, session.items, isGenerating, session.activeToolCalls.size)
}

/** Old records carry no run outcome. Never parse message or tool output to guess one. */
internal fun legacyLoopStatus(
    sessionId: String,
    items: List<ChatItem>,
    isGenerating: Boolean,
    activeTools: Int,
): AgentLoopUiSnapshot {
    val last = items.lastOrNull()
    val streaming = last is ChatItem.AssistantMessage && last.isStreaming
    val phase = when {
        isGenerating && activeTools > 0 -> AgentLoopUiPhase.WaitingTools
        isGenerating && streaming -> AgentLoopUiPhase.Streaming
        isGenerating -> AgentLoopUiPhase.WaitingModel
        last is ChatItem.SystemNoticeItem && last.isError -> AgentLoopUiPhase.Failed
        streaming || last is ChatItem.ToolStatusItem && !last.isCompleted ||
            last is ChatItem.PermissionRequestItem && !last.isCompleted -> AgentLoopUiPhase.Interrupted
        else -> AgentLoopUiPhase.Idle
    }
    return AgentLoopUiSnapshot(
        sessionId = sessionId,
        phase = phase,
        pendingTools = if (isGenerating) activeTools else 0,
        legacyTurnId = if (isGenerating) items.lastOrNull { it is ChatItem.UserMessage }?.id else null,
    )
}

/** A queued planner supplement belongs to the same turn. Older cards stay historical. */
internal fun List<ChatItem>.activeTurnIndices(sessionState: ChatSessionState, canStop: Boolean): IntRange {
    if (!canStop) return IntRange.EMPTY
    val base = (sessionState as? ChatSessionState.WaitingAnswer)?.resumeState ?: sessionState
    var queued = (base as? ChatSessionState.Planning)?.queuedExternalInputCount ?: 0
    for (index in indices.reversed()) {
        if (this[index] !is ChatItem.UserMessage) continue
        if (queued <= 0) return (index + 1)..lastIndex
        queued--
    }
    return IntRange.EMPTY
}

/** Substitute a legacy streaming bubble in place. Preview text never enters the stored timeline. */
internal fun AgentLoopUiSnapshot.previewMessage(last: ChatItem?): ChatItem.AssistantMessage? {
    if (phase != AgentLoopUiPhase.Streaming || preview.isBlank()) return null
    if (last is ChatItem.AssistantMessage && last.isStreaming) return last.copy(markdown = preview)
    return ChatItem.AssistantMessage(id = "preview", markdown = preview, isStreaming = true, createdAtMillis = 0L)
}

/** Recheck the target on click. A stale scoped stop must never fall through to the old unscoped one. */
internal fun AgentLoopUiSnapshot.confirmStop(
    latest: ChatUiState,
    source: AgentLoopUiSource?,
    stopLegacy: () -> Unit,
) {
    if (latest.currentSessionId != sessionId) return
    val observed = source?.snapshots(sessionId)?.value
    if (observed != null && observed.sessionId != sessionId) return
    if (observed?.isRunning == true && observed.round == null) return
    if (!canStopWith(latest.agentLoopStatus(observed))) return
    if (round != null) {
        source?.stop(sessionId, round.runId)
    } else if (latest.isGenerating) {
        stopLegacy()
    }
}
