package top.aaa000111.maid.agent.loop.presentation

import kotlinx.coroutines.flow.StateFlow
import top.aaa000111.maid.agent.loop.core.AgentOutcome
import top.aaa000111.maid.agent.loop.core.AgentPhase
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.AgentSnapshot
import top.aaa000111.maid.agent.loop.persistence.AgentSessionSnapshot
import top.aaa000111.maid.agent.loop.persistence.SnapshotRunStatus

/** Implemented by the session owner. Switching collectors must never cancel a run. */
interface AgentLoopUiSource {
    /**
     * Return a stable flow for this session. Null lets the original dispatcher supply the status.
     * Publish the matching outcome after the run, ignoring late events and stale Idle updates.
     * Clear the previous outcome when starting a new turn.
     */
    fun snapshots(sessionId: String): StateFlow<AgentLoopUiSnapshot?>

    /** Recheck ownership at dispatch and cancel only this run. The flow reports the actual outcome. */
    fun stop(sessionId: String, runId: Long)
}

/** Display state only. No tool results, exception text, callbacks or resumable jobs. */
data class AgentLoopUiSnapshot(
    val sessionId: String,
    val phase: AgentLoopUiPhase = AgentLoopUiPhase.Idle,
    val round: AgentRound? = null,
    val preview: String = "",
    val pendingTools: Int = 0,
    // The original chat dispatcher publishes no run ID. Anchor its buttons to a user item.
    val legacyTurnId: String? = null,
    // Only the provider's public summary, removed on text, cancellation and completion.
    val summary: String = "",
    val canRetry: Boolean = false,
    val resumePending: Boolean = false,
    val activeAsyncTasks: Int = 0,
    val readyAsyncTasks: Int = 0,
) {
    val isRunning: Boolean
        get() = when (phase) {
            AgentLoopUiPhase.WaitingModel, AgentLoopUiPhase.Streaming,
            AgentLoopUiPhase.WaitingTools, AgentLoopUiPhase.Yielding,
            AgentLoopUiPhase.Cancelling -> true
            AgentLoopUiPhase.Idle, AgentLoopUiPhase.Completed, AgentLoopUiPhase.Failed,
            AgentLoopUiPhase.Cancelled, AgentLoopUiPhase.Interrupted -> false
        }

    val canStop: Boolean
        get() = isRunning && phase != AgentLoopUiPhase.Cancelling

    /** A confirmation applies to the same run, even if its model round has advanced. */
    fun canStopWith(current: AgentLoopUiSnapshot): Boolean =
        canStop && current.canStop && sessionId == current.sessionId &&
            round?.runId == current.round?.runId && legacyTurnId == current.legacyTurnId
}

enum class AgentLoopUiPhase {
    Idle, WaitingModel, Streaming, WaitingTools, Yielding, Cancelling,
    Completed, Failed, Cancelled, Interrupted,
}

/** Associate the session at the source, before collecting or switching the displayed session. */
fun AgentSnapshot.toUiSnapshot(sessionId: String): AgentLoopUiSnapshot {
    val status = when (phase) {
        AgentPhase.Idle -> AgentLoopUiPhase.Idle
        AgentPhase.WaitingModel -> if (preview.isEmpty()) AgentLoopUiPhase.WaitingModel else AgentLoopUiPhase.Streaming
        AgentPhase.WaitingTools -> AgentLoopUiPhase.WaitingTools
        AgentPhase.Yielding -> AgentLoopUiPhase.Yielding
        AgentPhase.Cancelling -> AgentLoopUiPhase.Cancelling
    }
    return AgentLoopUiSnapshot(
        sessionId = sessionId,
        phase = status,
        round = round.takeUnless { status == AgentLoopUiPhase.Idle },
        preview = if (status == AgentLoopUiPhase.Streaming) preview else "",
        pendingTools = when (status) {
            AgentLoopUiPhase.WaitingTools, AgentLoopUiPhase.Yielding -> pendingTools.coerceAtLeast(0)
            else -> 0
        },
        canRetry = canRetry && status == AgentLoopUiPhase.Idle,
        resumePending = resumePending && status == AgentLoopUiPhase.Idle,
        activeAsyncTasks = activeAsyncTasks.coerceAtLeast(0),
        readyAsyncTasks = readyAsyncTasks.coerceAtLeast(0),
    )
}

/** An idle loop carries no outcome. Only the owner can publish the terminal result for its run. */
fun AgentOutcome.toUiSnapshot(sessionId: String): AgentLoopUiSnapshot = AgentLoopUiSnapshot(
    sessionId = sessionId,
    round = round,
    phase = when (this) {
        is AgentOutcome.Completed -> AgentLoopUiPhase.Completed
        is AgentOutcome.Failed -> AgentLoopUiPhase.Failed
        is AgentOutcome.ModelCancelled, is AgentOutcome.UserCancelled -> AgentLoopUiPhase.Cancelled
    },
    canRetry = (this as? AgentOutcome.Failed)?.canRetry ?: false,
)

/** A saved run is historical. Restoring it never shows a live job or enables Stop. */
fun AgentSessionSnapshot.restoredUiSnapshot(): AgentLoopUiSnapshot = AgentLoopUiSnapshot(
    sessionId = sessionId,
    phase = when (status) {
        SnapshotRunStatus.IDLE -> AgentLoopUiPhase.Idle
        SnapshotRunStatus.RUNNING, SnapshotRunStatus.INTERRUPTED -> AgentLoopUiPhase.Interrupted
    },
    resumePending = resumePending,
    readyAsyncTasks = readyTasks.size,
)
