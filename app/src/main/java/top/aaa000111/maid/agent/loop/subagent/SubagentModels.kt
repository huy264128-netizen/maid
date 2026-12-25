package top.aaa000111.maid.agent.loop.subagent

import kotlinx.coroutines.flow.StateFlow
import top.aaa000111.maid.agent.loop.core.AgentInput
import top.aaa000111.maid.agent.loop.core.AgentLoop
import top.aaa000111.maid.agent.loop.core.AgentOutcome
import top.aaa000111.maid.agent.loop.core.AgentSnapshot
import java.util.concurrent.atomic.AtomicLong

data class SubagentConfig(
    val maxDepth: Int = 2,
    val maxConcurrent: Int = 3,
    val maxRequestsPerRun: Int = 8,
    val maxPromptChars: Int = 8_192,
    val maxResultChars: Int = 12_000,
    val executionTimeoutMs: Long = 15 * 60_000L,
    val defaultMaxToolRounds: Int = 32,
    val maxToolRoundsCap: Int = 64,
    val maxRecentHistory: Int = 16,
) {
    init {
        require(maxDepth >= 0) { "maxDepth must be >= 0" }
        require(maxConcurrent >= 1) { "maxConcurrent must be >= 1" }
        require(maxRequestsPerRun >= 1) { "maxRequestsPerRun must be >= 1" }
        require(maxPromptChars >= 1) { "maxPromptChars must be >= 1" }
        require(maxResultChars >= 1) { "maxResultChars must be >= 1" }
        require(executionTimeoutMs > 0L) { "executionTimeoutMs must be > 0" }
        require(defaultMaxToolRounds in 1..maxToolRoundsCap) {
            "defaultMaxToolRounds must be in 1..maxToolRoundsCap"
        }
        require(maxRecentHistory >= 0) { "maxRecentHistory must be >= 0" }
    }
}

enum class SubagentStatus {
    QUEUED,
    RUNNING,
    COMPLETED,
    PARTIAL,
    FAILED,
    CANCELLED,
    TIMEOUT,
}

/**
 * Specification passed to the host's `runtimeFactory` when spawning a self-similar subagent.
 * Wave 2 uses this to build a full clone of the main AI (isolated [AgentLoop], cloned tool catalog,
 * nested [SubagentScheduler] at `depth + 1` when `depth + 1 < config.maxDepth`, and NO long-term memory writes).
 */
data class SubagentSpawnSpec(
    val taskId: String,
    val parentSessionId: String,
    val parentRunId: Long,
    val depth: Int,
    val task: String,
    val title: String,
    val maxToolRounds: Int,
)

data class SubagentUiState(
    val taskId: String,
    val parentRunId: Long,
    val depth: Int,
    val title: String,
    val task: String,
    val status: SubagentStatus,
    val currentRound: Int = 0,
    val pendingTools: Int = 0,
    val outputPreview: String = "",
    val resultText: String? = null,
    val errorMessage: String? = null,
    val startedAtMillis: Long? = null,
    val finishedAtMillis: Long? = null,
) {
    val isActive: Boolean
        get() = status == SubagentStatus.QUEUED || status == SubagentStatus.RUNNING

    val isStoppable: Boolean
        get() = isActive
}

/** Host-provided execution unit backing a single spawned subagent. Always closed in `finally`. */
interface SubagentRuntime : AutoCloseable {
    val snapshot: StateFlow<AgentSnapshot>
    suspend fun execute(task: String): AgentOutcome
    fun cancel()
    override fun close()
}

/**
 * Default [SubagentRuntime] wrapping an isolated [AgentLoop] (typically a full Main AI clone with
 * cloned tools and an optional nested [SubagentScheduler]).
 */
class AgentLoopSubagentRuntime(
    private val subagentSessionId: String,
    private val loop: AgentLoop,
    private val nestedScheduler: SubagentScheduler? = null,
) : SubagentRuntime {
    private val activeRunId = AtomicLong(0L)

    override val snapshot: StateFlow<AgentSnapshot>
        get() = loop.snapshot

    override suspend fun execute(task: String): AgentOutcome {
        val start = AgentLoop.Start(subagentSessionId)
        activeRunId.set(start.round.runId)
        return try {
            loop.run(AgentInput(subagentSessionId, task), start)
        } finally {
            nestedScheduler?.cancelRun(start.round.runId)
        }
    }

    override fun cancel() {
        val runId = activeRunId.get()
        if (runId != 0L) {
            loop.cancel(runId)
            nestedScheduler?.cancelRun(runId)
        }
    }

    override fun close() {
        cancel()
        nestedScheduler?.cancelAll()
        loop.close()
    }
}
