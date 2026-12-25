package top.aaa000111.maid.agent.loop.tasks

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import top.aaa000111.maid.agent.loop.core.ToolEvent
import top.aaa000111.maid.agent.loop.core.ToolRequest
import top.aaa000111.maid.agent.loop.core.ToolResult
import java.util.UUID

/** 完成事件保留登记时的原始句柄。给模型的只有 taskId，不能用它重建句柄。 */
internal class TaskHandle(request: ToolRequest) {
    val taskId: String = UUID.randomUUID().toString()
    val sessionId = request.sessionId
    val round = request.round
    val callId = request.call.callId
    val toolName = request.call.name
}

internal data class CollectedTask(val handle: TaskHandle, val result: ToolResult)

internal sealed interface TaskClaim {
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
 * 一个会话的一次运行独占一个实例。只接收纯文本完成事件，不持有执行任务或启动协程。
 * wait 和 yield 共用一次性领取语义。旧 AgentManager 的 ID 属于各自实例，waitTask 可
 * 重复读取，不能直接改为转发到这里。
 */
internal class RunTaskResultStore(
    private val sessionId: String,
    private val runId: Long,
) {
    private class PendingTask(val handle: TaskHandle) {
        val finished = CompletableDeferred<Unit>()
    }

    private val lock = Any()
    private val pending = mutableMapOf<String, PendingTask>()
    private val ready = linkedMapOf<String, CollectedTask>()
    private var yieldSignal: CompletableDeferred<Unit>? = null
    private var cancelled = false

    init {
        require(sessionId.isNotBlank())
    }

    /** 由调用方在完成授权与参数校验后登记。只保留归属信息，不保存工具参数。 */
    fun register(request: ToolRequest): TaskHandle? {
        if (request.sessionId != sessionId || request.round.runId != runId) return null
        if (request.call.callId.isBlank() || request.call.name.isBlank()) return null
        val handle = TaskHandle(request)
        synchronized(lock) {
            if (cancelled) return null
            pending[handle.taskId] = PendingTask(handle)
        }
        return handle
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
        }
        // 在锁外恢复等待者，避免在临界区运行调用方的协程。
        task.finished.complete(Unit)
        wakeYield?.complete(Unit)
        return true
    }

    fun wait(taskId: String): TaskClaim = synchronized(lock) {
        if (cancelled) return TaskClaim.Cancelled
        ready.remove(taskId)?.let { return TaskClaim.Ready(listOf(it)) }
        val task = pending[taskId] ?: return TaskClaim.UnknownTask
        TaskClaim.Pending(task.finished)
    }

    /** 一次取走此刻全部就绪结果。仍有未完成任务且没有就绪结果时才等待。 */
    fun yield(): TaskClaim = synchronized(lock) {
        if (cancelled) return TaskClaim.Cancelled
        if (ready.isNotEmpty()) {
            val results = ready.values.toList()
            ready.clear()
            return TaskClaim.Ready(results)
        }
        if (pending.isEmpty()) return TaskClaim.NoPendingTasks
        val signal = yieldSignal ?: CompletableDeferred<Unit>().also { yieldSignal = it }
        TaskClaim.Pending(signal)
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
            yieldSignal = null
        }
        signals.forEach { it.complete(Unit) }
    }
}
