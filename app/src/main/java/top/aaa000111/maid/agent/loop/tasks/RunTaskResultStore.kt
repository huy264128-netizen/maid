package top.aaa000111.maid.agent.loop.tasks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import top.aaa000111.maid.agent.loop.core.AgentRound
import top.aaa000111.maid.agent.loop.core.ToolCall
import top.aaa000111.maid.agent.loop.core.ToolEvent
import top.aaa000111.maid.agent.loop.core.ToolRequest
import top.aaa000111.maid.agent.loop.core.ToolResult
import top.aaa000111.maid.agent.loop.persistence.SnapshotCall
import top.aaa000111.maid.agent.loop.persistence.SnapshotReadyTask
import top.aaa000111.maid.agent.loop.persistence.SnapshotTask
import top.aaa000111.maid.agent.loop.persistence.SnapshotTaskStatus
import java.util.UUID

enum class AsyncTaskStatus {
    QUEUED,
    RUNNING,
    COMPLETED,
    FAILED,
    INTERRUPTED,
}

data class AsyncTaskInfo(
    val taskId: String,
    val sessionId: String,
    val round: AgentRound,
    val callId: String,
    val toolName: String,
    val status: AsyncTaskStatus,
    val progressJson: String? = null,
    val isInterrupted: Boolean = false,
)

/** 完成事件保留登记时的原始句柄。给模型的只有 taskId，不能用它重建句柄。 */
class TaskHandle internal constructor(
    val taskId: String,
    val sessionId: String,
    val round: AgentRound,
    val callId: String,
    val toolName: String,
) {
    constructor(request: ToolRequest) : this(
        taskId = "task-${UUID.randomUUID()}",
        sessionId = request.sessionId,
        round = request.round,
        callId = request.call.callId,
        toolName = request.call.name,
    )
}

data class CollectedTask(
    val handle: TaskHandle,
    val result: ToolResult,
    val isInterrupted: Boolean = false,
)

sealed interface TaskClaim {
    data class Ready(val results: List<CollectedTask>) : TaskClaim
    data object UnknownTask : TaskClaim
    data object NoPendingTasks : TaskClaim
    data object Cancelled : TaskClaim

    /** 唤醒后由所属循环按工具调用顺序重试领取。取消等待协程不会取消任务或消费结果。 */
    class Pending(private val signal: Deferred<Unit>) : TaskClaim {
        suspend fun awaitChange() {
            signal.await()
            // Deferred 已完成时 await 可以直接返回，已取消的等待者不能继续领取结果。
            currentCoroutineContext().ensureActive()
        }
    }
}

/**
 * 异步任务结果存储与状态表。
 * - 当指定 [boundRunId] 时，仅接受该次 runId 的注册（兼容单次运行隔离）。
 * - 当 [boundRunId] 为 null 时，归属同一会话的整个 [AgentLoop]，支持跨轮次与跨运行保留未消费结果，
 *   并在某次运行取消时通过 [retireRunTasks] 仅撤销该次运行发起的任务。
 */
class RunTaskResultStore(
    val sessionId: String,
    private val boundRunId: Long? = null,
) {
    private class PendingTask(val handle: TaskHandle) {
        val finished = CompletableDeferred<Unit>()
        var status: AsyncTaskStatus = AsyncTaskStatus.QUEUED
        var progressJson: String? = null
    }

    private val lock = Any()
    private val launchOrder = mutableListOf<String>()
    private val pending = linkedMapOf<String, PendingTask>()
    private val ready = linkedMapOf<String, CollectedTask>()
    private var yieldSignal: CompletableDeferred<Unit>? = null
    private var cancelled = false
    private val taskStates = MutableStateFlow<List<AsyncTaskInfo>>(emptyList())

    /** Observable snapshot of all unconsumed async tasks (queued, running, ready, interrupted) in launch order. */
    val tasks: StateFlow<List<AsyncTaskInfo>> = taskStates.asStateFlow()

    val activeCount: Int get() = synchronized(lock) { pending.size }
    val readyCount: Int get() = synchronized(lock) { ready.size }
    val totalCount: Int get() = synchronized(lock) { pending.size + ready.size }

    init {
        require(sessionId.isNotBlank())
    }

    /** 由调用方在完成授权与参数校验后登记。只保留归属信息，不保存工具参数。 */
    fun register(request: ToolRequest): TaskHandle? {
        if (request.sessionId != sessionId) return null
        if (boundRunId != null && request.round.runId != boundRunId) return null
        if (request.round.runId <= 0L || request.round.roundId <= 0L) return null
        if (request.call.callId.isBlank() || request.call.name.isBlank()) return null
        val handle = TaskHandle(request)
        synchronized(lock) {
            if (cancelled) return null
            pending[handle.taskId] = PendingTask(handle)
            launchOrder.add(handle.taskId)
            publishLocked()
        }
        return handle
    }

    fun markRunning(handle: TaskHandle): Boolean = synchronized(lock) {
        if (cancelled) return false
        val task = pending[handle.taskId] ?: return false
        if (task.handle !== handle) return false
        if (task.status == AsyncTaskStatus.QUEUED) {
            task.status = AsyncTaskStatus.RUNNING
            publishLocked()
        }
        true
    }

    /**
     * Coalesced progress report (<= 8 KiB UTF-8 JSON object).
     * Never completes a task or wakes wait/yield.
     */
    fun updateProgress(handle: TaskHandle, progressJson: String): Boolean {
        val trimmed = progressJson.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.toByteArray(Charsets.UTF_8).size > MAX_PROGRESS_BYTES) return false
        val parsed = runCatching { Json.parseToJsonElement(trimmed) }.getOrNull() as? JsonObject ?: return false
        val normalized = parsed.toString()
        synchronized(lock) {
            if (cancelled) return false
            val task = pending[handle.taskId] ?: return false
            if (task.handle !== handle) return false
            if (task.status == AsyncTaskStatus.QUEUED) {
                task.status = AsyncTaskStatus.RUNNING
            }
            if (task.progressJson == normalized) return true
            task.progressJson = normalized
            publishLocked()
            return true
        }
    }

    /** Non-blocking status & latest progress inspection. Never consumes the task. */
    fun monitor(taskId: String): AsyncTaskInfo? = synchronized(lock) {
        if (cancelled || taskId.isBlank()) return null
        pending[taskId]?.let { return it.toInfo() }
        ready[taskId]?.let { return it.toInfo() }
        null
    }

    fun monitorJson(taskId: String): String? {
        val info = monitor(taskId) ?: return null
        val progressObj = info.progressJson?.let {
            runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
        }
        return buildJsonObject {
            put("status", info.status.name.lowercase())
            put("task_id", info.taskId)
            put("tool", info.toolName)
            put("call_id", info.callId)
            if (progressObj != null && progressObj.isNotEmpty()) {
                put("progress", progressObj)
            }
        }.toString()
    }

    /** 以本实例接收完成事件的顺序为准。旧运行、已领取或重复的完成事件没有副作用。 */
    fun complete(handle: TaskHandle, event: ToolEvent.Finished): Boolean {
        if (event.round != handle.round || event.callId != handle.callId) return false
        val task: PendingTask
        val wakeYield: CompletableDeferred<Unit>?
        synchronized(lock) {
            task = pending[handle.taskId] ?: return false
            if (task.handle !== handle) return false
            pending.remove(handle.taskId)
            ready[handle.taskId] = CollectedTask(handle, event.result)
            wakeYield = yieldSignal
            yieldSignal = null
            publishLocked()
        }
        // 在锁外恢复等待者，避免在临界区运行调用方的协程。
        task.finished.complete(Unit)
        wakeYield?.complete(Unit)
        return true
    }

    fun wait(taskId: String): TaskClaim = synchronized(lock) {
        if (cancelled) return TaskClaim.Cancelled
        ready.remove(taskId)?.let {
            launchOrder.remove(taskId)
            publishLocked()
            return TaskClaim.Ready(listOf(it))
        }
        val task = pending[taskId] ?: return TaskClaim.UnknownTask
        TaskClaim.Pending(task.finished)
    }

    /** 一次取走此刻全部就绪结果。仍有未完成任务且没有就绪结果时才等待。 */
    fun yield(): TaskClaim = synchronized(lock) {
        if (cancelled) return TaskClaim.Cancelled
        if (ready.isNotEmpty()) {
            val results = ready.values.toList()
            val removedIds = ready.keys.toSet()
            ready.clear()
            launchOrder.removeAll(removedIds)
            publishLocked()
            return TaskClaim.Ready(results)
        }
        if (pending.isEmpty()) return TaskClaim.NoPendingTasks
        val signal = yieldSignal ?: CompletableDeferred<Unit>().also { yieldSignal = it }
        TaskClaim.Pending(signal)
    }

    /**
     * Retire all unconsumed (pending + ready) tasks belonging to [runId] without touching tasks
     * from earlier runs. Used when cancelling a single run in a multi-run session.
     */
    fun retireRunTasks(runId: Long): Int {
        val signals = mutableListOf<CompletableDeferred<Unit>>()
        var removedCount = 0
        synchronized(lock) {
            val pendingToRemove = pending.values.filter { it.handle.round.runId == runId }
            for (task in pendingToRemove) {
                pending.remove(task.handle.taskId)
                launchOrder.remove(task.handle.taskId)
                signals.add(task.finished)
                removedCount++
            }
            val readyToRemove = ready.values.filter { it.handle.round.runId == runId }.map { it.handle.taskId }
            for (id in readyToRemove) {
                ready.remove(id)
                launchOrder.remove(id)
                removedCount++
            }
            if (removedCount > 0) {
                yieldSignal?.let { signals.add(it) }
                yieldSignal = null
                publishLocked()
            }
        }
        signals.forEach { it.complete(Unit) }
        return removedCount
    }

    /** Export ready tasks (in completion order) plus active tasks converted to interrupted errors, without mutating live state. */
    fun exportReadyTasks(excludeRunId: Long? = null): List<SnapshotReadyTask> = synchronized(lock) {
        val out = mutableListOf<SnapshotReadyTask>()
        for (collected in ready.values) {
            if (excludeRunId != null && collected.handle.round.runId == excludeRunId) continue
            out.add(
                SnapshotReadyTask(
                    sessionId = sessionId,
                    taskId = collected.handle.taskId,
                    call = SnapshotCall(
                        runId = collected.handle.round.runId,
                        roundId = collected.handle.round.roundId,
                        callId = collected.handle.callId,
                        toolName = collected.handle.toolName,
                    ),
                    resultText = collected.result.text,
                    isError = collected.result.isError,
                    interrupted = collected.isInterrupted,
                ),
            )
        }
        for (id in launchOrder) {
            val active = pending[id] ?: continue
            if (excludeRunId != null && active.handle.round.runId == excludeRunId) continue
            out.add(
                SnapshotReadyTask(
                    sessionId = sessionId,
                    taskId = active.handle.taskId,
                    call = SnapshotCall(
                        runId = active.handle.round.runId,
                        roundId = active.handle.round.roundId,
                        callId = active.handle.callId,
                        toolName = active.handle.toolName,
                    ),
                    resultText = INTERRUPTED_RESULT_TEXT,
                    isError = true,
                    interrupted = true,
                ),
            )
        }
        out
    }

    fun exportSnapshotTasks(excludeRunId: Long? = null): List<SnapshotTask> = synchronized(lock) {
        val out = mutableListOf<SnapshotTask>()
        for (id in launchOrder) {
            val active = pending[id]
            if (active != null) {
                if (excludeRunId != null && active.handle.round.runId == excludeRunId) continue
                val status = if (active.status == AsyncTaskStatus.QUEUED) {
                    SnapshotTaskStatus.QUEUED
                } else {
                    SnapshotTaskStatus.RUNNING
                }
                out.add(
                    SnapshotTask(
                        sessionId = sessionId,
                        taskId = active.handle.taskId,
                        call = SnapshotCall(
                            runId = active.handle.round.runId,
                            roundId = active.handle.round.roundId,
                            callId = active.handle.callId,
                            toolName = active.handle.toolName,
                        ),
                        status = status,
                    ),
                )
            } else {
                val done = ready[id] ?: continue
                if (excludeRunId != null && done.handle.round.runId == excludeRunId) continue
                val status = when {
                    done.isInterrupted -> SnapshotTaskStatus.INTERRUPTED
                    done.result.isError -> SnapshotTaskStatus.FAILED
                    else -> SnapshotTaskStatus.COMPLETED
                }
                out.add(
                    SnapshotTask(
                        sessionId = sessionId,
                        taskId = done.handle.taskId,
                        call = SnapshotCall(
                            runId = done.handle.round.runId,
                            roundId = done.handle.round.roundId,
                            callId = done.handle.callId,
                            toolName = done.handle.toolName,
                        ),
                        status = status,
                    ),
                )
            }
        }
        out
    }

    /** Restore unconsumed ready/interrupted tasks from a persisted snapshot into an idle store. */
    fun restoreReadyTasks(restored: List<SnapshotReadyTask>): Long {
        var maxRunId = 0L
        synchronized(lock) {
            require(!cancelled && pending.isEmpty() && ready.isEmpty()) {
                "Can only restore ready tasks into an empty active store"
            }
            for (saved in restored) {
                require(saved.sessionId == sessionId) { "Mismatched sessionId in restored task" }
                require(saved.taskId !in ready) { "Duplicate taskId in restored tasks: ${saved.taskId}" }
                val round = AgentRound(saved.call.runId, saved.call.roundId)
                val handle = TaskHandle(
                    taskId = saved.taskId,
                    sessionId = saved.sessionId,
                    round = round,
                    callId = saved.call.callId,
                    toolName = saved.call.toolName,
                )
                ready[saved.taskId] = CollectedTask(
                    handle = handle,
                    result = ToolResult(saved.call.callId, saved.resultText, isError = saved.isError),
                    isInterrupted = saved.interrupted,
                )
                launchOrder.add(saved.taskId)
                if (round.runId > maxRunId) maxRunId = round.runId
            }
            publishLocked()
        }
        return maxRunId
    }

    fun clearAll() {
        val signals: List<CompletableDeferred<Unit>>
        synchronized(lock) {
            signals = pending.values.map { it.finished } + listOfNotNull(yieldSignal)
            pending.clear()
            ready.clear()
            launchOrder.clear()
            yieldSignal = null
            publishLocked()
        }
        signals.forEach { it.complete(Unit) }
    }

    /** 用户停止本次运行时释放全部未领取结果。执行协程的取消仍由原调用方负责。 */
    fun cancel() {
        val signals: List<CompletableDeferred<Unit>>
        synchronized(lock) {
            if (cancelled) return
            cancelled = true
            signals = pending.values.map { it.finished } + listOfNotNull(yieldSignal)
            pending.clear()
            ready.clear()
            launchOrder.clear()
            yieldSignal = null
            publishLocked()
        }
        signals.forEach { it.complete(Unit) }
    }

    private fun PendingTask.toInfo() = AsyncTaskInfo(
        taskId = handle.taskId,
        sessionId = handle.sessionId,
        round = handle.round,
        callId = handle.callId,
        toolName = handle.toolName,
        status = status,
        progressJson = progressJson,
    )

    private fun CollectedTask.toInfo() = AsyncTaskInfo(
        taskId = handle.taskId,
        sessionId = handle.sessionId,
        round = handle.round,
        callId = handle.callId,
        toolName = handle.toolName,
        status = when {
            isInterrupted -> AsyncTaskStatus.INTERRUPTED
            result.isError -> AsyncTaskStatus.FAILED
            else -> AsyncTaskStatus.COMPLETED
        },
        isInterrupted = isInterrupted,
    )

    private fun publishLocked() {
        val snapshot = ArrayList<AsyncTaskInfo>(launchOrder.size)
        for (id in launchOrder) {
            pending[id]?.let { snapshot.add(it.toInfo()) }
                ?: ready[id]?.let { snapshot.add(it.toInfo()) }
        }
        taskStates.value = snapshot
    }

    companion object {
        const val MAX_PROGRESS_BYTES = 8_192
        const val INTERRUPTED_RESULT_TEXT = "Background task interrupted by session restore"
    }
}
